package dev.usemcp.lsp;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import dev.usemcp.host.InvariantStatus;
import dev.usemcp.host.StatementDelta;
import dev.usemcp.host.UseHost;

import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;

/**
 * The live invariant-diagnostics engine (task L3). A saved {@code .soil}
 * scenario is run, <b>once, on a worker</b>, against the model it is attached to;
 * the invariant transitions each statement causes become diagnostics on the
 * script, the final-state violations become diagnostics on the model, and a
 * {@code use/liveStatus} notification tracks progress.
 *
 * <p><b>It never runs on edit.</b> Only {@link #runSaved} (called from
 * {@code didSave} and from the {@code use.runScript} command) executes anything.
 * {@code didChange}/{@code didClose} call {@link #dropLive} to discard stale live
 * diagnostics whose positions have moved.
 *
 * <p>Each run uses a <b>fresh</b> {@link UseHost} (no state is shared between
 * runs or documents) under the existing {@code ScriptBudget} and a
 * {@value #LIVE_DEADLINE_MS} ms wall-clock deadline ({@link #LIVE_DEADLINE}). A
 * newer save of the same document supersedes an in-progress run (newest-wins):
 * only the newest generation publishes.
 */
final class LiveRunner {

    /** Wall-clock budget for a single live run. */
    static final long LIVE_DEADLINE_MS = 5000;
    static final Duration LIVE_DEADLINE = Duration.ofMillis(LIVE_DEADLINE_MS);

    /** A model file larger than this is not loaded (its own limit, 1 MB). */
    static final int MAX_MODEL_BYTES = 1_000_000;

    static final String SOURCE = "use-live";

    /** What the {@link LiveRunner} needs from the document service that owns it. */
    interface LiveHost {
        /** Merge {@code live} over the URI's static diagnostics and publish. */
        void publishLive(String uri, List<Diagnostic> live);
        /** Drop the URI's live diagnostics and re-publish its static ones. */
        void clearLive(String uri);
        /** Send a {@code use/liveStatus} notification (no-op if no client). */
        void sendStatus(LiveStatus status);
        /** Latest text of an open document, or {@code null} if not open. */
        String openText(String uri);
        /** All open {@code .soil} document URIs. */
        List<String> openSoilUris();
        /** Workspace roots captured at {@code initialize} (possibly empty). */
        List<Path> workspaceRoots();
        /**
         * Publish one completed live run to the N5 observer feed (a no-op when the
         * feed is off). The host documents are the same maps the MCP live
         * resources render; {@code modelHash} is the SHA-256 content hash of the
         * loaded {@code .use} file.
         */
        default void observeRun(String uri, String modelName, String modelHash,
                Map<String, Object> stateDoc, Map<String, Object> invariantsDoc,
                Map<String, Object> eventsDoc, LiveStatus status) {
            observeRun(uri, modelName, stateDoc, invariantsDoc, eventsDoc, status);
        }

        /** Legacy 6-arg overload retained for existing stubs. */
        default void observeRun(String uri, String modelName, Map<String, Object> stateDoc,
                Map<String, Object> invariantsDoc, Map<String, Object> eventsDoc,
                LiveStatus status) {
            // default no-op: tests that stub LiveHost need not implement the feed
        }

        /** True when the observer feed is currently running and needs host docs. */
        default boolean observerActive() {
            return false;
        }
    }

    private final LiveHost host;
    private final Settings settings;
    private final ExecutorService workers =
            Executors.newCachedThreadPool(daemon("use-lsp-live"));
    /** Monotonic generation per URI; a newer run bumps it so older runs do not publish. */
    private final ConcurrentHashMap<String, AtomicInteger> generations = new ConcurrentHashMap<>();
    /**
     * Invariants that some run has been seen to violate, keyed by the attached
     * model's absolute path (task L4, additive). A code action offers a violating
     * scenario only for invariants <em>not</em> in this set, so that a vacuous
     * "add a violating scenario" is not offered once a run has already shown a
     * violation. The simple invariant names are stored. Populated per server
     * session; never cleared except at {@link #stop()}.
     */
    private final ConcurrentHashMap<Path, java.util.Set<String>> violatedByModel =
            new ConcurrentHashMap<>();
    private volatile boolean shutdown = false;

