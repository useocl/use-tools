#!/usr/bin/env python3
"""lsp_conformance.py - prove that a launch command speaks the USE LSP correctly.

Runs one fixed LSP session over the stdio of a given launch command, using
hand-written ``Content-Length`` framing (no LSP client library, Python 3
standard library only). It checks:

  1. ``initialize`` returns server capabilities (with ``textDocumentSync``);
  2. a ``.soil`` document with a syntax error yields ``publishDiagnostics``
     with at least one Error on the expected line;
  3. a ``.use`` document with a syntax error yields ``publishDiagnostics``
     with at least one Error on the expected line;
  4. ``textDocument/codeLens`` on a valid ``.use`` document returns at least
     one lens;
  5. ``shutdown`` + ``exit`` and the process terminates within 5 s.

It prints one ``ok``/``FAIL`` line per check and exits:
  0  all checks passed
  1  at least one check failed
  2  the launch command could not be started

It never reads a file outside ``--root`` (it sends inline document text only;
diagnostics are computed by the server from that text, not from disk), and it
never leaves a child process behind: the child is killed on any timeout or error.

Usage:
    lsp_conformance.py --cmd "<launch command>" [--root DIR]

Example (against a built distribution):
    lsp_conformance.py --cmd "dist/re-use-*/bin/re-use lsp"
"""
from __future__ import annotations

import argparse
import glob
import json
import os
import select
import shlex
import subprocess
import sys
import threading
import time
from pathlib import Path

# ---- document texts: deterministic errors on a known (zero-based) line -------

# A .soil script whose second line is a syntax error. Line 0 is a comment so
# the error maps to line index 1.
SOIL_BAD = "-- conformance soil\n!x := \n"
SOIL_BAD_ERROR_LINE = 1

# A .use model whose second line is a syntax error (illegal characters after a
# class name). Line 0 is the model header; the error is on line index 1.
USE_BAD = "model Conformance\nclass A ???\nend\n"
USE_BAD_ERROR_LINE = 1

# A valid .use model: the analyzer always emits at least a file-total code lens
# for a model that compiles.
USE_GOOD = (
    "model Good\n"
    "class Person\n"
    "  attributes\n"
    "    name : String\n"
    "end\n"
)


def frame(obj: dict) -> bytes:
    body = json.dumps(obj).encode("utf-8")
    return f"Content-Length: {len(body)}\r\n\r\n".encode("ascii") + body


class Reader:
    """Reads LSP frames from a stream with a per-read deadline."""

    def __init__(self, stream):
        self.stream = stream

    def _ready(self, deadline: float) -> bool:
        """True when a read will not block; False when the deadline passed first."""
        remaining = deadline - time.time()
        if remaining <= 0:
            return False
        r, _, _ = select.select([self.stream], [], [], remaining)
        return bool(r)

    def _readline(self, deadline: float) -> bytes | None:
        buf = bytearray()
        while time.time() < deadline:
            if not self._ready(deadline):
                return None
            ch = self.stream.read(1)
            if ch == b"":
                return None
            buf += ch
            if ch == b"\n":
                return bytes(buf)
        return None

    def _readn(self, n: int, deadline: float) -> bytes | None:
        buf = bytearray()
        while len(buf) < n and time.time() < deadline:
            if not self._ready(deadline):
                return None
            chunk = self.stream.read(n - len(buf))
            if chunk == b"":
                return None
            buf += chunk
        return bytes(buf) if len(buf) == n else None

    def read_message(self, timeout: float) -> dict | None:
        deadline = time.time() + timeout
        headers: dict[str, str] = {}
        while True:
            line = self._readline(deadline)
            if line is None:
                return None
            if line in (b"\r\n", b"\n", b""):
                break
            text = line.decode("ascii", "replace").strip()
            if ":" in text:
                k, v = text.split(":", 1)
                headers[k.strip().lower()] = v.strip()
        length = int(headers.get("content-length", "0"))
        body = self._readn(length, deadline)
        if body is None:
            return None
        try:
            return json.loads(body.decode("utf-8"))
        except ValueError:
            return None


