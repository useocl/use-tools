package dev.usemcp.lsp;

import static dev.usemcp.lsp.N3Support.incoming;
import static dev.usemcp.lsp.N3Support.outgoing;
import static dev.usemcp.lsp.N3Support.prepare;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;

import org.eclipse.lsp4j.CallHierarchyItem;
import org.eclipse.lsp4j.SymbolKind;
import org.junit.jupiter.api.Test;

/**
 * Call hierarchy (task N3) on {@code n3/shop}. Expectations are written by hand from
 * the fixture (0-based line:column):
 * <pre>
 *  shop.use  9 Item.total (col 2)   10 Item.discount, its self.total() call col 41
 *            18 Book.discount (an override), self.total() col 41
 *            29 Order.total   30 settle: pre 31:20 and post 32:29 call self.total()
 *            33 bump, begin body 35:38 calls self.total()
 *            40 inv positive (Item) self.total() col 32   41 inv bounded (Order) col 32
 *            42 inv cheap (Book) self.discount(1) col 29
 *            43 context Order::settle (settle col 15, not a call), post 44:28 self.total()
 *  a.soil    3 b1.total() (b1 is a Book)  4 b1.discount(2)  6 o1.total()  7 o1.settle()
 *            8 ghost.total() (ghost is not declared: unresolved)
 *  b.soil    2 p1.total() (a Pen)
 * </pre>
 * Item.total and Order.total are unrelated operations with one name.
 */
class N3CallsTest {

    private static List<String> sorted(String... s) {
        return List.of(s).stream().sorted().toList();
    }

    /** The class-aware assertions that a class-blind resolution must break (see N3MutationTest). */
    static void assertClassAwareCalls(RefsWorld w) {
        CallHierarchyItem itemTotal = prepare(w, "shop.use", 9, 2);
        assertNotNull(itemTotal);
        assertEquals(sorted(
                "Item::discount [shop.use:10:41]",
                "Book::discount [shop.use:18:41]",
                "inv positive (Item) [shop.use:40:32]",
                "a.soil [a.soil:3:4]",
                "b.soil [b.soil:2:4]"),
                incoming(w, itemTotal), "Item.total: inherited calls on a Book and a Pen, not Order.total's");
        CallHierarchyItem orderTotal = prepare(w, "shop.use", 29, 2);
        assertEquals(sorted(
                "Order::settle [shop.use:31:20, shop.use:32:29, shop.use:44:28]",
                "Order::bump [shop.use:35:38]",
                "inv bounded (Order) [shop.use:41:32]",
                "a.soil [a.soil:6:4]"),
                incoming(w, orderTotal), "Order.total: its own callers only");
    }

    @Test
    void incomingCallsAreClassAware() throws Exception {
        assertClassAwareCalls(N3Support.shop());
    }

    @Test
    void overriddenOperationHasItsOwnCallers() throws Exception {
        RefsWorld w = N3Support.shop();
        CallHierarchyItem book = prepare(w, "shop.use", 18, 2);
        assertEquals(sorted("inv cheap (Book) [shop.use:42:29]", "a.soil [a.soil:4:4]"),
                incoming(w, book), "a call on a Book is a call of Book.discount");
        CallHierarchyItem item = prepare(w, "shop.use", 10, 2);
        assertEquals(List.of(), incoming(w, item), "nobody calls Item.discount statically");
        assertEquals(List.of("Item::total [shop.use:18:41]"), outgoing(w, book),
                "Book.discount calls the inherited Item.total");
    }

    @Test
    void outgoingCallsOfOperationsInvariantsAndScripts() throws Exception {
        RefsWorld w = N3Support.shop();
        assertEquals(List.of("Order::total [shop.use:31:20, shop.use:32:29, shop.use:44:28]"),
                outgoing(w, prepare(w, "shop.use", 30, 2)), "pre, post and a context-form post");
        assertEquals(List.of("Order::total [shop.use:35:38]"), outgoing(w, prepare(w, "shop.use", 33, 2)),
                "a begin...end body");
        assertEquals(List.of("Item::total [shop.use:10:41]"), outgoing(w, prepare(w, "shop.use", 10, 2)));
        assertEquals(List.of(), outgoing(w, prepare(w, "shop.use", 11, 2)), "label calls nothing");
        CallHierarchyItem inv = CallsProvider.incoming(w, prepare(w, "shop.use", 9, 2)).stream()
                .map(c -> c.getFrom()).filter(f -> f.getName().equals("inv positive")).findFirst().orElseThrow();
        assertEquals(SymbolKind.Property, inv.getKind());
        assertEquals(List.of("Item::total [shop.use:40:32]"), outgoing(w, inv));
        CallHierarchyItem script = CallsProvider.incoming(w, prepare(w, "shop.use", 29, 2)).stream()
                .map(c -> c.getFrom()).filter(f -> f.getKind() == SymbolKind.File).findFirst().orElseThrow();
        assertEquals(sorted("Order::total [a.soil:6:4]", "Item::total [a.soil:3:4]",
                "Book::discount [a.soil:4:4]", "Order::settle [a.soil:7:4]"),
                outgoing(w, script), "a script's calls; the unresolved ghost.total() is not there");
    }

