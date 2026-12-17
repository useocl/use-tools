"""Raw JSON-RPC smoke test for the USE language server (task L1).

No LSP client library is used: the LSP base protocol frames
(``Content-Length: N\\r\\n\\r\\n<json>``) are written and read by hand, so this
test also doubles as a check that the server speaks the wire protocol correctly
and never writes anything but frames to stdout.

It covers:

* a clean session: ``initialize`` -> ``initialized`` -> ``didOpen`` a ``.soil``
  document with a syntax error -> read the ``textDocument/publishDiagnostics``
  notification -> ``shutdown`` -> ``exit``;
* robustness: feeding invalid UTF-8 bytes and a truncated frame must not crash
  the server (it stays alive or exits cleanly, never hangs).

The server jar defaults to this worktree's ``use-lsp/target/use-lsp.jar`` and
can be overridden with ``USE_LSP_CMD`` (a shlex-split command string).
"""
from __future__ import annotations

import json
import os
import shlex
import subprocess
import sys
import time
from pathlib import Path

import pytest

REPO_ROOT = Path(__file__).resolve().parents[1]
DEFAULT_JAR = REPO_ROOT / "use-lsp" / "target" / "use-lsp.jar"


def server_command() -> list[str]:
    raw = os.environ.get("USE_LSP_CMD")
    if raw and raw.strip():
        return shlex.split(raw)
    return ["java", "-Djava.awt.headless=true", "-jar", str(DEFAULT_JAR)]


def _frame(obj: dict) -> bytes:
    body = json.dumps(obj).encode("utf-8")
    header = f"Content-Length: {len(body)}\r\n\r\n".encode("ascii")
    return header + body


def _read_message(proc: subprocess.Popen, timeout: float = 10.0) -> dict | None:
    """Read one LSP frame from the server's stdout, or None on EOF/timeout."""
    deadline = time.time() + timeout
    # Read headers line by line until a blank line.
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


def test_initialize_didopen_diagnostics_shutdown_exit():
    proc = _start()
    try:
        proc.stdin.write(_frame({
            "jsonrpc": "2.0", "id": 1, "method": "initialize",
            "params": {"processId": None, "rootUri": None, "capabilities": {}},
        }))
        proc.stdin.flush()
        init = _read_response(proc, 1)
        assert init is not None, "no initialize response"
        assert init.get("id") == 1
        assert "result" in init
        caps = init["result"]["capabilities"]
        assert "textDocumentSync" in caps

        proc.stdin.write(_frame({
            "jsonrpc": "2.0", "method": "initialized", "params": {},
        }))
        proc.stdin.flush()

        # Open a .soil document with a syntax error.
        proc.stdin.write(_frame({
            "jsonrpc": "2.0", "method": "textDocument/didOpen",
            "params": {"textDocument": {
                "uri": "file:///smoke.soil", "languageId": "soil",
                "version": 1, "text": "!a.n := \n",
            }},
        }))
        proc.stdin.flush()

        # Expect a publishDiagnostics notification with at least one error.
        diag = None
        for _ in range(5):
            msg = _read_message(proc)
            if msg is None:
                break
            if msg.get("method") == "textDocument/publishDiagnostics":
                diag = msg
                break
        assert diag is not None, "no publishDiagnostics received"
        diags = diag["params"]["diagnostics"]
        assert any(d.get("severity") == 1 for d in diags), (
            f"expected an Error (severity 1) diagnostic, got {diags}"
        )

        # Shutdown then exit.
        proc.stdin.write(_frame({"jsonrpc": "2.0", "id": 2, "method": "shutdown"}))
        proc.stdin.flush()
        shut = _read_message(proc)
        assert shut is not None and shut.get("id") == 2

        proc.stdin.write(_frame({"jsonrpc": "2.0", "method": "exit"}))
        proc.stdin.flush()
        proc.stdin.close()
        proc.wait(timeout=10)
    finally:
        if proc.poll() is None:
            proc.kill()
            proc.wait(timeout=10)


def test_invalid_utf8_and_truncated_frame_do_not_crash():
    proc = _start()
    try:
        proc.stdin.write(_frame({
            "jsonrpc": "2.0", "id": 1, "method": "initialize",
            "params": {"processId": None, "rootUri": None, "capabilities": {}},
        }))
        proc.stdin.flush()
        init = _read_response(proc, 1)
        assert init is not None and init.get("id") == 1

        # Invalid UTF-8 body of the declared length: must not kill the server.
        bad = b"\xff\xfe\xfa\xfb"
        proc.stdin.write(f"Content-Length: {len(bad)}\r\n\r\n".encode("ascii") + bad)
        proc.stdin.flush()

        # A truncated frame: header declares more bytes than are sent.
        proc.stdin.write(b"Content-Length: 1000\r\n\r\n{\"jsonrpc\":\"2.0\"")
        proc.stdin.flush()
        time.sleep(0.5)

        # The process must still be alive (not crashed) after the garbage.
        assert proc.poll() is None, "server crashed on invalid UTF-8 / truncated frame"

        # Close stdin: the server must exit (not hang) within the timeout.
        proc.stdin.close()
        try:
            proc.wait(timeout=10)
        except subprocess.TimeoutExpired:
            pytest.fail("server hung after EOF on a truncated frame")
    finally:
        if proc.poll() is None:
            proc.kill()
            proc.wait(timeout=10)
