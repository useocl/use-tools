package dev.usemcp.lsp;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.eclipse.lsp4j.CodeAction;
import org.eclipse.lsp4j.CodeActionParams;
import org.eclipse.lsp4j.CodeLens;
import org.eclipse.lsp4j.CodeLensParams;
import org.eclipse.lsp4j.Command;
import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.CompletionList;
import org.eclipse.lsp4j.CompletionParams;
import org.eclipse.lsp4j.DefinitionParams;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.DidChangeTextDocumentParams;
import org.eclipse.lsp4j.DidCloseTextDocumentParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.DidSaveTextDocumentParams;
import org.eclipse.lsp4j.DocumentHighlight;
import org.eclipse.lsp4j.DocumentHighlightParams;
import org.eclipse.lsp4j.DocumentSymbol;
import org.eclipse.lsp4j.DocumentSymbolParams;
import org.eclipse.lsp4j.Hover;
import org.eclipse.lsp4j.HoverParams;
import org.eclipse.lsp4j.ImplementationParams;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.LocationLink;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.PrepareRenameDefaultBehavior;
import org.eclipse.lsp4j.PrepareRenameParams;
import org.eclipse.lsp4j.PrepareRenameResult;
import org.eclipse.lsp4j.PublishDiagnosticsParams;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.ReferenceParams;
import org.eclipse.lsp4j.RenameParams;
import org.eclipse.lsp4j.SymbolInformation;
import org.eclipse.lsp4j.TypeHierarchyItem;
import org.eclipse.lsp4j.TypeHierarchyPrepareParams;
import org.eclipse.lsp4j.TypeHierarchySubtypesParams;
import org.eclipse.lsp4j.TypeHierarchySupertypesParams;
import org.eclipse.lsp4j.WorkspaceEdit;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.eclipse.lsp4j.jsonrpc.messages.Either3;
import org.eclipse.lsp4j.services.TextDocumentService;

/**
 * The document-level LSP endpoints for USE {@code .use} models and {@code .soil}
 * scripts: full-text sync, pushed diagnostics and code lenses.
 *
 * <p><b>Bounds (task L1):</b>
 * <ul>
 *   <li>Analysis never runs on the request thread &mdash; it is submitted to a
 *       small worker pool.</li>
 *   <li>{@code didChange} is debounced by {@value #DEBOUNCE_MS} ms; a newer
 *       version of a document cancels the pending/running analysis of the
 *       older one.</li>
 *   <li>An analysis that runs longer than {@value #ANALYSIS_TIMEOUT_MS} ms is
 *       cancelled and reported once as a Hint on line 1.</li>
 *   <li>A document larger than {@value #MAX_DOC_BYTES} bytes is not analysed and
 *       gets one Information diagnostic explaining why.</li>
 *   <li>Code-lens results are cached by document version.</li>
 *   <li>After {@code shutdown} all endpoints return an error rather than run.</li>
 * </ul>
 */
final class UseTextDocumentService implements TextDocumentService {

    // Compile-time fallbacks. The live values come from {@link Settings}, which
    // loads them (and their bounds) from re-use-settings.schema.json; these must
    // stay equal to the schema defaults.
    static final long DEBOUNCE_MS = 250;
    static final long ANALYSIS_TIMEOUT_MS = 2000;
    static final int MAX_DOC_BYTES = 1_048_576;

    /**
     * The validated settings (task L5b). Read at use-time so a
     * {@code didChangeConfiguration} applies without a restart. Never null.
     */
    private final Settings settings;

    private final ExecutorService workers =
            Executors.newFixedThreadPool(Math.max(2, Runtime.getRuntime().availableProcessors() / 2),
                    daemon("use-lsp-analysis"));
    private final ScheduledExecutorService scheduler =
            Executors.newSingleThreadScheduledExecutor(daemon("use-lsp-debounce"));

    /** Open documents, by URI. */
    private final Map<String, Doc> docs = new ConcurrentHashMap<>();

    /** Latest static (L1/L2) diagnostics per URI, so the live layer can merge over them. */
    private final Map<String, List<Diagnostic>> staticDiags = new ConcurrentHashMap<>();
    /** Latest live (L3) diagnostics per URI. */
    private final Map<String, List<Diagnostic>> liveDiags = new ConcurrentHashMap<>();