class Checks:
    def __init__(self) -> None:
        self.failed = False

    def record(self, name: str, ok: bool, detail: str = "") -> None:
        status = "ok" if ok else "FAIL"
        line = f"{status}  {name}"
        if not ok and detail:
            line += f"  - {detail}"
        print(line, flush=True)
        if not ok:
            self.failed = True


def wait_for_diagnostics(reader: Reader, uri: str, timeout: float) -> list | None:
    """Return the diagnostics list for the given uri, or None on timeout."""
    deadline = time.time() + timeout
    while time.time() < deadline:
        msg = reader.read_message(timeout=max(0.1, deadline - time.time()))
        if msg is None:
            return None
        if msg.get("method") == "textDocument/publishDiagnostics":
            params = msg.get("params", {})
            if params.get("uri") == uri:
                return params.get("diagnostics", [])
    return None


def has_error_on_line(diags: list, line: int) -> bool:
    for d in diags:
        if d.get("severity") == 1:  # Error
            rng = d.get("range", {})
            start = rng.get("start", {})
            if start.get("line") == line:
                return True
    return False


_CHILD: list = []


def run(cmd_argv: list[str], root: Path, checks: Checks) -> None:
    root_uri = root.resolve().as_uri()

    try:
        proc = subprocess.Popen(
            cmd_argv,
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            bufsize=0,
        )
    except OSError as e:
        print(f"FAIL  launch  - could not start {cmd_argv!r}: {e}", flush=True)
        sys.exit(2)

    _CHILD.append(proc)
    reader = Reader(proc.stdout)
    killed = False

    def kill() -> None:
        nonlocal killed
        if proc.poll() is None:
            proc.kill()
            try:
                proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                pass
        killed = True

    try:
        # 1. initialize
        proc.stdin.write(frame({
            "jsonrpc": "2.0", "id": 1, "method": "initialize",
            "params": {
                "processId": os.getpid(),
                "rootUri": root_uri,
                "capabilities": {
                    "textDocument": {
                        "synchronization": {},
                        "publishDiagnostics": {},
                        "codeLens": {},
                    },
                    "workspace": {},
                },
            },
        }))
        proc.stdin.flush()
        init = None
        deadline = time.monotonic() + 10.0
        while time.monotonic() < deadline:
            msg = reader.read_message(timeout=max(0.1, deadline - time.monotonic()))
            if msg is None:
                break
            if msg.get("id") == 1 and ("result" in msg or "error" in msg):
                init = msg
                break
        caps = (init or {}).get("result", {}).get("capabilities", {})
        checks.record(
            "initialize returns capabilities",
            init is not None and init.get("id") == 1 and "textDocumentSync" in caps,
            "" if caps else "no capabilities in initialize result",
        )
        if init is None or init.get("id") != 1:
            return  # nothing else can work without an initialize answer

        proc.stdin.write(frame({
            "jsonrpc": "2.0", "method": "initialized", "params": {},
        }))
        proc.stdin.flush()

        # 2. didOpen a .soil with a syntax error
        soil_uri = root_uri + "/conformance.soil"
        proc.stdin.write(frame({
            "jsonrpc": "2.0", "method": "textDocument/didOpen",
            "params": {"textDocument": {
                "uri": soil_uri, "languageId": "soil",
                "version": 1, "text": SOIL_BAD,
            }},
        }))
        proc.stdin.flush()
        soil_diags = wait_for_diagnostics(reader, soil_uri, timeout=10)
        checks.record(
            ".soil syntax error reported as an Error",
            soil_diags is not None and has_error_on_line(soil_diags, SOIL_BAD_ERROR_LINE),
            "no Error on line %d" % SOIL_BAD_ERROR_LINE if soil_diags is not None
            else "no publishDiagnostics within 10 s",
        )

        # 3. didOpen a .use with a syntax error
        use_bad_uri = root_uri + "/conformance-bad.use"
        proc.stdin.write(frame({
            "jsonrpc": "2.0", "method": "textDocument/didOpen",
            "params": {"textDocument": {
                "uri": use_bad_uri, "languageId": "use",
                "version": 1, "text": USE_BAD,
            }},
        }))
        proc.stdin.flush()
        use_diags = wait_for_diagnostics(reader, use_bad_uri, timeout=10)
        checks.record(
            ".use syntax error reported as an Error",
            use_diags is not None and has_error_on_line(use_diags, USE_BAD_ERROR_LINE),
            "no Error on line %d" % USE_BAD_ERROR_LINE if use_diags is not None
            else "no publishDiagnostics within 10 s",
        )

        # 4. codeLens on a valid .use
        use_good_uri = root_uri + "/conformance-good.use"
        proc.stdin.write(frame({
            "jsonrpc": "2.0", "method": "textDocument/didOpen",
            "params": {"textDocument": {
                "uri": use_good_uri, "languageId": "use",
                "version": 1, "text": USE_GOOD,
            }},
        }))
        proc.stdin.flush()
        # Drain the valid document's diagnostics (should be empty) before asking
        # for lenses, so the server has analysed the current version.
        wait_for_diagnostics(reader, use_good_uri, timeout=10)
        proc.stdin.write(frame({
            "jsonrpc": "2.0", "id": 2, "method": "textDocument/codeLens",
            "params": {"textDocument": {"uri": use_good_uri}},
        }))
        proc.stdin.flush()
        lens_resp = None
        deadline = time.time() + 10
        while time.time() < deadline:
            msg = reader.read_message(timeout=max(0.1, deadline - time.time()))
            if msg is None:
                break
            if msg.get("id") == 2:
                lens_resp = msg
                break
        lenses = (lens_resp or {}).get("result") or []
        checks.record(
            "codeLens on a valid .use returns at least one lens",
            isinstance(lenses, list) and len(lenses) >= 1,
            "got %d lenses" % (len(lenses) if isinstance(lenses, list) else -1),
        )

        # 5. shutdown + exit, process terminates within 5 s
        proc.stdin.write(frame({"jsonrpc": "2.0", "id": 3, "method": "shutdown"}))
        proc.stdin.flush()
        shut = reader.read_message(timeout=5)
        proc.stdin.write(frame({"jsonrpc": "2.0", "method": "exit"}))
        proc.stdin.flush()
        try:
            proc.stdin.close()
        except OSError:
            pass
        exited = True
        try:
            proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            exited = False
        checks.record(
            "shutdown/exit terminates within 5 s",
            shut is not None and shut.get("id") == 3 and exited,
            "process did not exit within 5 s" if not exited else "",
        )
    finally:
        kill()


