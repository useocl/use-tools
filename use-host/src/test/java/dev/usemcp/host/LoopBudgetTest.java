package dev.usemcp.host;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * J10: a single-line {@code !while} is one statement, so only the run-time guard in
 * {@link UseHost} (host deadline plus {@link ScriptBudget#MAX_LOOP_ASSIGNMENTS}) can bound it
 * before the caller's own timeout.
 */
class LoopBudgetTest {

    private static final String RUNAWAY = "!i := 0\n!while i < 2000000000 do i := i + 1 end\n";

    @AfterEach
    void restoreGuard() {
        UseHost.guardEnabled = true;
    }

    private static UseHost host() throws Exception {
        Path dir = Files.createTempDirectory("loopbudget");
        Path m = dir.resolve("m.use");
        Files.writeString(m, "model M\nclass Item\n  attributes n : Integer\nend\n");
        UseHost h = new UseHost();
        h.loadModel(m);
        return h;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> error(Map<String, Object> r) {
        return (Map<String, Object>) r.get("error");
    }

    private static long usedAfterGcBytes() {
        System.gc();
        Runtime rt = Runtime.getRuntime();
        return rt.totalMemory() - rt.freeMemory();
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void runawayLoopEndsWithBudgetExceededAndHeapStaysSmall() throws Exception {
        UseHost h = host();
        long t0 = System.nanoTime();
        Map<String, Object> r = h.runSoil(RUNAWAY, false);
        long secs = (System.nanoTime() - t0) / 1_000_000_000L;
        assertTrue(secs < 30, "ended in " + secs + " s");
        assertNotNull(error(r), String.valueOf(r));
        assertEquals("BudgetExceeded", error(r).get("type"));
        assertTrue(String.valueOf(error(r).get("message")).contains("MAX_LOOP_ASSIGNMENTS"));
        assertTrue(String.valueOf(error(r).get("message")).contains("5000000"));
        assertEquals(Boolean.FALSE, r.get("ok"));
        assertEquals(2, ((Number) r.get("statements_executed")).intValue());
        assertTrue(usedAfterGcBytes() < 1L << 30, "heap after GC must stay below 1 GB");
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void shortDeadlineEndsTheLoopWithTimeoutAtTheDeadline() throws Exception {
        UseHost h = host();
        h.setDeadline(Duration.ofMillis(700));
        long t0 = System.nanoTime();
        Map<String, Object> r = h.runSoil("!i := 0\n!while true do end\n", false);
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        assertEquals("Timeout", error(r).get("type"), String.valueOf(r));
        assertTrue(ms >= 600 && ms < 5000, "ended after " + ms + " ms");
        assertEquals(Boolean.FALSE, r.get("ok"));
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void deadlineBeatsABudgetNotYetReached() throws Exception {
        UseHost h = host();
        h.setDeadline(Duration.ofMillis(800));
        Map<String, Object> r = h.runSoil(RUNAWAY, false);
        assertEquals("Timeout", error(r).get("type"), String.valueOf(r));
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aMillionIterationLoopCompletes() throws Exception {
        UseHost h = host();
        Map<String, Object> r = h.runSoil("!i := 0\n!while i < 1000000 do i := i + 1 end\n", false);
        assertEquals(Boolean.TRUE, r.get("ok"), String.valueOf(r));
        assertEquals(2, ((Number) r.get("statements_executed")).intValue());
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void budgetKeepsThePrefixAndTheSessionUsable() throws Exception {
        UseHost h = host();
        h.setAssignmentBudgetForTest(1000);
        Map<String, Object> r = h.runSoil("!new Item('a')\n!i := 0\n!while true do i := i + 1 end\n", false);
        assertEquals("BudgetExceeded", error(r).get("type"), String.valueOf(r));
        assertEquals(3, ((Number) r.get("statements_executed")).intValue());
        // a later, small script runs normally with a fresh count
        h.setAssignmentBudgetForTest(ScriptBudget.MAX_LOOP_ASSIGNMENTS);
        Map<String, Object> r2 = h.runSoil("!j := 5\n", false);
        assertEquals(Boolean.TRUE, r2.get("ok"), String.valueOf(r2));
    }

    /** Mutation: with the guard not installed the same small budget is not enforced. */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void mutationGuardDisabledLetsTheBudgetBeExceeded() throws Exception {
        UseHost.guardEnabled = false;
        UseHost h = host();
        h.setAssignmentBudgetForTest(1000);
        Map<String, Object> r = h.runSoil("!i := 0\n!while i < 20000 do i := i + 1 end\n", false);
        // the guard-on behaviour is BudgetExceeded (see budgetKeepsThePrefix...); disabled it must differ
        assertEquals(Boolean.TRUE, r.get("ok"), "guard disabled: no budget enforcement: " + r);
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void sameSmallBudgetWithGuardEnabledFails() throws Exception {
        UseHost h = host();
        h.setAssignmentBudgetForTest(1000);
        Map<String, Object> r = h.runSoil("!i := 0\n!while i < 20000 do i := i + 1 end\n", false);
        assertEquals("BudgetExceeded", error(r).get("type"), String.valueOf(r));
    }
}