    private volatile UseLanguageClient client;
    private volatile boolean shutdown = false;

    /** Workspace roots captured at {@code initialize} (possibly empty). */
    private volatile List<Path> workspaceRoots = List.of();

    /** The live invariant-diagnostics engine (task L3). */
    private final LiveRunner live;

    /** The N5 observer feed (off unless observer.enabled); started at initialize. */
    private final ObserverFeed observers;

    /** Last-good model snapshots per {@code .use} URI (task L4). */
    private final ModelSnapshot.Cache snapshots = new ModelSnapshot.Cache();

    /** Construct with the shared, validated {@link Settings} (task L5b). */
    UseTextDocumentService(Settings settings) {
        this.settings = settings;
        this.live = new LiveRunner(new LiveHostAdapter(), settings);
        this.observers = new ObserverFeed(settings, this::observerLog);
    }

    /** Start the observer feed if enabled, and mirror its events as LSP notifications. */
    void startObservers() {
        observers.setLspSink(this::observerNotify);
        observers.maybeStart();
    }

    void reconfigureObservers() { observers.reconfigure(); }
    int observerPort() { return observers.boundPort(); }

    private void observerLog(String message) {
        UseLanguageClient c = client;
        if (c != null) {
            c.logMessage(new org.eclipse.lsp4j.MessageParams(
                    org.eclipse.lsp4j.MessageType.Info, "re-use observer: " + message));
        }
    }

    private void observerNotify(String envelopeJson) {
        UseLanguageClient c = client;
        if (c != null) {
            c.observerEvent(com.google.gson.JsonParser.parseString(envelopeJson));
        }
    }

    /** One open document and the state needed to bound and cache its analysis. */
    private static final class Doc {
        final String uri;
        final Analyzer.Kind kind;
        volatile String text;
        volatile int version;
        /** The version whose code lenses are cached (or -1). */
        volatile int cachedVersion = -1;
        volatile List<CodeLens> cachedLenses = List.of();
        /** The currently scheduled debounce task, if any. */
        volatile ScheduledFuture<?> debounce;
        /** The currently running analysis future, if any. */
        volatile Future<?> running;

        Doc(String uri, Analyzer.Kind kind, String text, int version) {
            this.uri = uri;
            this.kind = kind;
            this.text = text;
            this.version = version;
        }
    }

    void connect(UseLanguageClient client) {
        this.client = client;
    }

    void setWorkspaceRoots(List<Path> roots) {
        this.workspaceRoots = roots == null ? List.of() : List.copyOf(roots);
    }

    void setShutdown() {
        this.shutdown = true;
    }

    void stop() {
        workers.shutdownNow();
        scheduler.shutdownNow();
        live.stop();
        observers.stop();
    }

    /** Run the live check for a saved document (used by the {@code use.runScript} command). */
    void runLive(String uri) {
        Doc doc = docs.get(uri);
        if (doc != null) {
            live.runSaved(uri, doc.text);
        }
    }

    // ---- text sync -----------------------------------------------------------

    @Override
    public void didOpen(DidOpenTextDocumentParams params) {
        if (shutdown) {
            return;
        }
        var td = params.getTextDocument();
        Analyzer.Kind kind = Analyzer.kindForUri(td.getUri());
        Doc doc = new Doc(td.getUri(), kind, td.getText(), td.getVersion());
        docs.put(td.getUri(), doc);
        scheduleNow(doc); // open analyses immediately (no debounce)
    }

    @Override
    public void didChange(DidChangeTextDocumentParams params) {
        if (shutdown) {
            return;
        }
        String uri = params.getTextDocument().getUri();
        Doc doc = docs.get(uri);
        if (doc == null) {
            return;
        }
        // Full text sync: the single change event carries the whole document.
        List<? extends org.eclipse.lsp4j.TextDocumentContentChangeEvent> changes =
                params.getContentChanges();
        if (!changes.isEmpty()) {
            doc.text = changes.get(changes.size() - 1).getText();
        }
        Integer v = params.getTextDocument().getVersion();
        if (v != null) {
            doc.version = v;
        } else {
            doc.version++;
        }
        // A newer version cancels the older analysis.
        cancel(doc);
        // Staleness (task L3): an edit moves positions, so drop this document's
        // live diagnostics now. This must NEVER trigger a live run.
        live.dropLive(uri);
        // Debounce: schedule analysis settings.analysisDebounceMs() from now; a
        // further change before then replaces this task.
        final int scheduledVersion = doc.version;
        doc.debounce = scheduler.schedule(() -> {
            if (doc.version == scheduledVersion) {
                scheduleNow(doc);
            }
        }, settings.analysisDebounceMs(), TimeUnit.MILLISECONDS);
    }

