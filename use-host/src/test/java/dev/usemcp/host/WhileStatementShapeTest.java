package dev.usemcp.host;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Pins two facts about SOIL loops that the LSP's live-run deadline design relies
 * on (task L3):
 *
 * <ul>
 *   <li>A single-line {@code !while ... do ... end} is <b>one</b> SOIL statement
 *       (the SOIL cost estimator counts {@code loops = 0}, {@code nesting = 0}),
 *       so it passes the {@link ScriptBudget} and, crucially, the host's
 *       deadline — which is checked <em>between</em> statements — can never
 *       interrupt it mid-loop.</li>
 * </ul>
 *
 * <p>Consequence captured here so a future reader does not re-derive it: the LSP
 * cannot stop a runaway loop through the host's between-statement deadline; it
 * must enforce its own wall-clock deadline by abandoning the worker (newest-wins
 * publish), counting completed statements from the {@link StatementDelta}s it has
 * already received. This test stays fast (no runaway loop is executed).
 */
class WhileStatementShapeTest {

    private static Path model() throws Exception {
        Path dir = Files.createTempDirectory("while-shape");
        Path m = dir.resolve("m.use");
        Files.writeString(m, "model M\nclass Item\n  attributes n : Integer\nend\n"
                + "constraints\ncontext Item inv nonNeg: self.n >= 0\n");
        return m;
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void singleLineWhileIsOneStatementAndPassesTheBudget() throws Exception {
        UseHost h = new UseHost();
        h.loadModel(model());
        String script = "!i := 0\n!while i < 10 do i := i + 1 end\n";
        Map<String, Object> v = h.validateSoil(script);
        assertEquals(Boolean.TRUE, v.get("ok"), "the while script parses");
        assertEquals(0, ((Number) v.get("loops")).intValue(),
                "the SOIL estimator does not count the while as a loop node");
        assertEquals(0, ((Number) v.get("max_nesting")).intValue());
        // statementLines maps the two runnable statements to their source lines.
        assertEquals(java.util.List.of(1, 2), UseHost.statementLines(script));
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void aSmallWhileLoopRunsToCompletion() throws Exception {
        UseHost h = new UseHost();
        h.loadModel(model());
        // A bounded loop completes well within the deadline; proves the
        // statement executes as a unit (one delta for the whole loop statement).
        Map<String, Object> r = h.runSoil("!i := 0\n!while i < 10 do i := i + 1 end\n", false);
        assertEquals(Boolean.TRUE, r.get("ok"));
        assertEquals(2, ((Number) r.get("statements_executed")).intValue());
        assertTrue(((java.util.List<?>) r.get("errors")).isEmpty());
    }
}
