package dev.usemcp.host;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static java.util.concurrent.TimeUnit.SECONDS;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * J01b: pre-flight check, estimate, budget, deadline and coalesced-invariant
 * tests for {@link UseHost}. Expected numbers are hand-computed in comments
 * before the assertions. Every test has a 30&nbsp;s safety timeout.
 */
@Timeout(value = 30, unit = SECONDS)
class UseHostBoundsTest {

    private static final Path SMOKE = Path.of("..", "tests", "fixtures", "smoke.use");

    private UseHost host;

    @AfterEach
    void tearDown() {
        if (host != null) {
            host.close();
        }
    }

    private UseHost loaded() {
        host = new UseHost();
        host.loadModel(SMOKE);
        return host;
    }

    // ---- validateSoil ---------------------------------------------------------

    @Test
    void validateValidScriptCountsStatements() {
        // Hand count for this script (one statement per line, no blanks):
        //   !new Item('a')   -> 1
        //   !a.n := 5        -> 1
        //   !a.n := -1       -> 1
        // statements = 3, loops = 0, max_nesting = 0.
        Map<String, Object> v = loaded().validateSoil("!new Item('a')\n!a.n := 5\n!a.n := -1");
        assertTrue((Boolean) v.get("ok"));
        assertEquals(3, v.get("statements"));
        assertEquals(0, v.get("loops"));
        assertEquals(0, v.get("max_nesting"));
        assertTrue(((List<?>) v.get("errors")).isEmpty());
    }