    @Override
    public void didClose(DidCloseTextDocumentParams params) {
        String uri = params.getTextDocument().getUri();
        Doc doc = docs.remove(uri);
        if (doc != null) {
            cancel(doc);
        }
        // Drop any live diagnostics (and those of scripts attached to a closed
        // model) before clearing, then clear all diagnostics for this document.
        live.dropLive(uri);
        ModelIndex.forget(uri);
        staticDiags.remove(uri);
        liveDiags.remove(uri);
        snapshots.drop(uri);
        publish(uri, List.of());
    }

    @Override
    public void didSave(DidSaveTextDocumentParams params) {
        if (shutdown) {
            return;
        }
        String uri = params.getTextDocument().getUri();
        Doc doc = docs.get(uri);
        if (doc == null) {
            return;
        }
        // Prefer the text the client sent with the save; fall back to the
        // full-sync text we already hold.
        String savedText = params.getText() != null ? params.getText() : doc.text;
        doc.text = savedText;
        // The live run happens ONLY here (and on the use.runScript command).
        // The live.onSave setting (task L5b) gates the save path only; the
        // explicit use.runScript command still runs regardless.
        if (settings.liveOnSave()) {
            live.runSaved(uri, savedText);
        }
    }

    // ---- code lens -----------------------------------------------------------

    @Override
    public CompletableFuture<List<? extends CodeLens>> codeLens(CodeLensParams params) {
        if (shutdown) {
            return failed("server is shut down");
        }
        String uri = params.getTextDocument().getUri();
        Doc doc = docs.get(uri);
        if (doc == null) {
            return CompletableFuture.completedFuture(List.of());
        }
        // Serve from cache when the version matches; otherwise compute on a
        // worker (never on this request thread).
        if (doc.cachedVersion == doc.version) {
            return CompletableFuture.completedFuture(doc.cachedLenses);
        }
        return CompletableFuture.supplyAsync(() -> {
            if (oversize(doc)) {
                return List.<CodeLens>of();
            }
            Analyzer.Result res = Analyzer.analyze(doc.kind, doc.text);
            doc.cachedLenses = res.lenses();
            doc.cachedVersion = doc.version;
            return res.lenses();
        }, workers);
    }

    // ---- completion (task L4) ------------------------------------------------

    @Override
    public CompletableFuture<Either<List<CompletionItem>, CompletionList>> completion(
            CompletionParams params) {
        if (shutdown) {
            return failed("server is shut down");
        }
        String uri = params.getTextDocument().getUri();
        Doc doc = docs.get(uri);
        if (doc == null) {
            return CompletableFuture.completedFuture(Either.forLeft(List.of()));
        }
        final org.eclipse.lsp4j.Position pos = params.getPosition();
        return CompletableFuture.supplyAsync(() -> {
            if (oversize(doc)) {
                return Either.forLeft(List.<CompletionItem>of());
            }
            ModelSnapshot snap = snapshotFor(doc);
            List<CompletionItem> items = CompletionProvider.complete(doc.kind, doc.text, pos, snap);
            return Either.forLeft(items);
        }, workers);
    }

    // ---- code action (task L4) -----------------------------------------------

