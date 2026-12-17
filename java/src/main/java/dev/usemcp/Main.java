package dev.usemcp;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapperSupplier;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;

import dev.usemcp.host.UseHost;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

/**
 * Entry point for the use-mcp server over stdio.
 *
 * <p>The server speaks MCP (JSON-RPC 2.0) exclusively on stdin/stdout. Nothing
 * may reach stdout except protocol frames; all diagnostics go to stderr.
 *
 * <p>Start-up: parse {@link Config} from the environment, create a single
 * {@link UseWorker} (confining all USE access to one thread), register the
 * {@link UseTools} specifications, then build the {@link McpSyncServer} with the
 * stdio transport. {@code main} returns once the server is built; the SDK's
 * non-daemon Reactor threads own stdin/stdout and keep the JVM alive until the
 * client closes stdin (EOF).
 */
public final class Main {

    public static final String SERVER_NAME = "use-mcp";
    public static final String SERVER_VERSION = Version.VALUE;

    private Main() {
    }

    public static void main(String[] args) {
        for (String arg : args) {
            if ("--version".equals(arg)) {
                System.out.println(SERVER_NAME + " " + SERVER_VERSION);
                System.out.flush();
                return;
            }
            if ("doctor".equals(arg)) {
                int code = doctor(Config.fromEnv());
                System.out.flush();
                System.exit(code);
            }
        }

        Config config = Config.fromEnv();
        System.err.println("use-mcp-java " + SERVER_VERSION
                + " starting; roots=" + config.roots()
                + " run_dir=" + config.runDir()
                + " timeout=" + config.timeout().toSeconds() + "s");

        Duration timeout = config.timeout();
        // The live-resource layer (J04) must be a delta listener on every host the
        // worker builds — including the FIRST host, built eagerly in the worker's
        // constructor, and any host rebuilt after a timeout. So create the live
        // layer first and have the factory consult it; bind its worker afterwards.
        LiveResources live = new LiveResources();
        // Every (re)built host carries the configured run deadline, so a host
        // rebuilt after a timeout still honours it, and is wired to the live layer.
        UseWorker worker = new UseWorker(() -> {
            UseHost h = new UseHost();
            h.setDeadline(timeout);
            h.addDeltaListener(live);
            return h;
        }, timeout);
        live.bindWorker(worker);

        Provenance provenance = new Provenance(config.runDir());

        UseTools tools = new UseTools(worker, config.roots(), provenance);
        tools.setPostCallHook(live::afterToolCall);

        McpJsonMapper jsonMapper = new JacksonMcpJsonMapperSupplier().get();
        StdioServerTransportProvider transport = new StdioServerTransportProvider(jsonMapper);

        McpSyncServer server = McpServer.sync(transport)
                .serverInfo(SERVER_NAME, SERVER_VERSION)
                .capabilities(McpSchema.ServerCapabilities.builder()
                        .tools(true)
                        .logging()
                        // Declare resource subscription support (subscribe=true,
                        // listChanged=false): the set of resources is fixed.
                        .resources(true, false)
                        .build())
                .tools(tools.specifications())
                .resources(live.specifications())
                .build();

        // The server exists now; hand it to the live layer so it can push
        // resources/updated notifications to subscribers.
        live.bindServer(server);

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                server.closeGracefully();
            } catch (RuntimeException e) {
                // ignore on shutdown
            }
            worker.close();
        }, "use-mcp-shutdown"));

        System.err.println("use-mcp-java started; 11 tools, 3 live resources registered.");
        // main returns; Reactor threads keep the JVM alive until stdin EOF.
    }

    /**
     * The {@code doctor} subcommand: a read-only environment self-check. It
     * prints one {@code ok}/{@code FAIL} line per check to stdout, returns 1 if
     * any check failed (0 otherwise), and <em>never</em> starts the MCP server,
     * opens a socket, or executes any USE model. It only:
     * <ul>
     *   <li>confirms the JVM is Java 21 or newer;</li>
     *   <li>confirms USE core is on the classpath by loading one core class
     *       ({@code org.tzi.use.uml.mm.ModelFactory}) with {@code Class.forName}
     *       — class loading, not instantiation, so nothing is executed;</li>
     *   <li>confirms the run directory ({@code USE_MCP_RUN_DIR} or the default)
     *       can be created and written to, then removes the probe file;</li>
     *   <li>confirms every configured root ({@code USE_MCP_ROOTS} or the default
     *       working directory) exists and is a directory.</li>
     * </ul>
     *
     * @return 0 if all checks passed, 1 if any failed.
     */
    static int doctor(Config config) {
        boolean allOk = true;

        // 1. Java 21 or newer. Runtime.version().feature() is the major version.
        int feature = Runtime.version().feature();
        allOk &= report("Java 21 or newer", feature >= 21,
                "running Java " + feature + " (" + System.getProperty("java.version") + ")",
                "need Java 21, found Java " + feature + " (" + System.getProperty("java.version") + ")");

        // 2. USE core loadable: load a core class without instantiating or running it.
        boolean useOk;
        String useDetail;
        try {
            Class.forName("org.tzi.use.uml.mm.ModelFactory", false,
                    Main.class.getClassLoader());
            useOk = true;
            useDetail = "org.tzi.use.uml.mm.ModelFactory on classpath";
        } catch (Throwable t) {
            useOk = false;
            useDetail = "cannot load USE core (org.tzi.use.uml.mm.ModelFactory): " + t;
        }
        allOk &= report("USE core loadable", useOk, useDetail, useDetail);

        // 3. Run directory writable: create it and write (then delete) a probe file.
        Path runDir = config.runDir();
        boolean runOk;
        String runDetail;
        try {
            Files.createDirectories(runDir);
            Path probe = runDir.resolve(".doctor-write-probe");
            Files.writeString(probe, "ok");
            Files.deleteIfExists(probe);
            runOk = true;
            runDetail = "writable: " + runDir;
        } catch (IOException | RuntimeException e) {
            runOk = false;
            runDetail = "cannot write run directory " + runDir + ": " + e;
        }
        allOk &= report("run directory writable", runOk, runDetail, runDetail);

        // 4. Each configured root exists and is a directory.
        for (Path root : config.roots()) {
            boolean rootOk = Files.isDirectory(root);
            String detail = rootOk ? "exists: " + root : "missing or not a directory: " + root;
            allOk &= report("root exists", rootOk, detail, detail);
        }

        return allOk ? 0 : 1;
    }

    /** Print one {@code ok}/{@code FAIL <name>} line and return the pass flag. */
    private static boolean report(String name, boolean ok, String okDetail, String failDetail) {
        if (ok) {
            System.out.println("ok   " + name + " — " + okDetail);
        } else {
            System.out.println("FAIL " + name + " — " + failDetail);
        }
        return ok;
    }
}
