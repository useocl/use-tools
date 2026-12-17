package dev.usemcp.lsp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.TimeUnit;

import org.eclipse.lsp4j.DidChangeConfigurationParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.DidSaveTextDocumentParams;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentItem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import com.google.gson.JsonObject;

/**
 * The {@code live.onSave} setting (task L5b) gates the save-triggered live run
 * (the L3 behaviour) and applies without a restart:
 * <ul>
 *   <li>with {@code live.onSave=false} supplied in {@code initializationOptions},
 *       saving a {@code .soil} produces no {@code use/liveStatus} and no live
 *       diagnostics;</li>
 *   <li>a {@code didChangeConfiguration} flipping it back to {@code true} makes a
 *       subsequent save run again &mdash; no restart.</li>
 * </ul>
 */
class LiveOnSaveSettingTest {

    private static Path liveDir() throws Exception {
        return Paths.get(LiveOnSaveSettingTest.class.getResource("/live").toURI());
    }

    private static void open(LspTestClient c, String uri, String text) {
        c.server.getTextDocumentService().didOpen(
                new DidOpenTextDocumentParams(new TextDocumentItem(uri, "soil", 1, text)));
    }

    private static void save(LspTestClient c, String uri, String text) {
        var p = new DidSaveTextDocumentParams(new TextDocumentIdentifier(uri));
        p.setText(text);
        c.server.getTextDocumentService().didSave(p);
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void saveDoesNotRunWhenLiveOnSaveIsFalse() throws Exception {
        Path dir = liveDir();
        Path soil = dir.resolve("ok.soil");
        String text = Files.readString(soil);
        String uri = soil.toUri().toString();

        try (LspTestClient c = new LspTestClient()) {
            JsonObject opts = new JsonObject();
            opts.addProperty("live.onSave", false);
            c.initializeWithRootAndOptions(dir, opts);

            open(c, uri, text);
            save(c, uri, text);

            // With onSave off, a save triggers nothing: no terminal status at all.
            LiveStatus terminal = c.awaitTerminalStatus(uri, 2500);
            assertNull(terminal, "live.onSave=false must suppress the save-triggered run");
            assertEquals(0, c.liveStatusCountFor(uri),
                    "no use/liveStatus of any kind should be sent");
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void didChangeConfigurationReenablesRunsWithoutRestart() throws Exception {
        Path dir = liveDir();
        Path soil = dir.resolve("ok.soil");
        String text = Files.readString(soil);
        String uri = soil.toUri().toString();

        try (LspTestClient c = new LspTestClient()) {
            JsonObject opts = new JsonObject();
            opts.addProperty("live.onSave", false);
            c.initializeWithRootAndOptions(dir, opts);
            open(c, uri, text);

            // First save: suppressed.
            save(c, uri, text);
            assertNull(c.awaitTerminalStatus(uri, 1000),
                    "precondition: suppressed while onSave is false");

            // Flip live.onSave back on at run time via didChangeConfiguration.
            JsonObject inner = new JsonObject();
            inner.addProperty("live.onSave", true);
            JsonObject settings = new JsonObject();
            settings.add("re-use", inner);
            c.server.getWorkspaceService().didChangeConfiguration(
                    new DidChangeConfigurationParams(settings));

            // Second save: now runs, no restart. Allow a generous window for the
            // live run (matches the other live tests' conventions).
            save(c, uri, text);
            LiveStatus terminal = c.awaitTerminalStatus(uri, 12000);
            assertNotNull(terminal,
                    "after re-enabling live.onSave a save must run again (no restart)");
            assertTrue(LiveStatus.DONE.equals(terminal.state())
                            || LiveStatus.SKIPPED.equals(terminal.state()),
                    "a terminal status is produced; got " + terminal.state());
        }
    }
}
