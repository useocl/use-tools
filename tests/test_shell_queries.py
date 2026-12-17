"""Black-box MCP test for J09: the Java host evaluates read-only USE-shell lines
(``?expr``, ``:expr``, ``check [-d -v -a]``) **in place** in ``use_run_soil`` and
returns their answers under ``queries`` (in script order), while keeping J08's
skipping for ``c``/``exit``/``quit``/``help``/``info`` and for every shell line
when ``evaluate_queries`` is false.

Trial 4 showed that skipping ``check -d`` and ``?`` lines (J08) meant an agent
could only check at the very end of a script. J09 makes the tools evaluate those
read-only lines where they stand, like the plain USE shell. This test drives the
server over real MCP stdio (launch it with the worktree's jar in
``USE_MCP_CMD``)::

    USE_MCP_CMD="java -Djava.awt.headless=true -jar java/target/use-mcp-java.jar" \
        .venv/bin/python -m pytest -q tests/test_shell_queries.py

Evaluating shell lines is a Java-host feature; the frozen Python server does not
do it. The tests skip unless the server offers ``use_validate_soil`` (the Java
host's pre-flight tool), which the Python reference server does not.

Model (tests/fixtures/account.use): ``class Account { balance : Integer }`` with
``inv nonNeg: balance >= 0``.

Hand-computed expectations are in comments. NOTE (verified against USE 7.5.0): an
*unset* Integer attribute violates ``balance >= 0`` — USE reports ``nonNeg``
violated with offender ``a`` — so a ``check`` run right after ``!new Account('a')``
(balance still unset) is ``ok: false`` with offender ``a``.
"""
from __future__ import annotations

from pathlib import Path

import anyio
import pytest

from serverproc import client_session, error_text, is_error, structured

pytestmark = pytest.mark.real_use

REPO_ROOT = Path(__file__).resolve().parents[1]
FIXTURE = REPO_ROOT / "tests" / "fixtures" / "account.use"

# The canonical scenario from the task.
#   1: !new Account('a')   -> SOIL 1 (balance unset)
#   2: check -d            -> query[0] check, after_statement 1, unset -> violated (a)
#   3: !a.balance := -5    -> SOIL 2
#   4: check -d            -> query[1] check, after_statement 2, -5 -> violated (a)
#   5: ? a.balance         -> query[2] query, after_statement 2, value -5
#   6: !a.balance := 5     -> SOIL 3
#   7: check               -> query[3] check, after_statement 3, ok
CANONICAL = (
    "!new Account('a')\n"
    "check -d\n"
    "!a.balance := -5\n"
    "check -d\n"
    "? a.balance\n"
    "!a.balance := 5\n"
    "check"
)


async def _tool_names(session):
    tools = await session.list_tools()
    return {t.name for t in tools.tools}


def _require_java(names):
    if "use_validate_soil" not in names:
        pytest.skip("server does not evaluate shell lines (not the Java host)")


def _offenders(check_entry):
    failed = check_entry.get("failed") or []
    return failed[0].get("offenders") if failed else []


def test_canonical_scenario_evaluates_four_shell_lines_in_place():
    async def run():
        async with client_session() as session:
            names = await _tool_names(session)
            _require_java(names)
            loaded = await session.call_tool("use_load_model", {"path": str(FIXTURE)})
            assert not is_error(loaded), error_text(loaded)

            ran = await session.call_tool("use_run_soil", {"script": CANONICAL})
            assert not is_error(ran), error_text(ran)
            sr = structured(ran)
            assert sr["ok"] is True, sr
            assert sr["statements_executed"] == 3, sr
            assert sr["ignored_shell_lines"] == [], sr
            assert sr["queries_skipped"] == 0, sr

            q = sr["queries"]
            assert len(q) == 4, q
            assert [e["after_statement"] for e in q] == [1, 2, 2, 3], q
            assert [e["line"] for e in q] == [2, 4, 5, 7], q

            # q[0]: check on unset balance -> violated with offender 'a' (USE 7.5.0).
            assert q[0]["kind"] == "check", q[0]
            assert q[0]["ok"] is False, q[0]
            assert q[0]["failures"] == 1, q[0]
            assert _offenders(q[0]) == ["a"], q[0]

            # q[1]: check on balance = -5 -> violated with offender 'a'.
            assert q[1]["kind"] == "check", q[1]
            assert q[1]["ok"] is False, q[1]
            assert _offenders(q[1]) == ["a"], q[1]

            # q[2]: ? a.balance -> value -5.
            assert q[2]["kind"] == "query", q[2]
            assert q[2]["expr"] == "a.balance", q[2]
            assert str(q[2]["value"]) == "-5", q[2]
            assert q[2]["undefined"] is False, q[2]

            # q[3]: check on balance = 5 -> ok.
            assert q[3]["kind"] == "check", q[3]
            assert q[3]["ok"] is True, q[3]
            assert q[3]["failures"] == 0, q[3]

            # Final state balance = 5.
            ev = await session.call_tool(
                "use_eval", {"ocl": "Account.allInstances()->any(true).balance"}
            )
            assert str(structured(ev)["value"]) == "5", structured(ev)

    anyio.run(run)


