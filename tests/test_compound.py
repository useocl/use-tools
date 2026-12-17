"""Black-box MCP test for J07: the Java host joins a multi-line compound SOIL
block into the one-line form USE executes, so ``use_validate_soil`` and
``use_run_soil`` agree over the wire.

USE's shell runs a script line by line, so only a one-line
``!for ... do ... end`` parses; a block spread over several lines fails. The
Java host now joins the block for the author. This test drives the server over
real MCP stdio (launch it with the worktree's jar in ``USE_MCP_CMD``)::

    USE_MCP_CMD="java -Djava.awt.headless=true -jar java/target/use-mcp-java.jar" \
        .venv/bin/python -m pytest -q tests/test_compound.py

Joining is a Java-host feature; the frozen Python server does not do it. The
tests therefore skip unless the server offers ``use_validate_soil`` (the Java
host's pre-flight tool), which the Python reference server does not.

Model (tests/fixtures/account.use):

    class Account { balance : Integer }   inv nonNeg: balance >= 0

Hand-computed expectations. A fresh ``!new Account('b')`` leaves ``balance``
undefined, so each loop first sets ``b.balance := 0``; the loop body adds 20 on
each of two iterations, so ``balance`` ends at 40. The whole ``for`` block is a
single runnable statement, so ``statements_executed`` is 3 for
``!new`` + ``!b.balance := 0`` + the loop.
"""
from __future__ import annotations

from pathlib import Path

import anyio
import pytest

from serverproc import client_session, error_text, is_error, structured

pytestmark = pytest.mark.real_use

REPO_ROOT = Path(__file__).resolve().parents[1]
FIXTURE = REPO_ROOT / "tests" / "fixtures" / "account.use"

# The one-line loop and its two multi-line equivalents (bang inner + !end, and
# plain inner + end). All three must run identically: balance 40, 3 statements.
ONE_LINE = (
    "!new Account('b')\n"
    "!b.balance := 0\n"
    "!for i in Sequence{1,2} do b.balance := b.balance + 20 end"
)
MULTI_BANG = (
    "!new Account('b')\n"
    "!b.balance := 0\n"
    "!for i in Sequence{1,2} do\n"
    "  !b.balance := b.balance + 20\n"
    "!end"
)
MULTI_PLAIN = (
    "!new Account('b')\n"
    "!b.balance := 0\n"
    "!for i in Sequence{1,2} do\n"
    "  b.balance := b.balance + 20\n"
    "end"
)


async def _tool_names(session):
    tools = await session.list_tools()
    return {t.name for t in tools.tools}


def _require_java(names):
    if "use_validate_soil" not in names:
        pytest.skip("server does not join multi-line blocks (not the Java host)")


def _balance(session):
    async def inner():
        ev = await session.call_tool(
            "use_eval", {"ocl": "Account.allInstances()->any(true).balance"}
        )
        assert not is_error(ev), error_text(ev)
        return str(structured(ev)["value"])

    return inner


def test_three_loop_forms_all_give_balance_40_and_three_statements():
    async def run():
        async with client_session() as session:
            names = await _tool_names(session)
            _require_java(names)
            for script in (ONE_LINE, MULTI_BANG, MULTI_PLAIN):
                loaded = await session.call_tool(
                    "use_load_model", {"path": str(FIXTURE)}
                )
                assert not is_error(loaded), error_text(loaded)

                # validate agrees it is one loop before running it.
                val = await session.call_tool("use_validate_soil", {"script": script})
                assert not is_error(val), error_text(val)
                sv = structured(val)
                assert sv["ok"] is True, sv
                assert sv["loops"] == 1, sv

                ran = await session.call_tool("use_run_soil", {"script": script})
                assert not is_error(ran), error_text(ran)
                sr = structured(ran)
                assert sr["ok"] is True, sr
                assert sr["statements_executed"] == 3, sr

                ev = await session.call_tool(
                    "use_eval", {"ocl": "Account.allInstances()->any(true).balance"}
                )
                assert not is_error(ev), error_text(ev)
                assert str(structured(ev)["value"]) == "40", (script, structured(ev))

    anyio.run(run)


def test_unterminated_block_is_a_validate_error_and_runs_nothing():
    # Opener on line 2 with no matching end: validate is not ok and names the
    # block; run executes nothing, so the Account from line 1 never exists.
    script = (
        "!new Account('b')\n"
        "!for i in Sequence{1,2} do\n"
        "  !b.balance := b.balance + 20"
    )

    async def run():
        async with client_session() as session:
            names = await _tool_names(session)
            _require_java(names)
            loaded = await session.call_tool("use_load_model", {"path": str(FIXTURE)})
            assert not is_error(loaded), error_text(loaded)

            val = await session.call_tool("use_validate_soil", {"script": script})
            assert not is_error(val), error_text(val)
            sv = structured(val)
            assert sv["ok"] is False, sv
            messages = " ".join(str(e.get("message", "")) for e in sv["errors"])
            assert "unterminated compound statement" in messages, sv

            ran = await session.call_tool("use_run_soil", {"script": script})
            sr = structured(ran)
            assert sr["statements_executed"] == 0, sr

            ev = await session.call_tool(
                "use_eval", {"ocl": "Account.allInstances()->size()"}
            )
            assert not is_error(ev), error_text(ev)
            assert str(structured(ev)["value"]) == "0", structured(ev)

    anyio.run(run)
