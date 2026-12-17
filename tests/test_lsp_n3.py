"""Raw JSON-RPC test for workspace symbols and call hierarchy (task N3).

Real stdio against the built jar (``use-lsp/target/use-lsp.jar`` or ``USE_LSP_CMD``), no
LSP client library, on a copy of ``use-lsp/src/test/resources/n3/shop`` in a temporary
workspace. Positions are 0-based LSP positions written down by hand from the fixture
(see ``N3CallsTest.java`` for the table):

    shop.use  9 Item.total   10 Item.discount (self.total() at col 41)   18 Book.discount
              29 Order.total  30 settle (pre 31:20, post 32:29, context post 44:28)
              33 bump (begin body 35:38)  40/41/42 invariants  43 context Order::settle
    a.soil    3 b1.total() (Book)  4 b1.discount(2)  6 o1.total()  7 o1.settle()  8 ghost.total()
    b.soil    2 p1.total() (Pen)

The fixture's claim that ``o1.total()`` is ``Order.total`` is also checked against real
USE 7.5.0 (``Item.total`` has no object to compute from there and prints something else).
"""
from __future__ import annotations

import shutil
from pathlib import Path

from test_lsp_l2 import _frame, _read_response
from test_lsp_n2 import USE_BIN, Session, run_use, session  # noqa: F401  (session fixture helper)

REPO_ROOT = Path(__file__).resolve().parents[1]
N3 = REPO_ROOT / "use-lsp" / "src" / "test" / "resources" / "n3"


def workspace(tmp_path: Path) -> Path:
    dest = tmp_path / "shop"
    shutil.copytree(N3 / "shop", dest)
    return dest


def prepare(s: Session, path: Path, line: int, ch: int):
    return s.at("textDocument/prepareCallHierarchy", path, line, ch)


def incoming(s: Session, item: dict):
    calls = s.request("callHierarchy/incomingCalls", {"item": item})
    return sorted(f"{label(c['from'])} " + at(sorted(rng(c['from']['uri'], r) for r in c["fromRanges"]))
                  for c in calls)


def outgoing(s: Session, item: dict):
    calls = s.request("callHierarchy/outgoingCalls", {"item": item})
    return sorted(f"{label(c['to'])} " + at(sorted(rng(item['uri'], r) for r in c["fromRanges"]))
                  for c in calls)


def at(places: list[str]) -> str:
    return "[" + ", ".join(places) + "]"


def label(item: dict) -> str:
    d = item.get("detail") or ""
    if "::" in d:
        return d[:d.index("(")]
    return item["name"] + ("" if d in ("", "script") else f" ({d})")


def rng(uri: str, r: dict) -> str:
    return f"{uri.rsplit('/', 1)[1]}:{r['start']['line']}:{r['start']['character']}"


def symbols(s: Session, query: str):
    res = s.request("workspace/symbol", {"query": query})
    return [f"{x['name']}@{x.get('containerName')} {rng(x['location']['uri'], x['location']['range'])}"
            for x in res]


# ---- the wire ----------------------------------------------------------------------


def test_capabilities(tmp_path):
    with session(workspace(tmp_path)) as s:
        assert s.caps.get("callHierarchyProvider") is True
        assert s.caps.get("workspaceSymbolProvider") is True


def test_fixture_matches_real_use(tmp_path):
    out = run_use(workspace(tmp_path))["a.soil"]
    assert "-> 5 : Integer" in out, "o1.total() is Order.total (amount 5)"
    assert "Undefined variable `ghost'" in out, "ghost is unresolvable, as the server treats it"


def test_incoming_calls_class_aware_over_stdio(tmp_path):
    ws = workspace(tmp_path)
    with session(ws, "shop.use", "a.soil", "b.soil") as s:
        item_total = prepare(s, ws / "shop.use", 9, 2)
        assert [i["name"] for i in item_total] == ["total"]
        assert item_total[0]["detail"] == "Item::total() : Integer"
        assert incoming(s, item_total[0]) == sorted([
            "Item::discount [shop.use:10:41]",
            "Book::discount [shop.use:18:41]",
            "inv positive (Item) [shop.use:40:32]",
            "a.soil [a.soil:3:4]",
            "b.soil [b.soil:2:4]"])
        order_total = prepare(s, ws / "shop.use", 29, 2)[0]
        assert incoming(s, order_total) == sorted([
            "Order::settle [shop.use:31:20, shop.use:32:29, shop.use:44:28]",
            "Order::bump [shop.use:35:38]",
            "inv bounded (Order) [shop.use:41:32]",
            "a.soil [a.soil:6:4]"])
        # the same item prepared from a call site in a script
        from_script = prepare(s, ws / "a.soil", 6, 4)
        assert from_script[0]["detail"] == "Order::total() : Integer"
        assert prepare(s, ws / "a.soil", 8, 7) == [], "ghost.total(): unresolved, nothing"


