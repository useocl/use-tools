package dev.usemcp.lsp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.TimeUnit;

import org.eclipse.lsp4j.DefinitionParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.Hover;
import org.eclipse.lsp4j.HoverParams;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentItem;
import org.eclipse.lsp4j.TypeHierarchyPrepareParams;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Regression tests for the defects the N1 verifier found. Lines are 0-based. */
class N1FixesTest {

    private static final String URI = "file:///f.use";

    // 0 model W / 1 class P1 / 2 attributes / 3 name:String / 4 end /
    // 5 class P2 / 6 attributes / 7 name:Integer / 8 operations / 9 g():Integer / 10 end /
    // 11 class Cat<P1 / 12 end / 13 class Dog<P2 / 14 end / 15 constraints /
    // 16 context Cat inv ci / 17 context Dog::g() : Integer / 18 pre pg: self.name > 0
    private static final String OPCTX = "model W\nclass P1\nattributes\n  name : String\nend\n"
            + "class P2\nattributes\n  name : Integer\noperations\n  g() : Integer = 1\nend\n"
            + "class Cat < P1\nend\nclass Dog < P2\nend\nconstraints\n"
            + "context Cat inv ci: self.name <> ''\n"
            + "context Dog::g() : Integer\n  pre pg: self.name > 0\n";

    private static void open(LspTestClient c, String text) {
        c.server.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(
                new TextDocumentItem(URI, "use", 1, text)));
    }

    private static String hover(LspTestClient c, int line, int ch) throws Exception {
        Hover h = c.server.getTextDocumentService().hover(
                new HoverParams(new TextDocumentIdentifier(URI), new Position(line, ch))).get();
        return h == null ? null : h.getContents().getRight().getValue();
    }

    @SuppressWarnings("unchecked")
    private static List<Location> definition(LspTestClient c, int line, int ch) throws Exception {
        return (List<Location>) c.server.getTextDocumentService().definition(
                new DefinitionParams(new TextDocumentIdentifier(URI), new Position(line, ch)))
                .get().getLeft();
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void operationContextScopeBeatsEarlierInvariantContext() throws Exception {
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            open(c, OPCTX);
            String inv = hover(c, 16, 27);
            assertTrue(inv != null && inv.contains("in class `P1`"), inv);
            String pre = hover(c, 18, 16);
            assertNotNull(pre, "hover null");
            assertTrue(pre.contains("name : Integer") && pre.contains("in class `P2`"), pre);
            List<Location> def = definition(c, 18, 16);
            assertEquals(1, def.size());
            assertEquals(7, def.get(0).getRange().getStart().getLine());
        }
    }

    @Test
    void scopeAtUsesTheOperationContextClass() {
        Hierarchy h = new Hierarchy(ModelIndex.of(OPCTX, null));
        assertEquals("Cat", h.scopeAt(17).name().text());
        assertEquals("Dog", h.scopeAt(19).name().text());
    }

    // 1 class Keeper name / 2 class Animal name / 3 class Cat<Animal / 4 end / 5 constraints /
    // 6 context Cat inv k3: Animal.allInstances()->forAll(a | a.name <> '')
    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void nameOnBoundVariableIsNotGuessedWhenAmbiguous() throws Exception {
        String text = "model Z\nclass Keeper\nattributes\n  name : String\nend\n"
                + "class Animal\nattributes\n  name : String\nend\nclass Cat < Animal\nend\n"
                + "constraints\ncontext Cat inv k3: Animal.allInstances()->forAll(a | a.name <> '')\n";
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            open(c, text);
            int col = text.split("\n")[12].indexOf("a.name") + 2;
            assertTrue(definition(c, 12, col).isEmpty(), "two classes declare name");
        }
        // unique name still resolves
        String uniq = text.replace("class Keeper\nattributes\n  name : String", "class Keeper\nattributes\n  nick : String");
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            open(c, uniq);
            int col = uniq.split("\n")[12].indexOf("a.name") + 2;
            List<Location> d = definition(c, 12, col);
            assertEquals(1, d.size());
            assertEquals(7, d.get(0).getRange().getStart().getLine());
        }
    }

    @Test
    void overriddenOperationResolvesToTheNearestOverride() {
        Hierarchy h = new Hierarchy(ModelIndex.of("model O\nclass A\noperations\n  g(a : Integer) : Integer = a\nend\n"
                + "class B < A\noperations\n  g(a : Integer) : Integer = a + 1\nend\nclass C < B\nend\n", null));
        ModelIndex.Cls cc = h.cls("C");
        assertEquals(1, h.inheritedOperations(cc).size());
        ModelIndex.Op op = h.operation(cc, "g");
        assertNotNull(op);
        assertEquals("B", op.className());
        // an overload with another signature stays ambiguous
        Hierarchy o = new Hierarchy(ModelIndex.of("model O\nclass A\noperations\n  g(a : Integer) : Integer = a\nend\n"
                + "class B < A\noperations\n  g(a : String) : Integer = 1\nend\nclass C < B\nend\n", null));
        assertNull(o.operation(o.cls("C"), "g"));
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void selfInheritingClassIsConsistentInDetailAndHover() throws Exception {
        String text = "model S\nclass A < A\nend\n";
        ModelIndex idx = ModelIndex.of(text, null);
        assertNull(OutlineProvider.classDetail(new Hierarchy(idx).cls("A")), "no 'extends A'");
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            open(c, text);
            String hv = hover(c, 1, 7);
            assertNotNull(hv);
            assertTrue(!hv.contains("extends"), hv);
            var items = c.server.getTextDocumentService().prepareTypeHierarchy(
                    new TypeHierarchyPrepareParams(new TextDocumentIdentifier(URI), new Position(1, 7))).get();
            assertNull(items.get(0).getDetail());
        }
    }
}
