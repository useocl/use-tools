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
import java.util.concurrent.CountDownLatch;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * J03 concurrency test: two simultaneous {@code use_run_soil} calls, each
 * creating a batch of objects, must both complete and must not interleave. The
 * single-thread worker serializes host access, so the final object count is the
 * exact sum of the two batches.
 */
@Timeout(value = 30, unit = SECONDS)
class ConcurrencyTest {

    private static final String SMOKE =
            "model Smoke\n"
            + "class Item\n"
            + "attributes\n"
            + "  n : Integer\n"
            + "end\n"
            + "constraints\n"
            + "context Item inv nonNeg: self.n >= 0\n";

    @Test
    void twoSimultaneousRunSoilCallsBothCompleteWithoutInterleaving(@TempDir Path root) throws Exception {
        Path model = root.resolve("smoke.use");
        Files.writeString(model, SMOKE);

        UseWorker worker = new UseWorker();
        try {
            UseTools tools = new UseTools(worker, List.of(root), null);
            assertFalse(tools.invoke(tools.def("use_load_model"),
                    Map.of("path", model.toString())).isError());

            final int perBatch = 100;
            String scriptA = batch("a", perBatch);
            String scriptB = batch("b", perBatch);

            CountDownLatch start = new CountDownLatch(1);
            boolean[] okA = {false};
            boolean[] okB = {false};

            Thread ta = new Thread(() -> {
                await(start);
                McpSchema.CallToolResult r = tools.invoke(
                        tools.def("use_run_soil"), Map.of("script", scriptA));
                okA[0] = !r.isError();
            }, "soil-A");
            Thread tb = new Thread(() -> {
                await(start);
                McpSchema.CallToolResult r = tools.invoke(
                        tools.def("use_run_soil"), Map.of("script", scriptB));
                okB[0] = !r.isError();
            }, "soil-B");

            ta.start();
            tb.start();
            start.countDown();
            ta.join(20_000);
            tb.join(20_000);

            assertTrue(okA[0], "batch A must complete");
            assertTrue(okB[0], "batch B must complete");

            // Both batches committed; the object count is the exact sum, proving
            // the two runs did not interleave or clobber each other.
            McpSchema.CallToolResult state = tools.invoke(tools.def("use_get_state"), Map.of());
            assertFalse(state.isError(), textOf(state));
            Object sc = state.structuredContent();
            @SuppressWarnings("unchecked")
            Map<String, Object> m = (Map<String, Object>) sc;
            List<?> objects = (List<?>) m.get("objects");
            assertEquals(2 * perBatch, objects.size(), "exactly A + B objects must exist");
        } finally {
            worker.close();
        }
    }

    private static String batch(String prefix, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            sb.append("!new Item('").append(prefix).append(i).append("')\n");
        }
        return sb.toString();
    }

    private static void await(CountDownLatch l) {
        try {
            l.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String textOf(McpSchema.CallToolResult r) {
        if (r.content() == null || r.content().isEmpty()) {
            return "";
        }
        McpSchema.Content c = r.content().get(0);
        return c instanceof McpSchema.TextContent t ? t.text() : "";
    }
}
