"""MCP-level check of the hierarchy keys of ``use_describe_model`` (task N1).

Needs the Java server (``USE_MCP_CMD="java -Djava.awt.headless=true -jar
java/target/use-mcp-java.jar"``); the Python server does not have the keys, so the
test is skipped when ``USE_MCP_CMD`` is not set.
"""
from __future__ import annotations

import os
from pathlib import Path

import anyio
import pytest

from serverproc import client_session, is_error, structured

pytestmark = pytest.mark.real_use

REPO_ROOT = Path(__file__).resolve().parents[1]
HIERARCHY = REPO_ROOT / "use-lsp" / "src" / "test" / "resources" / "n1" / "hierarchy.use"
SMOKE = REPO_ROOT / "tests" / "fixtures" / "smoke.use"

needs_java = pytest.mark.skipif(not os.environ.get("USE_MCP_CMD"),
                                reason="needs the Java server via USE_MCP_CMD")


def _describe(model: Path) -> dict:
    async def run():
        async with client_session() as session:
            loaded = await session.call_tool("use_load_model", {"path": str(model)})
            assert not is_error(loaded), structured(loaded)
            described = await session.call_tool("use_describe_model", {})
            assert not is_error(described), structured(described)
            return structured(described)
    return anyio.run(run)


@needs_java
def test_describe_model_reports_hierarchy():
    classes = _describe(HIERARCHY)["classes"]
    dog = classes["Dog"]
    assert dog["parents"] == ["Mammal"]
    assert dog["abstract"] is False
    assert classes["Animal"]["abstract"] is True
    assert classes["Animal"]["subclasses"] == ["Bird", "Mammal"]
    inherited = {a["name"]: a["defined_in"] for a in dog["inherited_attributes"]}
    assert inherited == {"legs": "Mammal", "name": "Animal"}
    assert [(o["name"], o["defined_in"]) for o in dog["inherited_operations"]] == [("describe", "Animal")]


@needs_java
def test_describe_model_old_keys_unchanged_without_inheritance():
    item = _describe(SMOKE)["classes"]["Item"]
    assert list(item)[:3] == ["attributes", "operations", "statemachines"]
    assert item["attributes"] == [{"name": "n", "type": "Integer"}]
    assert item["parents"] == [] and item["subclasses"] == [] and item["abstract"] is False
