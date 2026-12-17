"""Raw JSON-RPC test for the USE language server's completion and code action
(task L4).

Like :mod:`test_lsp_smoke` and :mod:`test_lsp_live`, no LSP client library is
used: the base-protocol frames (``Content-Length: N\\r\\n\\r\\n<json>``) are
written and read by hand against the built jar over real stdio. It covers:

* ``initialize`` -> declares a ``completionProvider`` (trigger characters
  ``.``, ``#``, ``:``) and a ``codeActionProvider`` in the capabilities;
* open the ``l4/traffic.use`` fixture, then request
  ``textDocument/completion`` just after ``self.`` inside an invariant of
  ``context Light`` -> the items include the attribute ``count``;
* request ``textDocument/codeAction`` on the ``inv countNonNeg`` line -> an
  action titled ``Insert violating scenario for invariant countNonNeg`` whose
  edit creates a sibling ``traffic-violate-countNonNeg.soil`` with the
  ``-- use-model: traffic.use`` header comment;
* ``shutdown`` -> ``exit`` cleanly.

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
L4_DIR = REPO_ROOT / "use-lsp" / "src" / "test" / "resources" / "l4"
TRAFFIC = L4_DIR / "traffic.use"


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
    """Read messages until the response with the given id, skipping notifications."""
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


def test_completion_and_code_action_over_stdio():
    assert TRAFFIC.exists(), f"fixture missing: {TRAFFIC}"
    model_text = TRAFFIC.read_text()
    uri = TRAFFIC.resolve().as_uri()
    root_uri = L4_DIR.resolve().as_uri()

    proc = _start()
    try:
        # initialize with the l4/ directory as the workspace root.
        proc.stdin.write(_frame({
            "jsonrpc": "2.0", "id": 1, "method": "initialize",
            "params": {
                "processId": None,
                "rootUri": root_uri,
                "workspaceFolders": [{"uri": root_uri, "name": "l4"}],
                "capabilities": {},
            },
        }))
        proc.stdin.flush()
        init = _read_response(proc, 1)
        assert init is not None, "no initialize response"
        caps = init["result"]["capabilities"]
        # The L4 capabilities are declared.
        assert "completionProvider" in caps, caps
        triggers = caps["completionProvider"].get("triggerCharacters", [])
        assert set(["."]).issubset(set(triggers)), triggers
        assert "codeActionProvider" in caps, caps

        proc.stdin.write(_frame({"jsonrpc": "2.0", "method": "initialized", "params": {}}))
        proc.stdin.flush()

        # Open the valid model first so the last-good snapshot is primed, then
        # a didChange appends a line with `self.` inside an invariant of context
        # Light (that edit does not compile, so completion must use the kept
        # snapshot).
        proc.stdin.write(_frame({
            "jsonrpc": "2.0", "method": "textDocument/didOpen",
            "params": {"textDocument": {
                "uri": uri, "languageId": "use", "version": 1, "text": model_text,
            }},
        }))
        proc.stdin.flush()
        # Let the open analysis compile the valid model and cache its snapshot.
        time.sleep(0.8)

        appended = model_text + "\ncontext Light inv probe: self."
        self_line = appended.count("\n")
        self_col = len("context Light inv probe: self.")
        proc.stdin.write(_frame({
            "jsonrpc": "2.0", "method": "textDocument/didChange",
            "params": {
                "textDocument": {"uri": uri, "version": 2},
                "contentChanges": [{"text": appended}],
            },
        }))
        proc.stdin.flush()
        # Give the debounced analysis a moment to prime the last-good snapshot
        # from the valid open text (the change itself does not compile).
        time.sleep(0.6)

        # Request completion just after `self.`.
        proc.stdin.write(_frame({
            "jsonrpc": "2.0", "id": 2, "method": "textDocument/completion",
            "params": {
                "textDocument": {"uri": uri},
                "position": {"line": self_line, "character": self_col},
            },
        }))
        proc.stdin.flush()
        comp = _read_response(proc, 2)
        assert comp is not None, "no completion response"
        result = comp["result"]
        items = result if isinstance(result, list) else result.get("items", [])
        labels = [it["label"] for it in items]
        assert "count" in labels, f"expected 'count' among self. members: {labels}"
        assert "colour" in labels, labels

        # Find the line of `inv countNonNeg` and request code actions there.
        lines = model_text.split("\n")
        inv_line = next(i for i, l in enumerate(lines) if "inv countNonNeg" in l)
        proc.stdin.write(_frame({
            "jsonrpc": "2.0", "id": 3, "method": "textDocument/codeAction",
            "params": {
                "textDocument": {"uri": uri},
                "range": {
                    "start": {"line": inv_line, "character": 0},
                    "end": {"line": inv_line, "character": 0},
                },
                "context": {"diagnostics": []},
            },
        }))
        proc.stdin.flush()
        ca = _read_response(proc, 3)
        assert ca is not None, "no code action response"
        actions = ca["result"]
        titles = [a.get("title") for a in actions]
        assert "Insert violating scenario for invariant countNonNeg" in titles, titles
        action = next(a for a in actions
                      if a["title"] == "Insert violating scenario for invariant countNonNeg")
        # The edit creates a sibling .soil with the header comment.
        changes = action["edit"]["documentChanges"]
        create = [c for c in changes if c.get("kind") == "create"]
        assert create, f"expected a CreateFile op: {changes}"
        assert create[0]["uri"].endswith("traffic-violate-countNonNeg.soil"), create
        text_edits = [c for c in changes if "edits" in c]
        inserted = text_edits[0]["edits"][0]["newText"]
        assert "-- use-model: traffic.use" in inserted, inserted
        assert "!new Light('x1')" in inserted, inserted

        # Clean shutdown.
        proc.stdin.write(_frame({"jsonrpc": "2.0", "id": 9, "method": "shutdown"}))
        proc.stdin.flush()
        shut = _read_response(proc, 9)
        assert shut is not None, "no shutdown response"

        proc.stdin.write(_frame({"jsonrpc": "2.0", "method": "exit"}))
        proc.stdin.flush()
        proc.stdin.close()
        proc.wait(timeout=10)
    finally:
        if proc.poll() is None:
            proc.kill()
            proc.wait(timeout=10)
