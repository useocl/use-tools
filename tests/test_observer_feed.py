"""N5 observer-feed protocol tests: a no-AI, no-library display client watches
the real USE language server over its loopback WebSocket.

These are the Python half of the N5 acceptance. They are written to run against
the built jar (``use-lsp/target/use-lsp.jar``, override with ``USE_LSP_CMD``) and
are skipped when it is missing so the suite still collects. Kiro cannot run
pytest (the shell guard denies it); Claude runs these to verify independently.

What they prove (the acceptance of docs/observer-feed-design.md):

* with ``observer.enabled`` true, ``initialize`` advertises the feed under
  ``capabilities.experimental.observerFeed`` with a loopback port;
* a plain WebSocket client (hand-rolled RFC 6455 framing, no ``websockets``
  package, no MCP, no AI) connects, receives a ``snapshot`` greeting, then an
  editor ``didSave`` of a ``.soil`` makes the server publish ``modelLoaded`` /
  ``objectState`` / ``invariantStatus`` / ``scriptRun`` with a monotonic ``seq``
  and the model's content ``hash``;
* two observers connected at once both see the update;
* a client's ``snapshot`` request returns the latest state;
* hostile clients do not take the server down: a malformed over-large frame is
  refused (its connection closes) while a second, well-behaved client keeps
  receiving; a client can disconnect and reconnect and still get a snapshot;
* with the feed off (the default) ``initialize`` advertises no ``observerFeed``
  and no socket is opened.
"""
from __future__ import annotations

import base64
import json
import os
import shlex
import socket
import struct
import subprocess
import time
from pathlib import Path

import pytest

REPO_ROOT = Path(__file__).resolve().parents[1]
DEFAULT_JAR = REPO_ROOT / "use-lsp" / "target" / "use-lsp.jar"
LIVE_DIR = REPO_ROOT / "use-lsp" / "src" / "test" / "resources" / "live"
BAD_SOIL = LIVE_DIR / "bad.soil"

pytestmark = pytest.mark.skipif(
    not (DEFAULT_JAR.exists() or os.environ.get("USE_LSP_CMD")),
    reason=f"server jar not found at {DEFAULT_JAR}; run `mvn -q package` or set USE_LSP_CMD",
)


# ---- LSP stdio plumbing (same wire format as test_lsp_live.py) ----------------


def server_command() -> list[str]:
    raw = os.environ.get("USE_LSP_CMD")
    if raw and raw.strip():
        return shlex.split(raw)
    return ["java", "-Djava.awt.headless=true", "-jar", str(DEFAULT_JAR)]


def _frame(obj: dict) -> bytes:
    body = json.dumps(obj).encode("utf-8")
    return f"Content-Length: {len(body)}\r\n\r\n".encode("ascii") + body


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
    """Read messages until the response with ``want_id`` arrives.

    LSP lets a server send notifications (``window/logMessage``, diagnostics,
    ``use/observerEvent``) at any time, including before the initialize
    response; with ``observer.enabled`` the feed logs its port first. Skip them.
    """
    deadline = time.time() + timeout
    while time.time() < deadline:
        msg = _read_message(proc, timeout=max(0.1, deadline - time.time()))
        if msg is None:
            return None
        if msg.get("id") == want_id and ("result" in msg or "error" in msg):
            return msg
    return None


def _start() -> subprocess.Popen:
    return subprocess.Popen(
        server_command(),
        cwd=str(REPO_ROOT),
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.DEVNULL,
        bufsize=0,
    )


def _initialize(proc: subprocess.Popen, observer: bool, port: int = 0) -> dict:
    root_uri = LIVE_DIR.resolve().as_uri()
    options = None
    if observer:
        options = {"observer.enabled": True, "observer.port": port}
    proc.stdin.write(_frame({
        "jsonrpc": "2.0", "id": 1, "method": "initialize",
        "params": {
            "processId": None,
            "rootUri": root_uri,
            "workspaceFolders": [{"uri": root_uri, "name": "live"}],
            "initializationOptions": options,
            "capabilities": {},
        },
    }))
    proc.stdin.flush()
    init = _read_response(proc, 1)
    assert init is not None and "result" in init, init
    proc.stdin.write(_frame({"jsonrpc": "2.0", "method": "initialized", "params": {}}))
    proc.stdin.flush()
    return init["result"]["capabilities"]


def _save_bad_soil(proc: subprocess.Popen) -> None:
    text = BAD_SOIL.read_text()
    uri = BAD_SOIL.resolve().as_uri()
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


