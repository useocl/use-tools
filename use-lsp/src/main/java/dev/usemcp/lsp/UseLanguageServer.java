package dev.usemcp.lsp;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import org.eclipse.lsp4j.CodeLensOptions;
import org.eclipse.lsp4j.ExecuteCommandOptions;
import org.eclipse.lsp4j.InitializeParams;
import org.eclipse.lsp4j.InitializeResult;
import org.eclipse.lsp4j.ServerCapabilities;
import org.eclipse.lsp4j.TextDocumentSyncKind;
import org.eclipse.lsp4j.WorkspaceFolder;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.eclipse.lsp4j.services.LanguageClient;
import org.eclipse.lsp4j.services.LanguageClientAware;
import org.eclipse.lsp4j.services.LanguageServer;
import org.eclipse.lsp4j.services.TextDocumentService;
import org.eclipse.lsp4j.services.WorkspaceService;

/**
 * The USE language server. Capabilities: full text sync, pushed
 * {@code publishDiagnostics}, {@code codeLens}, and the {@code use.runScript}
 * execute-command (task L3). Live invariant diagnostics (the {@code use-live}
 * source and the {@code use/liveStatus} notification) run on save and on command,
 * never on edit; see {@link UseTextDocumentService} and {@link LiveRunner}.
 */
public final class UseLanguageServer implements LanguageServer, LanguageClientAware {

    /** The custom command that runs the live check for a saved script URI. */
    static final String RUN_SCRIPT_COMMAND = "use.runScript";

    /** The validated, schema-backed settings shared across the server (task L5b). */
    private final Settings settings = new Settings();

    private final UseTextDocumentService textDocuments = new UseTextDocumentService(settings);
    private final UseWorkspaceService workspace = new UseWorkspaceService(textDocuments, settings);

    private volatile boolean initialized = false;
    private volatile boolean shutdown = false;

    /** The connected client, used for {@code window/logMessage} warnings. */
    private volatile LanguageClient languageClient;

    @Override
    public CompletableFuture<InitializeResult> initialize(InitializeParams params) {
        textDocuments.setWorkspaceRoots(workspaceRoots(params));
        // Route out-of-range warnings to the client as window/logMessage once a
        // client is connected; applied immediately to initializationOptions.
        settings.setWarn(this::logWarning);
        if (params != null && params.getInitializationOptions() != null) {
            settings.apply(params.getInitializationOptions());
        }
        // N5: start the observer feed now (after settings) if it is enabled, so
        // the bound port can be reported in the capabilities below.
        textDocuments.startObservers();
        ServerCapabilities caps = new ServerCapabilities();
        caps.setTextDocumentSync(TextDocumentSyncKind.Full);
        caps.setCodeLensProvider(new CodeLensOptions(false));
        // Task L2: outline, definition and hover.
        caps.setDocumentSymbolProvider(true);
        caps.setDefinitionProvider(true);
        caps.setHoverProvider(true);
        // N1: class hierarchy.
        caps.setTypeHierarchyProvider(true);
        caps.setImplementationProvider(true);
        // N2: references, document highlight, rename (with prepareRename).
        caps.setReferencesProvider(true);
        caps.setDocumentHighlightProvider(true);
        org.eclipse.lsp4j.RenameOptions rename = new org.eclipse.lsp4j.RenameOptions();
        rename.setPrepareProvider(true);
        caps.setRenameProvider(Either.forRight(rename));
        // N3: workspace symbols and call hierarchy.
        caps.setWorkspaceSymbolProvider(true);
        caps.setCallHierarchyProvider(true);
        caps.setExecuteCommandProvider(new ExecuteCommandOptions(List.of(RUN_SCRIPT_COMMAND)));
        // L4: completion with trigger characters, and the one code action (kinds
        // quickfix + source). Both delegate to UseTextDocumentService.
        org.eclipse.lsp4j.CompletionOptions completion = new org.eclipse.lsp4j.CompletionOptions();
        completion.setTriggerCharacters(List.of(".", "#", ":"));
        caps.setCompletionProvider(completion);
        caps.setCodeActionProvider(new org.eclipse.lsp4j.CodeActionOptions(List.of(
                org.eclipse.lsp4j.CodeActionKind.QuickFix,
                org.eclipse.lsp4j.CodeActionKind.Source,
                org.eclipse.lsp4j.CodeActionKind.RefactorRewrite)));
        // N4: pull diagnostics. interFileDependencies is true because a script's
        // live diagnostics depend on its attached model; workspaceDiagnostics lets
        // a client pull every open document at once. The server source id matches
        // the pushed diagnostics so a client can de-duplicate.
        org.eclipse.lsp4j.DiagnosticRegistrationOptions diag =
                new org.eclipse.lsp4j.DiagnosticRegistrationOptions(true, true);
        diag.setIdentifier("use-lsp");
        caps.setDiagnosticProvider(diag);
        // N5: advertise the optional custom notifications (and, when enabled, the
        // observer feed) under "experimental". Clients that do not know these keys
        // ignore them; the feed itself stays off unless observer.enabled is set.
        caps.setExperimental(experimentalCapabilities());
        initialized = true;
        return CompletableFuture.completedFuture(new InitializeResult(caps));
    }

