"""End-to-end tests driving the use-mcp server over the real MCP stdio transport.

These spawn the server under test via :mod:`tests.serverproc` (which honours
``USE_MCP_CMD``; the Python server by default), speak MCP through
``mcp.ClientSession`` + ``mcp.client.stdio.stdio_client``, and exercise it
against a real USE 7.5.0 install. Marked ``real_use``.

The async MCP interactions are driven with ``anyio.run`` from plain synchronous
test functions, so no pytest async plugin is required.

Hand-computed expectations (from tests/fixtures/smoke.use):

    model Smoke
    class Item
      attributes n : Integer
    constraints
      context Item inv nonNeg: self.n >= 0

  * The model name is "Smoke", with exactly 1 class (Item) and 1 invariant
    (full name "Item::nonNeg").
  * With no objects, `check` finds invariants_total=1, failures=0, ok=true
    (an empty state satisfies a universally-quantified invariant vacuously).
  * After `!new Item('a')` then `!a.n := -1`, Item 'a' has n = -1, which breaks
    `self.n >= 0`, so `check` reports failures=1 naming "Item::nonNeg".
  * `Item.allInstances()->size()` is then 1 (one Item exists).
  * The ten Python tools are present (a server may expose extras):
      use_load_model, use_describe_model, use_run_soil, use_check, use_eval,
      use_get_state, use_snapshot, use_restore, use_render_view, use_close.
"""
from __future__ import annotations

from pathlib import Path

import anyio
import pytest

from serverproc import client_session, error_text, is_error, structured

pytestmark = pytest.mark.real_use

REPO_ROOT = Path(__file__).resolve().parents[1]
FIXTURE = REPO_ROOT / "tests" / "fixtures" / "smoke.use"

TOOL_NAMES = {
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


def test_tool_list_contains_the_ten_tools():
    async def run():
        async with client_session() as session:
            tools = await session.list_tools()
            return {t.name for t in tools.tools}

    names = anyio.run(run)
    assert TOOL_NAMES <= names, f"missing: {TOOL_NAMES - names}; present: {names}"


def test_load_describe_check_soil_eval_flow():
    async def run():
        async with client_session() as session:
            # load_model -> name "Smoke", 1 class, 1 invariant
            loaded = await session.call_tool("use_load_model", {"path": str(FIXTURE)})
            assert not is_error(loaded), structured(loaded)
            sc = structured(loaded)
            assert sc["model"] == "Smoke"
            assert sc["classes"] == 1
            assert sc["invariants"] == 1

            # check on the empty state -> ok, 1 invariant total, 0 failures
            checked = await session.call_tool("use_check", {})
            assert not is_error(checked)
            sc = structured(checked)
            assert sc["ok"] is True
            assert sc["invariants_total"] == 1
            assert sc["failures"] == 0

            # SOIL creates Item 'a' and sets n = -1 (breaks nonNeg)
            ran = await session.call_tool(
                "use_run_soil", {"script": "!new Item('a')\n!a.n := -1"}
            )
            assert not is_error(ran), structured(ran)

            # check now -> 1 failure naming Item::nonNeg
            checked = await session.call_tool("use_check", {})
            assert not is_error(checked)
            sc = structured(checked)
            assert sc["failures"] == 1
            failed_names = {f["name"] for f in sc["failed"]}
            assert "Item::nonNeg" in failed_names

            # eval -> exactly one Item instance
            evaluated = await session.call_tool(
                "use_eval", {"ocl": "Item.allInstances()->size()"}
            )
            assert not is_error(evaluated)
            assert str(structured(evaluated)["value"]) == "1"

    anyio.run(run)


def test_missing_model_path_is_tool_error_then_recovers():
    async def run():
        async with client_session() as session:
            missing = str(REPO_ROOT / "tests" / "fixtures" / "does_not_exist.use")
            bad = await session.call_tool("use_load_model", {"path": missing})
            assert is_error(bad)
            # The interface's error object (type FileNotFoundError) reaches the
            # client unchanged in the error content.
            assert "FileNotFoundError" in error_text(bad)

            # A following valid call still works.
            good = await session.call_tool("use_load_model", {"path": str(FIXTURE)})
            assert not is_error(good), structured(good)
            assert structured(good)["model"] == "Smoke"

    anyio.run(run)
