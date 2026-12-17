package dev.usemcp.lsp;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.Hover;
import org.eclipse.lsp4j.HoverParams;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentItem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * {@code textDocument/hover} for {@code .use} and {@code .soil}. Content is
 * Markdown. Positions are hand-computed from the fixtures (0-based LSP).
 */
class L2HoverTest {

    private static final Path MODEL = Path.of("src", "test", "resources", "l2", "library.use");
    private static final Path SCRIPT = Path.of("src", "test", "resources", "l2", "scenario.soil");

    private static void open(LspTestClient c, String uri, String lang, String text) {
        c.server.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(
                new TextDocumentItem(uri, lang, 1, text)));
    }

    private static Hover hover(LspTestClient c, String uri, int line, int ch) throws Exception {
        return c.server.getTextDocumentService().hover(new HoverParams(
                new TextDocumentIdentifier(uri), new Position(line, ch))).get();
    }

    private static String md(Hover h) {
        return h.getContents().getRight().getValue();
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void attributeHoverShowsNameTypeAndClass() throws Exception {
        String text = Files.readString(MODEL);
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            String uri = "file:///library.use";
            open(c, uri, "use", text);
            // 'limit : Integer' on line 7 (0-based), 'limit' at char 2.
            Hover h = hover(c, uri, 7, 3);
            assertNotNull(h, "attribute hover present");
            String s = md(h);
            assertTrue(s.contains("limit : Integer"), "name:type shown; got " + s);
            assertTrue(s.contains("Member"), "owning class shown; got " + s);
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void operationHoverShowsSignatureAndPrePostCounts() throws Exception {
        String text = Files.readString(MODEL);
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            String uri = "file:///library.use";
            open(c, uri, "use", text);
            // 'borrow(count : Integer) : Boolean' on line 9 (0-based), name char 2.
            Hover h = hover(c, uri, 9, 4);
            assertNotNull(h, "operation hover present");
            String s = md(h);
            assertTrue(s.contains("borrow(count : Integer) : Boolean"), "signature; got " + s);
            assertTrue(s.contains("1 precondition"), "pre count; got " + s);
            assertTrue(s.contains("1 postcondition"), "post count; got " + s);
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void classHoverShowsCountsAndStateMachine() throws Exception {
        String text = Files.readString(MODEL);
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            String uri = "file:///library.use";
            open(c, uri, "use", text);
            // class 'Buch' name at line 15 (0-based), char 15.
            Hover h = hover(c, uri, 15, 16);
            assertNotNull(h, "class hover present");
            String s = md(h);
            assertTrue(s.contains("class") && s.contains("Buch"), "class name; got " + s);
            assertTrue(s.contains("state machine"), "state machine mention; got " + s);
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void invariantHoverShowsTextAndMetricsLine() throws Exception {
        String text = Files.readString(MODEL);
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            String uri = "file:///library.use";
            open(c, uri, "use", text);
            // inv 'titledAndTagged' name on line 43 (0-based), char 17.
            // body self.borrowers->forAll(m | self.borrowers->exists(n | n <> m))
            // => select 0 collect 0 forAll 1 exists 1 depth 2
            Hover h = hover(c, uri, 43, 20);
            assertNotNull(h, "invariant hover present");
            String s = md(h);
            assertTrue(s.contains("titledAndTagged"), "invariant name; got " + s);
            assertTrue(s.contains("forAll") && s.contains("->exists"),
                    "invariant OCL text; got " + s);
            assertTrue(s.contains("select 0 \u00b7 collect 0 \u00b7 forAll 1 \u00b7 exists 1 \u00b7 depth 2"),
                    "metrics line; got " + s);
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void enumLiteralHoverShowsQualifiedName() throws Exception {
        String text = Files.readString(MODEL);
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            String uri = "file:///library.use";
            open(c, uri, "use", text);
            // literal 'fiction' on line 2 (0-based), char 13.
            Hover h = hover(c, uri, 2, 14);
            assertNotNull(h, "enum literal hover present");
            assertTrue(md(h).contains("Genre::fiction"), "Enum::literal; got " + md(h));
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void soilObjectHoverShowsClass() throws Exception {
        String text = Files.readString(SCRIPT);
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            String uri = "file:///scenario.soil";
            open(c, uri, "soil", text);
            // '!alice.limit := 3' on line 3 (0-based); 'alice' created as Member.
            int line = 3;
            String src = text.split("\n", -1)[line];
            int ch = src.indexOf("alice") + 1;
            Hover h = hover(c, uri, line, ch);
            assertNotNull(h, "soil object hover present");
            assertTrue(md(h).contains("Member"), "object class shown; got " + md(h));
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void soilKeywordHoverIsNothing() throws Exception {
        String text = Files.readString(SCRIPT);
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            String uri = "file:///scenario.soil";
            open(c, uri, "soil", text);
            // 'for' keyword on line 5 (0-based) '!for b in alice.books do'.
            int line = 5;
            String src = text.split("\n", -1)[line];
            int ch = src.indexOf("for") + 1;
            Hover h = hover(c, uri, line, ch);
            assertNull(h, "a soil keyword yields no hover");
        }
    }
}
