package dev.usemcp.host;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * J08: {@link UseHost} recognises USE-shell-only lines in a SOIL script ({@code ?expr}, {@code :expr},
 * {@code check [-d -v -a]}, a bare {@code c}, {@code exit}/{@code quit}, {@code help}, {@code info ...}),
 * at compound-block depth 0, and <em>skips</em> them: they are never compiled, executed or counted, and
 * are reported under {@code ignored_shell_lines} (with a one-sentence {@code hint} each and a one-line
 * {@code note}) rather than failing the script. Scripts without shell lines behave exactly as before, and
 * J07's compound-statement behaviour is unchanged.
 *
 * <p>All expectations below are hand-computed. Model: {@code class Account { balance : Integer }} with
 * {@code inv nonNeg: balance >= 0}. Each test has a 30&nbsp;s safety timeout.
 */
@Timeout(value = 30, unit = SECONDS)
class UseHostShellLinesTest {

    private UseHost host;

    @AfterEach
    void tearDown() {
        if (host != null) {
            host.close();
        }
    }

    private static Path accountModel() throws Exception {
        Path dir = Files.createTempDirectory("shelllines");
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
    private static List<Map<String, Object>> errors(Map<String, Object> r) {
        return (List<Map<String, Object>>) r.get("errors");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> ignored(Map<String, Object> r) {
        return (List<Map<String, Object>>) r.get("ignored_shell_lines");
    }

    // ---- the canonical scenario from the task -------------------------------------------------------

    @Test
    void canonicalScenarioValidatesTwoStatementsAndIgnoresFourShellLines() throws Exception {
        //  1: !new Account('a')   -> SOIL statement 1
        //  2: !a.balance := 5     -> SOIL statement 2
        //  3: ? a.balance         -> shell (query),       hint "use use_eval for queries"
        //  4: check -d            -> shell (check),       hint "use use_check ..."
        //  5: c                   -> shell (not needed),  hint "not needed through the tools"
        //  6: exit                -> shell (not needed),  hint "not needed through the tools"
        // validate: ok, 2 statements, 4 ignored on lines 3..6. run: 2 executed, balance 5, no exit.
        loaded();
        String script = "!new Account('a')\n"
                + "!a.balance := 5\n"
                + "? a.balance\n"
                + "check -d\n"
                + "c\n"
                + "exit";

        Map<String, Object> v = host.validateSoil(script);
        assertTrue((Boolean) v.get("ok"), "errors=" + v.get("errors"));
        assertEquals(2, v.get("statements"));
        List<Map<String, Object>> ig = ignored(v);
        assertEquals(4, ig.size(), ig.toString());
        assertEquals(List.of(3, 4, 5, 6),
                ig.stream().map(e -> e.get("line")).toList());
        assertEquals(UseHost.SHELL_HINT_QUERY, ig.get(0).get("hint"));
        assertEquals("? a.balance", ig.get(0).get("text"));
        assertEquals(UseHost.SHELL_HINT_CHECK, ig.get(1).get("hint"));
        assertEquals(UseHost.SHELL_HINT_NOT_NEEDED, ig.get(2).get("hint"));
        assertEquals(UseHost.SHELL_HINT_NOT_NEEDED, ig.get(3).get("hint"));
        assertFalse((Boolean) v.get("ignored_shell_lines_truncated"));
        assertEquals(UseHost.IGNORED_SHELL_LINES_NOTE, v.get("note"));

        Map<String, Object> r = host.runSoil(script, false, false); // J09: evaluate_queries=false keeps J08 behaviour
        assertTrue((Boolean) r.get("ok"), "errors=" + errors(r));
        assertEquals(2, r.get("statements_executed"), "only the two SOIL statements ran");
        assertEquals(4, ignored(r).size());
        assertEquals(5L, balance(), "balance set by the two SOIL statements");
        // No 'check' was run: the run result carries no check verdict keys of its own.
        assertFalse(r.containsKey("failures"), "no check performed through run_soil");
        assertFalse(r.containsKey("failed"));
        // 'exit' did not exit: the session is still usable (eval above already proved it).
    }

    // ---- check flag combinations, : and ? forms, comments, indentation ------------------------------

    @Test
    void everyCheckFlagCombinationAndQueryFormIsRecognised() throws Exception {
        //  1: check               -> check
        //  2: check -d            -> check
        //  3: check -v            -> check
        //  4: check -d -v         -> check
        //  5:   check -a          -> check (indented)
        //  6: ? 1 + 1             -> query
        //  7: : Integer           -> query (type query)
        //  8: check -d   -- note  -> check (trailing comment blanked)
        //  9: ?x.y -- q           -> query (trailing comment blanked)
        // All 9 lines are shell; 0 SOIL statements.
        loaded();
        String script = "check\n"
                + "check -d\n"
                + "check -v\n"
                + "check -d -v\n"
                + "  check -a\n"
                + "? 1 + 1\n"
                + ": Integer\n"
                + "check -d   -- note\n"
                + "?x.y -- q";
        Map<String, Object> v = host.validateSoil(script);
        assertTrue((Boolean) v.get("ok"), "errors=" + v.get("errors"));
        assertEquals(0, v.get("statements"));
        List<Map<String, Object>> ig = ignored(v);
        assertEquals(9, ig.size(), ig.toString());
        assertEquals(UseHost.SHELL_HINT_CHECK, ig.get(0).get("hint"));
        assertEquals(UseHost.SHELL_HINT_CHECK, ig.get(4).get("hint"));
        assertEquals(UseHost.SHELL_HINT_QUERY, ig.get(5).get("hint"));
        assertEquals(UseHost.SHELL_HINT_QUERY, ig.get(6).get("hint"), ": is a type query");
        assertEquals(UseHost.SHELL_HINT_CHECK, ig.get(7).get("hint"));
        // The reported text is the original line (trimmed), comment and all.
        assertEquals("check -d   -- note", ig.get(7).get("text"));
    }

    // ---- lines that merely look like shell lines but are SOIL ---------------------------------------

    @Test
    void lookalikesAreSoilNotShellLines() throws Exception {
        //  1: !new Account('check1')      SOIL: object named check1 (not the word 'check' alone)
        //  2: !checkpoint := check1       SOIL: identifier starting 'check', := assignment
        //  3: !new Account('c')           SOIL: object named 'c' (c appears in a statement, not alone)
        //  4: !c.balance := 2             SOIL: navigation on object c
        //  5: -- ? comment                a comment line (skipped, not a shell line)
        //  6: !check1.balance := -1       SOIL: another navigation on 'check' prefix name (balance -1)
        // 5 SOIL statements, 0 ignored shell lines. nonNeg becomes violated (balance -1) but that is a
        // check concern, not a run error, so the run is still ok.
        loaded();
        String script = "!new Account('check1')\n"
                + "!checkpoint := check1\n"
                + "!new Account('c')\n"
                + "!c.balance := 2\n"
                + "-- ? comment\n"
                + "!check1.balance := -1";
        Map<String, Object> v = host.validateSoil(script);
        assertTrue((Boolean) v.get("ok"), "errors=" + v.get("errors"));
        assertEquals(5, v.get("statements"));
        assertEquals(0, ignored(v).size(), "none of these are shell lines");
        assertFalse((Boolean) v.get("ignored_shell_lines_truncated"));
        assertFalse(v.containsKey("note"), "no note when nothing was ignored");

        Map<String, Object> r = host.runSoil(script, false);
        assertTrue((Boolean) r.get("ok"), "errors=" + errors(r));
        assertEquals(5, r.get("statements_executed"));
        assertEquals(0, ignored(r).size());
    }

    @Test
    void stringLiteralContainingQueryOrCheckIsNotAShellLine() throws Exception {
        //  1: !new Account('a')
        //  2: !a.balance := ('? x check'.size())   a string with '? x check' inside -> SOIL, not shell.
        // 'size' of "? x check" = 9. 2 SOIL statements, 0 ignored.
        loaded();
        String script = "!new Account('a')\n"
                + "!a.balance := ('? x check'.size())";
        Map<String, Object> v = host.validateSoil(script);
        assertTrue((Boolean) v.get("ok"), "errors=" + v.get("errors"));
        assertEquals(2, v.get("statements"));
        assertEquals(0, ignored(v).size());
        Map<String, Object> r = host.runSoil(script, false);
        assertTrue((Boolean) r.get("ok"), "errors=" + errors(r));
        assertEquals(2, r.get("statements_executed"));
        assertEquals(9L, balance());
    }

    // ---- a lone 'c' inside a compound block is NOT a shell line (it is SOIL inside the block) --------

    @Test
    void loneCInsideCompoundBlockIsSoilAndErrorsAsBefore() throws Exception {
        // Shell-line recognition is only at block depth 0. Inside a !for block, a lone 'c' line is part of
        // the SOIL statement, exactly as in J07: the block is one statement and 'c' is an (illegal) inner
        // statement, so the run reports an error (not an ignored shell line) and nothing is ignored.
        //  1: !new Account('b')
        //  2: !for i in Sequence{1,2} do
        //  3:   c                         <- inside the block: SOIL, not a shell line
        //  4: end
        loaded();
        String script = "!new Account('b')\n"
                + "!for i in Sequence{1,2} do\n"
                + "  c\n"
                + "end";
        Map<String, Object> v = host.validateSoil(script);
        // validate: NOTHING is ignored (the 'c' is inside the block, so it was never treated as a shell
        // line). The AST pre-flight accepts a bare 'c' as an expression statement; the error only surfaces
        // when the block is compiled against the model at run time. There are two RUNNABLE statements: the
        // !new and the whole for-block (one statement), which statementLines confirms.
        assertEquals(0, ignored(v).size(), "no shell line: 'c' is inside the compound block");
        assertEquals(List.of(1, 2), UseHost.statementLines(script),
                "two runnable statements: !new (line 1) and the block (opens line 2)");

        // run: compiling 'for ... do ; c end' against the model fails ('c' is undefined), so the run is not
        // ok and reports an error - still nothing is ignored. (The error maps to the block's opening line 2,
        // the J07 fallback when the compiler gives no usable inner column.)
        Map<String, Object> r = host.runSoil(script, false);
        assertFalse((Boolean) r.get("ok"), "a lone 'c' inside a block errors at run time");
        assertEquals(0, ignored(r).size(), "no shell line inside the block");
        assertFalse(errors(r).isEmpty(), "the undefined 'c' is a run error");
        assertEquals(2, errors(r).get(0).get("line"), "mapped to the block's opening line");
    }

    // ---- a script of only shell lines: ok, 0 statements, nothing run, state unchanged ---------------

    @Test
    void scriptOfOnlyShellLinesRunsNothingAndLeavesStateUnchanged() throws Exception {
        loaded();
        String before = String.valueOf(host.getState(null, null).get("hash"));
        String script = "? 1 + 1\ncheck -d\nc\nhelp\ninfo vars\nexit";
        Map<String, Object> v = host.validateSoil(script);
        assertTrue((Boolean) v.get("ok"), "errors=" + v.get("errors"));
        assertEquals(0, v.get("statements"));
        assertEquals(6, ignored(v).size());

        Map<String, Object> r = host.runSoil(script, false, false); // J09: evaluate_queries=false keeps J08 behaviour
        assertTrue((Boolean) r.get("ok"), "errors=" + errors(r));
        assertEquals(0, r.get("statements_executed"));
        assertEquals(6, ignored(r).size());
        String after = String.valueOf(host.getState(null, null).get("hash"));
        assertEquals(before, after, "no statement ran, so the state is unchanged");
    }

    // ---- line numbers: an error after three ignored lines reports the ORIGINAL line -----------------

    @Test
    void errorAfterThreeIgnoredLinesReportsOriginalLine() throws Exception {
        //  1: !new Account('a')     SOIL statement 1 (ok)
        //  2: ? a.balance           ignored (line 2)
        //  3: check -d              ignored (line 3)
        //  4: c                     ignored (line 4)
        //  5: !a.nope()             SOIL statement 2: undefined op -> error reported on line 5
        loaded();
        String script = "!new Account('a')\n"
                + "? a.balance\n"
                + "check -d\n"
                + "c\n"
                + "!a.nope()";
        Map<String, Object> r = host.runSoil(script, false, false); // J09: evaluate_queries=false keeps J08 behaviour
        assertFalse((Boolean) r.get("ok"));
        assertEquals(3, ignored(r).size());
        Map<String, Object> e = errors(r).get(0);
        assertEquals(2, e.get("statement_index"), "the 2nd runnable SOIL statement");
        assertEquals(5, e.get("line"), "reported at the ORIGINAL line, past three ignored lines");
    }

    // ---- hostile: 5000 '?' lines accepted; ignored list capped at 200 with a truncated flag ---------

    @Test
    void fiveThousandQueryLinesAreAcceptedAndTheIgnoredListIsCappedAtTwoHundred() throws Exception {
        // 5000 '?' lines are all shell-only, so they do NOT count against MAX_STATEMENTS (= 5000). One real
        // SOIL statement runs. The ignored_shell_lines list is capped at 200 with ignored_shell_lines_truncated.
        loaded();
        StringBuilder sb = new StringBuilder("!new Account('a')\n");
        for (int i = 0; i < 5000; i++) {
            sb.append("? ").append(i).append('\n');
        }
        String script = sb.toString();
        Map<String, Object> v = host.validateSoil(script);
        assertTrue((Boolean) v.get("ok"), "errors=" + v.get("errors"));
        assertEquals(1, v.get("statements"), "only the single SOIL statement counts");
        assertEquals(UseHost.MAX_IGNORED_SHELL_LINES, ignored(v).size(), "capped at 200");
        assertTrue((Boolean) v.get("ignored_shell_lines_truncated"));

        Map<String, Object> r = host.runSoil(script, false, false); // J09: evaluate_queries=false keeps J08 behaviour
        assertTrue((Boolean) r.get("ok"), "errors=" + errors(r));
        assertEquals(1, r.get("statements_executed"));
        assertEquals(UseHost.MAX_IGNORED_SHELL_LINES, ignored(r).size());
        assertTrue((Boolean) r.get("ignored_shell_lines_truncated"));
    }

    @Test
    void aVeryLongQueryLineDoesNotBreakAnything() throws Exception {
        // A single '?' line of ~100 KB is one shell line, skipped. One SOIL statement runs.
        loaded();
        StringBuilder sb = new StringBuilder("? ");
        sb.append("x".repeat(100_000));
        String script = "!new Account('a')\n" + sb + "\n!a.balance := 1";
        Map<String, Object> v = host.validateSoil(script);
        assertTrue((Boolean) v.get("ok"), "errors=" + v.get("errors"));
        assertEquals(2, v.get("statements"));
        assertEquals(1, ignored(v).size());
        Map<String, Object> r = host.runSoil(script, false, false); // J09: evaluate_queries=false keeps J08 behaviour
        assertTrue((Boolean) r.get("ok"), "errors=" + errors(r));
        assertEquals(2, r.get("statements_executed"));
        assertEquals(1L, balance());
    }

    // ---- scripts without shell lines behave exactly as before ---------------------------------------

    @Test
    void scriptWithoutShellLinesHasEmptyIgnoredListAndNoNote() throws Exception {
        loaded();
        String script = "!new Account('a')\n!a.balance := 7";
        Map<String, Object> v = host.validateSoil(script);
        assertTrue((Boolean) v.get("ok"), "errors=" + v.get("errors"));
        assertEquals(2, v.get("statements"));
        assertTrue(v.containsKey("ignored_shell_lines"), "always present");
        assertEquals(0, ignored(v).size());
        assertFalse((Boolean) v.get("ignored_shell_lines_truncated"));
        assertFalse(v.containsKey("note"));
        Map<String, Object> r = host.runSoil(script, false);
        assertEquals(0, ignored(r).size());
        assertEquals(7L, balance());
    }

    // ---- statementLines/splitStatements skip shell lines --------------------------------------------

    @Test
    void statementLinesSkipShellLines() {
        //  1: !new Account('a')   -> line 1
        //  2: ? a.balance         (shell, skipped)
        //  3: check -d            (shell, skipped)
        //  4: !a.balance := 1     -> line 4
        String script = "!new Account('a')\n? a.balance\ncheck -d\n!a.balance := 1";
        assertEquals(List.of(1, 4), UseHost.statementLines(script));
        assertEquals(2, UseHost.splitStatements(script).size());
    }
}