    LiveRunner(LiveHost host, Settings settings) {
        this.host = host;
        this.settings = settings;
    }

    void stop() {
        shutdown = true;
        workers.shutdownNow();
    }

    // ---- entry points --------------------------------------------------------

    /**
     * Run the live check for a saved {@code .soil} URI, or (when a {@code .use}
     * is saved) re-run every open {@code .soil} that is attached to it.
     */
    void runSaved(String uri, String savedText) {
        if (shutdown || uri == null) {
            return;
        }
        String lower = uri.toLowerCase();
        if (lower.endsWith(".soil")) {
            launch(uri, savedText);
        } else if (lower.endsWith(".use")) {
            Path savedModel = uriToPath(uri);
            if (savedModel == null) {
                return;
            }
            for (String soil : host.openSoilUris()) {
                String text = host.openText(soil);
                if (text == null) {
                    continue;
                }
                ScriptAttachment att = resolveAttachment(soil, text);
                if (att.modelPath != null && att.modelPath.equals(savedModel.normalize())) {
                    launch(soil, text);
                }
            }
        }
    }

    /** Drop live diagnostics for a {@code .soil} (its own), or for a {@code .use}
     *  and every open script attached to it (positions have moved / closed). */
    void dropLive(String uri) {
        if (uri == null) {
            return;
        }
        String lower = uri.toLowerCase();
        // A newer edit supersedes any in-flight run for this URI.
        bumpGeneration(uri);
        if (lower.endsWith(".soil")) {
            host.clearLive(uri);
        } else if (lower.endsWith(".use")) {
            host.clearLive(uri);
            Path savedModel = uriToPath(uri);
            for (String soil : host.openSoilUris()) {
                String text = host.openText(soil);
                if (text == null) {
                    continue;
                }
                ScriptAttachment att = resolveAttachment(soil, text);
                if (savedModel != null && savedModel.normalize().equals(att.modelPath)) {
                    bumpGeneration(soil);
                    host.clearLive(soil);
                }
            }
        }
    }

    // ---- the run -------------------------------------------------------------

    private void launch(String soilUri, String scriptText) {
        final int gen = bumpGeneration(soilUri);
        host.sendStatus(new LiveStatus(soilUri, LiveStatus.RUNNING, 0, 0, 0, 0));
        workers.submit(() -> {
            try {
                runOne(soilUri, scriptText, gen);
            } catch (RuntimeException e) {
                // Never let a run throw on a worker; report nothing, publish nothing.
            }
        });
    }

