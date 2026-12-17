"""Raw JSON-RPC test for the USE language server's live invariant diagnostics
(task L3).

Like :mod:`test_lsp_smoke`, no LSP client library is used: the base-protocol
frames (``Content-Length: N\\r\\n\\r\\n<json>``) are written and read by hand, so
this also checks the server speaks the wire protocol for the custom
``use/liveStatus`` notification and the live ``publishDiagnostics``.

It opens and saves ``use-lsp/src/test/resources/live/bad.soil`` (sibling
``items.use``) over real stdio against the built jar, then:

* reads the ``use/liveStatus`` notifications: a ``running`` then a terminal
  ``done`` for the saved script, with ``violated == 1`` (the final state is
  violated by object ``a``);
* reads the live ``textDocument/publishDiagnostics`` for the script and asserts
  there are Warning diagnostics (``severity == 2``) from the ``use-live`` source;
* shuts the server down cleanly (``shutdown`` -> ``exit``).

Hand-computed expectations (verified against USE 7.5.0 by the Java
``UseHostLiveBaselineTest``): bad.soil is
``!new Item('a')`` / ``!a.n := 5`` / ``!a.n := -1`` / ``!a.n := 7`` /
``!a.n := -2``; the final state leaves ``nonNeg`` violated by ``a``.

The jar defaults to this worktree's ``use-lsp/target/use-lsp.jar`` and can be
overridden with ``USE_LSP_CMD`` (a shlex-split command string). Run
``mvn -q package`` first.
"""
from __future__ import annotations

import json
import os
import shlex
import subprocess
import time
from pathlib import Path

import pytest

REPO_ROOT = Path(__file__).resolve().parents[1]
DEFAULT_JAR = REPO_ROOT / "use-lsp" / "target" / "use-lsp.jar"
LIVE_DIR = REPO_ROOT / "use-lsp" / "src" / "test" / "resources" / "live"
BAD_SOIL = LIVE_DIR / "bad.soil"


def server_command() -> list[str]:
    raw = os.environ.get("USE_LSP_CMD")
    if raw and raw.strip():
        return shlex.split(raw)
    return ["java", "-Djava.awt.headless=true", "-jar", str(DEFAULT_JAR)]


def _frame(obj: dict) -> bytes:
    body = json.dumps(obj).encode("utf-8")
    header = f"Content-Length: {len(body)}\r\n\r\n".encode("ascii")
    return header + body


def _readline(proc: subprocess.Popen, deadline: float) -> bytes | None:
    buf = bytearray()
    while time.time() < deadline:
        ch = proc.stdout.read(1)
        if ch == b"":
            return None
        buf += ch
        if ch == b"\n":
            return bytes(buf)
    return None


def _readn(proc: subprocess.Popen, n: int, deadline: float) -> bytes | None:
    buf = bytearray()
    while len(buf) < n and time.time() < deadline:
        chunk = proc.stdout.read(n - len(buf))
        if chunk == b"":
            return None
        buf += chunk
    return bytes(buf) if len(buf) == n else None


def _read_message(proc: subprocess.Popen, timeout: float = 10.0) -> dict | None:
    deadline = time.time() + timeout
    headers: dict[str, str] = {}
    while True:
        line = _readline(proc, deadline)
        if line is None:
            return None
        if line in (b"\r\n", b"\n", b""):
            break
        text = line.decode("ascii", "replace").strip()
        if ":" in text:
            k, v = text.split(":", 1)
            headers[k.strip().lower()] = v.strip()
    length = int(headers.get("content-length", "0"))
    body = _readn(proc, length, deadline)
    if body is None:
        return None
    return json.loads(body.decode("utf-8"))


def _read_response(proc: subprocess.Popen, want_id: int, timeout: float = 10.0) -> dict | None:
    """Read messages until the response with ``want_id`` arrives, skipping the
    notifications LSP lets a server send at any time (also before initialize's)."""
    deadline = time.time() + timeout
    while time.time() < deadline:
        msg = _read_message(proc, timeout=max(0.1, deadline - time.time()))
        if msg is None:
            return None
        if msg.get("id") == want_id and ("result" in msg or "error" in msg):
            return msg
    return None


