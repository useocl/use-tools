"""Black-box MCP test for J08: the Java host recognises USE-shell-only lines in a
SOIL script (``?expr``, ``:expr``, ``check``/``check -d``/..., a bare ``c``,
``exit``/``quit``, ``help``, ``info ...``) and **skips** them instead of failing
the script. A skipped line is never run as SOIL, does not count as a statement,
and never performs a check or an exit; it is reported under
``ignored_shell_lines`` (``{line, text, hint}``) with a one-line ``note``.

Agents writing scenario files for the plain USE shell mix those shell commands
into ``.soil`` files; before J08 ``use_run_soil`` / ``use_validate_soil`` failed
such a script with ``no viable alternative at character '?'``. This test drives
the server over real MCP stdio (launch it with the worktree's jar in
``USE_MCP_CMD``)::

    USE_MCP_CMD="java -Djava.awt.headless=true -jar java/target/use-mcp-java.jar" \
        .venv/bin/python -m pytest -q tests/test_shell_lines.py

Skipping shell lines is a Java-host feature; the frozen Python server does not
do it. The tests therefore skip unless the server offers ``use_validate_soil``
(the Java host's pre-flight tool), which the Python reference server does not.

Model (tests/fixtures/account.use): ``class Account { balance : Integer }`` with
``inv nonNeg: balance >= 0``.
"""
from __future__ import annotations

import contextlib
import os

from pathlib import Path

import anyio
import pytest

from serverproc import client_session, error_text, is_error, server_parameters, structured

pytestmark = pytest.mark.real_use

REPO_ROOT = Path(__file__).resolve().parents[1]
FIXTURE = REPO_ROOT / "tests" / "fixtures" / "account.use"

# The canonical scenario from the task: two SOIL statements then four shell-only
# lines (a query, a check, a bare c, an exit).
#   1: !new Account('a')   -> SOIL statement 1
#   2: !a.balance := 5     -> SOIL statement 2
#   3: ? a.balance         -> shell (query)
#   4: check -d            -> shell (check)
#   5: c                   -> shell (not needed)
#   6: exit                -> shell (not needed)
CANONICAL = (
    "!new Account('a')\n"
    "!a.balance := 5\n"
    "? a.balance\n"
    "check -d\n"
    "c\n"
    "exit"
)

# Optional external scenario directory (skipped when unset or absent).
TRIAL_DIR = Path(os.environ["USE_TRIAL_DIR"]) if os.environ.get("USE_TRIAL_DIR") else Path("/nonexistent")
TRIAL_MODEL = TRIAL_DIR / "referral.use"
TRIAL_SCRIPT = TRIAL_DIR / "s1_normal.soil"


async def _tool_names(session):
    tools = await session.list_tools()
    return {t.name for t in tools.tools}


def _require_java(names):
    if "use_validate_soil" not in names:
        pytest.skip("server does not skip shell lines (not the Java host)")


def test_canonical_scenario_validates_two_statements_and_ignores_four_shell_lines():
    async def run():
        async with client_session() as session:
            names = await _tool_names(session)
            _require_java(names)
            loaded = await session.call_tool("use_load_model", {"path": str(FIXTURE)})
            assert not is_error(loaded), error_text(loaded)

            # validate: ok, 2 statements, 4 ignored on lines 3..6 with hints + note.
            val = await session.call_tool("use_validate_soil", {"script": CANONICAL})
            assert not is_error(val), error_text(val)
            sv = structured(val)
            assert sv["ok"] is True, sv
            assert sv["statements"] == 2, sv
            ig = sv["ignored_shell_lines"]
            assert [e["line"] for e in ig] == [3, 4, 5, 6], ig
            assert ig[0]["hint"] == "evaluated by use_run_soil (use use_eval for an ad-hoc query)", ig
            assert ig[1]["hint"] == "evaluated by use_run_soil (use use_check for an ad-hoc check)", ig
            assert ig[2]["hint"] == "not needed through the tools", ig
            assert ig[3]["hint"] == "not needed through the tools", ig
            assert sv["ignored_shell_lines_truncated"] is False, sv
            assert "note" in sv and sv["note"], sv

            # run with evaluate_queries=false keeps J08's behaviour: only the two SOIL statements run;
            # balance 5; no check performed; no exit; all four shell lines under ignored_shell_lines.
            ran = await session.call_tool(
                "use_run_soil", {"script": CANONICAL, "evaluate_queries": False}
            )
            assert not is_error(ran), error_text(ran)
            sr = structured(ran)
            assert sr["ok"] is True, sr
            assert sr["statements_executed"] == 2, sr
            assert len(sr["ignored_shell_lines"]) == 4, sr
            # No check verdict keys leaked into the run result from the 'check -d' line.
            assert "failures" not in sr, sr
            assert "failed" not in sr, sr

            # The session is still usable (exit did not happen) and balance is 5.
            ev = await session.call_tool(
                "use_eval", {"ocl": "Account.allInstances()->any(true).balance"}
            )
            assert not is_error(ev), error_text(ev)
            assert str(structured(ev)["value"]) == "5", structured(ev)

    anyio.run(run)