    private void runOne(String soilUri, String scriptText, int gen) {
        if (superseded(soilUri, gen)) {
            return;
        }
        // Resolve the model the script is attached to.
        ScriptAttachment att = resolveAttachment(soilUri, scriptText);
        if (att.state == ScriptAttachment.State.NONE) {
            // No model: no live diagnostics, silently; still clear any stale live
            // layer and report a skipped status.
            publishIfCurrent(soilUri, gen, List.of());
            status(soilUri, gen, LiveStatus.SKIPPED, 0, 0, 0, 0);
            return;
        }
        if (att.state == ScriptAttachment.State.OUTSIDE) {
            Diagnostic d = line1(scriptText, "use-model outside the workspace",
                    DiagnosticSeverity.Information);
            publishIfCurrent(soilUri, gen, List.of(d));
            status(soilUri, gen, LiveStatus.SKIPPED, 0, 0, 0, 0);
            return;
        }

        // Size gates: a model over 1 MB or a script over the L1 document limit.
        long modelBytes;
        try {
            modelBytes = Files.size(att.modelPath);
        } catch (IOException e) {
            modelBytes = 0;
        }
        if (modelBytes > MAX_MODEL_BYTES
                || utf8Len(scriptText) > settings.analysisMaxDocumentBytes()) {
            publishIfCurrent(soilUri, gen, List.of());
            status(soilUri, gen, LiveStatus.SKIPPED, 0, 0, 0, 0);
            return;
        }

        // A script that fails validateSoil or the budget is not run (L1 says why).
        Map<String, Object> v = new UseHost().validateSoil(scriptText);
        if (!Boolean.TRUE.equals(v.get("ok")) || overBudget(v)) {
            publishIfCurrent(soilUri, gen, List.of());
            status(soilUri, gen, LiveStatus.SKIPPED, 0, 0, 0, 0);
            return;
        }

        // Fresh host, fresh session, settings.liveDeadlineMs() deadline. Run on a
        // sub-task so a runaway loop (which the host's between-statement deadline
        // cannot interrupt) is abandoned at the deadline while the newest-wins rule
        // keeps it silent.
        final long deadlineMs = settings.liveDeadlineMs();
        final Duration deadline = Duration.ofMillis(deadlineMs);
        final List<Integer> lines = UseHost.statementLines(scriptText);
        final List<StatementDelta> deltas = java.util.Collections.synchronizedList(new ArrayList<>());
        final AtomicInteger completed = new AtomicInteger(0);
        final RunOutcome outcome = new RunOutcome();

        Future<Void> task = workers.submit(() -> {
            UseHost h = new UseHost();
            h.setDeadline(deadline);
            try {
                Map<String, Object> loaded = h.loadModel(att.modelPath);
                outcome.modelName = loaded == null ? null : String.valueOf(loaded.get("model"));
                outcome.modelHash = sha256Short(att.modelPath);
            } catch (RuntimeException e) {
                outcome.modelError = firstLine(e.getMessage());
                return null;
            }
            h.addDeltaListener(d -> {
                deltas.add(d);
                completed.incrementAndGet();
            });
            Map<String, Object> r = h.runSoil(scriptText, false);
            outcome.result = r;
            outcome.finalInvariants = new ArrayList<>(h.invariants());
            outcome.vacuous = h.vacuousInvariants(); // N4b: a probe of the final state
            // N5: capture the host documents while this host is still alive, only
            // when the feed is enabled/active (otherwise the feed never runs and
            // these stay null, keeping the run path unchanged).
            if (settings.observerEnabled() || host.observerActive()) {
                outcome.stateDoc = h.stateResource();
                outcome.invariantsDoc = h.invariantsResource();
                outcome.eventsDoc = h.eventsResource();
            }
            return null;
        });

        long start = System.nanoTime();
        boolean deadlineHit = false;
        try {
            task.get(deadlineMs + 500, TimeUnit.MILLISECONDS);
        } catch (TimeoutException te) {
            deadlineHit = true;
            task.cancel(true); // best effort; the host may not honour interrupt mid-loop
        } catch (Exception e) {
            // interrupted/cancelled by a newer generation, or an internal error
            if (superseded(soilUri, gen)) {
                return;
            }
        }
        long millis = (System.nanoTime() - start) / 1_000_000;

        if (superseded(soilUri, gen)) {
            return; // a newer save won; publish nothing.
        }

        if (outcome.modelError != null) {
            Diagnostic d = line1(scriptText, "use-model: " + outcome.modelError,
                    DiagnosticSeverity.Error);
            publishIfCurrent(soilUri, gen, List.of(d));
            status(soilUri, gen, LiveStatus.DONE, 0, 0, 1, millis);
            return;
        }

        // J10: the host guard now ends a runaway loop itself, at the host deadline (Timeout) or at
        // the loop-assignment budget (BudgetExceeded); both read as a stopped run like an abandoned one.
        String guardStop = null;
        if (outcome.result != null && outcome.result.get("error") instanceof Map<?, ?> em
                && ("Timeout".equals(em.get("type")) || "BudgetExceeded".equals(em.get("type")))) {
            guardStop = String.valueOf(em.get("type"));
        }
        if (deadlineHit || guardStop != null) {
            int n = completed.get();
            Diagnostic d = line1(scriptText,
                    "stopped at the deadline after " + n + " statements"
                            + ("BudgetExceeded".equals(guardStop) ? " (loop assignment budget exceeded)" : ""),
                    DiagnosticSeverity.Information);
            publishIfCurrent(soilUri, gen, List.of(d));
            status(soilUri, gen, LiveStatus.DONE, n, 0, 0, millis);
            return;
        }

        // Build the diagnostics from the completed run.
        LiveDiagnostics built = buildDiagnostics(scriptText, lines, deltas, outcome);
        // Record which invariants a run has been seen to violate (task L4): any
        // invariant whose final-state status is VIOLATED, and any that a
        // per-statement delta transitioned into VIOLATED during the run.
        recordViolations(att.modelPath, built, deltas);
        publishIfCurrent(soilUri, gen, built.soilDiags);
        // Final-state violations on the attached model file (if it is open).
        publishModelDiagnostics(att, soilUri, scriptText, built);
        status(soilUri, gen, LiveStatus.DONE, built.statements,
                built.violatedFinal, built.refused, millis);
        // N5: publish the completed run to the observer feed (no-op when off).
        host.observeRun(soilUri, outcome.modelName, outcome.modelHash, outcome.stateDoc,
                outcome.invariantsDoc, outcome.eventsDoc,
                new LiveStatus(soilUri, LiveStatus.DONE, built.statements,
                        built.violatedFinal, built.refused, millis));
    }

