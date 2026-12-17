package dev.usemcp;

import dev.usemcp.host.EventLog;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Provenance log for one run. Writes two files under the run directory:
 *
 * <ul>
 *   <li>{@code mcp-calls.jsonl} — one JSON object per tool call, carrying the
 *       call {@code time} (ISO-8601 UTC), the {@code tool} name, the
 *       {@code arguments} as supplied, whether the call succeeded ({@code ok}),
 *       and the wall-clock {@code elapsed} in milliseconds. Appended as calls
 *       happen, so the file is a faithful, ordered record of the session.</li>
 *   <li>{@code events.jsonl} — the host {@link EventLog}: one JSON object per
 *       recorded USE event ({@code seq}, {@code kind}, {@code detail},
 *       {@code timestamp}). Rewritten after each call that touches the host so
 *       it always reflects the full event history.</li>
 * </ul>
 *
 * <p>The companion {@link Replay} tool re-executes the recorded {@code calls}
 * against a fresh host and compares results, ignoring the volatile {@code
 * elapsed}, timestamps and run-directory paths.
 *
 * <p>Writes are best-effort and never surface as tool errors: a provenance I/O
 * failure must not break a working session.
 */
public final class Provenance {

    /** The file name of the per-call log, relative to the run directory. */
    public static final String CALLS_FILE = "mcp-calls.jsonl";
    /** The file name of the event log, relative to the run directory. */
    public static final String EVENTS_FILE = "events.jsonl";

    private final Path runDir;
    private final Path callsPath;
    private final Path eventsPath;
    private final Object lock = new Object();

    public Provenance(Path runDir) {
        this.runDir = runDir;
        this.callsPath = runDir.resolve(CALLS_FILE);
        this.eventsPath = runDir.resolve(EVENTS_FILE);
        try {
            Files.createDirectories(runDir);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot create run directory " + runDir, e);
        }
    }

    /** Name of the file that records the confinement roots of the run, so that a replay applies the same policy. */
    public static final String RUN_FILE = "run.json";

    /** Record the confinement roots of this run in {@code run.json} (overwrites). */
    public void recordRoots(List<Path> roots) {
        if (roots == null) {
            return;
        }
        List<String> names = new java.util.ArrayList<>();
        for (Path r : roots) {
            names.add(r.toAbsolutePath().normalize().toString());
        }
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("roots", names);
        synchronized (lock) {
            try {
                Files.writeString(runDir.resolve(RUN_FILE), Json.write(info) + "\n", StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException("cannot write " + RUN_FILE, e);
            }
        }
    }

    public Path runDir() {
        return runDir;
    }

    public Path callsPath() {
        return callsPath;
    }

    public Path eventsPath() {
        return eventsPath;
    }

    /**
     * Append one tool-call record. {@code arguments} is written as supplied
     * (minus nulls); {@code elapsedMillis} is the measured wall-clock duration.
     */
    public void recordCall(String tool, Map<String, Object> arguments, boolean ok, long elapsedMillis) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("time", Instant.now().toString());
        entry.put("tool", tool);
        entry.put("arguments", arguments == null ? Map.of() : arguments);
        entry.put("ok", ok);
        entry.put("elapsed", elapsedMillis);
        appendLine(callsPath, Json.write(entry));
    }

    /** Rewrite {@code events.jsonl} from the given event-log entries, oldest first. */
    public void writeEvents(List<EventLog.Entry> events) {
        StringBuilder sb = new StringBuilder();
        for (EventLog.Entry e : events) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("seq", e.seq());
            m.put("kind", e.kind());
            m.put("detail", e.detail());
            m.put("timestamp", e.timestamp());
            sb.append(Json.write(m)).append('\n');
        }
        synchronized (lock) {
            try {
                Files.writeString(eventsPath, sb.toString(), StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            } catch (IOException e) {
                // best effort: a provenance failure must not break the session
                System.err.println("use-mcp: could not write " + eventsPath + ": " + e);
            }
        }
    }

    private void appendLine(Path path, String line) {
        synchronized (lock) {
            try {
                Files.writeString(path, line + "\n", StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException e) {
                System.err.println("use-mcp: could not append to " + path + ": " + e);
            }
        }
    }
}