    @Override
    public CompletableFuture<List<Either<Command, CodeAction>>> codeAction(CodeActionParams params) {
        if (shutdown) {
            return failed("server is shut down");
        }
        String uri = params.getTextDocument().getUri();
        Doc doc = docs.get(uri);
        if (doc == null) {
            return CompletableFuture.completedFuture(List.of());
        }
        final org.eclipse.lsp4j.Range range = params.getRange();
        return CompletableFuture.supplyAsync(() -> {
            if (oversize(doc)) {
                return List.<Either<Command, CodeAction>>of();
            }
            if (doc.kind == Analyzer.Kind.MODEL) {
                ModelSnapshot snap = snapshots.forModelUri(doc.uri);
                List<Either<Command, CodeAction>> actions = new ArrayList<>(
                        CodeActionProvider.forModel(doc.uri, doc.text, range, snap));
                // A fresh, cache-free index: the refactorings' offsets must be of this very text.
                actions.addAll(RefactorActions.forModel(
                        doc.uri, doc.text, range, ModelIndex.of(doc.text, null)));
                return actions;
            }
            if (doc.kind == Analyzer.Kind.SCRIPT) {
                ModelSnapshot snap = ModelSnapshot.forSoil(
                        doc.uri, doc.text, workspaceRoots, settings.analysisMaxDocumentBytes());
                Path modelPath = ModelSnapshot.resolveAttachedModel(
                        doc.uri, doc.text, workspaceRoots);
                java.util.Set<String> violated = live.violatedInvariants(modelPath);
                return CodeActionProvider.forScript(doc.uri, doc.text, snap, violated);
            }
            return List.<Either<Command, CodeAction>>of();
        }, workers);
    }

    // ---- pull diagnostics (task N4, N4b: PullDiagnostics) --------------------

    @Override
    public CompletableFuture<org.eclipse.lsp4j.DocumentDiagnosticReport> diagnostic(
            org.eclipse.lsp4j.DocumentDiagnosticParams params) {
        if (shutdown) {
            return failed("server is shut down");
        }
        return CompletableFuture.supplyAsync(() -> pull.document(params), workers);
    }

    /** A {@code workspace/diagnostic} report (task N4; see {@link PullDiagnostics#workspace}). */
    org.eclipse.lsp4j.WorkspaceDiagnosticReport workspaceDiagnostics() {
        return pull.workspace();
    }

    private final PullDiagnostics pull = new PullDiagnostics(new PullDiagnostics.Source() {
        @Override
        public Map<String, String> openTexts() {
            Map<String, String> open = new java.util.HashMap<>();
            docs.forEach((u, d) -> open.put(u, d.text));
            return open;
        }

        @Override
        public List<Diagnostic> live(String uri) {
            return liveDiags.get(uri);
        }

        @Override
        public void storeStatic(String uri, List<Diagnostic> diags) {
            staticDiags.put(uri, diags);
        }

        @Override
        public List<Path> roots() {
            return workspaceRoots;
        }

        @Override
        public long maxBytes() {
            return settings.analysisMaxDocumentBytes();
        }
    });

    /**
     * The model snapshot that applies to a document: for a {@code .use} it is the
     * last-good cache entry; for a {@code .soil} it is a fresh compile of its
     * attached model (bounded, within the roots).
     */
    private ModelSnapshot snapshotFor(Doc doc) {
        if (doc.kind == Analyzer.Kind.MODEL) {
            // Ensure the cache is primed even before a didChange has run analysis.
            ModelSnapshot s = snapshots.forModelUri(doc.uri);
            if (s == null) {
                snapshots.updateFromModelText(doc.uri, doc.text);
                s = snapshots.forModelUri(doc.uri);
            }
            return s;
        }
        if (doc.kind == Analyzer.Kind.SCRIPT) {
            return ModelSnapshot.forSoil(
                    doc.uri, doc.text, workspaceRoots, settings.analysisMaxDocumentBytes());
        }
        return null;
    }

    // ---- document symbols / definition / hover (task L2) ---------------------

    @Override
    public CompletableFuture<List<Either<SymbolInformation, DocumentSymbol>>> documentSymbol(
            DocumentSymbolParams params) {
        if (shutdown) {
            return failed("server is shut down");
        }
        String uri = params.getTextDocument().getUri();
        Doc doc = docs.get(uri);
        if (doc == null) {
            return CompletableFuture.completedFuture(List.of());
        }
        return CompletableFuture.supplyAsync(() -> {
            List<Either<SymbolInformation, DocumentSymbol>> out = new ArrayList<>();
            if (oversize(doc)) {
                return out;
            }
            try {
                PositionMapper pm = new PositionMapper(doc.text);
                List<DocumentSymbol> symbols;
                if (doc.kind == Analyzer.Kind.MODEL) {
                    symbols = OutlineProvider.forModel(ModelIndex.of(doc.text, uri), pm);
                } else if (doc.kind == Analyzer.Kind.SCRIPT) {
                    symbols = OutlineProvider.forScript(SoilIndex.of(doc.text), pm);
                } else {
                    symbols = List.of();
                }
                for (DocumentSymbol s : symbols) {
                    out.add(Either.forRight(s));
                }
            } catch (Throwable t) {
                return new ArrayList<Either<SymbolInformation, DocumentSymbol>>();
            }
            return out;
        }, workers);
    }