    // ---- diagnostics building ------------------------------------------------

    /** A small bundle of what one run produced. */
    private static final class RunOutcome {
        volatile Map<String, Object> result;
        volatile List<InvariantStatus> finalInvariants = List.of();
        /** Qualified name to vacuity reason, from {@code UseHost.vacuousInvariants()} (N4b). */
        volatile Map<String, String> vacuous = Map.of();
        volatile String modelError;
        // N5 observer feed: the host documents captured while the run's host is
        // still alive (the same maps the MCP live resources render). Null when
        // the feed is off, so nothing is rendered on the hot path.
        volatile String modelName;
        volatile String modelHash;
        volatile Map<String, Object> stateDoc;
        volatile Map<String, Object> invariantsDoc;
        volatile Map<String, Object> eventsDoc;
    }

        private static final class LiveDiagnostics {
            final List<Diagnostic> soilDiags = new ArrayList<>();
            int statements;
            int violatedFinal;
            int refused;
            List<InvariantStatus> finalInvariants = List.of();
            Map<String, String> vacuous = Map.of();
            /** Qualified names (Class::inv) seen violated/undefined at any point in the run (N4 vacuity). */
            final java.util.Set<String> everFailed = new java.util.HashSet<>();
            /** True when the host coalesced deltas (so per-statement failure history is incomplete). */
            boolean coalesced;
        }

    @SuppressWarnings("unchecked")
    private LiveDiagnostics buildDiagnostics(String scriptText, List<Integer> lines,
            List<StatementDelta> deltas, RunOutcome outcome) {
        LiveDiagnostics out = new LiveDiagnostics();
        PositionMapper pm = new PositionMapper(scriptText);
        Map<String, Object> r = outcome.result;
        out.finalInvariants = outcome.finalInvariants;
        out.vacuous = outcome.vacuous;
        out.statements = r == null ? 0 : intval(r.get("statements_executed"));

        // Index refusals and errors by 1-based statement index for quick lookup.
        Map<Integer, String> refusalText = new java.util.HashMap<>();
        if (r != null) {
            for (Map<String, Object> e : (List<Map<String, Object>>) r.getOrDefault(
                    "refusals", List.of())) {
                int idx = intval(e.get("statement_index"));
                refusalText.put(idx, describeRefusal(e));
            }
            for (Map<String, Object> e : (List<Map<String, Object>>) r.getOrDefault(
                    "errors", List.of())) {
                int idx = intval(e.get("statement_index"));
                refusalText.put(idx, String.valueOf(e.get("message")));
            }
        }
        out.refused = refusalText.size();

        boolean coalesced = false;
        int coalescedCovers = 0;
        // Per-statement delta diagnostics (Warning/Hint) for invariant transitions.
        for (StatementDelta d : deltas) {
            if (d.coalesced()) {
                coalesced = true;
                coalescedCovers = d.covers();
            }
            int srcLine = srcLineFor(lines, d.statementIndex()); // 1-based
            for (StatementDelta.Change ch : d.changes()) {
                if (InvariantStatus.VIOLATED.equals(ch.to())) {
                    out.everFailed.add(ch.invariant());
                    String msg = coalesced
                            ? "violates " + ch.invariant() + " after " + coalescedCovers + " statements"
                            : "violates " + ch.invariant() + offenderSuffixForFinal(ch.invariant(),
                                    outcome.finalInvariants);
                    out.soilDiags.add(rangeDiag(pm, srcLine, msg, DiagnosticSeverity.Warning));
                } else if (InvariantStatus.UNDEFINED.equals(ch.to())) {
                    out.everFailed.add(ch.invariant());
                    out.soilDiags.add(rangeDiag(pm, srcLine, ch.invariant() + " undefined",
                            DiagnosticSeverity.Hint));
                }
            }
        }
        out.coalesced = coalesced;
        // Refusal/error diagnostics (Error) on each refused statement's range.
        for (Map.Entry<Integer, String> e : refusalText.entrySet()) {
            int srcLine = srcLineFor(lines, e.getKey());
            out.soilDiags.add(rangeDiag(pm, srcLine, e.getValue(), DiagnosticSeverity.Error));
        }

        // Final-state invariant tally and the all-satisfied Information line.
        int violated = 0;
        for (InvariantStatus s : out.finalInvariants) {
            if (!InvariantStatus.SATISFIED.equals(s.status())) {
                violated++;
            }
        }
        out.violatedFinal = violated;
        int totalInv = out.finalInvariants.size();
        if (violated == 0 && refusalText.isEmpty()) {
            out.soilDiags.add(line1(scriptText,
                    "live check: all " + totalInv + " invariants satisfied after "
                            + out.statements + " statements",
                    DiagnosticSeverity.Information));
        }
        return out;
    }

