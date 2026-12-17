package dev.usemcp;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Resolved server configuration, read from the environment. Mirrors the Python
 * {@code use_mcp.config.Config}.
 *
 * <p>Environment variables:
 * <ul>
 *   <li>{@code USE_MCP_ROOTS} — colon-separated directories the server may
 *       touch. Defaults to the current working directory. (Enforcement is a
 *       later task; this task only records the roots.)</li>
 *   <li>{@code USE_MCP_RUN_DIR} — directory for the run (provenance, views,
 *       snapshots). Defaults to {@code runs/<UTC timestamp>/} under cwd.</li>
 *   <li>{@code USE_MCP_TIMEOUT} — per-call timeout in seconds. Defaults to 120.
 *       (Enforcement of policy is a later task.)</li>
 * </ul>
 */
public final class Config {

    private static final DateTimeFormatter STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    private final List<Path> roots;
    private final Path runDir;
    private final Duration timeout;

    public Config(List<Path> roots, Path runDir, Duration timeout) {
        this.roots = List.copyOf(roots);
        this.runDir = runDir;
        this.timeout = timeout;
    }

    public List<Path> roots() {
        return roots;
    }

    public Path runDir() {
        return runDir;
    }

    public Duration timeout() {
        return timeout;
    }

    /** Build a Config from the process environment. */
    public static Config fromEnv() {
        return fromEnv(System.getenv());
    }

    /** Build a Config from a supplied environment mapping (for tests). */
    public static Config fromEnv(Map<String, String> env) {
        Path cwd = Path.of("").toAbsolutePath().normalize();

        List<Path> roots = new ArrayList<>();
        String rootsRaw = env.get("USE_MCP_ROOTS");
        if (rootsRaw != null && !rootsRaw.isBlank()) {
            for (String p : rootsRaw.split(":")) {
                if (!p.isBlank()) {
                    roots.add(Path.of(p).toAbsolutePath().normalize());
                }
            }
        }
        if (roots.isEmpty()) {
            roots.add(cwd);
        }

        Path runDir;
        String runDirRaw = env.get("USE_MCP_RUN_DIR");
        if (runDirRaw != null && !runDirRaw.isBlank()) {
            runDir = Path.of(runDirRaw).toAbsolutePath().normalize();
        } else {
            runDir = cwd.resolve("runs").resolve(STAMP.format(Instant.now()));
        }

        Duration timeout;
        String timeoutRaw = env.get("USE_MCP_TIMEOUT");
        if (timeoutRaw != null && !timeoutRaw.isBlank()) {
            double secs = Double.parseDouble(timeoutRaw.trim());
            timeout = Duration.ofMillis((long) (secs * 1000));
        } else {
            timeout = Duration.ofSeconds(120);
        }

        return new Config(roots, runDir, timeout);
    }
}
