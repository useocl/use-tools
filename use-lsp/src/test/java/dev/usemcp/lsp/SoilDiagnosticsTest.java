package dev.usemcp.lsp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.TimeUnit;

import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.PublishDiagnosticsParams;
import org.eclipse.lsp4j.TextDocumentItem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * {@code .soil} diagnostics and budget behaviour, driven through a real LSP4J
 * client over piped streams. Hand-computed expectations are in the comments.
 */
class SoilDiagnosticsTest {

    private static void open(LspTestClient c, String uri, String text) {
        TextDocumentItem item = new TextDocumentItem(uri, "soil", 1, text);
        c.server.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(item));
    }

    private static List<Diagnostic> errors(PublishDiagnosticsParams p) {
        return p.getDiagnostics().stream()
                .filter(d -> d.getSeverity() == DiagnosticSeverity.Error)
                .toList();
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void syntaxErrorOnLineOneGivesOneErrorOnZeroBasedLineZero() throws Exception {
        // "!a.n := " is an incomplete assignment on line 1; the SOIL parser
        // reports a syntax error on line 1 -> zero-based LSP line 0.
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            String uri = "file:///t1.soil";
            open(c, uri, "!a.n := \n");
            PublishDiagnosticsParams p = c.awaitPublish(uri, 1, 5000);
            assertNotNull(p, "expected a publishDiagnostics for " + uri);
            List<Diagnostic> errs = errors(p);
            assertEquals(1, errs.size(), "exactly one Error expected");
            assertEquals(0, errs.get(0).getRange().getStart().getLine(), "zero-based line 0");
            // range is at least one character wide
            Diagnostic d = errs.get(0);
            assertTrue(d.getRange().getEnd().getCharacter() > d.getRange().getStart().getCharacter(),
                    "range must cover at least one character");
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void errorOnLineFortyGivesErrorOnZeroBasedLineThirtyNine() throws Exception {
        // 60 lines: 39 valid assignments, a broken one on line 40, then more.
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 60; i++) {
            if (i == 40) {
                sb.append("!a.n := \n"); // broken assignment on line 40
            } else {
                sb.append("!x := ").append(i).append("\n");
            }
        }
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            String uri = "file:///t2.soil";
            open(c, uri, sb.toString());
            PublishDiagnosticsParams p = c.awaitPublish(uri, 1, 5000);
            assertNotNull(p);
            List<Diagnostic> errs = errors(p);
            assertEquals(1, errs.size(), "exactly one Error expected");
            assertEquals(39, errs.get(0).getRange().getStart().getLine(),
                    "error on line 40 -> zero-based line 39");
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void validScriptGivesNoErrors() throws Exception {
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            String uri = "file:///t3.soil";
            open(c, uri, "!x := 1\n!y := 2\n");
            PublishDiagnosticsParams p = c.awaitPublish(uri, 1, 5000);
            assertNotNull(p);
            assertTrue(errors(p).isEmpty(), "a valid script should have no Error diagnostics");
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void sixThousandStatementsGivesStatementLimitError() throws Exception {
        // 6000 > MAX_STATEMENTS (5000): a line-1 Error naming the statement limit.
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 6000; i++) {
            sb.append("!x := ").append(i).append("\n");
        }
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            String uri = "file:///t4.soil";
            open(c, uri, sb.toString());
            PublishDiagnosticsParams p = c.awaitPublish(uri, 1, 10000);
            assertNotNull(p);
            List<Diagnostic> errs = errors(p);
            assertFalse(errs.isEmpty(), "a statement-limit Error expected");
            Diagnostic limit = errs.stream()
                    .filter(d -> d.getMessage().contains("statement"))
                    .findFirst().orElseThrow();
            assertEquals(0, limit.getRange().getStart().getLine(), "budget error on line 1 (zero-based 0)");
            assertTrue(limit.getMessage().contains("5000"), "names the statement limit");
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void threeThousandStatementsGivesFiftyPercentInfoAndLens() throws Exception {
        // 3000 statements: >= 50% of 5000 -> Information at line 1, and the code
        // lens "3000 statements, nesting 0, cost ~3000".
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 3000; i++) {
            sb.append("!x := ").append(i).append("\n");
        }
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            String uri = "file:///t5.soil";
            open(c, uri, sb.toString());
            PublishDiagnosticsParams p = c.awaitPublish(uri, 1, 10000);
            assertNotNull(p);
            boolean hasInfo = p.getDiagnostics().stream()
                    .anyMatch(d -> d.getSeverity() == DiagnosticSeverity.Information
                            && d.getMessage().contains("statement")
                            && d.getRange().getStart().getLine() == 0);
            assertTrue(hasInfo, "a 50% Information diagnostic on line 1 expected");

            // The code lens summarises the script shape.
            var params = new org.eclipse.lsp4j.CodeLensParams(
                    new org.eclipse.lsp4j.TextDocumentIdentifier(uri));
            List<? extends org.eclipse.lsp4j.CodeLens> lenses =
                    c.server.getTextDocumentService().codeLens(params).get();
            assertTrue(lenses.stream().anyMatch(l -> l.getCommand().getTitle().startsWith("3000 statements")),
                    "expected a '3000 statements...' lens, got: "
                            + lenses.stream().map(l -> l.getCommand().getTitle()).toList());
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void errorRangesPointAtTheOffendingTokenInTheOriginalText() throws Exception {
        // Found by hand after L1: positions were computed on the normalised text, so a comment before the error
        // moved it up and every column was off. Hand-computed expectations (zero-based line and character):
        //   "!a.n := \n": the offending '.' is character 2 on line 0 -> range 2..3
        //   "-- header\n\n/* block\n   comment */\n!new Item('a')\n  !a.n := \n": '.' is on line 5, character 4 -> 4..5
        //   "!new Item('x')\n!a.n := 5 )\n": the stray ')' is line 1, character 10 -> 10..11
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            assertRange(c, "file:///r1.soil", "!a.n := \n", 0, 2, 3);
            assertRange(c, "file:///r2.soil",
                    "-- header\n\n/* block\n   comment */\n!new Item('a')\n  !a.n := \n", 5, 4, 5);
            assertRange(c, "file:///r3.soil", "!new Item('x')\n!a.n := 5 )\n", 1, 10, 11);
        }
    }

    private static void assertRange(LspTestClient c, String uri, String text, int line, int from, int to)
            throws Exception {
        open(c, uri, text);
        PublishDiagnosticsParams p = c.awaitPublish(uri, 1, 5000);
        assertNotNull(p, "expected a publishDiagnostics for " + uri);
        List<Diagnostic> errs = errors(p);
        assertEquals(1, errs.size(), "exactly one Error for " + uri + ": " + errs);
        assertEquals(line, errs.get(0).getRange().getStart().getLine(), "line for " + uri);
        assertEquals(from, errs.get(0).getRange().getStart().getCharacter(), "start character for " + uri);
        assertEquals(to, errs.get(0).getRange().getEnd().getCharacter(), "end character for " + uri);
    }
}