    /** Offender suffix computed from the final-state invariant list (best effort). */
    private static String offenderSuffixForFinal(String invName, List<InvariantStatus> finalInv) {
        for (InvariantStatus s : finalInv) {
            if (s.name().equals(invName) && !s.offenders().isEmpty()) {
                return " (offenders " + offenders(s.offenders()) + ")";
            }
        }
        return "";
    }

    private void publishModelDiagnostics(ScriptAttachment att, String soilUri, String scriptText,
            LiveDiagnostics built) {
        String modelUri = att.modelPath.toUri().toString();
        if (host.openText(modelUri) == null) {
            return; // model not open in the editor: nothing to annotate
        }
        String modelText = host.openText(modelUri);
        PositionMapper pm = new PositionMapper(modelText);
        // Use ModelIndex (ANTLR AST) for invariant declarations so comments are
        // never matched and two classes sharing an invariant name stay distinct.
        ModelIndex modelIx = ModelIndex.of(modelText, null);
        List<ModelIndex.Constraint> invDecls = modelIx.isGood() ? modelIx.invariants() : List.of();
        String scriptName = basename(soilUri);

        // N4 §2: related-information points at the offenders' !new lines in the
        // script. The script's own text (the saved text we just ran) is indexed
        // once here; the related-info locations target the script URI.
        SoilIndex scriptIndex = SoilIndex.of(scriptText);
        PositionMapper scriptPm = new PositionMapper(scriptText);

        List<Diagnostic> modelDiags = new ArrayList<>();
        for (InvariantStatus s : built.finalInvariants) {
            if (InvariantStatus.SATISFIED.equals(s.status())) {
                continue;
            }
            boolean violated = InvariantStatus.VIOLATED.equals(s.status());
            String msg = violated
                    ? "violated by " + offenders(s.offenders()) + " after the last run of " + scriptName
                    : s.name() + " undefined after the last run of " + scriptName;
            DiagnosticSeverity sev = violated ? DiagnosticSeverity.Warning : DiagnosticSeverity.Hint;
            List<org.eclipse.lsp4j.DiagnosticRelatedInformation> related = violated
                    ? EnrichedDiagnostics.offenderInfo(soilUri, scriptIndex, scriptPm, s.offenders())
                    : List.of();
            boolean placed = false;
            for (ModelIndex.Constraint decl : invDecls) {
                if (matchesDecl(s.name(), decl)) {
                    Diagnostic d = rangeDiag(pm, decl.declLine(), msg, sev);
                    if (!related.isEmpty()) {
                        d.setRelatedInformation(related);
                    }
                    modelDiags.add(d);
                    placed = true;
                }
            }
            if (!placed) {
                Diagnostic d = line1(modelText, s.name() + ": " + msg, sev);
                if (!related.isEmpty()) {
                    d.setRelatedInformation(related);
                }
                modelDiags.add(d);
            }
        }

        // N4/N4b: an invariant the run never saw fail gets a Hint on its
        // declaration line; only one the final-state probe showed vacuous is
        // tagged Unnecessary (EnrichedDiagnostics). Match by qualified name so
        // ClassA::pos and ClassB::pos never cross-contaminate or duplicate.
        if (!built.coalesced) {
            for (String qualified : EnrichedDiagnostics.neverFailedQualified(
                    built.finalInvariants, built.everFailed)) {
                String reason = EnrichedDiagnostics.vacuityReason(built.vacuous, qualified);
                for (ModelIndex.Constraint decl : invDecls) {
                    if (matchesDecl(qualified, decl)) {
                        modelDiags.add(EnrichedDiagnostics.heldHint(
                                pm.fullLine(decl.declLine() - 1), qualified, scriptName, reason));
                    }
                }
            }
        }
        host.publishLive(modelUri, modelDiags);
    }