    @Override
    public CompletableFuture<Either<List<? extends Location>, List<? extends LocationLink>>> definition(
            DefinitionParams params) {
        if (shutdown) {
            return failed("server is shut down");
        }
        String uri = params.getTextDocument().getUri();
        Doc doc = docs.get(uri);
        Position pos = params.getPosition();
        if (doc == null || pos == null) {
            return CompletableFuture.completedFuture(Either.forLeft(List.of()));
        }
        return CompletableFuture.supplyAsync(() -> {
            List<Location> locs = new ArrayList<>();
            try {
                if (!oversize(doc)) {
                    PositionMapper pm = new PositionMapper(doc.text);
                    if (doc.kind == Analyzer.Kind.MODEL) {
                        locs = DefinitionProvider.forModel(ModelIndex.of(doc.text, uri), uri, pm, pos);
                    } else if (doc.kind == Analyzer.Kind.SCRIPT) {
                        locs = DefinitionProvider.forScript(
                                SoilIndex.of(doc.text), uri, pm, pos, workspaceRoots);
                    }
                }
            } catch (Throwable t) {
                locs = new ArrayList<>();
            }
            return Either.<List<? extends Location>, List<? extends LocationLink>>forLeft(locs);
        }, workers);
    }

    @Override
    public CompletableFuture<Hover> hover(HoverParams params) {
        if (shutdown) {
            return failed("server is shut down");
        }
        String uri = params.getTextDocument().getUri();
        Doc doc = docs.get(uri);
        Position pos = params.getPosition();
        if (doc == null || pos == null) {
            return CompletableFuture.completedFuture(null);
        }
        return CompletableFuture.supplyAsync(() -> {
            if (oversize(doc)) {
                return null;
            }
            try {
                PositionMapper pm = new PositionMapper(doc.text);
                if (doc.kind == Analyzer.Kind.MODEL) {
                    return HoverProvider.forModel(ModelIndex.of(doc.text, uri), doc.text, pm, pos);
                }
                if (doc.kind == Analyzer.Kind.SCRIPT) {
                    return HoverProvider.forScript(SoilIndex.of(doc.text), pm, pos);
                }
            } catch (Throwable t) {
                return null;
            }
            return null;
        }, workers);
    }

    // ---- N1: class hierarchy ------------------------------------------------

    /** The index of a {@code .use} document, or null (unknown, not a model, oversize). */
    private ModelIndex modelIndexOf(String uri) {
        Doc doc = uri == null ? null : docs.get(uri);
        if (doc == null || doc.kind != Analyzer.Kind.MODEL || oversize(doc)) {
            return null;
        }
        return ModelIndex.of(doc.text, uri);
    }

    @Override
    public CompletableFuture<List<TypeHierarchyItem>> prepareTypeHierarchy(
            TypeHierarchyPrepareParams params) {
        if (shutdown) {
            return failed("server is shut down");
        }
        String uri = params.getTextDocument().getUri();
        Position pos = params.getPosition();
        return CompletableFuture.supplyAsync(() -> {
            try {
                ModelIndex index = modelIndexOf(uri);
                if (index == null || pos == null) {
                    return new ArrayList<TypeHierarchyItem>();
                }
                return HierarchyProvider.prepare(index, uri, new PositionMapper(docs.get(uri).text), pos);
            } catch (Throwable t) {
                return new ArrayList<TypeHierarchyItem>();
            }
        }, workers);
    }

    @Override
    public CompletableFuture<List<TypeHierarchyItem>> typeHierarchySupertypes(
            TypeHierarchySupertypesParams params) {
        if (shutdown) {
            return failed("server is shut down");
        }
        TypeHierarchyItem item = params.getItem();
        return CompletableFuture.supplyAsync(() -> {
            try {
                return HierarchyProvider.supertypes(
                        modelIndexOf(item == null ? null : item.getUri()), item);
            } catch (Throwable t) {
                return new ArrayList<TypeHierarchyItem>();
            }
        }, workers);
    }

