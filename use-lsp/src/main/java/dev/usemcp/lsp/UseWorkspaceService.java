package dev.usemcp.lsp;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import org.eclipse.lsp4j.DidChangeConfigurationParams;
import org.eclipse.lsp4j.DidChangeWatchedFilesParams;
import org.eclipse.lsp4j.ExecuteCommandParams;
import org.eclipse.lsp4j.SymbolInformation;
import org.eclipse.lsp4j.WorkspaceSymbol;
import org.eclipse.lsp4j.WorkspaceSymbolParams;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.eclipse.lsp4j.services.WorkspaceService;

import com.google.gson.JsonPrimitive;

/**
 * Workspace service: accepts (and ignores) configuration and watched-file
 * notifications, and implements the {@code use.runScript} execute-command
 * (task L3), which runs the live invariant check for a saved {@code .soil}
 * document URI, exactly as a {@code didSave} would.
 */
final class UseWorkspaceService implements WorkspaceService {

    private final UseTextDocumentService textDocuments;
    private final Settings settings;

    UseWorkspaceService(UseTextDocumentService textDocuments, Settings settings) {
        this.textDocuments = textDocuments;
        this.settings = settings;
    }

    @Override
    public void didChangeConfiguration(DidChangeConfigurationParams params) {
        // Apply the re-use section without a restart (task L5b). The payload's
        // shape varies by client; applyDidChangeConfiguration handles both the
        // bare settings object and one wrapped in a "re-use" property.
        if (params != null && params.getSettings() != null) {
            settings.applyDidChangeConfiguration(params.getSettings());
            textDocuments.reconfigureObservers();
        }
    }

    @Override
    public CompletableFuture<Either<List<? extends SymbolInformation>, List<? extends WorkspaceSymbol>>>
            symbol(WorkspaceSymbolParams params) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return Either.<List<? extends SymbolInformation>, List<? extends WorkspaceSymbol>>forLeft(
                        textDocuments.workspaceSymbols(params.getQuery()));
            } catch (Throwable t) {
                return Either.<List<? extends SymbolInformation>, List<? extends WorkspaceSymbol>>forLeft(
                        List.of());
            }
        });
    }

    @Override
    public void didChangeWatchedFiles(DidChangeWatchedFilesParams params) {
        // no-op
    }

    @Override
    public CompletableFuture<org.eclipse.lsp4j.WorkspaceDiagnosticReport> diagnostic(
            org.eclipse.lsp4j.WorkspaceDiagnosticParams params) {
        // Pull diagnostics for every open document (task N4). Reuses the same
        // per-URI static/live layers the pushed stream publishes.
        return CompletableFuture.supplyAsync(() -> {
            try {
                return textDocuments.workspaceDiagnostics();
            } catch (Throwable t) {
                return new org.eclipse.lsp4j.WorkspaceDiagnosticReport(List.of());
            }
        });
    }

    @Override
    public CompletableFuture<Object> executeCommand(ExecuteCommandParams params) {
        if (params != null && UseLanguageServer.RUN_SCRIPT_COMMAND.equals(params.getCommand())) {
            String uri = firstStringArg(params.getArguments());
            if (uri != null) {
                textDocuments.runLive(uri);
            }
        }
        return CompletableFuture.completedFuture(null);
    }

    /**
     * The first command argument as a string. LSP4J delivers JSON command
     * arguments as Gson elements, so a plain string arrives as a
     * {@link JsonPrimitive}; a direct {@link String} is also accepted.
     */
    private static String firstStringArg(List<Object> args) {
        if (args == null || args.isEmpty()) {
            return null;
        }
        Object a = args.get(0);
        if (a instanceof String s) {
            return s;
        }
        if (a instanceof JsonPrimitive jp && jp.isString()) {
            return jp.getAsString();
        }
        return a == null ? null : String.valueOf(a);
    }
}
