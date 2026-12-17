package dev.usemcp.lsp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.eclipse.lsp4j.DefinitionParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.LocationLink;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentItem;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * {@code textDocument/definition} for {@code .use} and {@code .soil}.
 *
 * <p>Positions are hand-computed from the fixtures (0-based LSP). In
 * {@code library.use}: the type {@code Genre} on line 18 (0-based) at the
 * {@code genre : Genre} attribute; {@code context Buch} on line 43; {@code self.
 * books} role on line 41; the {@code self.limit} attribute on line 40. The
 * resolver jumps to the declaration's name token (class {@code Buch} at line 15
 * char 15, attribute {@code limit} at line 7 char 2, etc.).
 */
class L2DefinitionTest {

    private static final Path MODEL = Path.of("src", "test", "resources", "l2", "library.use");
    private static final Path SCRIPT = Path.of("src", "test", "resources", "l2", "scenario.soil");

    private static void open(LspTestClient c, String uri, String lang, String text) {
        c.server.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(
                new TextDocumentItem(uri, lang, 1, text)));
    }

    private static List<? extends Location> define(LspTestClient c, String uri, int line, int ch)
            throws Exception {
        Either<List<? extends Location>, List<? extends LocationLink>> r =
                c.server.getTextDocumentService().definition(new DefinitionParams(
                        new TextDocumentIdentifier(uri), new Position(line, ch))).get();
        return r.getLeft();
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void typeNameJumpsToTheClass() throws Exception {
        String text = Files.readString(MODEL);
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            String uri = "file:///library.use";
            open(c, uri, "use", text);
            // 'context Buch' on line 43 (0-based), 'Buch' at char 8.
            List<? extends Location> locs = define(c, uri, 43, 9);
            assertFalse(locs.isEmpty(), "context class resolves");
            Location l = locs.get(0);
            assertEquals(uri, l.getUri());
            // Buch class declaration name token: line 15, char 15.
            assertEquals(15, l.getRange().getStart().getLine());
            assertEquals(15, l.getRange().getStart().getCharacter());
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void attributeTypeJumpsToTheEnum() throws Exception {
        String text = Files.readString(MODEL);
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            String uri = "file:///library.use";
            open(c, uri, "use", text);
            // 'genre : Genre' on line 18 (0-based); 'Genre' type at char 10.
            List<? extends Location> locs = define(c, uri, 18, 12);
            assertFalse(locs.isEmpty(), "attribute type Genre resolves");
            // Genre enum name token: line 2, char 5.
            assertEquals(2, locs.get(0).getRange().getStart().getLine());
            assertEquals(5, locs.get(0).getRange().getStart().getCharacter());
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void attributeInInvariantJumpsToItsDeclaration() throws Exception {
        String text = Files.readString(MODEL);
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            String uri = "file:///library.use";
            open(c, uri, "use", text);
            // 'self.limit' on line 41 (0-based): the invariant body
            //   self.books->select(...)->size() <= self.limit
            // The last 'limit' is near the end of that line.
            int line = 41;
            String src = text.split("\n", -1)[line];
            int ch = src.lastIndexOf("limit") + 1;
            List<? extends Location> locs = define(c, uri, line, ch);
            assertFalse(locs.isEmpty(), "self.limit resolves to the attribute");
            // limit attribute declaration: line 7, char 2.
            assertEquals(7, locs.get(0).getRange().getStart().getLine());
            assertEquals(2, locs.get(0).getRange().getStart().getCharacter());
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void roleAfterArrowJumpsToTheAssociationEnd() throws Exception {
        String text = Files.readString(MODEL);
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            String uri = "file:///library.use";
            open(c, uri, "use", text);
            // 'self.books->select' on line 41 (0-based): the role 'books'.
            int line = 41;
            String src = text.split("\n", -1)[line];
            int ch = src.indexOf("books") + 1;
            List<? extends Location> locs = define(c, uri, line, ch);
            assertFalse(locs.isEmpty(), "role 'books' resolves to its association end");
            // 'books' role name token is on the association: line 35.
            assertEquals(35, locs.get(0).getRange().getStart().getLine());
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void operationNameJumpsToTheOperation() throws Exception {
        String text = Files.readString(MODEL);
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            String uri = "file:///library.use";
            open(c, uri, "use", text);
            // resolve 'lend' on the transition line 29 (0-based): 'available ->
            // onLoan { lend() }'.
            int line = 29;
            String src = text.split("\n", -1)[line];
            int ch = src.indexOf("lend") + 1;
            List<? extends Location> locs = define(c, uri, line, ch);
            assertFalse(locs.isEmpty(), "operation 'lend' resolves");
            // lend operation declaration: line 20, char 2.
            assertEquals(20, locs.get(0).getRange().getStart().getLine());
            assertEquals(2, locs.get(0).getRange().getStart().getCharacter());
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void unresolvablePositionReturnsEmpty() throws Exception {
        String text = Files.readString(MODEL);
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            String uri = "file:///library.use";
            open(c, uri, "use", text);
            // line 1 (0-based) is blank: nothing to resolve.
            assertTrue(define(c, uri, 1, 0).isEmpty(), "blank position resolves to nothing");
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void soilObjectUseJumpsToItsNew() throws Exception {
        String text = Files.readString(SCRIPT);
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            String uri = "file:///scenario.soil";
            open(c, uri, "soil", text);
            // 'alice' is created on line 1 (0-based) and used on line 3
            // '!alice.limit := 3'; a use jumps to the creating line.
            int line = 3;
            String src = text.split("\n", -1)[line];
            int ch = src.indexOf("alice") + 1;
            List<? extends Location> locs = define(c, uri, line, ch);
            assertFalse(locs.isEmpty(), "object use resolves to its !new");
            assertEquals(1, locs.get(0).getRange().getStart().getLine(),
                    "alice created on line 1 (0-based)");
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void soilClassInNewJumpsToTheModelInWorkspace() throws Exception {
        String text = Files.readString(SCRIPT);
        Path root = MODEL.toAbsolutePath().getParent(); // src/test/resources/l2 holds library.use
        try (LspTestClient c = new LspTestClient()) {
            c.initializeWithRoot(root);
            String uri = "file:///scenario.soil";
            open(c, uri, "soil", text);
            // '!new Member('alice')' on line 1 (0-based); 'Member' is the class.
            int line = 1;
            String src = text.split("\n", -1)[line];
            int ch = src.indexOf("Member") + 1;
            List<? extends Location> locs = define(c, uri, line, ch);
            assertFalse(locs.isEmpty(), "class in !new resolves into the workspace model");
            assertTrue(locs.get(0).getUri().endsWith("library.use"),
                    "jumps into library.use; got " + locs.get(0).getUri());
        }
    }
}