def test_string_literal_and_lookalikes_are_not_shell_lines():
    # A '?'/'check' inside a string, an object named check1 and a 'check'-prefixed
    # identifier are all SOIL, not shell lines: nothing is ignored.
    script = (
        "!new Account('check1')\n"
        "!check1.balance := ('? x check'.size())"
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
            assert sv["ok"] is True, sv
            assert sv["statements"] == 2, sv
            assert sv["ignored_shell_lines"] == [], sv
            assert "note" not in sv, "no note when nothing was ignored"

            ran = await session.call_tool("use_run_soil", {"script": script})
            assert not is_error(ran), error_text(ran)
            sr = structured(ran)
            assert sr["ok"] is True, sr
            assert sr["statements_executed"] == 2, sr
            assert sr["ignored_shell_lines"] == [], sr
            # '? x check'.size() == 9
            ev = await session.call_tool(
                "use_eval", {"ocl": "Account.allInstances()->any(true).balance"}
            )
            assert str(structured(ev)["value"]) == "9", structured(ev)

    anyio.run(run)


def test_script_of_only_shell_lines_runs_nothing():
    script = "? 1 + 1\ncheck -d\nc\nhelp\ninfo vars\nexit"

    async def run():
        async with client_session() as session:
            names = await _tool_names(session)
            _require_java(names)
            loaded = await session.call_tool("use_load_model", {"path": str(FIXTURE)})
            assert not is_error(loaded), error_text(loaded)

            ran = await session.call_tool(
                "use_run_soil", {"script": script, "evaluate_queries": False}
            )
            assert not is_error(ran), error_text(ran)
            sr = structured(ran)
            assert sr["ok"] is True, sr
            assert sr["statements_executed"] == 0, sr
            assert len(sr["ignored_shell_lines"]) == 6, sr
            # No object was created.
            ev = await session.call_tool(
                "use_eval", {"ocl": "Account.allInstances()->size()"}
            )
            assert str(structured(ev)["value"]) == "0", structured(ev)

    anyio.run(run)


@contextlib.asynccontextmanager
async def _session_with_extra_root(extra: Path):
    """Like client_session(), but the server may also read ``extra`` (USE_MCP_ROOTS).

    The trial files are read-only inputs outside the repository; the server's path confinement
    (correctly) refuses them unless their directory is added to its roots.
    """
    from mcp import ClientSession
    from mcp.client.stdio import stdio_client

    params = server_parameters()
    roots = os.pathsep.join([str(params.cwd), str(extra)])
    params = params.model_copy(update={"env": {**os.environ, "USE_MCP_ROOTS": roots}})
    async with stdio_client(params) as (read, write):
        async with ClientSession(read, write) as session:
            await session.initialize()
            yield session




@pytest.mark.skipif(
    not (TRIAL_MODEL.is_file() and TRIAL_SCRIPT.is_file()),
    reason="trial 2 inputs not present (read-only, outside the repo)",
)
def test_trial2_s1_normal_scenario_runs_through_the_tools_without_errors():
    # The trial 2 scenario mixes ?, check -d, c and exit lines into a SOIL script
    # that drives the referral PSM. Through the tools those shell lines are skipped
    # and the real SOIL statements run with no SOIL errors (a refused precondition
    # is a structured refusal, not an error, and needs no 'c').
    model_text = TRIAL_MODEL.read_text(encoding="utf-8")
    script = TRIAL_SCRIPT.read_text(encoding="utf-8")

    async def run():
        async with _session_with_extra_root(TRIAL_DIR) as session:
            names = await _tool_names(session)
            _require_java(names)
            loaded = await session.call_tool("use_load_model", {"path": str(TRIAL_MODEL)})
            assert not is_error(loaded), error_text(loaded)

            # validate: the shell lines (?, check -d, c, exit) are skipped, reported.
            val = await session.call_tool("use_validate_soil", {"script": script})
            assert not is_error(val), error_text(val)
            sv = structured(val)
            assert sv["ok"] is True, sv
            ig = sv["ignored_shell_lines"]
            # The scenario has four ?-queries, two check -d, one c and one exit = 8 shell lines.
            assert len(ig) == 8, ig
            hints = {e["hint"] for e in ig}
            assert "evaluated by use_run_soil (use use_eval for an ad-hoc query)" in hints, ig
            assert "evaluated by use_run_soil (use use_check for an ad-hoc check)" in hints, ig
            assert "not needed through the tools" in hints, ig

            # run with evaluate_queries=false keeps J08's behaviour: the scenario runs with no SOIL
            # errors (refusals are allowed) and all eight shell lines stay under ignored_shell_lines.
            ran = await session.call_tool(
                "use_run_soil", {"script": script, "evaluate_queries": False}
            )
            assert not is_error(ran), error_text(ran)
            sr = structured(ran)
            assert sr["errors"] == [], f"scenario must run without SOIL errors: {sr}"
            assert len(sr["ignored_shell_lines"]) == 8, sr

    anyio.run(run)
