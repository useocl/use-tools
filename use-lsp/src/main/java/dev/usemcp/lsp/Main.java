package dev.usemcp.lsp;

import java.util.concurrent.Future;

import org.eclipse.lsp4j.jsonrpc.Launcher;

/**
 * Entry point for the USE language server. Speaks LSP over stdio (JSON-RPC
 * frames on {@code stdin}/{@code stdout}); all logging goes to {@code stderr}.
 *
 * <p>With {@code --version} (or {@code -v}) it prints the version to
 * {@code stdout} and exits 0 without starting the server. With
 * {@code --print-settings-schema} it prints the published settings JSON Schema
 * ({@code re-use-settings.schema.json}) to {@code stdout} and exits 0.
 */
public final class Main {

    /** Project version, kept in step with the other reactor modules. */
    public static final String VERSION = "0.0.1-SNAPSHOT";

    private Main() {
    }

    public static void main(String[] args) throws Exception {
        for (String a : args) {
            if (a.equals("--version") || a.equals("-v")) {
                System.out.println("use-lsp " + VERSION);
                return;
            }
            if (a.equals("--print-settings-schema")) {
                // Print the published settings schema verbatim and exit 0, so
                // clients and scripts can read it without starting the server.
                System.out.print(Settings.schemaText());
                System.out.flush();
                return;
            }
        }

        System.err.println("use-lsp " + VERSION + " starting on stdio");
        UseLanguageServer server = new UseLanguageServer();
        Launcher<UseLanguageClient> launcher = Launcher.createLauncher(
                server, UseLanguageClient.class, System.in, System.out);
        server.connect(launcher.getRemoteProxy());
        Future<Void> listening = launcher.startListening();
        // Block until the client closes the connection (EOF on stdin).
        listening.get();
        server.exit();
    }
}
