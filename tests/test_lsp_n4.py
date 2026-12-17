"""Raw JSON-RPC protocol test for N4: enriched diagnostics and refactoring code
actions (task N4). Client-neutral, standard LSP only.

Real stdio against the built jar (``use-lsp/target/use-lsp.jar`` or ``USE_LSP_CMD``),
no LSP client library, on a copy of ``use-lsp/src/test/resources/n4`` (and ``n4b``) in a
temporary workspace. The Java suites (``N4EnrichedTest``, ``N4bRefactorTest``,
``N4bDiagnosticsTest``) apply every refactoring and run it through the embedded USE; here
we check the same features reach a client over the wire, and independently re-run the
edits and the generated probing scenario through real USE 7.5.0 (``run_use``).

Kiro cannot run this (the shell guard allows only Maven); Claude runs it with::

    USE_LSP_CMD="java -Djava.awt.headless=true -jar use-lsp/target/use-lsp.jar" \
        .venv/bin/python -m pytest -q tests/test_lsp_n4.py
"""
from __future__ import annotations

import shutil
from pathlib import Path
from urllib.parse import unquote, urlparse

import pytest

from test_lsp_n2 import USE_BIN, Session, run_use, session  # noqa: F401 (fixture/helpers)

REPO_ROOT = Path(__file__).resolve().parents[1]
N4 = REPO_ROOT / "use-lsp" / "src" / "test" / "resources" / "n4"


def workspace(tmp_path: Path) -> Path:
    dest = tmp_path / "n4"
    shutil.copytree(N4, dest)
    return dest


def line_of(text: str, needle: str) -> int:
    for i, line in enumerate(text.split("\n")):
        if needle in line:
            return i
    raise AssertionError(f"{needle!r} not found")


def code_actions(s: Session, path: Path, line: int, ch: int):
    rng = {"start": {"line": line, "character": ch}, "end": {"line": line, "character": ch}}
    return s.request("textDocument/codeAction", {
        "textDocument": {"uri": path.as_uri()}, "range": rng, "context": {"diagnostics": []}})


def titles(actions) -> list[str]:
    return [a.get("title") for a in actions if isinstance(a, dict)]


def apply_document_changes(edit: dict) -> None:
    """Apply a WorkspaceEdit in ``documentChanges`` form to files on disk (UTF-16 columns).

    Handles both CreateFile resource operations and TextDocumentEdits.
    """
    for ch in edit.get("documentChanges", []):
        if "kind" in ch and ch["kind"] == "create":
            Path(unquote(urlparse(ch["uri"]).path)).touch()
    for ch in edit.get("documentChanges", []):
        if "kind" in ch:  # a resource operation, already handled
            continue
        uri = ch["textDocument"]["uri"]
        path = Path(unquote(urlparse(uri).path))
        text = path.read_text(encoding="utf-8") if path.exists() else ""
        lines = text.split("\n")
        for e in sorted(ch["edits"], key=lambda e: (e["range"]["start"]["line"],
                                                     e["range"]["start"]["character"]), reverse=True):
            lines = _apply_edit_to_lines(lines, e)
        path.write_text("\n".join(lines), encoding="utf-8")


def _apply_edit_to_lines(lines: list[str], e: dict) -> list[str]:
    s = e["range"]["start"]
    en = e["range"]["end"]
    text = "\n".join(lines)
    # Convert line/UTF-16 positions to absolute offsets on the joined text.
    def offset(pos):
        off = 0
        for i in range(pos["line"]):
            off += len(lines[i].encode("utf-16-le")) // 2 + 1  # +1 for the '\n'
        return off + pos["character"]
    raw = text.encode("utf-16-le")
    start = offset(s) * 2
    end = offset(en) * 2
    new = raw[:start] + e["newText"].encode("utf-16-le") + raw[end:]
    return new.decode("utf-16-le").split("\n")


# ---- the wire ----------------------------------------------------------------------


def test_capabilities_declare_pull_diagnostics_and_refactor(tmp_path):
    with session(workspace(tmp_path)) as s:
        diag = s.caps.get("diagnosticProvider")
        assert diag, "a diagnosticProvider capability is declared"
        # interFileDependencies and workspaceDiagnostics are both on.
        assert diag.get("interFileDependencies") is True
        assert diag.get("workspaceDiagnostics") is True
        ca = s.caps.get("codeActionProvider")
        # The refactor.rewrite kind is now offered alongside quickfix and source.
        kinds = ca.get("codeActionKinds") if isinstance(ca, dict) else None
        assert kinds is None or "refactor.rewrite" in kinds


def test_pull_document_diagnostics(tmp_path):
    ws = workspace(tmp_path)
    with session(ws, "bank.use", "scenario.soil") as s:
        report = s.request("textDocument/diagnostic",
                           {"textDocument": {"uri": (ws / "scenario.soil").as_uri()}})
        # A full report: kind "full" with an items array.
        assert report.get("kind") == "full"
        assert isinstance(report.get("items"), list)


def test_pull_workspace_diagnostics(tmp_path):
    ws = workspace(tmp_path)
    with session(ws, "bank.use", "scenario.soil") as s:
        report = s.request("workspace/diagnostic", {"previousResultIds": []})
        assert isinstance(report.get("items"), list)
        assert len(report["items"]) == 2, "one report per open document"