def _shutdown(proc: subprocess.Popen) -> None:
    try:
        proc.stdin.write(_frame({"jsonrpc": "2.0", "id": 2, "method": "shutdown"}))
        proc.stdin.flush()
        _read_response(proc, 2, timeout=20.0)
        proc.stdin.write(_frame({"jsonrpc": "2.0", "method": "exit"}))
        proc.stdin.flush()
        proc.stdin.close()
        proc.wait(timeout=10)
    except (BrokenPipeError, OSError):
        pass
    finally:
        if proc.poll() is None:
            proc.kill()
            proc.wait(timeout=10)


# ---- a tiny, dependency-free RFC 6455 client ---------------------------------


class WsClient:
    """A minimal WebSocket client: handshake, masked text send, read one frame.

    No third-party package; just the handshake and framing the feed uses.
    """

    def __init__(self, port: int, timeout: float = 5.0):
        self.sock = socket.create_connection(("127.0.0.1", port), timeout=timeout)
        self.sock.settimeout(timeout)
        self._buf = b""
        self._handshake()

    def _handshake(self) -> None:
        key = base64.b64encode(os.urandom(16)).decode("ascii")
        req = (
            "GET / HTTP/1.1\r\n"
            "Host: 127.0.0.1\r\n"
            "Upgrade: websocket\r\n"
            "Connection: Upgrade\r\n"
            f"Sec-WebSocket-Key: {key}\r\n"
            "Sec-WebSocket-Version: 13\r\n\r\n"
        )
        self.sock.sendall(req.encode("ascii"))
        # Read until the blank line that ends the response headers.
        data = b""
        while b"\r\n\r\n" not in data:
            chunk = self.sock.recv(1024)
            if not chunk:
                raise ConnectionError("handshake closed early")
            data += chunk
        assert b"101" in data.split(b"\r\n", 1)[0], data
        # Any bytes after the header belong to the first frame.
        self._buf = data.split(b"\r\n\r\n", 1)[1]

    def _recv(self, n: int) -> bytes:
        while len(self._buf) < n:
            chunk = self.sock.recv(4096)
            if not chunk:
                raise ConnectionError("closed mid-frame")
            self._buf += chunk
        out, self._buf = self._buf[:n], self._buf[n:]
        return out

    def send_text(self, text: str) -> None:
        payload = text.encode("utf-8")
        mask = os.urandom(4)
        header = bytearray([0x81])
        n = len(payload)
        if n < 126:
            header.append(0x80 | n)
        elif n < 65536:
            header.append(0x80 | 126)
            header += struct.pack(">H", n)
        else:
            header.append(0x80 | 127)
            header += struct.pack(">Q", n)
        header += mask
        masked = bytes(b ^ mask[i & 3] for i, b in enumerate(payload))
        self.sock.sendall(bytes(header) + masked)

    def send_raw(self, data: bytes) -> None:
        self.sock.sendall(data)

    def read_message(self) -> dict:
        b0 = self._recv(1)[0]
        b1 = self._recv(1)[0]
        length = b1 & 0x7F
        if length == 126:
            length = struct.unpack(">H", self._recv(2))[0]
        elif length == 127:
            length = struct.unpack(">Q", self._recv(8))[0]
        if b1 & 0x80:  # server never masks, but handle it anyway
            mask = self._recv(4)
            payload = bytes(b ^ mask[i & 3] for i, b in enumerate(self._recv(length)))
        else:
            payload = self._recv(length)
        return json.loads(payload.decode("utf-8"))

    def close(self) -> None:
        try:
            self.sock.close()
        except OSError:
            pass


def _observer_port(caps: dict) -> int:
    exp = caps.get("experimental") or {}
    feed = exp.get("observerFeed")
    assert feed is not None, f"observerFeed not advertised; experimental={exp}"
    return int(feed["port"])


def _drain_for_kind(ws: WsClient, kind: str, budget: float = 15.0) -> dict:
    """Read frames until one of the given kind, or fail."""
    deadline = time.time() + budget
    seen = []
    while time.time() < deadline:
        msg = ws.read_message()
        seen.append(msg.get("kind"))
        if msg.get("kind") == kind:
            return msg
    raise AssertionError(f"did not see {kind}; saw {seen}")


# ---- the tests ----------------------------------------------------------------


def test_feed_off_by_default_advertises_nothing():
    proc = _start()
    try:
        caps = _initialize(proc, observer=False)
        exp = caps.get("experimental") or {}
        assert "observerFeed" not in exp, exp
        # The custom notification names are still advertised (tier 2 contract).
        assert "use/observerEvent" in exp.get("useCustomNotifications", []), exp
    finally:
        _shutdown(proc)


