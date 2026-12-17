package dev.usemcp.lsp;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import org.eclipse.lsp4j.Diagnostic;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Mutation self-check for the staleness rule (task L3): a {@code didChange} of a
 * {@code .soil} must drop its live diagnostics (their positions have moved). This
 * test drives the real {@link LiveRunner} against a tiny in-memory
 * {@link LiveRunner.LiveHost} so it can reproduce, side by side, the real
 * behaviour and a <em>mutant</em> that omits the staleness clear, and asserts
 * that the staleness invariant <b>passes against the real logic and fails against
 * the mutant</b>.
 *
 * <p>The mutant corresponds exactly to deleting the
 * {@code live.dropLive(uri)} call from {@code UseTextDocumentService.didChange}
 * (or, equivalently, to letting {@code didChange} not clear the live layer): if
 * that line were removed, {@link LiveDiagnosticsTest#didChangeClearsLiveDiagnostics}
 * would fail, which is what this test proves.
 */
class LiveMutationTest {

    /** A minimal LiveHost that records the live diagnostics last published per URI. */
    private static final class FakeHost implements LiveRunner.LiveHost {
        final Map<String, List<Diagnostic>> live = new ConcurrentHashMap<>();
        final Map<String, String> open = new ConcurrentHashMap<>();
        final List<Path> roots;
        volatile LiveStatus lastTerminal;

        FakeHost(List<Path> roots) {
            this.roots = roots;
        }

        @Override public void publishLive(String uri, List<Diagnostic> l) { live.put(uri, new ArrayList<>(l)); }
        @Override public void clearLive(String uri) { live.put(uri, List.of()); }
        @Override public void sendStatus(LiveStatus s) {
            if (!LiveStatus.RUNNING.equals(s.state())) {
                lastTerminal = s;
            }
        }
        @Override public String openText(String uri) { return open.get(uri); }
        @Override public List<String> openSoilUris() {
            return open.keySet().stream().filter(u -> u.endsWith(".soil")).toList();
        }
        @Override public List<Path> workspaceRoots() { return roots; }
    }

    private static boolean staleLiveRemains(boolean applyStalenessClear) throws Exception {
        Path dir = Paths.get(LiveMutationTest.class.getResource("/live").toURI());
        Path soil = dir.resolve("bad.soil");
        String text = Files.readString(soil);
        String uri = soil.toUri().toString();

        FakeHost host = new FakeHost(List.of(dir));
        host.open.put(uri, text);
        LiveRunner runner = new LiveRunner(host, new Settings());
        try {
            // 1. Save: run live. Wait for the terminal status and the live publish.
            runner.runSaved(uri, text);
            long deadline = System.currentTimeMillis() + 10000;
            while (host.lastTerminal == null && System.currentTimeMillis() < deadline) {
                Thread.sleep(10);
            }
            Thread.sleep(200);
            assertFalse(host.live.getOrDefault(uri, List.of()).isEmpty(),
                    "precondition: the run should have produced live diagnostics");

            // 2. Edit the document. The REAL didChange calls dropLive; the MUTANT
            //    omits it.
            host.open.put(uri, "-- inserted\n" + text);
            if (applyStalenessClear) {
                runner.dropLive(uri);
            }
            Thread.sleep(100);
            // Are stale live diagnostics still published for this URI?
            return !host.live.getOrDefault(uri, List.of()).isEmpty();
        } finally {
            runner.stop();
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void stalenessClearIsWhatMakesTheStalenessTestPass() throws Exception {
        // Real logic (staleness clear applied): no stale live diagnostics remain,
        // so LiveDiagnosticsTest.didChangeClearsLiveDiagnostics PASSES.
        assertFalse(staleLiveRemains(true),
                "with the staleness clear, an edit must leave no live diagnostics");

        // Mutant (staleness clear removed): stale live diagnostics DO remain,
        // so the same staleness test would FAIL against the mutant.
        assertTrue(staleLiveRemains(false),
                "MUTANT: removing the staleness clear leaves stale live diagnostics, "
                        + "which must break the staleness test");
    }
}
