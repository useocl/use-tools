package dev.usemcp.host;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Unit test for the additive {@link UseHost#statementLines(String)} API: it maps
 * a {@link StatementDelta}'s 1-based {@code statementIndex} (and the
 * {@code statement_index} of a run's {@code errors}/{@code refusals}) back to the
 * 1-based source line of the ORIGINAL script, skipping blanks and comments and
 * accounting for block comments and the leading {@code !} shell prefix.
 */
class UseHostStatementLinesTest {

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void linesSkipBlanksAndComments() {
        // Hand-computed: original line numbers (1-based) of the runnable statements.
        //  1: !new Item('a')      -> line 1
        //  2: (blank)
        //  3: -- a comment         (skipped)
        //  4: !a.n := 5           -> line 4
        //  5: /* block
        //  6:    comment */ !a.n := -1   -> the statement is on line 6
        String script =
                "!new Item('a')\n"      // line 1
              + "\n"                      // line 2 blank
              + "-- a comment\n"         // line 3 comment
              + "!a.n := 5\n"            // line 4
              + "/* block\n"             // line 5
              + "   comment */ !a.n := -1\n"; // line 6
        List<Integer> lines = UseHost.statementLines(script);
        assertEquals(List.of(1, 4, 6), lines, "runnable statement source lines");
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void indexMatchesSplitStatementsOrder() {
        String script = "!new Item('a')\n!a.n := 5\n!a.n := -1\n";
        List<Integer> lines = UseHost.statementLines(script);
        // One line per runnable statement, same count and order as splitStatements.
        assertEquals(UseHost.splitStatements(script).size(), lines.size());
        assertEquals(List.of(1, 2, 3), lines);
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void nullScriptThrows() {
        assertThrows(HostException.class, () -> UseHost.statementLines(null));
    }
}
