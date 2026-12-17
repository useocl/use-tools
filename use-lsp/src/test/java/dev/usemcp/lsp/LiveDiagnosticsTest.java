package dev.usemcp.lsp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.DidChangeTextDocumentParams;
import org.eclipse.lsp4j.DidCloseTextDocumentParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.DidSaveTextDocumentParams;
import org.eclipse.lsp4j.PublishDiagnosticsParams;
import org.eclipse.lsp4j.TextDocumentContentChangeEvent;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentItem;
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Live invariant diagnostics (task L3), driven through a real {@link LspTestClient}
 * over piped streams. Hand-computed expectations (verified against USE 7.5.0 by
 * {@code UseHostLiveBaselineTest} in use-host) are in the comments.
 *
 * <p>The fixtures live under {@code src/test/resources/live/} and are copied to
 * {@code target/test-classes/live/}; {@link #liveDir()} resolves that directory
 * on disk so the server can read the model next to the script.
 */
class LiveDiagnosticsTest {

    private static Path liveDir() throws Exception {
        return Paths.get(LiveDiagnosticsTest.class.getResource("/live").toURI());
    }

    private static String uriOf(Path p) {
        return p.toUri().toString();
    }

    private static void open(LspTestClient c, String uri, String text) {
        TextDocumentItem item = new TextDocumentItem(uri, "soil", 1, text);
        c.server.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(item));
    }

    private static void save(LspTestClient c, String uri, String text) {
        var p = new DidSaveTextDocumentParams(new TextDocumentIdentifier(uri));
        p.setText(text);
        c.server.getTextDocumentService().didSave(p);
    }

    private static void change(LspTestClient c, String uri, int version, String text) {
        var vid = new VersionedTextDocumentIdentifier(uri, version);
        var ev = new TextDocumentContentChangeEvent(text);
        c.server.getTextDocumentService().didChange(
                new DidChangeTextDocumentParams(vid, List.of(ev)));
    }

    private static List<Diagnostic> live(PublishDiagnosticsParams p) {
        if (p == null) {
            return List.of();
        }
        return p.getDiagnostics().stream()
                .filter(d -> LiveRunner.SOURCE.equals(d.getSource()))
                .toList();
    }

    private static Diagnostic firstWith(List<Diagnostic> ds, DiagnosticSeverity sev) {
        return ds.stream().filter(d -> d.getSeverity() == sev).findFirst().orElse(null);
    }

    // ---- ok.soil: violated then satisfied, final all-satisfied Information ----

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void okScriptEndsAllSatisfied() throws Exception {
        // Hand-computed (ok.soil, sibling items.use):
        //   stmt 1 `!new Item('a')` (line 1): nonNeg violated  -> Warning on line 0
        //   stmt 2 `!a.n := 5`      (line 2): nonNeg satisfied -> nothing
        //   final state: all 1 invariants satisfied -> Information on line 1 (line 0)
        try (LspTestClient c = new LspTestClient()) {
            Path dir = liveDir();
            c.initializeWithRoot(dir);
            Path soil = dir.resolve("ok.soil");
            String text = Files.readString(soil);
            String uri = uriOf(soil);
            open(c, uri, text);
            save(c, uri, text);

            LiveStatus done = c.awaitTerminalStatus(uri, 10000);
            assertNotNull(done, "expected a terminal use/liveStatus");
            assertEquals(LiveStatus.DONE, done.state());
            assertEquals(0, done.violated(), "final state has no violations");

            // Wait for the publish that carries the live layer.
            Thread.sleep(200);
            List<Diagnostic> ds = live(c.latestFor(uri));
            // One Warning (stmt 1 violated) and one Information (all satisfied).
            Diagnostic warn = firstWith(ds, DiagnosticSeverity.Warning);
            assertNotNull(warn, "stmt 1 should warn nonNeg violated; got " + ds);
            assertEquals(0, warn.getRange().getStart().getLine(), "stmt 1 is line 0");
            assertTrue(warn.getMessage().contains("violates"), warn.getMessage());
            Diagnostic info = firstWith(ds, DiagnosticSeverity.Information);
            assertNotNull(info, "final all-satisfied Information expected; got " + ds);
            assertTrue(info.getMessage().contains("all 1 invariants satisfied"), info.getMessage());
            assertEquals(0, info.getRange().getStart().getLine(), "Information on line 1");
        }
    }

    // ---- bad.soil: warnings + model warning on inv nonNeg ---------------------

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void badScriptWarnsAndAnnotatesTheModel() throws Exception {
        // Hand-computed (bad.soil):
        //   v,s,v,s,v across lines 1..5. Warnings on the violating statements
        //   (lines 1,3,5 -> zero-based 0,2,4), none on the satisfying ones.
        //   final state violated by 'a' -> a Warning on items.use inv nonNeg line,
        //   message "violated by a after the last run of bad.soil".
        try (LspTestClient c = new LspTestClient()) {
            Path dir = liveDir();
            c.initializeWithRoot(dir);
            Path soil = dir.resolve("bad.soil");
            Path model = dir.resolve("items.use");
            String text = Files.readString(soil);
            String modelText = Files.readString(model);
            String uri = uriOf(soil);
            String modelUri = uriOf(model);
            // Open the model too so the final-state model diagnostics are published.
            open(c, modelUri, modelText);
            open(c, uri, text);
            save(c, uri, text);

            LiveStatus done = c.awaitTerminalStatus(uri, 10000);
            assertNotNull(done);
            assertEquals(LiveStatus.DONE, done.state());
            assertEquals(1, done.violated(), "final state violated by one invariant");
            Thread.sleep(200);

            List<Diagnostic> ds = live(c.latestFor(uri));
            List<Integer> warnLines = ds.stream()
                    .filter(d -> d.getSeverity() == DiagnosticSeverity.Warning)
                    .map(d -> d.getRange().getStart().getLine())
                    .sorted().toList();
            assertEquals(List.of(0, 2, 4), warnLines,
                    "warnings on the violating statements (lines 1,3,5); got " + warnLines);
            // No all-satisfied Information (the final state is violated).
            assertEquals(0, ds.stream()
                    .filter(d -> d.getSeverity() == DiagnosticSeverity.Information)
                    .filter(d -> d.getMessage().contains("all"))
                    .count());

            // Model file: a Warning on the inv nonNeg line (line 11 -> zero-based 10).
            List<Diagnostic> md = live(c.latestFor(modelUri));
            Diagnostic modelWarn = firstWith(md, DiagnosticSeverity.Warning);
            assertNotNull(modelWarn, "expected a model Warning; got " + md);
            assertTrue(modelWarn.getMessage().contains("violated by a"), modelWarn.getMessage());
            assertTrue(modelWarn.getMessage().contains("bad.soil"), modelWarn.getMessage());
        }
    }

    // ---- refused.soil: an Error on the out-of-order call, run continues -------

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void refusedScriptErrorsOnTheOutOfOrderCall() throws Exception {
        // Hand-computed (refused/refused.soil, sibling flight-psm.use):
        //   stmt 2 `!f.depart()` (line 2) is refused by the protocol state machine;
        //   an Error on line 2 (zero-based 1) with USE's refusal text; the run
        //   continues to stmt 3 (so statements_executed == 3).
        try (LspTestClient c = new LspTestClient()) {
            Path dir = liveDir();
            c.initializeWithRoot(dir);
            Path soil = dir.resolve("refused").resolve("refused.soil");
            String text = Files.readString(soil);
            String uri = uriOf(soil);
            open(c, uri, text);
            save(c, uri, text);

            LiveStatus done = c.awaitTerminalStatus(uri, 10000);
            assertNotNull(done);
            assertEquals(LiveStatus.DONE, done.state());
            assertEquals(1, done.refused(), "one refused/errored statement");
            assertEquals(3, done.statements(), "the run continues past the refusal");
            Thread.sleep(200);

            List<Diagnostic> ds = live(c.latestFor(uri));
            Diagnostic err = firstWith(ds, DiagnosticSeverity.Error);
            assertNotNull(err, "expected an Error on the refused statement; got " + ds);
            assertEquals(1, err.getRange().getStart().getLine(), "refusal on line 2 (zero-based 1)");
            assertTrue(err.getMessage().contains("No valid transition available"),
                    err.getMessage());
        }
    }

    // ---- attachment: header form ---------------------------------------------

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void headerFormAttachmentRuns() throws Exception {
        // header/scenario.soil has `-- use-model: model-a.use`; two .use files in
        // the dir so only the header resolves. ok sequence -> all satisfied.
        try (LspTestClient c = new LspTestClient()) {
            Path dir = liveDir();
            c.initializeWithRoot(dir);
            Path soil = dir.resolve("header").resolve("scenario.soil");
            String text = Files.readString(soil);
            String uri = uriOf(soil);
            open(c, uri, text);
            save(c, uri, text);
            LiveStatus done = c.awaitTerminalStatus(uri, 10000);
            assertNotNull(done);
            assertEquals(LiveStatus.DONE, done.state(), "header form resolves and runs");
            assertEquals(0, done.violated());
        }
    }

    // ---- attachment: two .use files and no header -> skipped, no crash --------

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void ambiguousDirectoryGivesNoLiveDiagnostics() throws Exception {
        // ambiguous/amb.soil: two .use files, no header -> no model, skipped.
        try (LspTestClient c = new LspTestClient()) {
            Path dir = liveDir();
            c.initializeWithRoot(dir);
            Path soil = dir.resolve("ambiguous").resolve("amb.soil");
            String text = Files.readString(soil);
            String uri = uriOf(soil);
            open(c, uri, text);
            save(c, uri, text);
            LiveStatus done = c.awaitTerminalStatus(uri, 10000);
            assertNotNull(done);
            assertEquals(LiveStatus.SKIPPED, done.state(), "ambiguous attachment -> skipped");
            Thread.sleep(100);
            assertTrue(live(c.latestFor(uri)).isEmpty(), "no live diagnostics");
        }
    }

    // ---- attachment: header pointing outside the workspace -> Information ------

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void headerOutsideWorkspaceGivesInformation() throws Exception {
        // outside/esc.soil points at ../../../../../../../../tmp/... (outside the
        // workspace root) -> one Information on line 1.
        try (LspTestClient c = new LspTestClient()) {
            Path dir = liveDir();
            c.initializeWithRoot(dir);
            Path soil = dir.resolve("outside").resolve("esc.soil");
            String text = Files.readString(soil);
            String uri = uriOf(soil);
            open(c, uri, text);
            save(c, uri, text);
            c.awaitTerminalStatus(uri, 10000);
            Thread.sleep(150);
            List<Diagnostic> ds = live(c.latestFor(uri));
            Diagnostic info = firstWith(ds, DiagnosticSeverity.Information);
            assertNotNull(info, "expected an Information; got " + ds);
            assertEquals("use-model outside the workspace", info.getMessage());
            assertEquals(0, info.getRange().getStart().getLine());
        }
    }

    // ---- never on edit --------------------------------------------------------

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void twentyEditsProduceNoLiveStatusThenOneSaveRunsOnce() throws Exception {
        try (LspTestClient c = new LspTestClient()) {
            Path dir = liveDir();
            c.initializeWithRoot(dir);
            Path soil = dir.resolve("ok.soil");
            String text = Files.readString(soil);
            String uri = uriOf(soil);
            open(c, uri, text);
            // 20 didChange, no save: zero use/liveStatus notifications.
            for (int i = 2; i <= 21; i++) {
                change(c, uri, i, text + "\n!a.n := " + i);
            }
            Thread.sleep(500);
            assertEquals(0, c.liveStatusCountFor(uri),
                    "didChange must NEVER produce a use/liveStatus");

            // One save: exactly one running then one done.
            save(c, uri, text);
            c.awaitLiveStatus(uri, 2, 10000);
            Thread.sleep(200);
            List<LiveStatus> st = c.liveStatusesFor(uri);
            assertEquals(2, st.size(), "exactly running then done; got " + st);
            assertEquals(LiveStatus.RUNNING, st.get(0).state());
            assertEquals(LiveStatus.DONE, st.get(1).state());
        }
    }

    // ---- staleness: a didChange clears live diagnostics -----------------------

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void didChangeClearsLiveDiagnostics() throws Exception {
        try (LspTestClient c = new LspTestClient()) {
            Path dir = liveDir();
            c.initializeWithRoot(dir);
            Path soil = dir.resolve("bad.soil");
            String text = Files.readString(soil);
            String uri = uriOf(soil);
            open(c, uri, text);
            save(c, uri, text);
            c.awaitTerminalStatus(uri, 10000);
            Thread.sleep(200);
            assertFalse(live(c.latestFor(uri)).isEmpty(), "live diagnostics present after the run");

            int before = c.publishCountFor(uri);
            // Insert a line above the flagged statements: positions move, so the
            // live layer must be dropped on the next publish.
            change(c, uri, 2, "-- inserted\n" + text);
            // Await a new publish (the staleness clear republishes immediately).
            long deadline = System.currentTimeMillis() + 5000;
            while (c.publishCountFor(uri) <= before && System.currentTimeMillis() < deadline) {
                Thread.sleep(10);
            }
            Thread.sleep(400); // let the debounced static re-analysis also land
            assertTrue(live(c.latestFor(uri)).isEmpty(),
                    "live diagnostics must be cleared after an edit; got "
                            + live(c.latestFor(uri)));
        }
    }

    // ---- isolation: bad then ok leaves no state from the first -----------------

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void runningBadThenOkIsIsolated() throws Exception {
        try (LspTestClient c = new LspTestClient()) {
            Path dir = liveDir();
            c.initializeWithRoot(dir);
            Path bad = dir.resolve("bad.soil");
            Path ok = dir.resolve("ok.soil");
            String badText = Files.readString(bad);
            String okText = Files.readString(ok);
            String badUri = uriOf(bad);
            String okUri = uriOf(ok);
            open(c, badUri, badText);
            save(c, badUri, badText);
            LiveStatus badDone = c.awaitTerminalStatus(badUri, 10000);
            assertNotNull(badDone);
            assertEquals(1, badDone.violated());

            open(c, okUri, okText);
            save(c, okUri, okText);
            LiveStatus okDone = c.awaitTerminalStatus(okUri, 10000);
            assertNotNull(okDone);
            // A fresh host per run: ok.soil ends all-satisfied regardless of bad.
            assertEquals(0, okDone.violated(), "ok.soil must not inherit bad.soil's state");
            assertEquals(2, okDone.statements());
        }
    }

    // ---- two saves in quick succession: only the second publishes --------------

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void twoQuickSavesOnlyNewestPublishes() throws Exception {
        try (LspTestClient c = new LspTestClient()) {
            Path dir = liveDir();
            c.initializeWithRoot(dir);
            Path soil = dir.resolve("ok.soil");
            String uri = uriOf(soil);
            String first = Files.readString(soil);           // ends all-satisfied
            String second = "!new Item('a')\n";              // leaves nonNeg violated
            open(c, uri, first);
            save(c, uri, first);
            save(c, uri, second); // supersedes
            c.awaitTerminalStatus(uri, 10000);
            Thread.sleep(300);
            // The published live layer must reflect the SECOND text: a single
            // violating create with no satisfying follow-up -> no all-satisfied info,
            // and the final state is violated.
            List<LiveStatus> terminals = c.liveStatusesFor(uri).stream()
                    .filter(s -> LiveStatus.DONE.equals(s.state())).toList();
            assertFalse(terminals.isEmpty());
            LiveStatus last = terminals.get(terminals.size() - 1);
            assertEquals(1, last.violated(), "newest run (second text) ends violated");
            List<Diagnostic> ds = live(c.latestFor(uri));
            assertEquals(0, ds.stream()
                    .filter(d -> d.getSeverity() == DiagnosticSeverity.Information)
                    .filter(d -> d.getMessage().contains("all"))
                    .count(), "second text is not all-satisfied");
        }
    }

    // ---- use.runScript command runs the live check ----------------------------

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void runScriptCommandRunsTheLiveCheck() throws Exception {
        try (LspTestClient c = new LspTestClient()) {
            Path dir = liveDir();
            c.initializeWithRoot(dir);
            Path soil = dir.resolve("ok.soil");
            String text = Files.readString(soil);
            String uri = uriOf(soil);
            open(c, uri, text);
            // No save: run via the command instead.
            c.server.getWorkspaceService().executeCommand(
                    new org.eclipse.lsp4j.ExecuteCommandParams(
                            UseLanguageServer.RUN_SCRIPT_COMMAND, List.of(uri))).get();
            LiveStatus done = c.awaitTerminalStatus(uri, 10000);
            assertNotNull(done, "the command must run the live check");
            assertEquals(LiveStatus.DONE, done.state());
            assertEquals(0, done.violated());
        }
    }

    // ---- didClose clears live diagnostics -------------------------------------

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void didCloseClearsDiagnostics() throws Exception {
        try (LspTestClient c = new LspTestClient()) {
            Path dir = liveDir();
            c.initializeWithRoot(dir);
            Path soil = dir.resolve("bad.soil");
            String text = Files.readString(soil);
            String uri = uriOf(soil);
            open(c, uri, text);
            save(c, uri, text);
            c.awaitTerminalStatus(uri, 10000);
            Thread.sleep(200);
            int before = c.publishCountFor(uri);
            c.server.getTextDocumentService().didClose(
                    new DidCloseTextDocumentParams(new TextDocumentIdentifier(uri)));
            long deadline = System.currentTimeMillis() + 5000;
            while (c.publishCountFor(uri) <= before && System.currentTimeMillis() < deadline) {
                Thread.sleep(10);
            }
            assertTrue(live(c.latestFor(uri)).isEmpty(), "close clears live diagnostics");
        }
    }
}
