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
 * J07: {@link UseHost} joins a multi-line compound SOIL block ({@code !for ... do}/{@code !if ... then}/
 * {@code !while ... do} up to its matching {@code end}) into the single one-line form USE executes, so
 * {@link UseHost#validateSoil} and {@link UseHost#runSoil} agree. USE's shell runs a script line by line,
 * so only the one-line form parses (verified in USE 7.5.0: inner statements are {@code ;}-separated, a
 * space separator fails with {@code mismatched input ... expecting 'end'}); the host now joins the block
 * for the author.
 *
 * <p>Expected numbers below are hand-computed. Model: {@code class Account { balance : Integer }}. A fresh
 * {@code !new Account('b')} leaves {@code balance} undefined, so every loop test first sets
 * {@code b.balance := 0}. Each test has a 30&nbsp;s safety timeout.
 */
@Timeout(value = 30, unit = SECONDS)
class UseHostCompoundTest {

    private UseHost host;

    @AfterEach
    void tearDown() {
        if (host != null) {
            host.close();
        }
    }

    private static Path accountModel() throws Exception {
        Path dir = Files.createTempDirectory("compound");
        Path m = dir.resolve("bank.use");
        Files.writeString(m, "model Bank\nclass Account\nattributes\n  balance : Integer\nend\n");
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

    // ---- the one-line form and its two multi-line equivalents all give balance 40 --------------------

    @Test
    void oneLineLoopAddsFortyToZeroOverTwoIterations() throws Exception {
        // 3 runnable statements: !new (1), !b.balance := 0 (1), the loop (1, counted once).
        // The loop body runs twice adding 20 each time: 0 -> 20 -> 40.
        loaded();
        String script = "!new Account('b')\n"
                + "!b.balance := 0\n"
                + "!for i in Sequence{1,2} do b.balance := b.balance + 20 end";
        Map<String, Object> r = host.runSoil(script, false);
        assertTrue((Boolean) r.get("ok"), "errors=" + errors(r));
        assertEquals(3, r.get("statements_executed"));
        assertEquals(40L, balance());
    }

    @Test
    void multiLineLoopWithBangInnerAndBangEndGivesFortyAsOneStatement() throws Exception {
        // Same loop over three lines, inner line prefixed with '!' and the closer written '!end'.
        //   line 3: !for i in Sequence{1,2} do
        //   line 4:   !b.balance := b.balance + 20
        //   line 5: !end
        // The block is ONE runnable statement at line 3; total runnable statements = 3.
        loaded();
        String script = "!new Account('b')\n"
                + "!b.balance := 0\n"
                + "!for i in Sequence{1,2} do\n"
                + "  !b.balance := b.balance + 20\n"
                + "!end";
        Map<String, Object> v = host.validateSoil(script);
        assertTrue((Boolean) v.get("ok"), "errors=" + v.get("errors"));
        assertEquals(1, v.get("loops"));
        assertEquals(1, v.get("max_nesting"));
        // statementLines: the block maps to its opening line (3); 3 runnable statements overall.
        assertEquals(List.of(1, 2, 3), UseHost.statementLines(script));
        Map<String, Object> r = host.runSoil(script, false);
        assertTrue((Boolean) r.get("ok"), "errors=" + errors(r));
        assertEquals(3, r.get("statements_executed"));
        assertEquals(40L, balance());
    }

    @Test
    void multiLineLoopWithPlainInnerAndPlainEndGivesFortyAsOneStatement() throws Exception {
        // Same loop, inner line WITHOUT '!' and the closer a bare 'end'. Both styles are accepted.
        loaded();
        String script = "!new Account('b')\n"
                + "!b.balance := 0\n"
                + "!for i in Sequence{1,2} do\n"
                + "  b.balance := b.balance + 20\n"
                + "end";
        Map<String, Object> r = host.runSoil(script, false);
        assertTrue((Boolean) r.get("ok"), "errors=" + errors(r));
        assertEquals(3, r.get("statements_executed"));
        assertEquals(40L, balance());
    }

    // ---- nesting ------------------------------------------------------------------------------------

    @Test
    void nestedForContainingIfOverSeveralLinesRunsAsOneStatement() throws Exception {
        // !for containing an !if, five lines. AST: for(1) + if(1) + assign(1) = loops 1, max_nesting 2.
        // Runnable statements: !new (1), !b.balance := 0 (1), the for-block (1) = 3; balance 0 -> 40.
        loaded();
        String script = "!new Account('b')\n"
                + "!b.balance := 0\n"
                + "!for i in Sequence{1,2} do\n"
                + "  !if true then\n"
                + "    !b.balance := b.balance + 20\n"
                + "  !end\n"
                + "!end";
        Map<String, Object> v = host.validateSoil(script);
        assertTrue((Boolean) v.get("ok"), "errors=" + v.get("errors"));
        assertEquals(1, v.get("loops"));
        assertEquals(2, v.get("max_nesting"));
        Map<String, Object> r = host.runSoil(script, false);
        assertTrue((Boolean) r.get("ok"), "errors=" + errors(r));
        assertEquals(3, r.get("statements_executed"));
        assertEquals(40L, balance());
    }

    @Test
    void fourDeepNestedBlockRefusedByBudgetJustLikeTheOneLineForm() throws Exception {
        // MAX_NESTING = 3. A loop nested four deep (for>for>for>for) has max_nesting 4 and must be refused
        // before anything runs, identically whether written over many lines or on one line.
        loaded();
        String multiLine = "!new Account('b')\n!b.balance := 0\n"
                + "!for a in Sequence{1} do\n"
                + "  !for c in Sequence{1} do\n"
                + "    !for d in Sequence{1} do\n"
                + "      !for e in Sequence{1} do\n"
                + "        !b.balance := b.balance + 1\n"
                + "      !end\n"
                + "    !end\n"
                + "  !end\n"
                + "!end";
        String oneLine = "!new Account('b')\n!b.balance := 0\n"
                + "!for a in Sequence{1} do for c in Sequence{1} do for d in Sequence{1} do "
                + "for e in Sequence{1} do b.balance := b.balance + 1 end end end end";
        for (String script : List.of(multiLine, oneLine)) {
            Map<String, Object> v = host.validateSoil(script);
            assertEquals(4, v.get("max_nesting"), "both forms nest four deep");
            HostException ex = org.junit.jupiter.api.Assertions.assertThrows(
                    HostException.class, () -> host.runSoil(script, false));
            assertEquals(HostException.VALUE_ERROR, ex.type());
            assertTrue(ex.getMessage().contains("MAX_NESTING"), ex.getMessage());
        }
        // Nothing executed by either: the object was never created.
        Map<String, Object> state = host.getState(null, null);
        assertEquals(0, ((List<?>) state.get("objects")).size());
    }

    // ---- unterminated block -------------------------------------------------------------------------

    @Test
    void unterminatedBlockIsAValidateErrorOnTheOpeningLineAndRunsNothing() throws Exception {
        // Opener on line 2 (!for...) with no matching end: validateSoil reports
        // "unterminated compound statement" at line 2, column 2 ('!'=col 1, 'for' starts at col 2),
        // and runSoil executes nothing, so the Account created on line 1 does not exist.
        loaded();
        String script = "!new Account('b')\n"
                + "!for i in Sequence{1,2} do\n"
                + "  !b.balance := b.balance + 20";
        Map<String, Object> v = host.validateSoil(script);
        assertFalse((Boolean) v.get("ok"));
        Map<String, Object> firstErr = errors(v).get(0);
        assertEquals(2, firstErr.get("line"));
        assertEquals(2, firstErr.get("column"));
        assertEquals("unterminated compound statement", firstErr.get("message"));
        Map<String, Object> r = host.runSoil(script, false);
        assertFalse((Boolean) r.get("ok"));
        assertEquals(0, r.get("statements_executed"));
        Map<String, Object> state = host.getState(null, null);
        assertEquals(0, ((List<?>) state.get("objects")).size(),
                "nothing ran, so the object created before the block does not exist");
    }

    // ---- end inside a string literal / -- comment does not close the block --------------------------

    @Test
    void endInStringLiteralAndCommentDoesNotCloseTheBlock() throws Exception {
        // The inner line mentions 'end do for' in a string and a trailing "-- end here" comment. Neither
        // closes the block: only the real !end on line 5 does. 'end do for'.size() = 10, added twice = 20.
        loaded();
        String script = "!new Account('b')\n"
                + "!b.balance := 0\n"
                + "!for i in Sequence{1,2} do\n"
                + "  !b.balance := b.balance + ('end do for'.size()) -- end here\n"
                + "!end";
        Map<String, Object> v = host.validateSoil(script);
        assertTrue((Boolean) v.get("ok"), "errors=" + v.get("errors"));
        assertEquals(1, v.get("loops"));
        Map<String, Object> r = host.runSoil(script, false);
        assertTrue((Boolean) r.get("ok"), "errors=" + errors(r));
        assertEquals(3, r.get("statements_executed"));
        assertEquals(20L, balance());
    }

    // ---- error inside a block maps to the offending inner line --------------------------------------

    @Test
    void errorInsideBlockReportsTheOriginalInnerLine() throws Exception {
        // Second inner line (line 4) calls an undefined operation b.nope(). The run error maps to the
        // original line 4, column 3 (two spaces of indentation then 'b'), not the block's opening line.
        loaded();
        String script = "!new Account('b')\n"
                + "!for i in Sequence{1,2} do\n"
                + "  b.balance := 1\n"
                + "  b.nope()\n"
                + "end";
        Map<String, Object> r = host.runSoil(script, false);
        assertFalse((Boolean) r.get("ok"));
        Map<String, Object> e = errors(r).get(0);
        assertEquals(4, e.get("line"), "error maps to the offending inner line");
        assertEquals(3, e.get("column"));
    }

    // ---- a block followed by more statements keeps the later lines' numbers -------------------------

    @Test
    void statementsAfterABlockKeepTheirOriginalLineNumbers() throws Exception {
        // Block on lines 3-5, then two plain statements on lines 6 and 7. statementLines must be
        // [1, 2, 3, 6, 7]: the block is one statement at its opening line 3, and the trailing statements
        // keep lines 6 and 7. The undefined op on line 7 reports line 7 in the run error.
        loaded();
        String script = "!new Account('b')\n"           // 1
                + "!b.balance := 0\n"                     // 2
                + "!for i in Sequence{1,2} do\n"          // 3 (block opens)
                + "  b.balance := b.balance + 20\n"       // 4
                + "end\n"                                   // 5 (block closes)
                + "!b.balance := b.balance + 5\n"         // 6
                + "!b.nope()";                              // 7 (undefined op)
        assertEquals(List.of(1, 2, 3, 6, 7), UseHost.statementLines(script));
        Map<String, Object> r = host.runSoil(script, false);
        assertFalse((Boolean) r.get("ok"));
        // The error is the undefined op on the trailing line 7 (not inside the block).
        Map<String, Object> e = errors(r).get(0);
        assertEquals(5, e.get("statement_index"), "5th runnable statement");
        assertEquals(7, e.get("line"));
    }
}
