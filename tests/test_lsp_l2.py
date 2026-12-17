"""Raw JSON-RPC test for the USE language server's L2 features (task L2).

No LSP client library is used: the base-protocol frames
(``Content-Length: N\\r\\n\\r\\n<json>``) are written and read by hand, exercising
``textDocument/documentSymbol`` and ``textDocument/hover`` on the shipped fixture
over real stdio against the built jar.

The server jar defaults to this worktree's ``use-lsp/target/use-lsp.jar`` and can
be overridden with ``USE_LSP_CMD`` (a shlex-split command string).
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
FIXTURE = REPO_ROOT / "use-lsp" / "src" / "test" / "resources" / "l2" / "library.use"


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
    """Read messages until the response with ``want_id`` arrives (skip notifications)."""
    deadline = time.time() + timeout
    while time.time() < deadline:
        msg = _read_message(proc, timeout=deadline - time.time())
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


def _initialize(proc: subprocess.Popen) -> dict:
    proc.stdin.write(_frame({
        "jsonrpc": "2.0", "id": 1, "method": "initialize",
        "params": {"processId": None, "rootUri": None, "capabilities": {}},
    }))
    proc.stdin.flush()
    init = _read_response(proc, 1)
    assert init is not None and "result" in init, "no initialize response"
    proc.stdin.write(_frame({"jsonrpc": "2.0", "method": "initialized", "params": {}}))
    proc.stdin.flush()
    return init


def _open(proc: subprocess.Popen, uri: str, lang: str, text: str) -> None:
    proc.stdin.write(_frame({
        "jsonrpc": "2.0", "method": "textDocument/didOpen",
        "params": {"textDocument": {
            "uri": uri, "languageId": lang, "version": 1, "text": text,
        }},
    }))
    proc.stdin.flush()


def _flatten(symbols: list) -> list:
    """Depth-first flatten of a DocumentSymbol tree into (name, kind) pairs."""
    out = []
    for s in symbols:
        out.append((s.get("name"), s.get("kind")))
        out.extend(_flatten(s.get("children") or []))
    return out


def test_initialize_declares_l2_capabilities():
    proc = _start()
    try:
        init = _initialize(proc)
        caps = init["result"]["capabilities"]
        assert caps.get("documentSymbolProvider"), "documentSymbolProvider advertised"
        assert caps.get("definitionProvider"), "definitionProvider advertised"
        assert caps.get("hoverProvider"), "hoverProvider advertised"
        proc.stdin.write(_frame({"jsonrpc": "2.0", "id": 99, "method": "shutdown"}))
        proc.stdin.flush()
        _read_response(proc, 99)
        proc.stdin.write(_frame({"jsonrpc": "2.0", "method": "exit"}))
        proc.stdin.flush()
        proc.stdin.close()
        proc.wait(timeout=10)
    finally:
        if proc.poll() is None:
            proc.kill()
            proc.wait(timeout=10)


def test_document_symbol_and_hover_on_fixture():
    text = FIXTURE.read_text(encoding="utf-8")
    proc = _start()
    try:
        _initialize(proc)
        uri = "file:///library.use"
        _open(proc, uri, "use", text)

        # documentSymbol
        proc.stdin.write(_frame({
            "jsonrpc": "2.0", "id": 2, "method": "textDocument/documentSymbol",
            "params": {"textDocument": {"uri": uri}},
        }))
        proc.stdin.flush()
        resp = _read_response(proc, 2)
        assert resp is not None and "result" in resp, "documentSymbol response"
        symbols = resp["result"]
        assert len(symbols) == 1, f"one top-level model symbol, got {symbols}"
        assert symbols[0]["name"] == "Library"
        flat = _flatten(symbols)
        names = {n for (n, _k) in flat}
        for expected in ["Library", "Genre", "fiction", "Member", "name", "limit",
                         "borrow", "Buch", "shelfLife", "Borrows"]:
            assert expected in names, f"symbol {expected!r} present; got {sorted(names)}"

        # Buch's name selection range: the astral emoji before it makes the
        # UTF-16 column 15 (0-based), line 15.
        buch = _find(symbols, "Buch")
        assert buch is not None
        start = buch["selectionRange"]["start"]
        assert start["line"] == 15 and start["character"] == 15, (
            f"Buch name at line 15 char 15 (UTF-16), got {start}"
        )

        # hover on the attribute 'limit' (line 7, char 2 -> click char 3)
        proc.stdin.write(_frame({
            "jsonrpc": "2.0", "id": 3, "method": "textDocument/hover",
            "params": {"textDocument": {"uri": uri},
                       "position": {"line": 7, "character": 3}},
        }))
        proc.stdin.flush()
        hv = _read_response(proc, 3)
        assert hv is not None and "result" in hv, "hover response"
        contents = hv["result"]["contents"]
        value = contents["value"] if isinstance(contents, dict) else str(contents)
        assert "limit : Integer" in value, f"attribute hover; got {value!r}"
        assert "Member" in value, f"owning class in hover; got {value!r}"

        # shutdown / exit
        proc.stdin.write(_frame({"jsonrpc": "2.0", "id": 4, "method": "shutdown"}))
        proc.stdin.flush()
        _read_response(proc, 4)
        proc.stdin.write(_frame({"jsonrpc": "2.0", "method": "exit"}))
        proc.stdin.flush()
        proc.stdin.close()
        proc.wait(timeout=10)
    finally:
        if proc.poll() is None:
            proc.kill()
            proc.wait(timeout=10)


def _find(symbols: list, name: str) -> dict | None:
    for s in symbols:
        if s.get("name") == name:
            return s
        found = _find(s.get("children") or [], name)
        if found is not None:
            return found
    return None
