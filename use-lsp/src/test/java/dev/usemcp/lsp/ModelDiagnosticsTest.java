package dev.usemcp.lsp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.eclipse.lsp4j.CodeLens;
import org.eclipse.lsp4j.CodeLensParams;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.PublishDiagnosticsParams;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentItem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * {@code .use} model diagnostics and code lenses, driven through a real LSP4J
 * client. Expectations for the {@code lib.use} fixture are hand-computed from
 * the fixture (read before writing): {@code everyBookTagged} has forAll 1,
 * exists 1, depth 2; {@code hasLongBook} has select 1, depth 1;
 * {@code positivePages} is all zeros.
 */
class ModelDiagnosticsTest {

    private static final Path FIXTURE =
            Path.of("..", "tests", "fixtures", "lib.use");

    private static void open(LspTestClient c, String uri, String text) {
        TextDocumentItem item = new TextDocumentItem(uri, "use", 1, text);
        c.server.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(item));
    }

    private static List<Diagnostic> errors(PublishDiagnosticsParams p) {
        return p.getDiagnostics().stream()
                .filter(d -> d.getSeverity() == DiagnosticSeverity.Error)
                .toList();
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void syntaxErrorHasKnownRange() throws Exception {
        // 'attribute' (misspelt 'attributes') at the start of line 3.
        // USE 1-based: line 3, column 1 -> LSP zero-based line 2, char 0.
        // The token "attribute" is 9 UTF-16 units wide.
        String src = "model S\nclass A\nattribute\n  x : Integer\nend\n";
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            String uri = "file:///syntax.use";
            open(c, uri, src);
            PublishDiagnosticsParams p = c.awaitPublish(uri, 1, 5000);
            assertNotNull(p);
            List<Diagnostic> errs = errors(p);
            assertFalse(errs.isEmpty(), "a syntax error expected");
            Diagnostic d = errs.get(0);
            assertEquals(2, d.getRange().getStart().getLine(), "line 3 -> zero-based 2");
            assertEquals(0, d.getRange().getStart().getCharacter(), "column 1 -> zero-based 0");
            assertEquals(9, d.getRange().getEnd().getCharacter() - d.getRange().getStart().getCharacter(),
                    "token 'attribute' is 9 chars wide");
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void unknownTypeGivesSemanticErrorWithPosition() throws Exception {
        // Unknown type 'Nonesuch' on line 4. USE semantic column is 1-based and
        // kept; the message '...:4:6:' -> LSP zero-based line 3, char 5.
        String src = "model M\nclass A\nattributes\n  x : Nonesuch\nend\n";
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            String uri = "file:///semantic.use";
            open(c, uri, src);
            PublishDiagnosticsParams p = c.awaitPublish(uri, 1, 5000);
            assertNotNull(p);
            List<Diagnostic> errs = errors(p);
            assertFalse(errs.isEmpty(), "a semantic error expected");
            Diagnostic d = errs.get(0);
            assertEquals(3, d.getRange().getStart().getLine(), "line 4 -> zero-based 3");
            assertEquals(5, d.getRange().getStart().getCharacter(), "column 6 -> zero-based 5");
            assertTrue(d.getMessage().length() > 0, "raw message preserved");
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void libFixtureLensesMatchHandComputedMetrics() throws Exception {
        String text = Files.readString(FIXTURE);
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            String uri = FIXTURE.toUri().toString();
            open(c, uri, text);
            // Wait for diagnostics (model compiles -> no errors) then ask lenses.
            c.awaitPublish(uri, 1, 5000);
            List<? extends CodeLens> lenses = c.server.getTextDocumentService()
                    .codeLens(new CodeLensParams(new TextDocumentIdentifier(uri))).get();
            List<String> titles = lenses.stream().map(l -> l.getCommand().getTitle()).toList();

            assertTrue(titles.stream().anyMatch(t ->
                            t.contains("forAll 1") && t.contains("exists 1") && t.contains("depth 2")),
                    "everyBookTagged lens forAll 1 / exists 1 / depth 2; got " + titles);
            assertTrue(titles.stream().anyMatch(t ->
                            t.contains("select 1") && t.contains("depth 1")),
                    "hasLongBook lens select 1 / depth 1; got " + titles);
            assertTrue(titles.stream().anyMatch(t ->
                            t.equals("select 0 \u00b7 collect 0 \u00b7 forAll 0 \u00b7 exists 0 \u00b7 depth 0")),
                    "positivePages lens all zeros; got " + titles);
            assertTrue(titles.stream().anyMatch(t -> t.startsWith("file totals:")),
                    "a file-total lens expected; got " + titles);
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void nonCompilingModelHasNoLenses() throws Exception {
        String src = "model X\nclass A\nattribute\n  x : Integer\nend\n";
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            String uri = "file:///broken.use";
            open(c, uri, src);
            PublishDiagnosticsParams p = c.awaitPublish(uri, 1, 5000);
            assertNotNull(p);
            assertFalse(errors(p).isEmpty(), "a broken model has an Error diagnostic");
            List<? extends CodeLens> lenses = c.server.getTextDocumentService()
                    .codeLens(new CodeLensParams(new TextDocumentIdentifier(uri))).get();
            assertTrue(lenses.isEmpty(), "a model that does not compile shows no lenses");
        }
    }
}
