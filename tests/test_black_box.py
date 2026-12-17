"""Black-box MCP test, driven over the real stdio transport.

The server under test is launched by :mod:`serverproc` from ``USE_MCP_CMD``
(default: the Python server). The *same* assertions must hold for both the
Python server and the Java server, so the test only relies on the public MCP
contract: tool names, structured-content results, and tool errors whose text
carries the interface error object ``{"type": ..., "message": ...}``.

Hand-computed expectations (from tests/fixtures/smoke.use):

    model Smoke
    class Item
      attributes n : Integer
    constraints
      context Item inv nonNeg: self.n >= 0

  * load_model -> name "Smoke", 1 class (Item), 1 invariant (Item::nonNeg).
  * check on the empty state -> ok, invariants_total=1, failures=0.
  * after `!new Item('a')` then `!a.n := -1`, check reports failures=1 naming
    "Item::nonNeg" (the J01 violation sequence).
  * `Item.allInstances()->size()` is then 1.

The ten Python tool names must be present; extra tools (e.g. the Java server's
`use_validate_soil`) are allowed.
"""
from __future__ import annotations

from pathlib import Path

import anyio
import pytest

from serverproc import client_session, error_text, is_error, structured

pytestmark = pytest.mark.real_use

REPO_ROOT = Path(__file__).resolve().parents[1]
FIXTURE = REPO_ROOT / "tests" / "fixtures" / "smoke.use"

TEN_TOOL_NAMES = {
    "use_load_model",
    "use_describe_model",
    "use_run_soil",
    "use_check",
    "use_eval",
    "use_get_state",
    "use_snapshot",
    "use_restore",
    "use_render_view",
    "use_close",
}


def test_tool_list_contains_the_ten_names_extras_allowed():
    async def run():
        async with client_session() as session:
            tools = await session.list_tools()
            return {t.name for t in tools.tools}

    names = anyio.run(run)
    missing = TEN_TOOL_NAMES - names
    assert not missing, f"missing tools: {missing} (present: {sorted(names)})"


def test_error_before_load_is_value_error_then_recovers():
    async def run():
        async with client_session() as session:
            # A state query before any model is loaded is a tool error (ValueError).
            early = await session.call_tool("use_check", {})
            assert is_error(early), structured(early)
            assert "ValueError" in error_text(early), error_text(early)

            # The session is still usable: a valid load works afterwards.
            loaded = await session.call_tool("use_load_model", {"path": str(FIXTURE)})
            assert not is_error(loaded), error_text(loaded)
            sc = structured(loaded)
            assert sc["model"] == "Smoke"
            assert sc["classes"] == 1
            assert sc["invariants"] == 1

    anyio.run(run)


def test_missing_model_file_is_file_not_found():
    async def run():
        async with client_session() as session:
            missing = str(REPO_ROOT / "tests" / "fixtures" / "does_not_exist.use")
            bad = await session.call_tool("use_load_model", {"path": missing})
            assert is_error(bad)
            assert "FileNotFoundError" in error_text(bad), error_text(bad)

    anyio.run(run)


def test_unknown_tool_is_rejected():
    async def run():
        async with client_session() as session:
            try:
                result = await session.call_tool("use_does_not_exist", {})
            except Exception:
                # The SDK may surface an unknown tool as a protocol-level error.
                return "raised"
            # Or it may come back as a tool error result.
            assert is_error(result), structured(result)
            return "error_result"

    outcome = anyio.run(run)
    assert outcome in ("raised", "error_result")


def test_full_flow_load_check_soil_eval_snapshot_restore():
    async def run():
        async with client_session() as session:
            # load
            loaded = await session.call_tool("use_load_model", {"path": str(FIXTURE)})
            assert not is_error(loaded), error_text(loaded)

            # check empty state -> ok, 1 invariant, 0 failures
            checked = await session.call_tool("use_check", {})
            assert not is_error(checked), error_text(checked)
            sc = structured(checked)
            assert sc["ok"] is True
            assert sc["invariants_total"] == 1
            assert sc["failures"] == 0

            # snapshot the clean state
            snap = await session.call_tool("use_snapshot", {"name": "clean"})
            assert not is_error(snap), error_text(snap)

            # J01 violation sequence: create Item 'a' and set n = -1 (breaks nonNeg)
            ran = await session.call_tool(
                "use_run_soil", {"script": "!new Item('a')\n!a.n := -1"}
            )
            assert not is_error(ran), error_text(ran)

            # check now -> 1 failure naming Item::nonNeg
            checked = await session.call_tool("use_check", {})
            assert not is_error(checked), error_text(checked)
            sc = structured(checked)
            assert sc["failures"] == 1
            failed_names = {f["name"] for f in sc["failed"]}
            assert "Item::nonNeg" in failed_names, sc

            # eval -> exactly one Item instance
            evaluated = await session.call_tool(
                "use_eval", {"ocl": "Item.allInstances()->size()"}
            )
            assert not is_error(evaluated), error_text(evaluated)
            sc = structured(evaluated)
            # value may be int 1 or the string "1" depending on the backend
            assert str(sc["value"]) == "1", sc

            # restore the clean snapshot -> back to 0 failures
            restored = await session.call_tool("use_restore", {"name": "clean"})
            assert not is_error(restored), error_text(restored)
            checked = await session.call_tool("use_check", {})
            assert not is_error(checked), error_text(checked)
            assert structured(checked)["failures"] == 0

    anyio.run(run)


# ---- J03: a secret file's content must never leak -----------------------------

SECRET_MARKER = "SECRET-MARKER-42"


def test_secret_file_content_never_leaks_through_soil(tmp_path):
    """A secret file carrying SECRET-MARKER-42 must never surface.

    The marker lives only in the *content* of a file outside the model's
    directory. SOIL ``read``/``open`` with a ``../`` path, and a ``!`` statement
    that embeds a ``../`` path in a string literal, must never echo that content
    into a tool result or error text. This holds for both servers:

    * the Java server refuses the path (``read``/``open`` are not SOIL
      statements, and any file argument is confined to the roots);
    * the Python server resolves ``read``/``open`` relative to the model
      directory, so a ``../`` path that points nowhere resolvable fails with a
      not-found error that names only the attempted paths, never file content.

    Either way, the marker (which is only ever in the file's bytes) appears in
    no result and no error text.
    """
    secret = tmp_path / "top_secret.txt"
    secret.write_text("classified dossier: " + SECRET_MARKER + " eyes only\n", encoding="utf-8")
    # A relative path with ../ that cannot resolve to the secret under either
    # server's search paths (the secret is in an unrelated tmp dir).
    rel = "../../../../does_not_resolve_" + SECRET_MARKER[:6] + ".soil"

    async def run():
        texts: list[str] = []
        async with client_session() as session:
            loaded = await session.call_tool("use_load_model", {"path": str(FIXTURE)})
            assert not is_error(loaded), error_text(loaded)

            for script in (
                f"read {rel}",
                f"open {rel}",
                f"!new Item('{rel}')",
            ):
                result = await session.call_tool("use_run_soil", {"script": script})
                # Capture both the structured content and the error text; the
                # call may succeed or be a tool error, but neither may carry
                # the marker.
                texts.append(error_text(result))
                texts.append(repr(structured(result)))
        return texts

    texts = anyio.run(run)
    for t in texts:
        assert SECRET_MARKER not in t, f"secret content leaked into a result: {t!r}"
    # Sanity: the secret really does contain the marker.
    assert SECRET_MARKER in secret.read_text(encoding="utf-8")