    @Test
    void validateTruncatedAssignmentReportsLineOne() {
        // "!a.n := " is a truncated assignment: a syntax error on line 1.
        Map<String, Object> v = loaded().validateSoil("!a.n := ");
        assertFalse((Boolean) v.get("ok"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> errors = (List<Map<String, Object>>) v.get("errors");
        assertFalse(errors.isEmpty());
        assertEquals(1, errors.get(0).get("line"));
        assertNotNull(errors.get(0).get("message"));
        assertFalse(errors.get(0).get("message").toString().isBlank());
    }

    @Test
    void validateGarbageBytesReturnsNotOkWithoutException() {
        // Arbitrary non-SOIL bytes: ok:false, no exception thrown.
        Map<String, Object> v = loaded().validateSoil("@@@ \u0000 %%% \uFFFD not soil $$$");
        assertFalse((Boolean) v.get("ok"));
        assertFalse(((List<?>) v.get("errors")).isEmpty());
    }

    @Test
    void validateEmptyScriptIsOkWithZeroStatements() {
        Map<String, Object> v = loaded().validateSoil("");
        assertTrue((Boolean) v.get("ok"));
        assertEquals(0, v.get("statements"));
    }

    @Test
    void validateHandCountLoopAndConditional() {
        // Script: one !for loop containing two statements, plus one !if.
        //   !for x in Sequence{1,2} do
        //     !new Item('i')        (in loop body)
        //     !new Item('j')        (in loop body)
        //   end
        //   !if true then
        //     !new Item('z')        (then branch)
        //   end
        // AST nodes counted as statements (sequence wrappers + empty else excluded):
        //   ASTIterationStatement (for)            -> 1
        //   ASTNewObjectStatement 'i'              -> 1
        //   ASTNewObjectStatement 'j'              -> 1
        //   ASTConditionalExecutionStatement (if)  -> 1
        //   ASTNewObjectStatement 'z'              -> 1
        // statements = 5, loops = 1, max_nesting = 1 (for and if each nest one
        // level; neither loop nor conditional is nested inside the other).
        String script = String.join("\n",
                "!for x in Sequence{1,2} do",
                "  !new Item('i')",
                "  !new Item('j')",
                "end",
                "!if true then",
                "  !new Item('z')",
                "end");
        Map<String, Object> v = loaded().validateSoil(script);
        assertTrue((Boolean) v.get("ok"), "errors=" + v.get("errors"));
        assertEquals(5, v.get("statements"));
        assertEquals(1, v.get("loops"));
        assertEquals(1, v.get("max_nesting"));
    }

    // ---- budget refusals ------------------------------------------------------

    @Test
    void twoMegabyteScriptRefusedForByteLimitQuickly() {
        host = loaded();
        // ~2 MB of valid statements. Must be refused for MAX_BYTES, fast.
        StringBuilder sb = new StringBuilder(2_100_000);
        int n = 0;
        while (sb.length() < 2_000_000) {
            sb.append("!new Item('i").append(n++).append("')\n");
        }
        long t0 = System.nanoTime();
        HostException ex = assertThrows(HostException.class,
                () -> host.runSoil(sb.toString(), false));
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertEquals(HostException.VALUE_ERROR, ex.type());
        assertTrue(ex.getMessage().contains("MAX_BYTES"), ex.getMessage());
        assertTrue(ms < 2000, "byte-limit refusal must be under 2 s, was " + ms + " ms");
        // Nothing executed: object count unchanged.
        @SuppressWarnings("unchecked")
        Map<String, Object> state = (Map<String, Object>) host.getState(null, null);
        assertEquals(0, ((List<?>) state.get("objects")).size());
    }

    @Test
    void sixThousandStatementsRefusedForStatementCountNothingExecuted() {
        host = loaded();
        // 6000 trivial statements (< MAX_BYTES, > MAX_STATEMENTS=5000).
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 6000; i++) {
            sb.append("!a.n := ").append(i % 10).append('\n');
        }
        assertTrue(sb.length() < ScriptBudget.MAX_BYTES, "must be under the byte limit");
        HostException ex = assertThrows(HostException.class,
                () -> host.runSoil(sb.toString(), false));
        assertEquals(HostException.VALUE_ERROR, ex.type());
        assertTrue(ex.getMessage().contains("MAX_STATEMENTS"), ex.getMessage());
        // Nothing executed: no objects created.
        Map<String, Object> state = host.getState(null, null);
        assertEquals(0, ((List<?>) state.get("objects")).size());
    }

    @Test
    void syntaxErrorOnLine40NothingExecuted() {
        host = loaded();
        // 39 valid statements (lines 1..39), one garbage line (line 40).
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 39; i++) {
            sb.append("!new Item('i").append(i).append("')\n");
        }
        sb.append("!a.n := \n"); // line 40: truncated assignment (syntax error)
        Map<String, Object> r = host.runSoil(sb.toString(), false);
        assertFalse((Boolean) r.get("ok"));
        assertEquals(0, r.get("statements_executed"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> errors = (List<Map<String, Object>>) r.get("errors");
        assertFalse(errors.isEmpty());
        assertEquals(40, errors.get(0).get("line"));
        // Nothing executed: no objects created.
        Map<String, Object> state = host.getState(null, null);
        assertEquals(0, ((List<?>) state.get("objects")).size());
    }

    @Test
    void quarterMegabyteOfSimpleStatementsOverStatementLimit() {
        host = loaded();
        // 250 KB of "!a.n := 1" (each line 10 bytes) ~ 25k statements, well over
        // MAX_STATEMENTS. Under MAX_BYTES (250 KB < 256 KB), so it must be
        // refused for the statement count, not the byte count.
        StringBuilder sb = new StringBuilder(260_000);
        while (sb.length() < 250_000) {
            sb.append("!a.n := 1\n");
        }
        assertTrue(sb.length() < ScriptBudget.MAX_BYTES);
        HostException ex = assertThrows(HostException.class,
                () -> host.runSoil(sb.toString(), false));
        assertEquals(HostException.VALUE_ERROR, ex.type());
        assertTrue(ex.getMessage().contains("MAX_STATEMENTS"), ex.getMessage());
    }

    // ---- coalesced delta, within budget ---------------------------------------

    @Test
    void fourThousandStatementsRunWithCoalescedDeltaUnder20s() {
        host = loaded();
        // Exactly 4000 simple statements (<= MAX_STATEMENTS=5000, loops=0 so
        // cost_units = 4000 x 1 = 4000 << MAX_COST_UNITS). Runs, with a single
        // coalesced delta, and finishes well under 20 s.
        List<StatementDelta> deltas = new java.util.ArrayList<>();
        host.addDeltaListener(deltas::add);
        StringBuilder sb = new StringBuilder();
        sb.append("!new Item('a')\n");
        for (int i = 0; i < 3999; i++) {
            sb.append("!a.n := ").append(i % 20).append('\n');
        }
        long t0 = System.nanoTime();
        Map<String, Object> r = host.runSoil(sb.toString(), false);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertEquals(4000, r.get("statements_executed"));
        assertTrue((Boolean) r.get("ok"));
        assertTrue(ms < 20_000, "4000 statements must finish under 20 s, was " + ms + " ms");
        // Coalesced: exactly one delta covering all 4000 statements.
        assertEquals(1, deltas.size(), "coalesced run emits one delta");
        assertTrue(deltas.get(0).coalesced());
        assertEquals(4000, deltas.get(0).covers());
    }

    // ---- deadline -------------------------------------------------------------

    @Test
    void deadlineStopsLongRunAndKeepsExecutedPrefix() {
        host = loaded();
        host.setDeadline(Duration.ofMillis(1));
        // 3000 growing-population statements; a 1 ms deadline expires partway.
        // Build via per-statement path so the deadline is checked between each.
        host.forcePerStatementDeltas = true;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 3000; i++) {
            sb.append("!new Item('i").append(i).append("')\n");
        }
        Map<String, Object> r = host.runSoil(sb.toString(), false);
        assertFalse((Boolean) r.get("ok"));
        @SuppressWarnings("unchecked")
        Map<String, Object> err = (Map<String, Object>) r.get("error");
        assertNotNull(err, "a timed-out run must carry an error");
        assertEquals("Timeout", err.get("type"));
        int executed = (Integer) r.get("statements_executed");
        assertTrue(executed < 3000, "deadline must stop before all 3000, was " + executed);
        // Session still usable: the executed prefix is visible in get_state.
        Map<String, Object> state = host.getState(null, null);
        assertEquals(executed, ((List<?>) state.get("objects")).size(),
                "the executed prefix must be visible in get_state");
        // And a fresh statement still runs afterwards.
        host.setDeadline(Duration.ofSeconds(30));
        Map<String, Object> after = host.runSoil("!new Item('zzz')", false);
        assertEquals(1, after.get("statements_executed"));
    }

    // ---- error positions refer to the ORIGINAL script --------------------------

    @Test
    void errorPositionsAreReportedInTheOriginalScript() {
        // Found by hand after L1: validateSoil reported positions in the normalised text (no '!', no comments,
        // no blank lines), so errors after a comment line were off by the number of dropped lines and every
        // column was relative to the stripped statement. Hand-computed expectations, 1-based line and column:
        //   "-- c\n\n!new Item('a')\n!a.n := \n": the offending '.' is on source line 4, column 3 ('!'=1, 'a'=2, '.'=3)
        //   "!new Item('a')\n/* b\nc */\n!a.n := \n": same, after a two-line block comment: line 4, column 3
        //   "  !a.n := ": two spaces of indentation: column 5
        //   "!a.n := 5 )": the stray ')' is the 11th character: column 11
        //   "! a.n := ": a space after '!': '.' is the 4th character: column 4
        host = loaded();
        assertErrorAt(host, "-- c\n\n!new Item('a')\n!a.n := \n", 4, 3);
        assertErrorAt(host, "!new Item('a')\n/* b\nc */\n!a.n := \n", 4, 3);
        assertErrorAt(host, "  !a.n := ", 1, 5);
        assertErrorAt(host, "!a.n := 5 )", 1, 11);
        assertErrorAt(host, "! a.n := ", 1, 4);
        // CRLF line ends do not shift lines or columns
        assertErrorAt(host, "!new Item('a')\r\n!a.n := \r\n", 2, 3);
    }

    @SuppressWarnings("unchecked")
    private static void assertErrorAt(UseHost h, String script, int line, int column) {
        Map<String, Object> r = h.validateSoil(script);
        List<Map<String, Object>> errors = (List<Map<String, Object>>) r.get("errors");
        assertFalse(errors.isEmpty(), "expected an error for: " + script);
        Map<String, Object> first = errors.get(0);
        assertEquals(line, first.get("line"), "line for: " + script + " -> " + errors);
        assertEquals(column, first.get("column"), "column for: " + script + " -> " + errors);
    }
}
