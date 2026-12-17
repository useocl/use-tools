package dev.usemcp;

import io.modelcontextprotocol.spec.McpSchema;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Re-executes a recorded run against a fresh host and reports mismatches.
 *
 * <p>Usage: {@code dev.usemcp.Replay <run dir>}. The run directory must contain
 * a {@code mcp-calls.jsonl} written by {@link Provenance}. Each recorded call is
 * replayed, in order, through a fresh {@link UseWorker}/{@link UseTools} pair,
 * and the replay outcome ({@code ok}) is compared to the recorded one. The
 * resulting event log is compared to the recorded {@code events.jsonl}.
 *
 * <p>The comparison <strong>ignores</strong> the volatile fields: a call's
 * {@code elapsed} duration, event {@code timestamp}s, and any absolute
 * run-directory path (which differs between the original run and the replay).
 * A faithful replay therefore reports zero mismatches.
 *
 * <p>Exit status is {@code 0} when there are no mismatches, {@code 1} when there
 * are, and {@code 2} on a usage or I/O error.
 */
public final class Replay {

    /** One recorded tool call (the fields Replay needs; others are ignored). */
    record RecordedCall(String tool, Map<String, Object> arguments, boolean ok) {}

    /** The outcome of replaying a whole run. */
    public record Report(List<String> mismatches) {
        public boolean clean() {
            return mismatches.isEmpty();
        }
    }

    private Replay() {
    }

    public static void main(String[] args) {
        if (args.length != 1) {
            System.err.println("usage: dev.usemcp.Replay <run dir>");
            System.exit(2);
            return;
        }
        Path runDir = Path.of(args[0]);
        try {
            Report report = replay(runDir);
            if (report.clean()) {
                System.out.println("replay OK: 0 mismatches");
                System.exit(0);
            } else {
                System.out.println("replay FAILED: " + report.mismatches().size() + " mismatch(es)");
                for (String m : report.mismatches()) {
                    System.out.println("  - " + m);
                }
                System.exit(1);
            }
        } catch (Exception e) {
            System.err.println("replay error: " + e.getMessage());
            System.exit(2);
        }
    }

    /**
     * Replay the run in {@code runDir} and return the mismatch report. Does not
     * call {@link System#exit}; used by tests.
     */
    public static Report replay(Path runDir) throws Exception {
        List<RecordedCall> calls = readCalls(runDir.resolve(Provenance.CALLS_FILE));
        List<String> recordedEvents = normalizeEvents(runDir.resolve(Provenance.EVENTS_FILE));

        List<String> mismatches = new ArrayList<>();

        // Replay with the SAME confinement roots as the original run (recorded in
        // run.json): a call the policy refused must be refused again, otherwise the
        // replay would report a false mismatch. A legacy run without run.json is
        // replayed without confinement and says so on stderr.
        List<Path> roots = readRoots(runDir.resolve(Provenance.RUN_FILE));
        Path tmp = Files.createTempDirectory("use-replay");
        Provenance replayProv = new Provenance(tmp);
        UseWorker worker = new UseWorker();
        try {
            UseTools tools = new UseTools(worker, roots, replayProv);
            int idx = 0;
            for (RecordedCall rc : calls) {
                idx++;
                UseTools.ToolDef def;
                try {
                    def = tools.def(rc.tool());
                } catch (IllegalArgumentException unknown) {
                    mismatches.add("call " + idx + " (" + rc.tool() + "): tool no longer exists");
                    continue;
                }
                McpSchema.CallToolResult result = tools.invoke(def, rc.arguments());
                boolean replayOk = !result.isError();
                if (replayOk != rc.ok()) {
                    mismatches.add("call " + idx + " (" + rc.tool() + "): recorded ok=" + rc.ok()
                            + " but replay ok=" + replayOk);
                }
            }

            List<String> replayEvents = normalizeEvents(replayProv.eventsPath());
            if (!replayEvents.equals(recordedEvents)) {
                mismatches.add("event log differs: recorded " + recordedEvents.size()
                        + " event(s), replay " + replayEvents.size() + " event(s)");
            }
        } finally {
            worker.close();
            deleteRecursively(tmp);
        }
        return new Report(mismatches);
    }

    // ---- reading recorded provenance ------------------------------------------

    @SuppressWarnings("unchecked")
    private static List<Path> readRoots(Path runFile) throws Exception {
        if (!Files.isRegularFile(runFile)) {
            System.err.println("replay: no " + Provenance.RUN_FILE + " in the run directory; replaying without path confinement");
            return List.of();
        }
        Map<String, Object> obj = (Map<String, Object>) JsonRead.parse(Files.readString(runFile));
        List<Path> roots = new ArrayList<>();
        Object r = obj.get("roots");
        if (r instanceof List<?> l) {
            for (Object o : l) {
                roots.add(Path.of(String.valueOf(o)));
            }
        }
        return roots;
    }

    @SuppressWarnings("unchecked")
    private static List<RecordedCall> readCalls(Path callsPath) throws Exception {
        if (!Files.isRegularFile(callsPath)) {
            throw new IllegalArgumentException("no " + Provenance.CALLS_FILE + " in run dir");
        }
        List<RecordedCall> out = new ArrayList<>();
        for (String line : Files.readAllLines(callsPath)) {
            if (line.isBlank()) {
                continue;
            }
            Map<String, Object> obj = (Map<String, Object>) JsonRead.parse(line);
            String tool = String.valueOf(obj.get("tool"));
            Map<String, Object> arguments = obj.get("arguments") instanceof Map<?, ?> m
                    ? new LinkedHashMap<>((Map<String, Object>) m)
                    : new LinkedHashMap<>();
            boolean ok = Boolean.TRUE.equals(obj.get("ok"));
            out.add(new RecordedCall(tool, arguments, ok));
        }
        return out;
    }

    /**
     * Read {@code events.jsonl} and return one normalized string per event with
     * the volatile {@code timestamp} dropped, so two runs compare equal when
     * their event sequences match regardless of when they happened.
     */
    @SuppressWarnings("unchecked")
    private static List<String> normalizeEvents(Path eventsPath) throws Exception {
        List<String> out = new ArrayList<>();
        if (!Files.isRegularFile(eventsPath)) {
            return out;
        }
        for (String line : Files.readAllLines(eventsPath)) {
            if (line.isBlank()) {
                continue;
            }
            Map<String, Object> obj = (Map<String, Object>) JsonRead.parse(line);
            Map<String, Object> normal = new LinkedHashMap<>();
            normal.put("seq", obj.get("seq"));
            normal.put("kind", obj.get("kind"));
            normal.put("detail", obj.get("detail"));
            out.add(Json.write(normal));
        }
        return out;
    }

    private static void deleteRecursively(Path root) {
        try {
            if (!Files.exists(root)) {
                return;
            }
            Files.walk(root)
                    .sorted((a, b) -> b.getNameCount() - a.getNameCount())
                    .forEach(p -> {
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
}
