package dev.usemcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static java.util.concurrent.TimeUnit.SECONDS;

import io.modelcontextprotocol.spec.McpSchema;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * J03 provenance + replay tests. Three tool calls must leave three lines in
 * {@code mcp-calls.jsonl}, the event log must be written, and {@link Replay}
 * must re-execute the run against a fresh host with zero mismatches.
 */
@Timeout(value = 30, unit = SECONDS)
class ProvenanceReplayTest {

    private static final String SMOKE =
            "model Smoke\n"
            + "class Item\n"
            + "attributes\n"
            + "  n : Integer\n"
            + "end\n"
            + "constraints\n"
            + "context Item inv nonNeg: self.n >= 0\n";

    @Test
    void threeCallsLeaveThreeLinesAndReplayIsClean(@TempDir Path base) throws Exception {
        Path root = Files.createDirectory(base.resolve("root"));
        Path model = root.resolve("smoke.use");
        Files.writeString(model, SMOKE);
        Path runDir = base.resolve("run");

        Provenance prov = new Provenance(runDir);
        UseWorker worker = new UseWorker();
        try {
            UseTools tools = new UseTools(worker, List.of(root), prov);

            McpSchema.CallToolResult loaded = tools.invoke(
                    tools.def("use_load_model"), Map.of("path", model.toString()));
            assertFalse(loaded.isError(), text(loaded));

            McpSchema.CallToolResult ran = tools.invoke(
                    tools.def("use_run_soil"), Map.of("script", "!new Item('a')\n!a.n := 5"));
            assertFalse(ran.isError(), text(ran));

            McpSchema.CallToolResult checked = tools.invoke(
                    tools.def("use_check"), Map.of());
            assertFalse(checked.isError(), text(checked));
        } finally {
            worker.close();
        }

        // Three calls -> three lines in mcp-calls.jsonl.
        List<String> callLines = Files.readAllLines(prov.callsPath());
        callLines.removeIf(String::isBlank);
        assertEquals(3, callLines.size(), callLines.toString());
        // Each line carries the required fields.
        for (String line : callLines) {
            assertTrue(line.contains("\"tool\":"), line);
            assertTrue(line.contains("\"arguments\":"), line);
            assertTrue(line.contains("\"ok\":"), line);
            assertTrue(line.contains("\"elapsed\":"), line);
            assertTrue(line.contains("\"time\":"), line);
        }
        // events.jsonl exists and is non-empty (the run created an object etc.).
        assertTrue(Files.isRegularFile(prov.eventsPath()));
        List<String> eventLines = Files.readAllLines(prov.eventsPath());
        eventLines.removeIf(String::isBlank);
        assertFalse(eventLines.isEmpty(), "the run must have recorded events");

        // Replay re-executes the recorded calls against a fresh host: zero mismatches.
        Replay.Report report = Replay.replay(runDir);
        assertTrue(report.clean(), "replay mismatches: " + report.mismatches());
    }

    @Test
    void callsRefusedByThePathPolicyReplayAsRefused(@TempDir Path base) throws Exception {
        // Found by hand on J03: replay ran with confinement disabled, so a call the policy had
        // refused replayed as accepted and was reported as a mismatch.
        Path root = Files.createDirectory(base.resolve("root"));
        Path model = root.resolve("smoke.use");
        Files.writeString(model, SMOKE);
        Path other = Files.createDirectory(base.resolve("root-other"));
        Path outside = other.resolve("evil.use");
        Files.writeString(outside, SMOKE);
        Path runDir = base.resolve("run");

        Provenance prov = new Provenance(runDir);
        UseWorker worker = new UseWorker();
        try {
            UseTools tools = new UseTools(worker, List.of(root), prov);
            assertFalse(tools.invoke(tools.def("use_load_model"), Map.of("path", model.toString())).isError());
            // sibling prefix: refused
            assertTrue(tools.invoke(tools.def("use_load_model"), Map.of("path", outside.toString())).isError());
            // base_dir outside the roots: refused
            assertTrue(tools.invoke(tools.def("use_run_soil"),
                    Map.of("script", "!new Item('a')", "base_dir", base.toString())).isError());
            assertFalse(tools.invoke(tools.def("use_check"), Map.of()).isError());
        } finally {
            worker.close();
        }
        assertTrue(Files.isRegularFile(runDir.resolve(Provenance.RUN_FILE)), "roots must be recorded");
        Replay.Report report = Replay.replay(runDir);
        assertTrue(report.clean(), "replay mismatches: " + report.mismatches());
    }

    private static String text(McpSchema.CallToolResult r) {
        if (r.content() == null || r.content().isEmpty()) {
            return "";
        }
        McpSchema.Content c = r.content().get(0);
        return c instanceof McpSchema.TextContent t ? t.text() : "";
    }
}
