package dev.usemcp.lsp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import org.eclipse.lsp4j.CodeLensParams;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.DidChangeTextDocumentParams;
import org.eclipse.lsp4j.DidCloseTextDocumentParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.PublishDiagnosticsParams;
import org.eclipse.lsp4j.TextDocumentContentChangeEvent;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentItem;
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Bounds and lifecycle: debounce/coalescing, oversize documents, shutdown and
 * didClose. Driven through a real LSP4J client over piped streams.
 */
class BoundsTest {

    private static void open(LspTestClient c, String uri, String text) {
        c.server.getTextDocumentService().didOpen(
                new DidOpenTextDocumentParams(new TextDocumentItem(uri, "soil", 1, text)));
    }

    private static void change(LspTestClient c, String uri, int version, String text) {
        VersionedTextDocumentIdentifier id = new VersionedTextDocumentIdentifier(uri, version);
        TextDocumentContentChangeEvent ev = new TextDocumentContentChangeEvent(text);
        c.server.getTextDocumentService().didChange(
                new DidChangeTextDocumentParams(id, List.of(ev)));
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void fiftyRapidChangesCoalesceToAtMostThreePublishes() throws Exception {
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            String uri = "file:///rapid.soil";
            open(c, uri, "!x := 0\n");
            // Fire 50 didChange within ~1 second (20 ms apart = 1s total).
            String lastText = null;
            for (int i = 1; i <= 50; i++) {
                lastText = "!x := " + i + "\n";
                change(c, uri, i + 1, lastText);
                Thread.sleep(20);
            }
            // Allow the debounce (250 ms) plus analysis to settle.
            Thread.sleep(1500);
            int count = c.publishCountFor(uri);
            assertTrue(count <= 3, "at most three publishDiagnostics expected, got " + count);
            // The last publish must reflect the last text (a valid script -> no errors).
            PublishDiagnosticsParams latest = c.latestFor(uri);
            assertNotNull(latest);
            assertTrue(latest.getDiagnostics().stream()
                            .noneMatch(d -> d.getSeverity() == DiagnosticSeverity.Error),
                    "the final valid text should yield no Error diagnostics");
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void oversizeDocumentReturnsInfoAndServerStillAnswersAnother() throws Exception {
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            // ~5 MB document: over the 1 MB analysis limit.
            String big = "!x := 1\n".repeat(650_000); // ~5.2 MB
            assertTrue(big.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 5_000_000);
            String bigUri = "file:///big.soil";
            open(c, bigUri, big);
            PublishDiagnosticsParams p = c.awaitPublish(bigUri, 1, 8000);
            assertNotNull(p, "the oversize document should get a prompt reply");
            assertTrue(p.getDiagnostics().stream()
                            .anyMatch(d -> d.getSeverity() == DiagnosticSeverity.Information
                                    && d.getMessage().contains("limit")),
                    "an Information diagnostic explaining the size limit expected");

            // The server still answers another, small document.
            String smallUri = "file:///small.soil";
            open(c, smallUri, "!y := 2\n");
            PublishDiagnosticsParams sp = c.awaitPublish(smallUri, 1, 5000);
            assertNotNull(sp, "the server must still analyse another document");
            assertTrue(sp.getDiagnostics().stream()
                            .noneMatch(d -> d.getSeverity() == DiagnosticSeverity.Error),
                    "the small valid document should have no errors");
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void requestAfterShutdownReturnsError() throws Exception {
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            String uri = "file:///post-shutdown.soil";
            open(c, uri, "!x := 1\n");
            c.server.shutdown().get();
            CodeLensParams params = new CodeLensParams(new TextDocumentIdentifier(uri));
            ExecutionException ex = assertThrows(ExecutionException.class,
                    () -> c.server.getTextDocumentService().codeLens(params).get(),
                    "a request after shutdown must fail, not crash");
            assertNotNull(ex.getCause());
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void didCloseClearsDiagnostics() throws Exception {
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            String uri = "file:///close.soil";
            open(c, uri, "!a.n := \n"); // a syntax error
            PublishDiagnosticsParams p = c.awaitPublish(uri, 1, 5000);
            assertNotNull(p);
            assertTrue(p.getDiagnostics().stream()
                            .anyMatch(d -> d.getSeverity() == DiagnosticSeverity.Error),
                    "expected an error before close");
            int before = c.publishCountFor(uri);
            c.server.getTextDocumentService().didClose(
                    new DidCloseTextDocumentParams(new TextDocumentIdentifier(uri)));
            PublishDiagnosticsParams cleared = c.awaitPublish(uri, before + 1, 5000);
            assertNotNull(cleared);
            assertEquals(Collections.emptyList(), cleared.getDiagnostics(),
                    "didClose must publish an empty diagnostics list");
        }
    }
}
