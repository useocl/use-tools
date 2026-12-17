package dev.usemcp.lsp;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import org.eclipse.lsp4j.DefinitionParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.DocumentSymbolParams;
import org.eclipse.lsp4j.HoverParams;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentItem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Hostile-input robustness for the L2 endpoints: positions past the end of a
 * line and of the file, a 2&nbsp;MB document, 50 rapid requests while edits
 * arrive, a request after {@code shutdown}, and a cancel. The server must
 * survive each; no request may throw an unexpected error (shutdown is the one
 * case that is expected to complete exceptionally).
 */
class L2HostileTest {

    private static final Path MODEL = Path.of("src", "test", "resources", "l2", "library.use");

    private static void open(LspTestClient c, String uri, String lang, String text) {
        c.server.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(
                new TextDocumentItem(uri, lang, 1, text)));
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void positionsPastEndOfLineAndFileAreSafe() throws Exception {
        String text = Files.readString(MODEL);
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            String uri = "file:///library.use";
            open(c, uri, "use", text);
            // Far past the end of a line, and far past the end of the file.
            assertDoesNotThrow(() -> c.server.getTextDocumentService().hover(new HoverParams(
                    new TextDocumentIdentifier(uri), new Position(0, 9999))).get());
            assertDoesNotThrow(() -> c.server.getTextDocumentService().hover(new HoverParams(
                    new TextDocumentIdentifier(uri), new Position(99999, 0))).get());
            assertDoesNotThrow(() -> c.server.getTextDocumentService().definition(new DefinitionParams(
                    new TextDocumentIdentifier(uri), new Position(99999, 9999))).get());
            var syms = c.server.getTextDocumentService()
                    .documentSymbol(new DocumentSymbolParams(new TextDocumentIdentifier(uri))).get();
            assertNotNull(syms);
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void twoMegabyteDocumentReturnsEmptyNotError() throws Exception {
        StringBuilder sb = new StringBuilder("model Big\n");
        while (sb.length() < 2 * 1024 * 1024) {
            sb.append("class C").append(sb.length()).append(" end\n");
        }
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            String uri = "file:///big.use";
            open(c, uri, "use", sb.toString());
            var syms = c.server.getTextDocumentService()
                    .documentSymbol(new DocumentSymbolParams(new TextDocumentIdentifier(uri))).get();
            assertTrue(syms.isEmpty(), "an oversize document yields an empty outline");
            var hover = c.server.getTextDocumentService().hover(new HoverParams(
                    new TextDocumentIdentifier(uri), new Position(0, 7))).get();
            // oversize -> null hover (no analysis), never an error.
            assertTrue(hover == null, "oversize document yields no hover");
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void fiftyRapidRequestsWhileEditsArrive() throws Exception {
        String text = Files.readString(MODEL);
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            String uri = "file:///library.use";
            open(c, uri, "use", text);
            List<CompletableFuture<?>> futures = new ArrayList<>();
            for (int i = 0; i < 50; i++) {
                // interleave an edit with a symbol/hover/definition request
                var id = new org.eclipse.lsp4j.VersionedTextDocumentIdentifier(uri, i + 2);
                var change = new org.eclipse.lsp4j.TextDocumentContentChangeEvent(text);
                c.server.getTextDocumentService().didChange(
                        new org.eclipse.lsp4j.DidChangeTextDocumentParams(id, List.of(change)));
                futures.add(c.server.getTextDocumentService()
                        .documentSymbol(new DocumentSymbolParams(new TextDocumentIdentifier(uri))));
                futures.add(c.server.getTextDocumentService().hover(new HoverParams(
                        new TextDocumentIdentifier(uri), new Position(4, 7))));
            }
            for (CompletableFuture<?> f : futures) {
                assertDoesNotThrow(() -> f.get(10, TimeUnit.SECONDS));
            }
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void requestAfterShutdownFailsButServerSurvives() throws Exception {
        String text = Files.readString(MODEL);
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            String uri = "file:///library.use";
            open(c, uri, "use", text);
            c.server.shutdown().get();
            ExecutionException ex = assertThrows(ExecutionException.class, () ->
                    c.server.getTextDocumentService()
                            .documentSymbol(new DocumentSymbolParams(new TextDocumentIdentifier(uri)))
                            .get());
            assertNotNull(ex.getCause(), "a request after shutdown completes exceptionally");
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void cancelledRequestDoesNotKillTheServer() throws Exception {
        String text = Files.readString(MODEL);
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            String uri = "file:///library.use";
            open(c, uri, "use", text);
            var f = c.server.getTextDocumentService()
                    .documentSymbol(new DocumentSymbolParams(new TextDocumentIdentifier(uri)));
            f.cancel(true);
            // A fresh request still works afterwards.
            var syms = c.server.getTextDocumentService()
                    .documentSymbol(new DocumentSymbolParams(new TextDocumentIdentifier(uri))).get();
            assertNotNull(syms, "server still answers after a cancel");
        }
    }
}