def _start() -> subprocess.Popen:
    assert DEFAULT_JAR.exists() or os.environ.get("USE_LSP_CMD"), (
        f"server jar not found at {DEFAULT_JAR}; run `mvn -q package` first "
        f"or set USE_LSP_CMD"
    )
    return subprocess.Popen(
        server_command(),
        cwd=str(REPO_ROOT),
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.DEVNULL,
        bufsize=0,
    )


def test_live_diagnostics_on_save_over_stdio():
    assert BAD_SOIL.exists(), f"fixture missing: {BAD_SOIL}"
    text = BAD_SOIL.read_text()
    uri = BAD_SOIL.resolve().as_uri()
    root_uri = LIVE_DIR.resolve().as_uri()

    proc = _start()
    try:
        # initialize with the live/ directory as the workspace root.
        proc.stdin.write(_frame({
            "jsonrpc": "2.0", "id": 1, "method": "initialize",
            "params": {
                "processId": None,
                "rootUri": root_uri,
                "workspaceFolders": [{"uri": root_uri, "name": "live"}],
                "capabilities": {},
            },
        }))
        proc.stdin.flush()
        init = _read_response(proc, 1)
        assert init is not None and init.get("id") == 1, init
        caps = init["result"]["capabilities"]
        # The execute-command capability for use.runScript is declared (L3).
        assert "executeCommandProvider" in caps, caps

        proc.stdin.write(_frame({"jsonrpc": "2.0", "method": "initialized", "params": {}}))
        proc.stdin.flush()

        # didOpen then didSave the .soil (the run happens on save, never on open/edit).
        proc.stdin.write(_frame({
            "jsonrpc": "2.0", "method": "textDocument/didOpen",
            "params": {"textDocument": {
                "uri": uri, "languageId": "soil", "version": 1, "text": text,
            }},
        }))
        proc.stdin.flush()
        proc.stdin.write(_frame({
            "jsonrpc": "2.0", "method": "textDocument/didSave",
            "params": {"textDocument": {"uri": uri}, "text": text},
        }))
        proc.stdin.flush()

        # Collect notifications until we have a terminal use/liveStatus for the
        # script, keeping the latest live publishDiagnostics for it.
        statuses: list[dict] = []
        latest_diags: list[dict] | None = None
        deadline = time.time() + 20.0
        terminal = None
        while time.time() < deadline:
            msg = _read_message(proc, timeout=max(0.1, deadline - time.time()))
            if msg is None:
                break
            method = msg.get("method")
            if method == "use/liveStatus":
                params = msg["params"]
                if params.get("uri") == uri:
                    statuses.append(params)
                    if params.get("state") in ("done", "cancelled", "skipped"):
                        terminal = params
                        break
            elif method == "textDocument/publishDiagnostics":
                params = msg["params"]
                if params.get("uri") == uri:
                    latest_diags = params.get("diagnostics", [])

        assert statuses, "expected at least one use/liveStatus notification"
        assert statuses[0]["state"] == "running", statuses
        assert terminal is not None, f"no terminal status; got {statuses}"
        assert terminal["state"] == "done", terminal
        # Final state of bad.soil is violated by exactly one invariant.
        assert terminal["violated"] == 1, terminal
        assert terminal["statements"] == 5, terminal

        # One more read to make sure we have the final live publish (it may have
        # arrived just after the terminal status).
        if latest_diags is None:
            extra = _read_message(proc, timeout=2.0)
            if extra and extra.get("method") == "textDocument/publishDiagnostics" \
                    and extra["params"].get("uri") == uri:
                latest_diags = extra["params"]["diagnostics"]

        assert latest_diags is not None, "no publishDiagnostics for the script"
        live_warnings = [
            d for d in latest_diags
            if d.get("source") == "use-live" and d.get("severity") == 2
        ]
        assert live_warnings, f"expected use-live Warning diagnostics; got {latest_diags}"

        # Clean shutdown.
        proc.stdin.write(_frame({"jsonrpc": "2.0", "id": 2, "method": "shutdown"}))
        proc.stdin.flush()
        shut = _read_response(proc, 2, timeout=20.0)
        assert shut is not None and shut.get("id") == 2, shut

        proc.stdin.write(_frame({"jsonrpc": "2.0", "method": "exit"}))
        proc.stdin.flush()
        proc.stdin.close()
        proc.wait(timeout=10)
    finally:
        if proc.poll() is None:
            proc.kill()
            proc.wait(timeout=10)