    // ---- violated-invariant tracking (task L4, additive) ---------------------

    /** Record every invariant a run has been seen to violate, by model path. */
    private void recordViolations(Path modelPath, LiveDiagnostics built,
            List<StatementDelta> deltas) {
        if (modelPath == null) {
            return;
        }
        java.util.Set<String> set = violatedByModel.computeIfAbsent(
                modelPath.toAbsolutePath().normalize(),
                k -> java.util.concurrent.ConcurrentHashMap.newKeySet());
        for (InvariantStatus s : built.finalInvariants) {
            if (InvariantStatus.VIOLATED.equals(s.status())) {
                set.add(simpleName(s.name()));
            }
        }
        for (StatementDelta d : deltas) {
            for (StatementDelta.Change ch : d.changes()) {
                if (InvariantStatus.VIOLATED.equals(ch.to())) {
                    set.add(simpleName(ch.invariant()));
                }
            }
        }
    }

    /**
     * The simple names of invariants that some run has been seen to violate for
     * the model at {@code modelPath} in this server session (task L4). Never
     * {@code null}. Used by the code action to avoid offering a violating
     * scenario for an invariant already shown to be violable.
     */
    java.util.Set<String> violatedInvariants(Path modelPath) {
        if (modelPath == null) {
            return java.util.Set.of();
        }
        java.util.Set<String> set = violatedByModel.get(modelPath.toAbsolutePath().normalize());
        return set == null ? java.util.Set.of() : java.util.Set.copyOf(set);
    }

    // ---- attachment resolution (ScriptAttachment) ----------------------------

    /** The model a script is attached to; see {@link ScriptAttachment#resolve}. */
    ScriptAttachment resolveAttachment(String soilUri, String scriptText) {
        return ScriptAttachment.resolve(soilUri, scriptText, host.workspaceRoots());
    }

    // ---- generation / publishing helpers -------------------------------------

    private int bumpGeneration(String uri) {
        return generations.computeIfAbsent(uri, k -> new AtomicInteger(0)).incrementAndGet();
    }

    private boolean superseded(String uri, int gen) {
        AtomicInteger g = generations.get(uri);
        return shutdown || g == null || g.get() != gen;
    }

    private void publishIfCurrent(String uri, int gen, List<Diagnostic> live) {
        if (!superseded(uri, gen)) {
            host.publishLive(uri, live);
        }
    }

    private void status(String uri, int gen, String state, int statements,
            int violated, int refused, long millis) {
        if (!superseded(uri, gen) || LiveStatus.CANCELLED.equals(state)) {
            host.sendStatus(new LiveStatus(uri, state, statements, violated, refused, millis));
        }
    }

    // ---- small helpers -------------------------------------------------------

    private static int srcLineFor(List<Integer> lines, int statementIndex1Based) {
        int i = statementIndex1Based - 1;
        if (i >= 0 && i < lines.size()) {
            return lines.get(i);
        }
        return lines.isEmpty() ? 1 : lines.get(lines.size() - 1);
    }

