"""Spawn the use-mcp server under test and speak MCP to it over stdio.

The command to launch is taken from the ``USE_MCP_CMD`` environment variable, a
shell-style string split with :func:`shlex.split`. When unset it defaults to
running the built Java MCP server jar::

    java -Djava.awt.headless=true -jar java/target/use-mcp-java.jar

Both are started with the repository root as the working directory so relative
fixture paths resolve the same way.
"""
from __future__ import annotations

import os
import shlex
import sys
from contextlib import asynccontextmanager
from pathlib import Path

from mcp import ClientSession, StdioServerParameters
from mcp.client.stdio import stdio_client

REPO_ROOT = Path(__file__).resolve().parents[1]


def server_command() -> list[str]:
    """The argv for the server under test (``USE_MCP_CMD`` or the built Java jar)."""
    raw = os.environ.get("USE_MCP_CMD")
    if raw and raw.strip():
        return shlex.split(raw)
    jar = REPO_ROOT / "java" / "target" / "use-mcp-java.jar"
    return ["java", "-Djava.awt.headless=true", "-jar", str(jar)]


def server_parameters() -> StdioServerParameters:
    """Build :class:`StdioServerParameters` for the server under test."""
    argv = server_command()
    return StdioServerParameters(
        command=argv[0],
        args=argv[1:],
        cwd=str(REPO_ROOT),
    )


@asynccontextmanager
async def client_session():
    """Async context manager yielding an initialised :class:`ClientSession`."""
    params = server_parameters()
    async with stdio_client(params) as (read, write):
        async with ClientSession(read, write) as session:
            await session.initialize()
            yield session


# ---- result helpers (tolerant to SDK field-name variants) ---------------------


def structured(result):
    """Read structured content across SDK field-name variants."""
    for attr in ("structured_content", "structuredContent"):
        value = getattr(result, attr, None)
        if value is not None:
            return value
    return None


def is_error(result) -> bool:
    return bool(getattr(result, "is_error", None) or getattr(result, "isError", None))


def error_text(result) -> str:
    return " ".join(
        getattr(c, "text", "") for c in (getattr(result, "content", None) or [])
    )