    /**
     * The {@code experimental} server-capabilities map (N5): the names of the
     * custom {@code use/*} notifications the server may push, plus an
     * {@code observerFeed} object describing the loopback WebSocket when the feed
     * is enabled (so a display plugin can discover its port without guessing).
     */
    private java.util.Map<String, Object> experimentalCapabilities() {
        java.util.Map<String, Object> exp = new java.util.LinkedHashMap<>();
        exp.put("useCustomNotifications", List.of("use/liveStatus", "use/observerEvent"));
        if (settings.observerEnabled() && textDocuments.observerPort() > 0) {
            java.util.Map<String, Object> feed = new java.util.LinkedHashMap<>();
            feed.put("enabled", true);
            feed.put("transport", "websocket");
            feed.put("address", "127.0.0.1");
            feed.put("port", textDocuments.observerPort());
            feed.put("protocolVersion", ObserverEvent.VERSION);
            exp.put("observerFeed", feed);
        }
        return exp;
    }

    /** Send a {@code window/logMessage} warning (no-op until a client connects). */
    private void logWarning(String message) {
        LanguageClient c = languageClient;
        if (c != null) {
            c.logMessage(new org.eclipse.lsp4j.MessageParams(
                    org.eclipse.lsp4j.MessageType.Warning, "re-use settings: " + message));
        }
    }

    /** Workspace roots from {@code workspaceFolders} (preferred) or the legacy {@code rootUri}. */
    private static List<Path> workspaceRoots(InitializeParams params) {
        List<Path> roots = new ArrayList<>();
        if (params == null) {
            return roots;
        }
        List<WorkspaceFolder> folders = params.getWorkspaceFolders();
        if (folders != null) {
            for (WorkspaceFolder f : folders) {
                Path p = uriToPath(f.getUri());
                if (p != null) {
                    roots.add(p);
                }
            }
        }
        if (roots.isEmpty() && params.getRootUri() != null) {
            Path p = uriToPath(params.getRootUri());
            if (p != null) {
                roots.add(p);
            }
        }
        return roots;
    }

    private static Path uriToPath(String uri) {
        try {
            if (uri == null) {
                return null;
            }
            return uri.startsWith("file:") ? Paths.get(java.net.URI.create(uri)) : Paths.get(uri);
        } catch (RuntimeException e) {
            return null;
        }
    }

    @Override
    public CompletableFuture<Object> shutdown() {
        shutdown = true;
        textDocuments.setShutdown();
        return CompletableFuture.completedFuture(null);
    }

    /**
     * Release the server's worker threads and live-run state without exiting the
     * process. {@link #exit()} does this and then exits; embedders and tests that
     * run a server inside a longer-lived JVM call this instead.
     */
    void dispose() {
        shutdown = true;
        textDocuments.setShutdown();
        textDocuments.stop();
    }

    @Override
    public void exit() {
        textDocuments.stop();
        // LSP convention: exit 0 if shutdown was requested first, else 1. This
        // also guarantees the process terminates even if a launcher thread is
        // still alive (e.g. after an EOF on a truncated frame).
        System.exit(shutdown ? 0 : 1);
    }

    @Override
    public TextDocumentService getTextDocumentService() {
        return textDocuments;
    }

    @Override
    public WorkspaceService getWorkspaceService() {
        return workspace;
    }

    @Override
    public void connect(LanguageClient client) {
        this.languageClient = client;
        // The launcher's remote proxy implements UseLanguageClient (it declares
        // the custom use/liveStatus notification); this cast is always safe.
        textDocuments.connect((UseLanguageClient) client);
    }

    boolean isShutdown() {
        return shutdown;
    }

    boolean isInitialized() {
        return initialized;
    }
}