    @Override
    public CompletableFuture<List<TypeHierarchyItem>> typeHierarchySubtypes(
            TypeHierarchySubtypesParams params) {
        if (shutdown) {
            return failed("server is shut down");
        }
        TypeHierarchyItem item = params.getItem();
        return CompletableFuture.supplyAsync(() -> {
            try {
                return HierarchyProvider.subtypes(
                        modelIndexOf(item == null ? null : item.getUri()), item);
            } catch (Throwable t) {
                return new ArrayList<TypeHierarchyItem>();
            }
        }, workers);
    }

    @Override
    public CompletableFuture<Either<List<? extends Location>, List<? extends LocationLink>>> implementation(
            ImplementationParams params) {
        if (shutdown) {
            return failed("server is shut down");
        }
        String uri = params.getTextDocument().getUri();
        Position pos = params.getPosition();
        return CompletableFuture.supplyAsync(() -> {
            List<Location> locs = new ArrayList<>();
            try {
                ModelIndex index = modelIndexOf(uri);
                if (index != null && pos != null) {
                    locs = HierarchyProvider.implementations(
                            index, uri, new PositionMapper(docs.get(uri).text), pos);
                }
            } catch (Throwable t) {
                locs = new ArrayList<>();
            }
            return Either.<List<? extends Location>, List<? extends LocationLink>>forLeft(locs);
        }, workers);
    }

    // ---- references, highlight, rename (task N2) -------------------------------

    /** The open documents as the references engine sees them (open text wins over disk). */
    private RefsWorld.Host openDocs() {
        Map<String, String> open = new java.util.HashMap<>();
        docs.forEach((u, d) -> open.put(u, d.text));
        return RefsWorld.hostOf(open);
    }

    /** The references world of a request on {@code doc}, or null (not a model or script, too big, no model). */
    private RefsWorld refsWorld(Doc doc) {
        if (doc == null || oversize(doc) || doc.kind == Analyzer.Kind.OTHER) {
            return null;
        }
        return RefsWorld.build(doc.uri, doc.text, doc.kind == Analyzer.Kind.MODEL, workspaceRoots,
                settings.analysisMaxDocumentBytes(), openDocs());
    }

    @Override
    public CompletableFuture<List<? extends Location>> references(ReferenceParams params) {
        if (shutdown) {
            return failed("server is shut down");
        }
        Doc doc = docs.get(params.getTextDocument().getUri());
        boolean decl = params.getContext() == null || params.getContext().isIncludeDeclaration();
        return CompletableFuture.supplyAsync(() -> {
            try {
                return RefsProvider.references(refsWorld(doc), doc.uri, params.getPosition(), decl);
            } catch (Throwable t) {
                return new ArrayList<Location>();
            }
        }, workers);
    }

    @Override
    public CompletableFuture<List<? extends DocumentHighlight>> documentHighlight(
            DocumentHighlightParams params) {
        if (shutdown) {
            return failed("server is shut down");
        }
        Doc doc = docs.get(params.getTextDocument().getUri());
        return CompletableFuture.supplyAsync(() -> {
            try {
                return RefsProvider.highlights(refsWorld(doc), doc.uri, params.getPosition());
            } catch (Throwable t) {
                return new ArrayList<DocumentHighlight>();
            }
        }, workers);
    }

    @Override
    public CompletableFuture<Either3<Range, PrepareRenameResult, PrepareRenameDefaultBehavior>>
            prepareRename(PrepareRenameParams params) {
        if (shutdown) {
            return failed("server is shut down");
        }
        Doc doc = docs.get(params.getTextDocument().getUri());
        return CompletableFuture.supplyAsync(() -> {
            try {
                Range r = RefsProvider.prepareRename(refsWorld(doc), doc.uri, params.getPosition());
                return r == null ? null : Either3.<Range, PrepareRenameResult,
                        PrepareRenameDefaultBehavior>forFirst(r);
            } catch (Throwable t) {
                return null;
            }
        }, workers);
    }