def test_evaluate_queries_false_gives_j08_behaviour():
    async def run():
        async with client_session() as session:
            names = await _tool_names(session)
            _require_java(names)
            loaded = await session.call_tool("use_load_model", {"path": str(FIXTURE)})
            assert not is_error(loaded), error_text(loaded)

            ran = await session.call_tool(
                "use_run_soil", {"script": CANONICAL, "evaluate_queries": False}
            )
            assert not is_error(ran), error_text(ran)
            sr = structured(ran)
            assert sr["statements_executed"] == 3, sr
            assert sr["queries"] == [], sr
            assert sr["queries_skipped"] == 0, sr
            ig = sr["ignored_shell_lines"]
            # The four read-only shell lines (check -d, check -d, ?, check) are all ignored.
            assert [e["line"] for e in ig] == [2, 4, 5, 7], ig

    anyio.run(run)


def test_query_error_is_returned_and_script_continues():
    #   1: !new Account('a')   SOIL 1
    #   2: ? a.nosuch          query error -> entry has 'error', script continues
    #   3: !a.balance := 3     SOIL 2
    #   4: ? a.balance         query value 3
    script = (
        "!new Account('a')\n"
        "? a.nosuch\n"
        "!a.balance := 3\n"
        "? a.balance"
    )

    async def run():
        async with client_session() as session:
            names = await _tool_names(session)
            _require_java(names)
            loaded = await session.call_tool("use_load_model", {"path": str(FIXTURE)})
            assert not is_error(loaded), error_text(loaded)

            ran = await session.call_tool("use_run_soil", {"script": script})
            assert not is_error(ran), error_text(ran)
            sr = structured(ran)
            assert sr["ok"] is True, "a query error never fails the script"
            assert sr["statements_executed"] == 2, sr
            q = sr["queries"]
            assert len(q) == 2, q
            assert "error" in q[0] and "value" not in q[0], q[0]
            assert q[0]["after_statement"] == 1, q[0]
            assert str(q[1]["value"]) == "3", q[1]

    anyio.run(run)


def test_two_hundred_query_cap_with_queries_skipped():
    # 300 '?' lines: the first 200 are evaluated, the remaining 100 counted in queries_skipped.
    lines = ["!new Account('a')"] + [f"? {i}" for i in range(300)]
    script = "\n".join(lines)

    async def run():
        async with client_session() as session:
            names = await _tool_names(session)
            _require_java(names)
            loaded = await session.call_tool("use_load_model", {"path": str(FIXTURE)})
            assert not is_error(loaded), error_text(loaded)

            ran = await session.call_tool("use_run_soil", {"script": script})
            assert not is_error(ran), error_text(ran)
            sr = structured(ran)
            assert sr["ok"] is True, sr
            assert sr["statements_executed"] == 1, sr
            assert len(sr["queries"]) == 200, len(sr["queries"])
            assert sr["queries_skipped"] == 100, sr

    anyio.run(run)


def test_scenario_with_check_after_each_step_returns_one_check_per_check_line():
    # Trial-4 shape: a check -d after each step returns one check result per check line.
    #   1: !new Account('a')   SOIL 1
    #   2: !a.balance := 1     SOIL 2
    #   3: check -d            query[0] after_statement 2, ok
    #   4: !a.balance := -1    SOIL 3
    #   5: check -d            query[1] after_statement 3, violated (a)
    #   6: !a.balance := 0     SOIL 4
    #   7: check -d            query[2] after_statement 4, ok
    script = (
        "!new Account('a')\n"
        "!a.balance := 1\n"
        "check -d\n"
        "!a.balance := -1\n"
        "check -d\n"
        "!a.balance := 0\n"
        "check -d"
    )

    async def run():
        async with client_session() as session:
            names = await _tool_names(session)
            _require_java(names)
            loaded = await session.call_tool("use_load_model", {"path": str(FIXTURE)})
            assert not is_error(loaded), error_text(loaded)

            ran = await session.call_tool("use_run_soil", {"script": script})
            assert not is_error(ran), error_text(ran)
            sr = structured(ran)
            assert sr["statements_executed"] == 4, sr
            q = sr["queries"]
            assert len(q) == 3, q
            assert [e["after_statement"] for e in q] == [2, 3, 4], q
            assert q[0]["ok"] is True, q[0]
            assert q[1]["ok"] is False and _offenders(q[1]) == ["a"], q[1]
            assert q[2]["ok"] is True, q[2]

    anyio.run(run)
