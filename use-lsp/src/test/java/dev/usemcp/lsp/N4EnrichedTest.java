package dev.usemcp.lsp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.eclipse.lsp4j.CodeAction;
import org.eclipse.lsp4j.CodeActionContext;
import org.eclipse.lsp4j.CodeActionParams;
import org.eclipse.lsp4j.Command;
import org.eclipse.lsp4j.CreateFile;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.DiagnosticTag;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.DidSaveTextDocumentParams;
import org.eclipse.lsp4j.DocumentDiagnosticParams;
import org.eclipse.lsp4j.DocumentDiagnosticReport;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.ResourceOperation;
import org.eclipse.lsp4j.TextDocumentEdit;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentItem;
import org.eclipse.lsp4j.TextEdit;
import org.eclipse.lsp4j.WorkspaceDiagnosticParams;
import org.eclipse.lsp4j.WorkspaceDiagnosticReport;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import dev.usemcp.host.InvariantStatus;
import dev.usemcp.host.UseHost;

/**
 * N4: enriched diagnostics (vacuity tag, related information, pull diagnostics)
 * and the refactoring code actions, driven through a real {@link LspTestClient}
 * over piped streams, with every refactoring's {@code WorkspaceEdit} applied and
 * fed through real USE 7.5.0 (the embedded {@link UseHost}) to prove the model
 * still compiles and the attached script's {@code check} output is unchanged.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class N4EnrichedTest {

    private static Path n4Dir() throws Exception {
        return Paths.get(N4EnrichedTest.class.getResource("/n4").toURI());
    }

    static void open(LspTestClient c, String uri, String lang, String text) {
        c.server.getTextDocumentService().didOpen(
                new DidOpenTextDocumentParams(new TextDocumentItem(uri, lang, 1, text)));
    }

    static void save(LspTestClient c, String uri, String text) {
        var p = new DidSaveTextDocumentParams(new TextDocumentIdentifier(uri));
        p.setText(text);
        c.server.getTextDocumentService().didSave(p);
    }

    static List<Either<Command, CodeAction>> codeActions(
            LspTestClient c, String uri, int line, int col) throws Exception {
        Range r = new Range(new Position(line, col), new Position(line, col));
        CodeActionParams p = new CodeActionParams(
                new TextDocumentIdentifier(uri), r, new CodeActionContext(List.of()));
        return c.server.getTextDocumentService().codeAction(p).get();
    }

    static CodeAction byTitle(List<Either<Command, CodeAction>> actions, String title) {
        return actions.stream().filter(Either::isRight).map(Either::getRight)
                .filter(a -> title.equals(a.getTitle())).findFirst().orElse(null);
    }

    /** Apply a WorkspaceEdit's single-document TextEdits to the given text. */
    static String applyEdits(String text, CodeAction action) {
        List<TextEdit> edits = new ArrayList<>();
        for (Either<TextDocumentEdit, ResourceOperation> ch : action.getEdit().getDocumentChanges()) {
            if (ch.isLeft()) {
                edits.addAll(ch.getLeft().getEdits());
            }
        }
        // Apply last-to-first so earlier ranges are not shifted.
        edits.sort((a, b) -> {
            Position pa = a.getRange().getStart();
            Position pb = b.getRange().getStart();
            return pb.getLine() != pa.getLine()
                    ? Integer.compare(pb.getLine(), pa.getLine())
                    : Integer.compare(pb.getCharacter(), pa.getCharacter());
        });
        String out = text;
        for (TextEdit e : edits) {
            int s = offsetOf(out, e.getRange().getStart());
            int en = offsetOf(out, e.getRange().getEnd());
            out = out.substring(0, s) + e.getNewText() + out.substring(en);
        }
        return out;
    }

    /**
     * The char offset of an LSP position (0-based line, UTF-16 column), counting
     * {@code \n}, {@code \r\n} and a lone {@code \r} as line breaks (LSP's rule),
     * written independently of the server's own conversion.
     */
    static int offsetOf(String text, Position p) {
        int line = 0;
        int i = 0;
        while (line < p.getLine() && i < text.length()) {
            char ch = text.charAt(i++);
            if (ch == '\r' && i < text.length() && text.charAt(i) == '\n') {
                i++;
                line++;
            } else if (ch == '\n' || ch == '\r') {
                line++;
            }
        }
        int lineEnd = i;
        while (lineEnd < text.length() && text.charAt(lineEnd) != '\n' && text.charAt(lineEnd) != '\r') {
            lineEnd++;
        }
        return Math.min(i + p.getCharacter(), lineEnd);
    }

    /** The {@code check} verdict of a model text + attached script, as a stable string. */
    static String checkVerdict(Path dir, String modelText, String scriptText) throws Exception {
        Path tmp = Files.createTempDirectory("n4check");
        try {
            Path model = tmp.resolve("m.use");
            Files.writeString(model, modelText);
            UseHost host = new UseHost();
            host.loadModel(model);
            host.runSoil(scriptText, false);
            Map<String, Object> chk = host.check(true);
            // A stable, order-independent verdict: ok flag + sorted invariant statuses.
            List<InvariantStatus> invs = host.invariants();
            String statuses = invs.stream()
                    .map(i -> i.name() + "=" + i.status())
                    .sorted().collect(Collectors.joining(","));
            return "ok=" + chk.get("ok") + ";failures=" + chk.get("failures") + ";" + statuses;
        } finally {
            deleteTree(tmp);
        }
    }

    static void deleteTree(Path dir) {
        try {
            Files.walk(dir).sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (Exception ignore) {
                    // best effort
                }
            });
        } catch (Exception ignore) {
            // best effort
        }
    }

    static int lineOf(String text, String needle) {
        String[] ls = text.split("\r\n|\r|\n", -1);
        for (int i = 0; i < ls.length; i++) {
            if (ls[i].contains(needle)) {
                return i;
            }
        }
        return -1;
    }

    // =====================================================================
    //  Refactorings: apply the edit, compile with real USE, check unchanged
    // =====================================================================

    @Test
    void moveInvariantToContextCompilesAndCheckUnchanged() throws Exception {
        try (LspTestClient c = new LspTestClient()) {
            Path dir = n4Dir();
            c.initializeWithRoot(dir);
            Path use = dir.resolve("bank.use");
            String uri = use.toUri().toString();
            String text = Files.readString(use);
            String script = Files.readString(dir.resolve("scenario.soil"));
            open(c, uri, "use", text);

            int invLine = lineOf(text, "inv nonNeg");
            List<Either<Command, CodeAction>> actions = codeActions(c, uri, invLine, 4);
            CodeAction move = byTitle(actions, RefactorActions.moveToContextTitle("nonNeg"));
            assertNotNull(move, "move-to-context offered on a class-embedded inv");

            String edited = applyEdits(text, move);
            Map<String, Object> vr = UseHost.validateModel(edited, "edited");
            assertTrue(vr.get("ok").equals(Boolean.TRUE),
                    "edited model must compile: errors=" + vr.get("errors") + "\n---\n" + edited);
            assertFalse(edited.contains("inv nonNeg: self.balance >= 0\n")
                    && edited.indexOf("inv nonNeg") < edited.indexOf("context Account inv nonNeg"),
                    "the class-embedded inv should have moved, not duplicated");
            assertTrue(edited.contains("context Account inv nonNeg"), "a context clause was added: " + edited);
            assertEquals(checkVerdict(dir, text, script), checkVerdict(dir, edited, script),
                    "check output must be unchanged by the move");
        }
    }

    @Test
    void noPrePostConversionIsOffered() throws Exception {
        // N4b: invariant <-> pre/post pair changes behaviour (a precondition makes
        // calls fail), so neither direction is offered anywhere.
        try (LspTestClient c = new LspTestClient()) {
            Path dir = n4Dir();
            c.initializeWithRoot(dir);
            Path use = dir.resolve("bank.use");
            String uri = use.toUri().toString();
            String text = Files.readString(use);
            open(c, uri, "use", text);
            for (String needle : List.of("inv nonNeg", "deposit(amount")) {
                List<String> titles = titles(codeActions(c, uri, lineOf(text, needle), 6));
                assertTrue(titles.stream().noneMatch(t -> t.contains("pre/post")),
                        "no pre/post action on '" + needle + "': " + titles);
            }
        }
    }

    static List<String> titles(List<Either<Command, CodeAction>> actions) {
        return actions.stream().filter(Either::isRight).map(a -> a.getRight().getTitle()).toList();
    }

    /** The {@code .soil} text a probing-scenario action creates (and its CreateFile URI). */
    static String[] probeContent(CodeAction probe) {
        String uri = null;
        String content = null;
        for (Either<TextDocumentEdit, ResourceOperation> ch : probe.getEdit().getDocumentChanges()) {
            if (ch.isRight() && ch.getRight() instanceof CreateFile cf) {
                uri = cf.getUri();
            } else if (ch.isLeft()) {
                content = ch.getLeft().getEdits().get(0).getNewText();
            }
        }
        assertNotNull(uri, "a CreateFile op is expected");
        assertNotNull(content, "the created file gets content");
        return new String[]{uri, content};
    }

    /**
     * Run a generated probe scenario in real USE 7.5.0 and check that exactly
     * {@code probes} calls are refused, each with the machine's message, nothing
     * else fails, and every {@code oclIsInState} query afterwards is true.
     */
    @SuppressWarnings("unchecked")
    static void assertProbesRefused(Path model, String content, int probes) {
        assertFalse(content.contains("-- !"), "no commented-out calls: " + content);
        assertFalse(content.contains("expect"), "no 'expect' claims: " + content);
        UseHost host = new UseHost();
        host.loadModel(model);
        Map<String, Object> vr = host.validateSoil(content);
        assertEquals(Boolean.TRUE, vr.get("ok"), "validates: " + vr + "\n" + content);
        Map<String, Object> r = host.runSoil(content, false);
        List<Map<String, Object>> errors = (List<Map<String, Object>>) r.get("errors");
        assertTrue(((List<?>) r.get("refusals")).isEmpty(), "no precondition refusals: " + r);
        assertEquals(probes, errors.size(), "one refusal per probe: " + r + "\n" + content);
        for (Map<String, Object> e : errors) {
            assertTrue(String.valueOf(e.get("message"))
                            .contains("No valid transition available in protocol state machine"),
                    "refused by the machine: " + e);
        }
        List<Map<String, Object>> queries = (List<Map<String, Object>>) r.get("queries");
        assertEquals(probes, queries.size(), "one state query per probe: " + queries);
        for (Map<String, Object> q : queries) {
            assertEquals("true", String.valueOf(q.get("value")), "the object stayed in its state: " + q);
        }
    }

    @Test
    void probingScenarioDrivesEachStateAndIsRefused() throws Exception {
        try (LspTestClient c = new LspTestClient()) {
            Path dir = n4Dir();
            c.initializeWithRoot(dir);
            Path use = dir.resolve("bank.use");
            String uri = use.toUri().toString();
            String text = Files.readString(use);
            open(c, uri, "use", text);

            int psmLine = lineOf(text, "psm Lifecycle");
            CodeAction probe = byTitle(codeActions(c, uri, psmLine, 8),
                    RefactorActions.probeScenarioTitle("Lifecycle"));
            assertNotNull(probe, "a probing-scenario action is offered on a psm");
            String[] made = probeContent(probe);
            assertTrue(made[0].endsWith("bank-probe-Lifecycle.soil"), made[0]);
            // Gate: in `closed` every trigger (open) has a transition, so only
            // `opened` is probed: drive there with open(), then open() again.
            assertTrue(made[1].contains("-- state closed: every operation"), made[1]);
            assertTrue(made[1].contains("!p_opened.open()\n-- no transition from opened is triggered by open()\n"
                    + "!p_opened.open()\n? p_opened.oclIsInState(opened)"), made[1]);
            assertFalse(made[1].contains("oclIsInState(start)"), "no query of the initial pseudostate");
            assertProbesRefused(use, made[1], 1);
        }
    }

    @Test
    void transitionStubCompilesAndCheckUnchanged() throws Exception {
        try (LspTestClient c = new LspTestClient()) {
            Path dir = n4Dir();
            c.initializeWithRoot(dir);
            Path use = dir.resolve("bank.use");
            String uri = use.toUri().toString();
            String text = Files.readString(use);
            String script = Files.readString(dir.resolve("scenario.soil"));
            open(c, uri, "use", text);

            // Cursor on the `opened` state declaration line.
            int stateLine = lineOf(text, "        opened");
            CodeAction stub = byTitle(codeActions(c, uri, stateLine, 8),
                    RefactorActions.transitionStubTitle("opened"));
            assertNotNull(stub, "a transition-stub action is offered on a state");

            String edited = applyEdits(text, stub);
            assertTrue(UseHost.validateModel(edited, "edited").get("ok").equals(Boolean.TRUE),
                    "edited model with the new transition must compile: " + edited);
            assertTrue(edited.contains("opened ->"), "a transition from opened was inserted: " + edited);
            assertEquals(checkVerdict(dir, text, script), checkVerdict(dir, edited, script),
                    "check ignores state machines, so its output is unchanged");
        }
    }

    // =====================================================================
    //  Vacuity / never-failed tag and related information (live run)
    // =====================================================================

    @Test
    void vacuousInvariantGetsUnnecessaryTag() throws Exception {
        // `vacuous` is a forAll over an empty select: the final-state probe shows
        // it vacuous, so after the run its model line is tagged Unnecessary.
        try (LspTestClient c = new LspTestClient()) {
            Path dir = n4Dir();
            c.initializeWithRoot(dir);
            Path use = dir.resolve("bank.use");
            Path soil = dir.resolve("scenario.soil");
            String modelUri = use.toUri().toString();
            String soilUri = soil.toUri().toString();
            open(c, modelUri, "use", Files.readString(use));
            open(c, soilUri, "soil", Files.readString(soil));
            save(c, soilUri, Files.readString(soil));

            LiveStatus done = c.awaitTerminalStatus(soilUri, 30000);
            assertNotNull(done, "expected a terminal live status");
            assertEquals(LiveStatus.DONE, done.state(), "done; statements=" + done.statements());
            Thread.sleep(300);

            var modelPub = c.latestFor(modelUri);
            assertNotNull(modelPub, "model diagnostics should have been published");
            List<Diagnostic> md = modelPub.getDiagnostics().stream()
                    .filter(d -> LiveRunner.SOURCE.equals(d.getSource())).toList();
            Diagnostic tagged = md.stream()
                    .filter(d -> d.getTags() != null && d.getTags().contains(DiagnosticTag.Unnecessary))
                    .findFirst().orElse(null);
            assertNotNull(tagged, "the vacuous invariant should be tagged Unnecessary; use-live md="
                    + md + " ALL=" + modelPub.getDiagnostics());
            assertEquals(DiagnosticSeverity.Hint, tagged.getSeverity());
            assertTrue(tagged.getMessage().contains(EnrichedDiagnostics.VACUOUS_TEXT),
                    tagged.getMessage());
            assertTrue(tagged.getMessage().contains("empty collection"),
                    "the probe's reason is named: " + tagged.getMessage());
            assertTrue(tagged.getMessage().startsWith("vacuous "),
                    "the vacuous rule is the one tagged: " + tagged.getMessage());
            // The tag sits on the vacuous invariant's declaration line.
            int invLine = lineOf(Files.readString(use), "inv vacuous");
            assertEquals(invLine, tagged.getRange().getStart().getLine(),
                    "tag on the inv vacuous line");
            // nonNeg WAS exercised (undefined at creation, then satisfied), so it
            // is NOT tagged: only report what a run actually showed.
            assertFalse(md.stream()
                    .filter(d -> d.getTags() != null && d.getTags().contains(DiagnosticTag.Unnecessary))
                    .anyMatch(d -> d.getMessage().contains("nonNeg")),
                    "nonNeg was exercised and must not be tagged: " + md);
        }
    }

    @Test
    void violatedInvariantCarriesRelatedInformation() throws Exception {
        // A script that leaves nonNeg violated: the model diagnostic should carry
        // related information pointing at the offending object's !new line.
        try (LspTestClient c = new LspTestClient()) {
            Path dir = n4Dir();
            c.initializeWithRoot(dir);
            Path use = dir.resolve("bank.use");
            String modelUri = use.toUri().toString();
            String modelText = Files.readString(use);
            open(c, modelUri, "use", modelText);

            // An ad-hoc script in the same dir that violates nonNeg.
            Path soil = dir.resolve("violate.soil");
            String script = "-- use-model: bank.use\n!new Account('bad')\n!bad.balance := -5\n";
            Files.writeString(soil, script);
            String soilUri = soil.toUri().toString();
            try {
                open(c, soilUri, "soil", script);
                save(c, soilUri, script);
                LiveStatus done = c.awaitTerminalStatus(soilUri, 30000);
                assertNotNull(done);
                assertEquals(1, done.violated(), "nonNeg violated in the final state");
                Thread.sleep(300);

                List<Diagnostic> md = c.latestFor(modelUri).getDiagnostics().stream()
                        .filter(d -> LiveRunner.SOURCE.equals(d.getSource()))
                        .filter(d -> d.getSeverity() == DiagnosticSeverity.Warning).toList();
                assertFalse(md.isEmpty(), "a model warning for the violation is expected");
                Diagnostic warn = md.get(0);
                assertNotNull(warn.getRelatedInformation(), "related information expected");
                assertFalse(warn.getRelatedInformation().isEmpty(), "at least one offender location");
                var rel = warn.getRelatedInformation().get(0);
                assertTrue(rel.getLocation().getUri().endsWith("violate.soil"),
                        "related info points into the script: " + rel.getLocation().getUri());
                assertEquals(1, rel.getLocation().getRange().getStart().getLine(),
                        "the !new Account('bad') is on line 2 (zero-based 1)");
            } finally {
                Files.deleteIfExists(soil);
            }
        }
    }

    // =====================================================================
    //  Pull diagnostics
    // =====================================================================

    @Test
    void pullDiagnosticsReturnsTheSameAsPush() throws Exception {
        try (LspTestClient c = new LspTestClient()) {
            Path dir = n4Dir();
            c.initializeWithRoot(dir);
            Path soil = dir.resolve("scenario.soil");
            String uri = soil.toUri().toString();
            String text = Files.readString(soil);
            open(c, uri, "soil", text);
            save(c, uri, text);
            c.awaitTerminalStatus(uri, 30000);
            Thread.sleep(300);

            DocumentDiagnosticReport report = c.server.getTextDocumentService()
                    .diagnostic(new DocumentDiagnosticParams(new TextDocumentIdentifier(uri))).get();
            assertNotNull(report);
            assertTrue(report.isLeft(), "a full report (RelatedFullDocumentDiagnosticReport)");
            List<Diagnostic> pulled = report.getLeft().getItems();
            // The pulled report contains the live info line ("all ... satisfied").
            assertTrue(pulled.stream().anyMatch(d -> d.getMessage().contains("satisfied")),
                    "pull should include the live layer: " + pulled);
        }
    }

    @Test
    void pullWorkspaceDiagnosticsCoversOpenDocuments() throws Exception {
        try (LspTestClient c = new LspTestClient()) {
            Path dir = n4Dir();
            c.initializeWithRoot(dir);
            Path use = dir.resolve("bank.use");
            Path soil = dir.resolve("scenario.soil");
            open(c, use.toUri().toString(), "use", Files.readString(use));
            open(c, soil.toUri().toString(), "soil", Files.readString(soil));

            WorkspaceDiagnosticReport report = c.server.getWorkspaceService()
                    .diagnostic(new WorkspaceDiagnosticParams(List.of())).get();
            assertNotNull(report);
            assertEquals(2, report.getItems().size(), "one report per open document");
        }
    }
}