    /** A diagnostic over a statement's first source line (1-based), first char to end of line. */
    private static Diagnostic rangeDiag(PositionMapper pm, int useLine1Based, String msg,
            DiagnosticSeverity sev) {
        int line0 = useLine1Based - 1;
        Range range = pm.fullLine(line0);
        Diagnostic d = new Diagnostic(range, msg);
        d.setSeverity(sev);
        d.setSource(SOURCE);
        return d;
    }

    private static Diagnostic line1(String text, String msg, DiagnosticSeverity sev) {
        PositionMapper pm = new PositionMapper(text);
        Diagnostic d = new Diagnostic(pm.fullLine(0), msg);
        d.setSeverity(sev);
        d.setSource(SOURCE);
        return d;
    }

    private static String describeRefusal(Map<String, Object> e) {
        Object op = e.get("operation");
        Object conds = e.get("conditions");
        Object kind = e.get("kind");
        StringBuilder sb = new StringBuilder("refused");
        if (kind != null) {
            sb.append(" (").append(kind).append(")");
        }
        if (op != null) {
            sb.append(" ").append(op);
        }
        if (conds instanceof List<?> cl && !cl.isEmpty()) {
            sb.append(": ").append(String.join(", ", cl.stream().map(String::valueOf).toList()));
        }
        return sb.toString();
    }

    /** At most three offenders, then "(+n more)". */
    static String offenders(List<String> names) {
        if (names == null || names.isEmpty()) {
            return "";
        }
        int shown = Math.min(3, names.size());
        String head = String.join(", ", names.subList(0, shown));
        int more = names.size() - shown;
        return more > 0 ? head + " (+" + more + " more)" : head;
    }

    private static boolean overBudget(Map<String, Object> v) {
        int bytes = intval(v.get("bytes"));
        int statements = intval(v.get("statements"));
        int nesting = intval(v.get("max_nesting"));
        long cost = 0;
        Object est = v.get("estimate");
        if (est instanceof Map<?, ?> m) {
            Object c = m.get("cost_units");
            if (c instanceof Number n) {
                cost = n.longValue();
            }
        }
        return bytes > dev.usemcp.host.ScriptBudget.MAX_BYTES
                || statements > dev.usemcp.host.ScriptBudget.MAX_STATEMENTS
                || nesting > dev.usemcp.host.ScriptBudget.MAX_NESTING
                || cost > dev.usemcp.host.ScriptBudget.MAX_COST_UNITS;
    }

    private static boolean matchesDecl(String qualifiedStatusName, ModelIndex.Constraint decl) {
        if (qualifiedStatusName == null || decl == null || decl.name() == null) {
            return false;
        }
        String declSimple = decl.name().text();
        if (qualifiedStatusName.contains("::")) {
            String declQualified = decl.owner() == null ? declSimple : decl.owner() + "::" + declSimple;
            return qualifiedStatusName.equals(declQualified);
        }
        return qualifiedStatusName.equals(declSimple);
    }

    /** Short SHA-256 content hash of the {@code .use} model file, or null on I/O error. */
    private static String sha256Short(Path p) {
        if (p == null) {
            return null;
        }
        try {
            byte[] bytes = Files.readAllBytes(p);
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                sb.append(String.format("%02x", digest[i] & 0xFF));
            }
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }

    private static String simpleName(String qualified) {
        int colon = qualified.lastIndexOf("::");
        return colon >= 0 ? qualified.substring(colon + 2) : qualified;
    }

    private static String firstLine(String s) {
        if (s == null) {
            return "model did not compile";
        }
        int nl = s.indexOf('\n');
        return (nl < 0 ? s : s.substring(0, nl)).strip();
    }

    private static String basename(String uri) {
        int slash = uri.lastIndexOf('/');
        return slash >= 0 ? uri.substring(slash + 1) : uri;
    }

    private static Path uriToPath(String uri) {
        return ScriptAttachment.uriToPath(uri);
    }

    private static int utf8Len(String s) {
        return s == null ? 0 : s.getBytes(StandardCharsets.UTF_8).length;
    }

    private static int intval(Object o) {
        return o instanceof Number n ? n.intValue() : 0;
    }

    private static java.util.concurrent.ThreadFactory daemon(String name) {
        AtomicLong n = new AtomicLong();
        return r -> {
            Thread t = new Thread(r, name + "-" + n.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
    }
}