    @Test
    void prepareFindsOperationsOnlyWhereResolved() throws Exception {
        RefsWorld w = N3Support.shop();
        assertEquals("total", prepare(w, "shop.use", 9, 2).getName());
        assertEquals("Item::total() : Integer", prepare(w, "shop.use", 10, 41).getDetail(), "a call inside the model");
        assertEquals("Item::total() : Integer", prepare(w, "a.soil", 3, 4).getDetail(), "a call on a Book in a script");
        assertEquals("Order::total() : Integer", prepare(w, "a.soil", 6, 4).getDetail());
        assertEquals("Order::settle() : Integer", prepare(w, "shop.use", 43, 15).getDetail(), "context C::op");
        assertNull(prepare(w, "a.soil", 8, 7), "ghost is unknown: nothing rather than a guess");
        assertNull(prepare(w, "shop.use", 6, 2), "an attribute is not an operation");
        assertNull(prepare(w, "shop.use", 4, 6), "a class is not an operation");
        assertNull(prepare(w, "shop.use", 100, 0), "past the end");
    }

    @Test
    void contextOperationNameIsNotACall() throws Exception {
        RefsWorld w = N3Support.shop();
        // the `context Order::settle` token is no incoming call of settle; only a.soil:7:4 is
        assertEquals(List.of("a.soil [a.soil:7:4]"), incoming(w, prepare(w, "shop.use", 30, 2)));
    }

    @Test
    void itemsComeBackFromTheWireWithGsonDataAndForgedItemsGiveNothing() throws Exception {
        RefsWorld w = N3Support.shop();
        CallHierarchyItem wire = prepare(w, "shop.use", 29, 2);
        wire.setData(new com.google.gson.JsonPrimitive((String) wire.getData()));
        assertEquals(4, CallsProvider.incoming(w, wire).size(), "data as a JsonPrimitive, as lsp4j delivers it");
        for (Object forged : new Object[] {null, "", "SYM\tOP\tItem", "SYM\tNOPE\tx\ty", "FILE\t", 17,
                new com.google.gson.JsonObject(), "SYM\tOP\tNoSuchClass\tnosuch"}) {
            CallHierarchyItem it = prepare(w, "shop.use", 29, 2);
            it.setData(forged);
            assertEquals(List.of(), CallsProvider.incoming(w, it), String.valueOf(forged));
            assertEquals(List.of(), CallsProvider.outgoing(w, it), String.valueOf(forged));
        }
    }

    @Test
    void implicitSelfIteratorsAndUnknownReceivers() throws Exception {
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("n3-bare");
        java.nio.file.Files.writeString(dir.resolve("m.use"), String.join("\n",
                "model M", "class A", "operations", "  f() : Integer = 1", "  g() : Integer = f() + 1", "end",
                "class B", "operations", "  f() : Integer = 2", "end",
                "constraints",
                "context A inv bare: f() > 0",
                "context A inv each: A.allInstances()->forAll(a | a.f() > 0)",
                "context A inv other: B.allInstances()->forAll(b | b.f() > 0)",
                "context A inv unk: Set{1}->collect(x | x.f())->size() > 0", ""));
        RefsWorld w = N2Support.world(dir, "m.use");
        String uri = N2Support.uri(dir.resolve("m.use"));
        CallHierarchyItem af = CallsProvider.prepare(w, uri, N2Support.at(3, 2)).get(0);
        CallHierarchyItem bf = CallsProvider.prepare(w, uri, N2Support.at(8, 2)).get(0);
        java.util.function.Function<CallHierarchyItem, List<String>> who = it -> CallsProvider.incoming(w, it)
                .stream().map(c -> c.getFrom().getName() + c.getFromRanges().size()).sorted().toList();
        assertEquals(List.of("g1", "inv bare1", "inv each1"), who.apply(af), "bare f(), a.f() of A; not B's, not the Integer's");
        assertEquals(List.of("inv other1"), who.apply(bf));
    }

    @Test
    void attributeDerivationsAreCallersAndOpenterIsNotACall() throws Exception {
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("n3-derive");
        java.nio.file.Files.writeString(dir.resolve("m.use"), String.join("\n",
                "model M", "class A", "attributes", "  d : Integer derived = self.f() + 1", "operations",
                "  f() : Integer = 1", "end", ""));
        java.nio.file.Files.writeString(dir.resolve("s.soil"), String.join("\n",
                "-- use-model: m.use", "!new A('a1')", "?a1.f()", "openter a1 f()", ""));
        RefsWorld w = N2Support.world(dir, "m.use");
        CallHierarchyItem f = CallsProvider.prepare(w, N2Support.uri(dir.resolve("m.use")),
                N2Support.at(5, 2)).get(0);
        List<String> who = CallsProvider.incoming(w, f).stream()
                .map(c -> c.getFrom().getName() + ":" + c.getFrom().getKind() + ":" + c.getFromRanges().size())
                .sorted().toList();
        assertEquals(List.of("d:Field:1", "s.soil:File:1"), who, "the derive expression and the one real call");
    }
}
