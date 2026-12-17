package dev.usemcp.lsp;

import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;

import org.eclipse.lsp4j.InitializeParams;
import org.eclipse.lsp4j.MessageActionItem;
import org.eclipse.lsp4j.MessageParams;
import org.eclipse.lsp4j.PublishDiagnosticsParams;
import org.eclipse.lsp4j.ShowMessageRequestParams;
import org.eclipse.lsp4j.jsonrpc.Launcher;
import org.eclipse.lsp4j.services.LanguageServer;

/**
 * Launches a {@link UseLanguageServer} and a {@link UseLanguageClient} over a
 * pair of piped streams (client&rarr;server and server&rarr;client), as the task
 * requires. The client records every {@code publishDiagnostics} notification and
 * every {@code use/liveStatus} notification so tests can assert on counts and the
 * latest contents per URI.
 */
final class LspTestClient implements AutoCloseable, UseLanguageClient {

    /** All diagnostics notifications received, in arrival order. */
    final List<PublishDiagnosticsParams> received =
            java.util.Collections.synchronizedList(new ArrayList<>());

    /** Latest diagnostics per URI. */
    private final ConcurrentHashMap<String, PublishDiagnosticsParams> latest =
            new ConcurrentHashMap<>();

    /** All use/liveStatus notifications received, in arrival order. */
    final List<LiveStatus> liveStatuses =
            java.util.Collections.synchronizedList(new ArrayList<>());

    /** All use/observerEvent notifications received, in arrival order (N5). */
    final List<Object> observerEvents =
            java.util.Collections.synchronizedList(new ArrayList<>());

    final LanguageServer server;
    private final Future<Void> serverListening;
    private final Future<Void> clientListening;
    private final UseLanguageServer serverImpl;

    LspTestClient() throws Exception {
        // client writes -> clientToServer -> server reads
        PipedOutputStream clientOut = new PipedOutputStream();
        PipedInputStream serverIn = new PipedInputStream(clientOut, 1 << 20);
        // server writes -> serverToClient -> client reads
        PipedOutputStream serverOut = new PipedOutputStream();
        PipedInputStream clientIn = new PipedInputStream(serverOut, 1 << 20);

        this.serverImpl = new UseLanguageServer();
        Launcher<UseLanguageClient> serverLauncher = Launcher.createLauncher(
                serverImpl, UseLanguageClient.class, serverIn, serverOut);
        serverImpl.connect(serverLauncher.getRemoteProxy());
        this.serverListening = serverLauncher.startListening();

        Launcher<LanguageServer> clientLauncher = Launcher.createLauncher(
                this, LanguageServer.class, clientIn, clientOut);
        this.server = clientLauncher.getRemoteProxy();
        this.clientListening = clientLauncher.startListening();
    }

    void initialize() throws Exception {
        server.initialize(new InitializeParams()).get();
    }

    /** Initialize declaring the given directory as the single workspace root. */
    void initializeWithRoot(java.nio.file.Path root) throws Exception {
        InitializeParams p = new InitializeParams();
        p.setWorkspaceFolders(List.of(
                new org.eclipse.lsp4j.WorkspaceFolder(root.toUri().toString(), "root")));
        server.initialize(p).get();
    }

    /** Initialize with a workspace root and {@code initializationOptions} (task L5b). */
    void initializeWithRootAndOptions(java.nio.file.Path root, Object options) throws Exception {
        InitializeParams p = new InitializeParams();
        p.setWorkspaceFolders(List.of(
                new org.eclipse.lsp4j.WorkspaceFolder(root.toUri().toString(), "root")));
        p.setInitializationOptions(options);
        server.initialize(p).get();
    }

    PublishDiagnosticsParams latestFor(String uri) {
        return latest.get(uri);
    }

    int publishCountFor(String uri) {
        int n = 0;
        synchronized (received) {
            for (PublishDiagnosticsParams p : received) {
                if (p.getUri().equals(uri)) {
                    n++;
                }
            }
        }
        return n;
    }

    /** Wait until at least {@code n} notifications for {@code uri} have arrived. */
    PublishDiagnosticsParams awaitPublish(String uri, int n, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (publishCountFor(uri) >= n) {
                return latestFor(uri);
            }
            Thread.sleep(10);
        }
        return latestFor(uri);
    }

    // ---- use/liveStatus helpers ---------------------------------------------

    List<LiveStatus> liveStatusesFor(String uri) {
        List<LiveStatus> out = new ArrayList<>();
        synchronized (liveStatuses) {
            for (LiveStatus s : liveStatuses) {
                if (uri.equals(s.uri())) {
                    out.add(s);
                }
            }
        }
        return out;
    }

    int liveStatusCountFor(String uri) {
        return liveStatusesFor(uri).size();
    }

    /** Wait until at least {@code n} use/liveStatus notifications for {@code uri} have arrived. */
    List<LiveStatus> awaitLiveStatus(String uri, int n, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (liveStatusCountFor(uri) >= n) {
                return liveStatusesFor(uri);
            }
            Thread.sleep(10);
        }
        return liveStatusesFor(uri);
    }

    /** Wait for a terminal (done/cancelled/skipped) status for {@code uri}, or null. */
    LiveStatus awaitTerminalStatus(String uri, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            synchronized (liveStatuses) {
                for (LiveStatus s : liveStatuses) {
                    if (uri.equals(s.uri()) && !LiveStatus.RUNNING.equals(s.state())) {
                        return s;
                    }
                }
            }
            Thread.sleep(10);
        }
        return null;
    }

    @Override
    public void close() {
        // Stop the server's analysis and live-run pools; cancelling the listeners
        // alone leaves their threads (and every open document) alive for the JVM.
        serverImpl.dispose();
        serverListening.cancel(true);
        clientListening.cancel(true);
    }

    // ---- UseLanguageClient callbacks ----------------------------------------

    @Override
    public void liveStatus(LiveStatus params) {
        liveStatuses.add(params);
    }

    @Override
    public void observerEvent(Object params) {
        observerEvents.add(params);
    }

    @Override
    public void publishDiagnostics(PublishDiagnosticsParams diagnostics) {
        received.add(diagnostics);
        latest.put(diagnostics.getUri(), diagnostics);
    }

    @Override
    public void telemetryEvent(Object object) {
    }

    @Override
    public void showMessage(MessageParams messageParams) {
    }

    @Override
    public java.util.concurrent.CompletableFuture<MessageActionItem> showMessageRequest(
            ShowMessageRequestParams requestParams) {
        return java.util.concurrent.CompletableFuture.completedFuture(null);
    }

    @Override
    public void logMessage(MessageParams message) {
    }
}