def test_outgoing_calls_and_overrides_over_stdio(tmp_path):
    ws = workspace(tmp_path)
    with session(ws, "shop.use", "a.soil") as s:
        book = prepare(s, ws / "shop.use", 18, 2)[0]
        assert incoming(s, book) == sorted(["inv cheap (Book) [shop.use:42:29]", "a.soil [a.soil:4:4]"])
        assert outgoing(s, book) == ["Item::total [shop.use:18:41]"]
        settle = prepare(s, ws / "shop.use", 43, 15)[0]
        assert settle["detail"] == "Order::settle() : Integer"
        assert outgoing(s, settle) == ["Order::total [shop.use:31:20, shop.use:32:29, shop.use:44:28]"]
        assert incoming(s, settle) == ["a.soil [a.soil:7:4]"]
        bump = prepare(s, ws / "shop.use", 33, 2)[0]
        assert outgoing(s, bump) == ["Order::total [shop.use:35:38]"], "a begin...end body"
        script = [c["from"] for c in s.request("callHierarchy/incomingCalls", {"item": settle})][0]
        assert outgoing(s, script) == sorted([
            "Order::total [a.soil:6:4]", "Item::total [a.soil:3:4]",
            "Book::discount [a.soil:4:4]", "Order::settle [a.soil:7:4]"])


def test_unopened_scripts_are_read_from_disk(tmp_path):
    ws = workspace(tmp_path)
    with session(ws, "shop.use") as s:
        item_total = prepare(s, ws / "shop.use", 9, 2)[0]
        got = incoming(s, item_total)
        assert "a.soil [a.soil:3:4]" in got and "b.soil [b.soil:2:4]" in got


def test_edits_in_open_documents_win_over_disk(tmp_path):
    ws = workspace(tmp_path)
    text = (ws / "a.soil").read_text().replace("?b1.total()", "?o1.total()")
    with session(ws, "shop.use") as s:
        from test_lsp_l2 import _open
        _open(s.proc, (ws / "a.soil").as_uri(), "soil", text)
        item_total = prepare(s, ws / "shop.use", 9, 2)[0]
        assert "a.soil [a.soil:3:4]" not in incoming(s, item_total), "b1.total() was edited into o1.total()"
        order_total = prepare(s, ws / "shop.use", 29, 2)[0]
        assert "a.soil [a.soil:3:4, a.soil:6:4]" in incoming(s, order_total)


def test_workspace_symbols(tmp_path):
    ws = workspace(tmp_path)
    with session(ws, "shop.use") as s:
        assert symbols(s, "total") == ["total@Item shop.use:9:2", "total@Order shop.use:29:2"]
        assert symbols(s, "item")[0] == "Item@None shop.use:4:6"
        assert "positive@Item shop.use:40:17" in symbols(s, "pos")
        assert symbols(s, "b1") == ["b1@a.soil a.soil:1:0"], "a script object, found on disk"
        assert symbols(s, "TOTAL") == symbols(s, "total"), "case-insensitive"
        assert symbols(s, "no-such-thing") == []
        assert len(symbols(s, "")) > 20


def test_hostile_requests_do_not_hurt_the_server(tmp_path):
    ws = workspace(tmp_path)
    (ws / "bad.use").write_text("model Bad\nclass Oops\nattributes\n  x : \nend\n")
    with session(ws, "shop.use", "bad.use") as s:
        bad_item = {"name": "x", "kind": 6, "uri": (ws / "nowhere.use").as_uri(), "data": 17,
                    "range": {"start": {"line": 0, "character": 0}, "end": {"line": 0, "character": 1}},
                    "selectionRange": {"start": {"line": 0, "character": 0}, "end": {"line": 0, "character": 1}}}
        assert s.request("callHierarchy/incomingCalls", {"item": bad_item}) == []
        assert s.request("callHierarchy/outgoingCalls", {"item": bad_item}) == []
        good = prepare(s, ws / "shop.use", 9, 2)[0]
        for data in (None, "", "SYM\tOP\tItem", "SYM\tNOPE\tx\ty", "FILE\t", {"a": 1}, ["SYM"]):
            forged = dict(good, data=data)
            if data is None:
                forged.pop("data")
            assert s.request("callHierarchy/incomingCalls", {"item": forged}) == []
            assert s.request("callHierarchy/outgoingCalls", {"item": forged}) == []
        forged = dict(good, data="SYM\tOP\tNoSuchClass\tnosuch")
        assert s.request("callHierarchy/incomingCalls", {"item": forged}) == []
        assert s.request("callHierarchy/outgoingCalls", {"item": forged}) == []
        assert prepare(s, ws / "shop.use", 9999, 9999) == []
        assert prepare(s, ws / "shop.use", -1, -1) == []
        assert prepare(s, ws / "bad.use", 3, 2) == [], "a model with a syntax error"
        assert prepare(s, ws / "unopened.soil", 0, 0) == []
        for q in ("(", "[*", ".*", "\\", "é\U0001F600", "x" * 5000, "\t\n"):
            assert isinstance(s.request("workspace/symbol", {"query": q}), list)
        # still alive and right after all of that
        assert incoming(s, prepare(s, ws / "shop.use", 29, 2)[0])[0].startswith("Order::bump")
