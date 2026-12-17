package dev.usemcp.lsp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.DidSaveTextDocumentParams;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentItem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The {@link LiveRunner#LIVE_DEADLINE 5 s deadline} (task L3). A single
 * {@code !while} loop is one SOIL statement, so the host's between-statement
 * deadline can never interrupt it (pinned by {@code WhileStatementShapeTest} in
 * use-host); the LSP therefore abandons the run at its own wall-clock deadline,
 * reports {@code done}, and places an Information diagnostic
 * {@code stopped at the deadline after N statements}.
 *
 * <p>Hand-computed: statement 1 ({@code !i := 0}) completes and emits one delta
 * before the loop begins, so {@code N == 1}. The whole test stays under the
 * 20&nbsp;s cap (the deadline fires at ~5&nbsp;s plus a short grace).
 */
class LiveDeadlineTest {

    @Test
    @Timeout(value = 19, unit = TimeUnit.SECONDS)
    void runawayLoopStopsAtTheDeadline() throws Exception {
        Path dir = Paths.get(LiveDeadlineTest.class.getResource("/live/deadline").toURI());
        Path soil = dir.resolve("loop.soil");
        String text = Files.readString(soil);
        String uri = soil.toUri().toString();

        try (LspTestClient c = new LspTestClient()) {
            c.initializeWithRoot(dir);
            var item = new TextDocumentItem(uri, "soil", 1, text);
            c.server.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(item));
            var sp = new DidSaveTextDocumentParams(new TextDocumentIdentifier(uri));
            sp.setText(text);
            c.server.getTextDocumentService().didSave(sp);

            // The deadline + grace is ~5.5 s; allow up to 12 s for the terminal status.
            LiveStatus done = c.awaitTerminalStatus(uri, 12000);
            assertNotNull(done, "a runaway loop must still produce a terminal status");
            assertEquals(LiveStatus.DONE, done.state(), "deadline run reports done");

            Thread.sleep(200);
            List<Diagnostic> ds = c.latestFor(uri) == null ? List.of()
                    : c.latestFor(uri).getDiagnostics().stream()
                        .filter(d -> LiveRunner.SOURCE.equals(d.getSource())).toList();
            Diagnostic info = ds.stream()
                    .filter(d -> d.getSeverity() == DiagnosticSeverity.Information)
                    .findFirst().orElse(null);
            assertNotNull(info, "expected a deadline Information diagnostic; got " + ds);
            assertTrue(info.getMessage().startsWith("stopped at the deadline after "),
                    info.getMessage());
            assertEquals(0, info.getRange().getStart().getLine(), "on line 1");
        }
    }
}