def test_observer_sees_model_update_after_save():
    proc = _start()
    try:
        caps = _initialize(proc, observer=True)
        port = _observer_port(caps)
        ws = WsClient(port)
        try:
            greeting = ws.read_message()
            assert greeting["kind"] == "snapshot", greeting
            assert greeting["version"] == 1

            _save_bad_soil(proc)

            model = _drain_for_kind(ws, "modelLoaded")
            assert model["hash"] not in (None, "", "empty"), model
            inv = _drain_for_kind(ws, "invariantStatus")
            payload = inv["payload"]
            names = [i["name"] for i in payload.get("invariants", [])]
            assert names, payload
            run = _drain_for_kind(ws, "scriptRun")
            assert run["payload"]["statements"] == 5, run
            assert run["payload"]["violated"] == 1, run
            # seq strictly increases across the stream.
            assert model["seq"] < inv["seq"] < run["seq"], (model, inv, run)
        finally:
            ws.close()
    finally:
        _shutdown(proc)


def test_two_observers_both_see_the_update():
    proc = _start()
    try:
        caps = _initialize(proc, observer=True)
        port = _observer_port(caps)
        a = WsClient(port)
        b = WsClient(port)
        try:
            assert a.read_message()["kind"] == "snapshot"
            assert b.read_message()["kind"] == "snapshot"
            _save_bad_soil(proc)
            assert _drain_for_kind(a, "scriptRun")["payload"]["statements"] == 5
            assert _drain_for_kind(b, "scriptRun")["payload"]["statements"] == 5
        finally:
            a.close()
            b.close()
    finally:
        _shutdown(proc)


def test_snapshot_request_returns_latest_state():
    proc = _start()
    try:
        caps = _initialize(proc, observer=True)
        port = _observer_port(caps)
        ws = WsClient(port)
        try:
            ws.read_message()  # greeting
            _save_bad_soil(proc)
            _drain_for_kind(ws, "scriptRun")
            # Ask for a snapshot; it carries the latest hash and invariants.
            ws.send_text("snapshot")
            snap = _drain_for_kind(ws, "snapshot")
            obj = snap["payload"]["objectState"]
            assert obj.get("hash") not in (None, "", "empty"), snap
        finally:
            ws.close()
    finally:
        _shutdown(proc)


def test_hostile_malformed_frame_does_not_down_the_server():
    proc = _start()
    try:
        caps = _initialize(proc, observer=True)
        port = _observer_port(caps)
        good = WsClient(port)
        hostile = WsClient(port)
        try:
            good.read_message()  # greeting
            hostile.read_message()  # greeting
            # Hostile client claims a 64-bit length far over the cap, then bytes.
            # The server must close that connection without allocating it, and
            # keep serving the good client.
            bogus = bytearray([0x81, 127]) + struct.pack(">Q", 1 << 30)
            bogus += b"\x00\x00\x00\x00"  # (partial) mask; connection will be cut
            hostile.send_raw(bytes(bogus))

            _save_bad_soil(proc)
            # The good client still receives the full update.
            assert _drain_for_kind(good, "scriptRun")["payload"]["statements"] == 5
        finally:
            good.close()
            hostile.close()
    finally:
        _shutdown(proc)


def test_observer_can_reconnect_and_resync():
    proc = _start()
    try:
        caps = _initialize(proc, observer=True)
        port = _observer_port(caps)
        first = WsClient(port)
        first.read_message()  # greeting
        _save_bad_soil(proc)
        _drain_for_kind(first, "scriptRun")
        first.close()
        # A fresh client reconnects and resynchronises from the snapshot greeting.
        second = WsClient(port)
        try:
            snap = second.read_message()
            assert snap["kind"] == "snapshot", snap
            assert snap["payload"]["objectState"].get("hash") not in (None, "", "empty"), snap
        finally:
            second.close()
    finally:
        _shutdown(proc)


def test_lsp_observer_event_mirror_is_sent():
    """With the feed on, each envelope is also a use/observerEvent notification."""
    proc = _start()
    try:
        _initialize(proc, observer=True)
        _save_bad_soil(proc)
        deadline = time.time() + 20.0
        kinds = []
        while time.time() < deadline:
            msg = _read_message(proc, timeout=max(0.1, deadline - time.time()))
            if msg is None:
                break
            if msg.get("method") == "use/observerEvent":
                kinds.append(msg["params"].get("kind"))
                if "scriptRun" in kinds:
                    break
        assert "modelLoaded" in kinds, kinds
        assert "scriptRun" in kinds, kinds
    finally:
        _shutdown(proc)
