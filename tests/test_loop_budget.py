"""J10 black-box test: a runaway single-line loop is bounded over the real MCP transport.

Hand-computed: ``!i := 0`` then ``!while i < 2000000000 do i := i + 1 end`` is 2 statements
and would need 2 billion assignments. The host counts assignments per run_soil call and stops
at ScriptBudget.MAX_LOOP_ASSIGNMENTS (5,000,000) with error type BudgetExceeded; with a 3 s
USE_MCP_TIMEOUT (passed explicitly in the server's environment) the deadline fires first
and the call ends with a Timeout near 3 s. A 1,000,000-iteration loop is legitimate.
"""
from __future__ import annotations

import os
import time
from contextlib import asynccontextmanager
from pathlib import Path

import anyio
import pytest
from mcp import ClientSession
from mcp.client.stdio import stdio_client

from serverproc import error_text, is_error, server_parameters, structured

pytestmark = pytest.mark.real_use

REPO_ROOT = Path(__file__).resolve().parents[1]
FIXTURE = REPO_ROOT / "tests" / "fixtures" / "smoke.use"
RUNAWAY = "!i := 0\n!while i < 2000000000 do i := i + 1 end\n"


@asynccontextmanager
async def session_with_env(**extra):
    params = server_parameters()
    params = params.model_copy(update={"env": {**os.environ, **extra}})
    async with stdio_client(params) as (read, write):
        async with ClientSession(read, write) as session:
            await session.initialize()
            yield session


def test_runaway_loop_ends_with_budget_exceeded_quickly():
    async def run():
        async with session_with_env() as s:
            assert not is_error(await s.call_tool("use_load_model", {"path": str(FIXTURE)}))
            t0 = time.monotonic()
            r = await s.call_tool("use_run_soil", {"script": RUNAWAY})
            secs = time.monotonic() - t0
            assert not is_error(r), error_text(r)
            sc = structured(r)
            assert sc["ok"] is False
            assert sc["error"]["type"] == "BudgetExceeded", sc
            assert "5000000" in sc["error"]["message"]
            assert sc["statements_executed"] == 2
            assert secs < 60, secs
            # the session stays usable
            ev = await s.call_tool("use_eval", {"ocl": "1 + 1"})
            assert not is_error(ev), error_text(ev)

    anyio.run(run)


def test_short_timeout_ends_the_loop_with_timeout_near_the_deadline():
    async def run():
        async with session_with_env(USE_MCP_TIMEOUT="3") as s:
            assert not is_error(await s.call_tool("use_load_model", {"path": str(FIXTURE)}))
            t0 = time.monotonic()
            r = await s.call_tool("use_run_soil", {"script": "!i := 0\n!while true do end\n"})
            secs = time.monotonic() - t0
            text = error_text(r) if is_error(r) else str((structured(r) or {}).get("error"))
            assert "Timeout" in text or "timeout" in text, text
            assert 2.5 <= secs < 20, secs

    anyio.run(run)


def test_a_million_iteration_loop_still_completes():
    async def run():
        async with session_with_env() as s:
            assert not is_error(await s.call_tool("use_load_model", {"path": str(FIXTURE)}))
            r = await s.call_tool(
                "use_run_soil", {"script": "!i := 0\n!while i < 1000000 do i := i + 1 end\n"})
            assert not is_error(r), error_text(r)
            assert structured(r)["ok"] is True

    anyio.run(run)
