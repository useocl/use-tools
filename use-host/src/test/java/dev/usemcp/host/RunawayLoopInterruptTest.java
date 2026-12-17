package dev.usemcp.host;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression guard for the unbounded runaway loop. USE's {@code while} has no
 * interrupt check, so a caller that gave up on a run (the LSP live runner at its
 * deadline, {@code UseWorker} on a tool timeout) used to leave the worker thread
 * spinning for the rest of the process, growing USE's undo log by about 150 MB per
 * second until the JVM ran out of heap. The host now ends the statement when its
 * thread is interrupted.
 */
class RunawayLoopInterruptTest {

    private static Path model() throws Exception {
        Path dir = Files.createTempDirectory("runaway");
        Path m = dir.resolve("m.use");
        Files.writeString(m, "model M\nclass Item\n  attributes n : Integer\nend\n");
        return m;
    }

    private static void assertInterruptEndsTheRun(String script) throws Exception {
        ExecutorService ex = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "runaway-test");
            t.setDaemon(true);
            return t;
        });
        try {
            Callable<Map<String, Object>> run = () -> {
                UseHost h = new UseHost();
                h.loadModel(model());
                return h.runSoil(script, false);
            };
            Future<Map<String, Object>> f = ex.submit(run);
            Thread.sleep(500); // let the loop get going
            assertFalse(f.isDone(), "the loop must still be running before the interrupt");
            f.cancel(true);
            // The worker thread must go idle again: a follow-up task on the same
            // single-thread executor can only start once the loop has ended.
            Future<String> next = ex.submit(() -> "free");
            assertEquals("free", next.get(10, TimeUnit.SECONDS),
                    "an interrupted runaway loop must release its thread");
        } finally {
            ex.shutdownNow();
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void interruptEndsALoopThatAssigns() throws Exception {
        assertInterruptEndsTheRun("!i := 0\n!while i < 2000000000 do i := i + 1 end\n");
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void interruptEndsALoopWithAnEmptyBody() throws Exception {
        assertInterruptEndsTheRun("!while true do end\n");
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void interruptedRunReportsATimeoutAndKeepsThePrefix() throws Exception {
        UseHost h = new UseHost();
        h.loadModel(model());
        Thread self = Thread.currentThread();
        Thread timer = new Thread(() -> {
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                return;
            }
            self.interrupt();
        });
        timer.setDaemon(true);
        timer.start();
        Map<String, Object> r;
        try {
            r = h.runSoil("!new Item('a')\n!i := 0\n!while true do i := i + 1 end\n", false);
        } finally {
            timer.interrupt();
            Thread.interrupted(); // clear the flag for the test runner
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> err = (Map<String, Object>) r.get("error");
        assertEquals(3, ((Number) r.get("statements_executed")).intValue(), String.valueOf(r));
        assertNotNull(err, "an interrupted run reports an error: " + r);
        assertEquals("Timeout", err.get("type"));
        assertEquals(Boolean.FALSE, r.get("ok"));
    }
}
