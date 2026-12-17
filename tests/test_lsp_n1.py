"""Raw JSON-RPC test for the class-hierarchy features of the USE language server (task N1).

Real stdio against the built jar (``use-lsp/target/use-lsp.jar`` or ``USE_LSP_CMD``),
no LSP client library. It reuses the framing helpers of ``test_lsp_l2``.

Fixture: ``use-lsp/src/test/resources/n1/hierarchy.use`` (0-based LSP positions, written
down by hand from the file):

    line  8  abstract class Animal       name cols 15..21
    line 10    name : String             (Keeper declares a ``name`` too, line 4)
    line 15  class Mammal < Animal       name cols 6..12, parent Animal col 15
    line 17    legs : Integer
    line 20  class Dog < Mammal          name cols 6..9
    line 27  class Cat < Mammal
    line 30  class Bird < Animal         name cols 6..10
    line 40  context Dog inv dogNamed: self.name <> '' and self.legs >= 0
             self.name: name cols 31..35
"""
from __future__ import annotations

from contextlib import contextmanager
from pathlib import Path

from test_lsp_l2 import _frame, _initialize, _open, _read_response, _start

REPO_ROOT = Path(__file__).resolve().parents[1]
N1 = REPO_ROOT / "use-lsp" / "src" / "test" / "resources" / "n1"
URI = "file:///hierarchy.use"


class Session:
    def __init__(self, proc):
        self.proc = proc
        self.next_id = 10

    def request(self, method: str, params: dict):
        self.next_id += 1
        self.proc.stdin.write(_frame({
            "jsonrpc": "2.0", "id": self.next_id, "method": method, "params": params,
        }))
        self.proc.stdin.flush()
        resp = _read_response(self.proc, self.next_id)
        assert resp is not None, f"no response to {method}"
        assert "error" not in resp, f"{method} failed: {resp.get('error')}"
        return resp["result"]

    def at(self, method: str, line: int, ch: int, uri: str = URI):
        return self.request(method, {"textDocument": {"uri": uri},
                                     "position": {"line": line, "character": ch}})


@contextmanager
def session(uri: str = URI, fixture: str = "hierarchy.use"):
    proc = _start()
    try:
        init = _initialize(proc)
        s = Session(proc)
        s.caps = init["result"]["capabilities"]
        _open(proc, uri, "use", (N1 / fixture).read_text(encoding="utf-8"))
        yield s
        proc.stdin.write(_frame({"jsonrpc": "2.0", "id": 99, "method": "shutdown"}))
        proc.stdin.flush()
        _read_response(proc, 99)
        proc.stdin.write(_frame({"jsonrpc": "2.0", "method": "exit"}))
        proc.stdin.flush()
        proc.stdin.close()
        proc.wait(timeout=10)
    finally:
        if proc.poll() is None:
            proc.kill()
            proc.wait(timeout=10)


def _names(items):
    return [i["name"] for i in items]


def _rng(loc):
    r = loc["range"]
    return (r["start"]["line"], r["start"]["character"], r["end"]["character"])


def test_capabilities_advertise_type_hierarchy_and_implementation():
    with session() as s:
        assert s.caps.get("typeHierarchyProvider") is True
        assert s.caps.get("implementationProvider") is True


def test_type_hierarchy_direct_supertypes_and_subtypes():
    with session() as s:
        dog = s.at("textDocument/prepareTypeHierarchy", 20, 7)
        assert _names(dog) == ["Dog"]
        assert dog[0]["selectionRange"]["start"] == {"line": 20, "character": 6}
        sup = s.request("typeHierarchy/supertypes", {"item": dog[0]})
        assert _names(sup) == ["Mammal"]
        # next level up, from the returned item
        assert _names(s.request("typeHierarchy/supertypes", {"item": sup[0]})) == ["Animal"]

        animal = s.at("textDocument/prepareTypeHierarchy", 8, 17)
        assert animal[0]["detail"] == "abstract"
        subs = s.request("typeHierarchy/subtypes", {"item": animal[0]})
        assert _names(subs) == ["Mammal", "Bird"], "direct subclasses only"
        assert _names(s.request("typeHierarchy/subtypes", {"item": subs[0]})) == ["Dog", "Cat"]
        assert not s.at("textDocument/prepareTypeHierarchy", 22, 3), "an attribute is not a class"


def test_diamond_has_two_supertypes():
    uri = "file:///diamond.use"
    with session(uri, "diamond.use") as s:
        bottom = s.at("textDocument/prepareTypeHierarchy", 19, 8, uri)
        assert _names(s.request("typeHierarchy/supertypes", {"item": bottom[0]})) == ["Left", "Right"]


def test_implementation_returns_subclass_declarations():
    with session() as s:
        locs = s.at("textDocument/implementation", 8, 17)
        assert [_rng(l) for l in locs] == [(15, 6, 12), (30, 6, 10)]
        assert all(l["uri"] == URI for l in locs)
        assert s.at("textDocument/implementation", 20, 7) == []


def test_outline_detail_and_no_inherited_members():
    with session() as s:
        syms = s.request("textDocument/documentSymbol", {"textDocument": {"uri": URI}})
        by_name = {c["name"]: c for c in syms[0]["children"]}
        assert by_name["Animal"].get("detail") == "abstract"
        assert by_name["Dog"].get("detail") == "extends Mammal"
        assert [c["name"] for c in by_name["Dog"]["children"]] == ["tricks", "fetch"]


def test_hover_class_and_inherited_attribute():
    with session() as s:
        dog = s.at("textDocument/hover", 20, 7)["contents"]["value"]
        assert "extends `Mammal`" in dog
        assert "attribute `legs : Integer` from `Mammal`" in dog
        assert "attribute `name : String` from `Animal`" in dog
        name = s.at("textDocument/hover", 40, 33)["contents"]["value"]
        assert "name : String" in name and "in class `Animal`" in name


def test_definition_of_inherited_attribute_goes_to_superclass_not_first_match():
    with session() as s:
        locs = s.at("textDocument/definition", 40, 33)
        assert [_rng(l) for l in locs] == [(10, 2, 6)], "Animal.name, not Keeper.name (line 4)"
        assert [_rng(l) for l in s.at("textDocument/definition", 40, 52)] == [(17, 2, 6)]


def test_unknown_parent_and_broken_model_do_not_crash():
    uri = "file:///unknown_parent.use"
    with session(uri, "unknown_parent.use") as s:
        child = s.at("textDocument/prepareTypeHierarchy", 2, 7, uri)
        assert _names(child) == ["Child"]
        assert s.request("typeHierarchy/supertypes", {"item": child[0]}) == []
        assert s.at("textDocument/implementation", 2, 7, uri) == []
    uri = "file:///broken.use"
    with session(uri, "broken.use") as s:
        assert not s.at("textDocument/prepareTypeHierarchy", 7, 7, uri)
        assert s.at("textDocument/implementation", 7, 7, uri) == []
        assert s.at("textDocument/hover", 7, 7, uri) is None