    @Override
    public CompletableFuture<WorkspaceEdit> rename(RenameParams params) {
        if (shutdown) {
            return failed("server is shut down");
        }
        Doc doc = docs.get(params.getTextDocument().getUri());
        return CompletableFuture.supplyAsync(() -> {
            String reason;
            try {
                RefsWorld w = refsWorld(doc);
                if (w == null) {
                    reason = "no model is attached to this document";
                } else {
                    return RefsProvider.rename(w, doc.uri, params.getPosition(), params.getNewName());
                }
            } catch (Rename.Refused r) {
                reason = r.getMessage();
            } catch (Throwable t) {
                reason = "rename failed: " + t;
            }
            throw new org.eclipse.lsp4j.jsonrpc.ResponseErrorException(
                    new org.eclipse.lsp4j.jsonrpc.messages.ResponseError(
                            org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode.RequestFailed,
                            reason, null));
        }, workers);
    }

    // ---- N3: call hierarchy and workspace symbols (logic in CallsProvider, WorkspaceSymbols) ----

    private final N3Navigation n3 = new N3Navigation(workers, this::worldOf);

    private RefsWorld worldOf(String uri) {
        Doc d = docs.get(uri);
        return d != null ? refsWorld(d) : RefsWorld.fromUri(uri, workspaceRoots,
                settings.analysisMaxDocumentBytes(), openDocs());
    }

    @Override
    public CompletableFuture<List<org.eclipse.lsp4j.CallHierarchyItem>> prepareCallHierarchy(
            org.eclipse.lsp4j.CallHierarchyPrepareParams p) {
        return n3.prepare(p);
    }

    @Override
    public CompletableFuture<List<org.eclipse.lsp4j.CallHierarchyIncomingCall>> callHierarchyIncomingCalls(
            org.eclipse.lsp4j.CallHierarchyIncomingCallsParams p) {
        return n3.incoming(p);
    }

    @Override
    public CompletableFuture<List<org.eclipse.lsp4j.CallHierarchyOutgoingCall>> callHierarchyOutgoingCalls(
            org.eclipse.lsp4j.CallHierarchyOutgoingCallsParams p) {
        return n3.outgoing(p);
    }

    /** {@code workspace/symbol} over the roots and the open documents. */
    List<org.eclipse.lsp4j.SymbolInformation> workspaceSymbols(String query) {
        Map<String, String> open = new java.util.HashMap<>();
        docs.forEach((u, d) -> open.put(u, d.text));
        return WorkspaceSymbols.search(query, workspaceRoots, open, settings.analysisMaxDocumentBytes(), client);
    }

    // ---- analysis plumbing ---------------------------------------------------

    /** Cancel any pending debounce and running analysis for a document. */
    private void cancel(Doc doc) {
        ScheduledFuture<?> d = doc.debounce;
        if (d != null) {
            d.cancel(false);
        }
        Future<?> run = doc.running;
        if (run != null) {
            run.cancel(true);
        }
    }

    /** Submit analysis of the current document text to the worker pool now. */
    private void scheduleNow(Doc doc) {
        final int analyzedVersion = doc.version;
        doc.running = workers.submit(() -> runAnalysis(doc, analyzedVersion));
    }

    private void runAnalysis(Doc doc, int analyzedVersion) {
        // Skip if a newer version has already superseded this one.
        if (doc.version != analyzedVersion || shutdown) {
            return;
        }
        if (oversize(doc)) {
            publishVersioned(doc, analyzedVersion,
                    List.of(PullDiagnostics.oversizeInfo(doc.text, settings.analysisMaxDocumentBytes())));
            return;
        }

        // Run the analysis under a time budget on a separate single task so we
        // can abandon it if it overruns.
        Future<Analyzer.Result> task = workers.submit(() -> Analyzer.analyze(doc.kind, doc.text));
        Analyzer.Result res;
        long timeoutMs = settings.analysisTimeoutMs();
        try {
            res = task.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException te) {
            task.cancel(true);
            Diagnostic hint = new Diagnostic(line1(doc),
                    "analysis exceeded " + timeoutMs + " ms and was cancelled");
            hint.setSeverity(DiagnosticSeverity.Hint);
            hint.setSource("use-lsp");
            publishVersioned(doc, analyzedVersion, List.of(hint));
            return;
        } catch (Exception e) {
            return; // interrupted/cancelled by a newer version: drop silently
        }

        doc.cachedLenses = res.lenses();
        doc.cachedVersion = analyzedVersion;
        // L4: keep the last good model snapshot for .use documents (used by
        // completion and code actions; kept across edits that break compilation).
        if (doc.kind == Analyzer.Kind.MODEL) {
            snapshots.updateFromModelText(doc.uri, doc.text);
        }
        publishVersioned(doc, analyzedVersion, res.diagnostics());
    }

