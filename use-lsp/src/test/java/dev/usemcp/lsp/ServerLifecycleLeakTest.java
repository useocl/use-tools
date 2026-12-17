package dev.usemcp.lsp;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.TimeUnit;

import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.DidSaveTextDocumentParams;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentItem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import com.google.gson.JsonObject;

/**
 * Regression guards for the growth that made the full suite run out of heap:
 * (1) an abandoned runaway live run must stop consuming CPU and memory, and
 * (2) opening and closing servers must not leave their threads behind.
 */
class ServerLifecycleLeakTest {

    private static long runnableLiveThreads() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.getName().startsWith("use-lsp-live")
                        && t.getState() == Thread.State.RUNNABLE)
                .count();
    }

    private static long useLspThreads() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.getName().startsWith("use-lsp") && t.isAlive())
                .count();
    }

    private static void awaitUseLspThreadsAtMost(long max, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline && useLspThreads() > max) {
            Thread.sleep(50);
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void abandonedRunawayLoopStops() throws Exception {
        Path dir = Paths.get(ServerLifecycleLeakTest.class.getResource("/live/deadline").toURI());
        Path soil = dir.resolve("loop.soil");
        String text = Files.readString(soil);
        String uri = soil.toUri().toString();

        try (LspTestClient c = new LspTestClient()) {
            JsonObject opts = new JsonObject();
            opts.addProperty("live.deadlineMs", 500);
            c.initializeWithRootAndOptions(dir, opts);
            c.server.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(
                    new TextDocumentItem(uri, "soil", 1, text)));
            var sp = new DidSaveTextDocumentParams(new TextDocumentIdentifier(uri));
            sp.setText(text);
            c.server.getTextDocumentService().didSave(sp);
            c.awaitTerminalStatus(uri, 10000);

            // After the deadline the abandoned worker must wind down, not spin on.
            long until = System.currentTimeMillis() + 5000;
            while (System.currentTimeMillis() < until && runnableLiveThreads() > 0) {
                Thread.sleep(50);
            }
            assertTrue(runnableLiveThreads() == 0,
                    "the abandoned runaway loop is still running (CPU and heap grow without bound)");
        }
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void closingServersReleasesTheirThreads() throws Exception {
        long before = useLspThreads();
        Path dir = Paths.get(ServerLifecycleLeakTest.class.getResource("/live/deadline").toURI());
        for (int i = 0; i < 40; i++) {
            try (LspTestClient c = new LspTestClient()) {
                c.initializeWithRoot(dir);
                String uri = dir.resolve("doc" + i + ".use").toUri().toString();
                c.server.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(
                        new TextDocumentItem(uri, "use", 1, "model M\nclass A\nend\n")));
                c.awaitPublish(uri, 1, 2000);
            }
        }
        awaitUseLspThreadsAtMost(before + 4, 10000);
        long after = useLspThreads();
        assertTrue(after <= before + 4,
                "40 opened and closed servers left " + (after - before) + " use-lsp threads behind");
    }
}
