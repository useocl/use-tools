package dev.usemcp.host;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * J09: {@link UseHost#runSoil(String, boolean, boolean)} with {@code evaluateQueries} true evaluates the
 * read-only USE-shell lines ({@code ?expr}, {@code :expr}, {@code check [-d -v -a]}) <em>in place</em> at
 * their position in the script and returns their answers under {@code queries}, in script order, while
 * {@code c}/{@code exit}/{@code quit}/{@code help}/{@code info} stay under {@code ignored_shell_lines}
 * (J08). With {@code evaluateQueries} false the behaviour is exactly J08's. {@code validateSoil} never
 * evaluates.
 *
 * <p>All expectations below are hand-computed. Model: {@code class Account { balance : Integer }} with
 * {@code inv nonNeg: self.balance >= 0}. Each test has a 30&nbsp;s safety timeout.
 *
 * <p><b>Verified against USE 7.5.0 before writing these tests</b> (ran the host directly): an
 * <em>unset</em> {@code Integer} attribute makes {@code self.balance >= 0} evaluate to a violation — USE
 * reports {@code nonNeg} <em>violated</em> with offender {@code a}, not satisfied. So the first
 * {@code check -d}, run right after {@code !new Account('a')} with {@code balance} still unset, reports
 * {@code ok:false, failures:1, offenders:[a]} (recorded here as what USE really says, per the task note).
 * Also verified: {@code ?a.balance} resolves the SOIL variable {@code a} (so its value is returned), and
 * {@code 1/0}-style undefined results come back as a value with {@code undefined:true}, never a throw.
 */
@Timeout(value = 30, unit = SECONDS)
class UseHostShellQueriesTest {

    private UseHost host;

    @AfterEach
    void tearDown() {
        if (host != null) {
            host.close();
        }
    }

    private static Path accountModel() throws Exception {
        Path dir = Files.createTempDirectory("shellqueries");
        Path m = dir.resolve("bank.use");
        Files.writeString(m,
                "model Bank\nclass Account\nattributes\n  balance : Integer\nend\n"
                + "constraints\ncontext Account inv nonNeg: self.balance >= 0\n");
        return m;
    }

    private UseHost loaded() throws Exception {
        host = new UseHost();
        host.loadModel(accountModel());
        return host;
    }

    private long balance() {
        Map<String, Object> ev = host.eval("Account.allInstances()->any(true).balance");
        return Long.parseLong(String.valueOf(ev.get("value")));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> queries(Map<String, Object> r) {
        return (List<Map<String, Object>>) r.get("queries");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> ignored(Map<String, Object> r) {
        return (List<Map<String, Object>>) r.get("ignored_shell_lines");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> errors(Map<String, Object> r) {
        return (List<Map<String, Object>>) r.get("errors");
    }

    @SuppressWarnings("unchecked")
    private static List<String> offenders(Map<String, Object> checkEntry) {
        List<Map<String, Object>> failed = (List<Map<String, Object>>) checkEntry.get("failed");
        return failed.isEmpty() ? List.of() : (List<String>) failed.get(0).get("offenders");
    }

    // ---- the canonical scenario from the task -------------------------------------------------------

    @Test
    void canonicalScenarioEvaluatesFourShellLinesInPlace() throws Exception {
        //  1: !new Account('a')   -> SOIL statement 1 (balance unset)
        //  2: check -d            -> query[0] kind=check,  after_statement=1, unset balance -> VIOLATED (a)
        //  3: !a.balance := -5    -> SOIL statement 2
        //  4: check -d            -> query[1] kind=check,  after_statement=2, balance -5 -> VIOLATED (a)
        //  5: ? a.balance         -> query[2] kind=query,  after_statement=2, value -5
        //  6: !a.balance := 5     -> SOIL statement 3
        //  7: check               -> query[3] kind=check,  after_statement=3, balance 5 -> OK (0 failures)
        // statements_executed = 3; final balance = 5; queries.size = 4; ignored_shell_lines empty.
        loaded();
        String script = "!new Account('a')\n"
                + "check -d\n"
                + "!a.balance := -5\n"
                + "check -d\n"
                + "? a.balance\n"
                + "!a.balance := 5\n"
                + "check";

        Map<String, Object> r = host.runSoil(script, false); // evaluate_queries defaults to true
        assertTrue((Boolean) r.get("ok"), "errors=" + errors(r));
        assertEquals(3, r.get("statements_executed"), "three SOIL statements ran");
        assertEquals(0, ignored(r).size(), "no non-evaluable shell lines in this script");
        assertEquals(0, r.get("queries_skipped"));

        List<Map<String, Object>> q = queries(r);
        assertEquals(4, q.size(), q.toString());

        // after_statement sequence is 1, 2, 2, 3 (hand-computed).
        assertEquals(List.of(1, 2, 2, 3), q.stream().map(e -> e.get("after_statement")).toList());
        // original line sequence is 2, 4, 5, 7.
        assertEquals(List.of(2, 4, 5, 7), q.stream().map(e -> e.get("line")).toList());

        // q[0]: check on unset balance -> USE reports VIOLATED with offender 'a' (verified).
        assertEquals("check", q.get(0).get("kind"));
        assertEquals(false, q.get(0).get("ok"), "unset Integer violates balance >= 0 in USE 7.5.0");
        assertEquals(1, q.get(0).get("invariants_total"));
        assertEquals(1, q.get(0).get("failures"));
        assertEquals(List.of("a"), offenders(q.get(0)));

        // q[1]: check on balance = -5 -> violated with offender 'a'.
        assertEquals("check", q.get(1).get("kind"));
        assertEquals(false, q.get(1).get("ok"));
        assertEquals(1, q.get(1).get("failures"));
        assertEquals(List.of("a"), offenders(q.get(1)));

        // q[2]: ? a.balance -> value -5 (SOIL variable 'a' resolves).
        assertEquals("query", q.get(2).get("kind"));
        assertEquals("a.balance", q.get(2).get("expr"));
        assertEquals("-5", String.valueOf(q.get(2).get("value")));
        assertEquals("Integer", q.get(2).get("type"));
        assertEquals(false, q.get(2).get("undefined"));

        // q[3]: check on balance = 5 -> ok, 0 failures.
        assertEquals("check", q.get(3).get("kind"));
        assertEquals(true, q.get(3).get("ok"));
        assertEquals(0, q.get(3).get("failures"));

        assertEquals(5L, balance(), "final state balance = 5");
    }

    // ---- evaluate_queries=false gives J08's behaviour ------------------------------------------------

    @Test
    void evaluateQueriesFalseGivesJ08Behaviour() throws Exception {
        // Same script as above, but evaluate_queries=false: nothing is evaluated, queries is empty, and the
        // four read-only shell lines (check -d, check -d, ?, check) are all under ignored_shell_lines.
        loaded();
        String script = "!new Account('a')\n"
                + "check -d\n"
                + "!a.balance := -5\n"
                + "check -d\n"
                + "? a.balance\n"
                + "!a.balance := 5\n"
                + "check";
        Map<String, Object> r = host.runSoil(script, false, false);
        assertEquals(3, r.get("statements_executed"));
        assertEquals(0, queries(r).size(), "no queries when evaluate_queries=false");
        assertEquals(0, r.get("queries_skipped"));
        List<Map<String, Object>> ig = ignored(r);
        assertEquals(4, ig.size(), ig.toString());
        assertEquals(List.of(2, 4, 5, 7), ig.stream().map(e -> e.get("line")).toList());
        assertEquals(5L, balance(), "final state still balance = 5");
    }

    // ---- query error: ? a.nosuch returns an error entry and the script continues --------------------

    @Test
    void queryErrorIsReturnedAndScriptContinues() throws Exception {
        //  1: !new Account('a')    SOIL 1
        //  2: ? a.nosuch           query error (no such attribute) -> entry has 'error', script continues
        //  3: !a.balance := 3      SOIL 2 (runs despite the query error above)
        //  4: ? a.balance          query value 3
        loaded();
        String script = "!new Account('a')\n"
                + "? a.nosuch\n"
                + "!a.balance := 3\n"
                + "? a.balance";
        Map<String, Object> r = host.runSoil(script, false);
        assertTrue((Boolean) r.get("ok"), "a query error never fails the script: errors=" + errors(r));
        assertEquals(2, r.get("statements_executed"), "both SOIL statements ran");
        List<Map<String, Object>> q = queries(r);
        assertEquals(2, q.size());
        // q[0]: the bad query carries an error (a {type,message} map), no value.
        assertTrue(q.get(0).containsKey("error"), q.get(0).toString());
        assertFalse(q.get(0).containsKey("value"));
        assertEquals(1, q.get(0).get("after_statement"));
        // q[1]: the later query still ran and saw balance = 3.
        assertEquals("3", String.valueOf(q.get(1).get("value")));
        assertEquals(2, q.get(1).get("after_statement"));
        assertEquals(3L, balance());
    }

    @Test
    void undefinedQueryResultIsReturnedAsAValue() throws Exception {
        //  1: ? 1 div 0   -> undefined result, returned as a value the way use_eval does (no throw).
        loaded();
        Map<String, Object> r = host.runSoil("? 1 div 0", false);
        assertTrue((Boolean) r.get("ok"));
        List<Map<String, Object>> q = queries(r);
        assertEquals(1, q.size());
        assertFalse(q.get(0).containsKey("error"), "an undefined result is a value, not an error");
        assertEquals(true, q.get(0).get("undefined"));
        assertEquals("OclVoid", q.get(0).get("type"));
        assertEquals(0, q.get(0).get("after_statement"), "no statement ran before the query");
    }

    // ---- a refused statement in the middle: later check lines still run -----------------------------

    @Test
    void laterChecksRunAfterARefusedStatement() throws Exception {
        // A precondition refusal on a middle statement must not stop later shell lines. The model has no
        // operations, so to get a refusal-shaped failure we use an undefined operation call as a run error
        // (an error, like a refusal, does not stop the loop) and confirm the later check still evaluates.
        //  1: !new Account('a')    SOIL 1
        //  2: !a.balance := 2      SOIL 2
        //  3: !a.nope()            SOIL 3: undefined op -> run error (statement fails, loop continues)
        //  4: check                query[0] after_statement=3 (a.nope did not change state) -> ok (balance 2)
        //  5: ? a.balance          query[1] after_statement=3 value 2
        loaded();
        String script = "!new Account('a')\n"
                + "!a.balance := 2\n"
                + "!a.nope()\n"
                + "check\n"
                + "? a.balance";
        Map<String, Object> r = host.runSoil(script, false);
        assertFalse((Boolean) r.get("ok"), "the undefined op is a run error");
        assertFalse(errors(r).isEmpty());
        List<Map<String, Object>> q = queries(r);
        assertEquals(2, q.size(), "both shell lines after the failed statement still evaluated");
        assertEquals("check", q.get(0).get("kind"));
        assertEquals(true, q.get(0).get("ok"), "balance 2 satisfies nonNeg");
        assertEquals("2", String.valueOf(q.get(1).get("value")));
    }

    // ---- the 200 cap: 300 '?' lines -> 200 entries, queries_skipped 100 -----------------------------

    @Test
    void queriesAreCappedAtTwoHundredWithQueriesSkippedCount() throws Exception {
        // 300 '?' lines are all read-only shell lines. With evaluate_queries true the first 200 are
        // evaluated (queries.size == 200) and the remaining 100 are counted in queries_skipped.
        loaded();
        StringBuilder sb = new StringBuilder("!new Account('a')\n");
        for (int i = 0; i < 300; i++) {
            sb.append("? ").append(i).append('\n');
        }
        Map<String, Object> r = host.runSoil(sb.toString(), false);
        assertTrue((Boolean) r.get("ok"), "errors=" + errors(r));
        assertEquals(1, r.get("statements_executed"), "only the single SOIL statement counts");
        assertEquals(UseHost.MAX_EVALUATED_QUERIES, queries(r).size(), "capped at 200");
        assertEquals(100, r.get("queries_skipped"));
        // Skipped (not evaluated) lines are not added to ignored_shell_lines either.
        assertEquals(0, ignored(r).size());
    }

    @Test
    void aFiveThousandLineScriptStaysWithinTheDeadline() throws Exception {
        // Hostile but legal: 5000 '?' lines (all shell) plus one SOIL statement. Only 200 are evaluated;
        // the run completes well within the default deadline and within the 30 s test timeout.
        loaded();
        StringBuilder sb = new StringBuilder("!new Account('a')\n");
        for (int i = 0; i < 5000; i++) {
            sb.append("? ").append(i).append('\n');
        }
        Map<String, Object> r = host.runSoil(sb.toString(), false);
        assertTrue((Boolean) r.get("ok"), "errors=" + errors(r));
        assertEquals(1, r.get("statements_executed"));
        assertEquals(UseHost.MAX_EVALUATED_QUERIES, queries(r).size());
        assertEquals(5000 - UseHost.MAX_EVALUATED_QUERIES, r.get("queries_skipped"));
    }

    // ---- deadline: a query honours the run deadline just like a statement ---------------------------

    @Test
    void aQueryHonoursTheRunDeadline() throws Exception {
        // The deadline is checked before every statement AND before every in-place evaluation. With a 1 ns
        // deadline the very first line - here a query - is already past the deadline, so the run stops with
        // the Timeout note, evaluates nothing, and keeps the (empty) executed prefix; the session stays
        // usable. This exercises the deadline check on the query/evaluation path.
        loaded();
        host.setDeadline(Duration.ofNanos(1));
        Map<String, Object> r = host.runSoil("? 1 + 1\n!new Account('a')\ncheck", false);
        assertFalse((Boolean) r.get("ok"), "a timed-out run is not ok");
        @SuppressWarnings("unchecked")
        Map<String, Object> err = (Map<String, Object>) r.get("error");
        assertEquals("Timeout", err.get("type"), "deadline note present");
        assertEquals(0, r.get("statements_executed"), "nothing ran before the deadline");
        assertEquals(0, queries(r).size(), "no query evaluated past the deadline");

        // The session is still usable after the deadline stop (a fresh run with the default deadline works).
        host.setDeadline(null); // restore the 60 s default
        Map<String, Object> ok = host.runSoil("!new Account('b')\n? b.balance", false);
        assertTrue((Boolean) ok.get("ok"), "errors=" + errors(ok));
        assertEquals(1, ok.get("statements_executed"));
        assertEquals(1, queries(ok).size());
    }

    // ---- trial-4 shape: a check -d after each step returns one check result per check line -----------

    @Test
    void scenarioWithCheckAfterEachStepReturnsOneCheckResultPerCheckLine() throws Exception {
        //  1: !new Account('a')   SOIL 1
        //  2: !a.balance := 1     SOIL 2
        //  3: check -d            query[0] after_statement=2, ok (balance 1)
        //  4: !a.balance := -1    SOIL 3
        //  5: check -d            query[1] after_statement=3, violated with offender a (balance -1)
        //  6: !a.balance := 0     SOIL 4
        //  7: check -d            query[2] after_statement=4, ok (balance 0)
        loaded();
        String script = "!new Account('a')\n"
                + "!a.balance := 1\n"
                + "check -d\n"
                + "!a.balance := -1\n"
                + "check -d\n"
                + "!a.balance := 0\n"
                + "check -d";
        Map<String, Object> r = host.runSoil(script, false);
        assertEquals(4, r.get("statements_executed"));
        List<Map<String, Object>> q = queries(r);
        assertEquals(3, q.size(), "one check result per check line");
        assertEquals(List.of(2, 3, 4), q.stream().map(e -> e.get("after_statement")).toList());
        assertEquals(true, q.get(0).get("ok"));
        assertEquals(false, q.get(1).get("ok"));
        assertEquals(List.of("a"), offenders(q.get(1)));
        assertEquals(true, q.get(2).get("ok"));
    }

    // ---- validate_soil never evaluates: ?/:/check stay under ignored_shell_lines --------------------

    @Test
    void validateSoilNeverEvaluatesAndKeepsShellLinesIgnored() throws Exception {
        loaded();
        String script = "!new Account('a')\n? a.balance\ncheck -d\n: Integer";
        Map<String, Object> v = host.validateSoil(script);
        assertTrue((Boolean) v.get("ok"), "errors=" + v.get("errors"));
        assertEquals(1, v.get("statements"));
        assertFalse(v.containsKey("queries"), "validate_soil never produces a queries list");
        List<Map<String, Object>> ig = ignored(v);
        assertEquals(3, ig.size(), ig.toString());
        // The hints now point to use_run_soil for the read-only kinds.
        assertEquals(UseHost.SHELL_HINT_QUERY, ig.get(0).get("hint"));
        assertEquals(UseHost.SHELL_HINT_CHECK, ig.get(1).get("hint"));
        assertEquals(UseHost.SHELL_HINT_QUERY, ig.get(2).get("hint"), ": is a type query");
    }
}