    /** Publish only if this is still the current version of the document. */
    private void publishVersioned(Doc doc, int analyzedVersion, List<Diagnostic> diags) {
        if (doc.version == analyzedVersion && !shutdown && docs.containsKey(doc.uri)) {
            publish(doc.uri, diags);
        }
    }

    /** Store a document's static (L1/L2) diagnostics and publish them merged with any live ones. */
    private void publish(String uri, List<Diagnostic> diags) {
        staticDiags.put(uri, List.copyOf(diags));
        publishMerged(uri);
    }

    /** Publish the union of a URI's static and live diagnostics (live after static). */
    private void publishMerged(String uri) {
        UseLanguageClient c = client;
        if (c == null) {
            return;
        }
        List<Diagnostic> merged = new ArrayList<>();
        List<Diagnostic> st = staticDiags.get(uri);
        if (st != null) {
            merged.addAll(st);
        }
        List<Diagnostic> lv = liveDiags.get(uri);
        if (lv != null) {
            merged.addAll(lv);
        }
        c.publishDiagnostics(new PublishDiagnosticsParams(uri, merged));
    }

    /** Bridges the {@link LiveRunner} to this document service's publish/track state. */
    private final class LiveHostAdapter implements LiveRunner.LiveHost {
        @Override
        public void publishLive(String uri, List<Diagnostic> liveDiagnostics) {
            liveDiags.put(uri, List.copyOf(liveDiagnostics));
            publishMerged(uri);
        }

        @Override
        public void clearLive(String uri) {
            List<Diagnostic> prev = liveDiags.remove(uri);
            // Only republish when there were live diagnostics to drop; otherwise
            // an edit on a never-run document would defeat the static debounce.
            if (prev != null && !prev.isEmpty()) {
                publishMerged(uri);
            }
        }

        @Override
        public void sendStatus(LiveStatus status) {
            UseLanguageClient c = client;
            if (c != null) {
                c.liveStatus(status);
            }
        }

        @Override
        public void observeRun(String uri, String modelName, String modelHash,
                Map<String, Object> stateDoc, Map<String, Object> invariantsDoc,
                Map<String, Object> eventsDoc, LiveStatus status) {
            observers.onLiveRun(uri, modelName, modelHash, stateDoc, invariantsDoc,
                    ObserverFeed.transitionsFromEvents(eventsDoc), status);
        }

        @Override public boolean observerActive() { return observers.isRunning(); }
        @Override public List<Path> workspaceRoots() { return workspaceRoots; }
        @Override public String openText(String uri) { Doc d = docs.get(uri); return d == null ? null : d.text; }
        @Override public List<String> openSoilUris() {
            return docs.values().stream().filter(d -> d.kind == Analyzer.Kind.SCRIPT).map(d -> d.uri).toList();
        }
    }

    private boolean oversize(Doc doc) {
        return byteLen(doc.text) > settings.analysisMaxDocumentBytes();
    }

    private static int byteLen(String s) {
        return s == null ? 0 : s.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
    }

    private static Range line1(Doc doc) {
        return new PositionMapper(doc.text).fullLine(0);
    }

    private static <T> CompletableFuture<T> failed(String message) {
        CompletableFuture<T> f = new CompletableFuture<>();
        f.completeExceptionally(new org.eclipse.lsp4j.jsonrpc.ResponseErrorException(
                new org.eclipse.lsp4j.jsonrpc.messages.ResponseError(
                        org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode.InvalidRequest,
                        message, null)));
        return f;
    }

    private static java.util.concurrent.ThreadFactory daemon(String name) {
        AtomicBoolean first = new AtomicBoolean(true);
        return r -> {
            Thread t = new Thread(r, first.getAndSet(false) ? name : name + "-" + System.nanoTime());
            t.setDaemon(true);
            return t;
        };
    }
}