def resolve_cmd(cmd: str) -> list[str]:
    """Shlex-split the command and expand a glob in the program path."""
    argv = shlex.split(cmd)
    if not argv:
        print("FAIL  launch  - empty --cmd", flush=True)
        sys.exit(2)
    matches = sorted(glob.glob(argv[0]))
    if matches:
        argv[0] = matches[0]
    return argv


def main() -> None:
    ap = argparse.ArgumentParser(description="USE LSP conformance checker")
    ap.add_argument("--cmd", required=True, help="launch command (stdio LSP server)")
    ap.add_argument("--root", default=".", help="workspace root (never read outside it)")
    args = ap.parse_args()

    root = Path(args.root).resolve()
    if not root.is_dir():
        print(f"FAIL  launch  - --root {root} is not a directory", flush=True)
        sys.exit(2)

    argv = resolve_cmd(args.cmd)

    checks = Checks()
    # Hard wall-clock guard so a hung server never hangs the whole script.
    done = threading.Event()

    def guard() -> None:
        if not done.wait(60):
            print("FAIL  overall  - conformance run exceeded 60 s", flush=True)
            for c in _CHILD:
                try:
                    c.kill()
                except OSError:
                    pass
            os._exit(1)

    t = threading.Thread(target=guard, daemon=True)
    t.start()
    try:
        run(argv, root, checks)
    finally:
        done.set()

    sys.exit(1 if checks.failed else 0)


if __name__ == "__main__":
    main()
