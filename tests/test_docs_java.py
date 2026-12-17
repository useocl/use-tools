"""Documentation consistency test for the Java USE MCP server (task J05).

This checks that the docs do not drift from the server:

1. Every tool name (``use_*``) and every resource URI (``use://*``) mentioned in
   ``java/README.md`` and ``docs/registration-java.md`` is actually offered by
   the running server (``tools/list`` / ``resources/list`` over real MCP stdio).
2. Every environment variable (``USE_MCP_*``) named in those docs is actually
   read somewhere in the Java sources ``Main.java`` / ``Config.java``.
3. Every relative Markdown link in those docs points at a file that exists.

The server under test is launched by :mod:`serverproc` from ``USE_MCP_CMD``
(point it at this worktree's jar, e.g.
``java -Djava.awt.headless=true -jar java/target/use-mcp-java.jar``), so listing
tools and resources needs a built jar and a real USE 7.5.0 on the classpath.
"""
from __future__ import annotations

import re
from pathlib import Path

import anyio
import pytest

from serverproc import client_session

pytestmark = pytest.mark.real_use

REPO_ROOT = Path(__file__).resolve().parents[1]

README = REPO_ROOT / "java" / "README.md"
REGISTRATION = REPO_ROOT / "docs" / "registration-java.md"
DOC_FILES = [README, REGISTRATION]

MAIN_JAVA = REPO_ROOT / "java" / "src" / "main" / "java" / "dev" / "usemcp" / "Main.java"
CONFIG_JAVA = REPO_ROOT / "java" / "src" / "main" / "java" / "dev" / "usemcp" / "Config.java"

TOOL_RE = re.compile(r"(?<![/\w])use_[a-z_]+\b")  # not a path component such as src/use_mcp
RESOURCE_RE = re.compile(r"use://[a-z]+")
ENV_RE = re.compile(r"\bUSE_MCP_[A-Z_]+\b")
# A Markdown inline link whose target is not an http(s) URL and not an anchor.
LINK_RE = re.compile(r"\]\((?!https?://)(?!#)([^)]+)\)")


def _read(path: Path) -> str:
    return path.read_text(encoding="utf-8")


def _tools_mentioned() -> set[str]:
    names: set[str] = set()
    for doc in DOC_FILES:
        names |= set(TOOL_RE.findall(_read(doc)))
    return names


def _resources_mentioned() -> set[str]:
    uris: set[str] = set()
    for doc in DOC_FILES:
        uris |= set(RESOURCE_RE.findall(_read(doc)))
    return uris


def _env_vars_mentioned() -> set[str]:
    names: set[str] = set()
    for doc in DOC_FILES:
        names |= set(ENV_RE.findall(_read(doc)))
    return names


def test_doc_files_exist():
    for doc in DOC_FILES:
        assert doc.is_file(), f"missing doc: {doc}"


def test_tools_in_docs_exist_in_server_list():
    mentioned = _tools_mentioned()
    assert mentioned, "no tools mentioned in the docs — docs likely broken"

    async def run():
        async with client_session() as session:
            tools = await session.list_tools()
            return {t.name for t in tools.tools}

    served = anyio.run(run)
    missing = mentioned - served
    assert not missing, (
        f"docs mention tools the server does not offer: {sorted(missing)} "
        f"(served: {sorted(served)})"
    )


def test_resources_in_docs_exist_in_server_list():
    mentioned = _resources_mentioned()
    assert mentioned, "no resources mentioned in the docs — docs likely broken"

    async def run():
        async with client_session() as session:
            resources = await session.list_resources()
            return {str(r.uri) for r in resources.resources}

    served = anyio.run(run)
    # Normalise trailing slashes the SDK may add to a URI.
    served_norm = {u.rstrip("/") for u in served}
    missing = {u for u in mentioned if u.rstrip("/") not in served_norm}
    assert not missing, (
        f"docs mention resources the server does not offer: {sorted(missing)} "
        f"(served: {sorted(served)})"
    )


def test_env_vars_in_docs_are_read_in_sources():
    mentioned = _env_vars_mentioned()
    assert mentioned, "no env vars mentioned in the docs — docs likely broken"

    source = _read(MAIN_JAVA) + "\n" + _read(CONFIG_JAVA)
    missing = {name for name in mentioned if name not in source}
    assert not missing, (
        f"docs mention env vars not read in Main.java/Config.java: {sorted(missing)}"
    )


def test_relative_links_in_docs_exist():
    broken: list[str] = []
    for doc in DOC_FILES:
        text = _read(doc)
        for target in LINK_RE.findall(text):
            # Strip any in-file anchor from the link target.
            path_part = target.split("#", 1)[0]
            if not path_part:
                continue
            resolved = (doc.parent / path_part).resolve()
            if not resolved.exists():
                broken.append(f"{doc.name}: {target} -> {resolved}")
    assert not broken, "broken relative links:\n" + "\n".join(broken)
