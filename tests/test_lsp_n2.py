"""Raw JSON-RPC test for references, document highlight and rename (task N2).

Real stdio against the built jar (``use-lsp/target/use-lsp.jar`` or ``USE_LSP_CMD``),
no LSP client library, on copies of ``use-lsp/src/test/resources/n2/zoo`` (and
``.../n2/body``) in a temporary workspace. Positions are 0-based LSP positions
written down by hand from the fixtures (see ``N2RefsTest.java`` for the table).

The rename tests are the end-to-end check: the ``WorkspaceEdit`` the server returns
is applied to a second copy (UTF-16 columns), real USE 7.5.0 loads the renamed model
and re-runs every attached script, and its output must equal the output of the
original with the new name mapped back to the old one. A refused rename must change
nothing.
"""
from __future__ import annotations

import os
import re
import shutil
import subprocess
from contextlib import contextmanager
from pathlib import Path
from urllib.parse import unquote, urlparse

import pytest

from test_lsp_l2 import _frame, _open, _read_response, _start

REPO_ROOT = Path(__file__).resolve().parents[1]
N2 = REPO_ROOT / "use-lsp" / "src" / "test" / "resources" / "n2"
USE_BIN = Path(os.environ.get("USE_HOME", Path.home() / "tools" / "use-7.5.0")) / "bin" / "use"


class Session:
    def __init__(self, proc, caps):
        self.proc = proc
        self.caps = caps
        self.next_id = 10

    def call(self, method: str, params: dict) -> dict:
        self.next_id += 1
        self.proc.stdin.write(_frame({"jsonrpc": "2.0", "id": self.next_id,
                                      "method": method, "params": params}))
        self.proc.stdin.flush()
        resp = _read_response(self.proc, self.next_id)
        assert resp is not None, f"no response to {method}"
        return resp

    def request(self, method: str, params: dict):
        resp = self.call(method, params)
        assert "error" not in resp, f"{method} failed: {resp.get('error')}"
        return resp["result"]

    def at(self, method: str, path: Path, line: int, ch: int, **extra):
        return self.request(method, {"textDocument": {"uri": path.as_uri()},
                                     "position": {"line": line, "character": ch}, **extra})

    def refs(self, path: Path, line: int, ch: int, decl: bool = True):
        locs = self.at("textDocument/references", path, line, ch, context={"includeDeclaration": decl})
        return sorted(f"{Path(unquote(urlparse(l['uri']).path)).name}:"
                      f"{l['range']['start']['line']}:{l['range']['start']['character']}" for l in locs)


@contextmanager
def session(workspace: Path, *open_files: str):
    proc = _start()
    try:
        proc.stdin.write(_frame({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {
            "processId": None, "rootUri": workspace.as_uri(), "capabilities": {},
            "workspaceFolders": [{"uri": workspace.as_uri(), "name": "ws"}]}}))
        proc.stdin.flush()
        init = _read_response(proc, 1)
        assert init is not None and "result" in init
        proc.stdin.write(_frame({"jsonrpc": "2.0", "method": "initialized", "params": {}}))
        proc.stdin.flush()
        s = Session(proc, init["result"]["capabilities"])
        for name in open_files:
            lang = "use" if name.endswith(".use") else "soil"
            _open(proc, (workspace / name).as_uri(), lang,
                  (workspace / name).read_text(encoding="utf-8"))
        yield s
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


def workspace(tmp_path: Path, name: str = "zoo") -> Path:
    dest = tmp_path / name
    shutil.copytree(N2 / name, dest)
    return dest


def apply_edit(edit: dict) -> None:
    """Apply a WorkspaceEdit (``changes`` form) to files on disk, columns in UTF-16 units."""
    for uri, edits in edit["changes"].items():
        path = Path(unquote(urlparse(uri).path))
        lines = path.read_text(encoding="utf-8").split("\n")
        for e in sorted(edits, key=lambda e: (e["range"]["start"]["line"],
                                              e["range"]["start"]["character"]), reverse=True):
            r = e["range"]
            assert r["start"]["line"] == r["end"]["line"]
            raw = lines[r["start"]["line"]].encode("utf-16-le")
            new = (raw[:2 * r["start"]["character"]] + e["newText"].encode("utf-16-le")
                   + raw[2 * r["end"]["character"]:])
            lines[r["start"]["line"]] = new.decode("utf-16-le")
        path.write_text("\n".join(lines), encoding="utf-8")