def test_refactor_actions_offered(tmp_path):
    ws = workspace(tmp_path)
    text = (ws / "bank.use").read_text()
    with session(ws, "bank.use") as s:
        inv_line = line_of(text, "inv nonNeg")
        acts = titles(code_actions(s, ws / "bank.use", inv_line, 4))
        assert any("context clause" in t for t in acts), acts
        # N4b: the invariant <-> pre/post conversion changes behaviour and is not offered.
        assert not any("pre/post" in t for t in acts), acts
        psm_line = line_of(text, "psm Lifecycle")
        acts2 = titles(code_actions(s, ws / "bank.use", psm_line, 8))
        assert any("probing scenario" in t for t in acts2), acts2
        state_line = line_of(text, "        opened")
        acts3 = titles(code_actions(s, ws / "bank.use", state_line, 8))
        assert any("transition stub" in t for t in acts3), acts3
        # N4b h11: never a stub from the initial state.
        start_line = line_of(text, "start  : initial")
        acts4 = titles(code_actions(s, ws / "bank.use", start_line, 8))
        assert not any("transition stub" in t for t in acts4), acts4


@pytest.mark.skipif(not USE_BIN.exists(), reason="real USE 7.5.0 not installed")
def test_move_to_context_preserves_check_output(tmp_path):
    ws = workspace(tmp_path)
    before = run_use(ws)
    text = (ws / "bank.use").read_text()
    with session(ws, "bank.use") as s:
        inv_line = line_of(text, "inv nonNeg")
        acts = code_actions(s, ws / "bank.use", inv_line, 4)
        move = next(a for a in acts if "context clause" in a.get("title", ""))
        apply_document_changes(move["edit"])
    # The model still compiles and the attached script's invariant verdicts are unchanged.
    after = run_use(ws)
    assert set(before) == set(after)
    for name in before:
        assert before[name] == after[name], f"check output changed for {name}"


N4B = REPO_ROOT / "use-lsp" / "src" / "test" / "resources" / "n4b"
REFUSED = "No valid transition available in protocol state machine"


@pytest.mark.skipif(not USE_BIN.exists(), reason="real USE 7.5.0 not installed")
def test_probing_scenario_runs_in_real_use_and_every_probe_is_refused(tmp_path):
    ws = tmp_path / "machine"
    shutil.copytree(N4B / "machine", ws)
    text = (ws / "machine.use").read_text()
    with session(ws, "machine.use") as s:
        acts = code_actions(s, ws / "machine.use", line_of(text, "psm Life"), 8)
        probe = next(a for a in acts if "probing scenario" in a.get("title", ""))
        apply_document_changes(probe["edit"])
    script = (ws / "machine-probe-Life.soil").read_text()
    assert "-- !" not in script and "expect" not in script, script
    out = run_use(ws)["machine-probe-Life.soil"]
    # closed, opened and locked are probed (gone is reachable only over a guard).
    assert out.count(REFUSED) == 3, out
    assert out.count("-> true : Boolean") == 3, out
    assert "-> false" not in out, out


@pytest.mark.skipif(not USE_BIN.exists(), reason="real USE 7.5.0 not installed")
def test_move_of_a_multi_line_invariant_compiles_in_real_use(tmp_path):
    ws = tmp_path / "moves"
    shutil.copytree(N4B / "moves", ws)
    before = run_use(ws)
    text = (ws / "moves.use").read_text()
    with session(ws, "moves.use") as s:
        acts = code_actions(s, ws / "moves.use", line_of(text, "and self.h > 0"), 6)
        move = next(a for a in acts if a.get("title", "").startswith("Move invariant wide"))
        apply_document_changes(move["edit"])
    edited = (ws / "moves.use").read_text()
    assert "context Box inv wide:" in edited, edited
    # The edited model loads in real USE and the script's output is the same.
    assert run_use(ws) == before


def test_server_survives_hostile_pull_and_action_requests(tmp_path):
    ws = workspace(tmp_path)
    with session(ws, "bank.use") as s:
        # A pull for an unopened document that is not on disk answers a full
        # report that says it was not analysed (never an empty "clean" list).
        rep = s.request("textDocument/diagnostic",
                        {"textDocument": {"uri": (ws / "nowhere.use").as_uri()}})
        assert rep.get("kind") == "full"
        assert len(rep["items"]) == 1 and "not analysed" in rep["items"][0]["message"], rep
        # Without a textDocument: invalid params.
        err = s.call("textDocument/diagnostic", {})
        assert err.get("error", {}).get("code") == -32602, err
        # Code actions far past the end of the document return a list, never an error.
        assert isinstance(code_actions(s, ws / "bank.use", 9999, 9999), list)
        assert isinstance(code_actions(s, ws / "bank.use", -1, -1), list)


def test_pull_unopened_document_is_analysed_from_disk(tmp_path):
    ws = workspace(tmp_path)
    (ws / "broken.use").write_text("model M\nclass A\n  attributes\n    x : Nope\nend\n")
    with session(ws) as s:
        rep = s.request("textDocument/diagnostic",
                        {"textDocument": {"uri": (ws / "broken.use").as_uri()}})
        assert rep.get("kind") == "full"
        assert any(d.get("severity") == 1 for d in rep["items"]), rep


def test_pull_workspace_includes_unopened_attached_scripts(tmp_path):
    ws = workspace(tmp_path)
    with session(ws, "bank.use") as s:
        report = s.request("workspace/diagnostic", {"previousResultIds": []})
        uris = [i["uri"] for i in report["items"]]
        assert (ws / "bank.use").as_uri() in uris
        # scenario.soil is not open but is attached (the only .use in its folder).
        assert any(u.endswith("/scenario.soil") for u in uris), uris