def run_use(ws: Path) -> dict[str, str]:
    """Load the workspace's model in real USE 7.5.0 and run each script; the outputs by script."""
    model = next(ws.glob("*.use"))
    out = {}
    for soil in sorted(ws.glob("*.soil")):
        p = subprocess.run([str(USE_BIN), "-nogui", "-nr", model.name, soil.name], cwd=ws,
                           stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=120)
        text = (p.stdout + p.stderr).split("\n", 1)[1]
        out[soil.name] = re.sub(r" in [0-9.]+m?s", " in <time>", text)  # USE prints timings
    return out


# ---- capabilities and navigation over the wire ---------------------------------------


def test_capabilities(tmp_path):
    with session(workspace(tmp_path)) as s:
        assert s.caps.get("referencesProvider") is True
        assert s.caps.get("documentHighlightProvider") is True
        assert s.caps["renameProvider"] == {"prepareProvider": True}


def test_references_are_class_aware_across_model_and_scripts(tmp_path):
    ws = workspace(tmp_path)
    zoo = ws / "zoo.use"
    with session(ws, "zoo.use") as s:
        animal_name = sorted(["zoo.use:13:2", "zoo.use:38:31", "zoo.use:39:57", "zoo.use:40:69",
                              "zoo.soil:5:4", "zoo.soil:8:4", "zoo.soil:13:24"])
        assert s.refs(zoo, 13, 2) == animal_name
        assert s.refs(zoo, 39, 57) == animal_name, "inherited use on a Dog"
        assert s.refs(zoo, 7, 2) == sorted(["zoo.use:7:2", "zoo.use:40:82", "zoo.use:41:38", "zoo.soil:3:4"])
        assert s.refs(zoo, 13, 2, decl=False) == [r for r in animal_name if r != "zoo.use:13:2"]
        assert s.refs(zoo, 24, 2) == sorted(["zoo.use:24:2", "zoo.use:39:83", "zoo.use:41:131",
                                             "zoo.soil:6:4"]), "UTF-16 column 83 after an emoji"
        assert s.refs(zoo, 34, 17) == sorted(["zoo.use:34:17", "zoo.use:40:50", "zoo.soil:13:4"])
        assert s.refs(zoo, 3, 23) == sorted(["zoo.use:3:23", "zoo.use:39:38", "zoo.soil:7:13"])
        assert s.refs(zoo, 0, 0) == [], "keyword"


def test_references_and_highlight_from_a_script(tmp_path):
    ws = workspace(tmp_path)
    with session(ws, "block.soil") as s:
        block = ws / "block.soil"
        assert s.refs(block, 5, 20) == sorted(["zoo.use:8:2", "zoo.use:40:30", "zoo.soil:4:4",
                                               "block.soil:3:3", "block.soil:4:29", "block.soil:5:20"])
        hl = s.at("textDocument/documentHighlight", block, 5, 20)
        assert [(h["kind"], h["range"]["start"]["line"], h["range"]["start"]["character"],
                 h["range"]["end"]["character"]) for h in hl] == [
            (3, 3, 3, 9), (3, 4, 29, 35), (2, 5, 20, 26)], "Write, Write, Read; UTF-16 columns"


def test_highlight_in_model(tmp_path):
    ws = workspace(tmp_path)
    with session(ws, "zoo.use") as s:
        hl = s.at("textDocument/documentHighlight", ws / "zoo.use", 13, 2)
        assert [(h["kind"], h["range"]["start"]["line"]) for h in hl] == [
            (1, 13), (2, 38), (2, 39), (2, 40)]


# ---- rename: refusals ------------------------------------------------------------------


def rename(s: Session, path: Path, line: int, ch: int, new: str) -> dict:
    return s.call("textDocument/rename", {"textDocument": {"uri": path.as_uri()},
                                          "position": {"line": line, "character": ch},
                                          "newName": new})


def test_prepare_rename(tmp_path):
    ws = workspace(tmp_path)
    with session(ws, "zoo.use") as s:
        r = s.at("textDocument/prepareRename", ws / "zoo.use", 13, 2)
        assert r == {"start": {"line": 13, "character": 2}, "end": {"line": 13, "character": 6}}
        assert s.at("textDocument/prepareRename", ws / "zoo.use", 0, 0) is None
        assert s.at("textDocument/prepareRename", ws / "zoo.use", 2, 5) is None


@pytest.mark.parametrize("line,ch,new,fragment", [
    (13, 2, "and", "reserved word"),
    (13, 2, "self", "reserved word"),
    (13, 2, "end", "reserved word"),
    (13, 2, "1x", "not a valid USE identifier"),
    (13, 2, "diet", "already has"),
    (24, 2, "name", "already has"),
    (22, 6, "Cat", "already exists"),
    (0, 0, "x", "not on a symbol"),
])
def test_rename_refusals_are_errors_and_change_nothing(tmp_path, line, ch, new, fragment):
    ws = workspace(tmp_path)
    before = {p.name: p.read_text(encoding="utf-8") for p in ws.iterdir()}
    with session(ws, "zoo.use") as s:
        resp = rename(s, ws / "zoo.use", line, ch, new)
        assert "error" in resp and fragment in resp["error"]["message"], resp
        assert s.at("textDocument/references", ws / "zoo.use", 13, 2,
                    context={"includeDeclaration": True}), "server still answers"
    assert {p.name: p.read_text(encoding="utf-8") for p in ws.iterdir()} == before


def test_rename_refused_when_an_occurrence_cannot_be_resolved(tmp_path):
    ws = workspace(tmp_path, "body")
    with session(ws, "body.use") as s:
        body = ws / "body.use"
        assert s.at("textDocument/prepareRename", body, 4, 2) is None, "count is used in a begin body"
        resp = rename(s, body, 4, 2, "total")
        assert "error" in resp and "cannot resolve `count`" in resp["error"]["message"]
        assert "result" in rename(s, body, 5, 2, "title"), "label never occurs in the body"


# ---- rename: apply the edit, then run real USE and compare -----------------------------

RENAMES = [
    (13, 2, "name", "label"),        # Animal.name, inherited by Dog and Cat; Keeper.name untouched
    (7, 2, "name", "handle"),        # Keeper.name
    (24, 2, "tricks", "stunts"),
    (8, 2, "salary", "wage"),        # used in a script block (one-line for)
    (34, 17, "pets", "herd"),        # role used in a constraint and a script
    (3, 23, "carnivore", "flesh"),   # enum literal
    (16, 2, "feed", "nourish"),      # operation, called inherited, in a post clause and a script
    (22, 6, "Dog", "Hound"),
    (5, 6, "Keeper", "Owner"),
    (3, 5, "Diet", "Menu"),
    (38, 19, "named", "labelled"),   # invariant name
]


@pytest.mark.real_use
@pytest.mark.parametrize("line,ch,old,new", RENAMES)
def test_rename_then_real_use_gives_the_same_check_output(tmp_path, line, ch, old, new):
    ref = workspace(tmp_path / "ref")
    expect = run_use(ref)
    assert all("0 failures" in o for n, o in expect.items() if n == "zoo.soil"), expect["zoo.soil"]
    assert "Error" not in "".join(expect.values())

    ws = workspace(tmp_path / "ws")
    with session(ws, "zoo.use") as s:
        edit = s.request("textDocument/rename", {
            "textDocument": {"uri": (ws / "zoo.use").as_uri()},
            "position": {"line": line, "character": ch}, "newName": new})
    assert edit["changes"], "an edit"
    apply_edit(edit)
    assert re.search(rf"\b{new}\b", (ws / "zoo.use").read_text(encoding="utf-8"))
    after = run_use(ws)
    mapped = {n: re.sub(rf"\b{new}\b", old, o) for n, o in after.items()}
    assert mapped == expect, f"renaming {old} to {new} changed what USE reports"
    # the file set is unchanged: only edits, no new files
    assert sorted(p.name for p in ws.iterdir()) == sorted(p.name for p in ref.iterdir())


@pytest.mark.real_use
def test_rename_from_a_script_edits_model_and_all_scripts(tmp_path):
    ref = workspace(tmp_path / "ref")
    expect = run_use(ref)
    ws = workspace(tmp_path / "ws")
    with session(ws, "zoo.soil") as s:
        edit = s.request("textDocument/rename", {
            "textDocument": {"uri": (ws / "zoo.soil").as_uri()},
            "position": {"line": 5, "character": 4}, "newName": "label"})
    assert {Path(unquote(urlparse(u).path)).name for u in edit["changes"]} == {"zoo.use", "zoo.soil"}
    apply_edit(edit)
    after = run_use(ws)
    assert {n: re.sub(r"\blabel\b", "name", o) for n, o in after.items()} == expect
