package dev.usemcp.host;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Pins USE's real per-statement verdicts for the L3 live-diagnostics fixtures,
 * so the LSP's hand-computed expectations cannot silently drift from USE's
 * actual behaviour. Each expectation here was recorded by running USE 7.5.0
 * (headless, {@code -nogui -nr}) and reproduced through {@link UseHost}.
 *
 * <p>Key facts this test locks in:
 * <ul>
 *   <li>An invariant {@code self.n >= 0} over an object whose attribute {@code n}
 *       is unset evaluates to <b>violated</b> (not undefined), with the object as
 *       an offender.</li>
 *   <li>A protocol-state-machine refusal (an out-of-order operation call) surfaces
 *       as an entry in the run result's {@code errors} list keyed by
 *       {@code statement_index}, not in {@code refusals}; the run continues.</li>
 * </ul>
 */
class UseHostLiveBaselineTest {

    private static UseHost loaded(Path model) {
        UseHost h = new UseHost();
        h.loadModel(model);
        return h;
    }

    private static Path itemsModel() throws Exception {
        Path dir = Files.createTempDirectory("l3base-items");
        Path items = dir.resolve("items.use");
        Files.writeString(items,
                "model Items\n"
              + "class Item\n  attributes n : Integer\nend\n"
              + "constraints\ncontext Item inv nonNeg: self.n >= 0\n");
        return items;
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void okScriptViolatesThenSatisfies() throws Exception {
        UseHost h = loaded(itemsModel());
        List<StatementDelta> deltas = new ArrayList<>();
        h.addDeltaListener(deltas::add);
        Map<String, Object> r = h.runSoil("!new Item('a')\n!a.n := 5\n", false);

        assertTrue(Boolean.TRUE.equals(r.get("ok")), "ok.soil runs clean");
        assertEquals(2, deltas.size());
        // stmt 1: unset n -> violated
        assertEquals("violated", deltas.get(0).changes().get(0).to());
        assertEquals("satisfied", deltas.get(0).changes().get(0).from());
        // stmt 2: n := 5 -> satisfied
        assertEquals("satisfied", deltas.get(1).changes().get(0).to());
        // final state: all satisfied
        assertEquals("satisfied", h.invariants().get(0).status());
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void badScriptFinalStateViolatedWithOffender() throws Exception {
        UseHost h = loaded(itemsModel());
        List<StatementDelta> deltas = new ArrayList<>();
        h.addDeltaListener(deltas::add);
        h.runSoil("!new Item('a')\n!a.n := 5\n!a.n := -1\n!a.n := 7\n!a.n := -2\n", false);
        // Alternating violated/satisfied across the five statements.
        assertEquals(List.of("violated", "satisfied", "violated", "satisfied", "violated"),
                deltas.stream().map(d -> d.changes().get(0).to()).toList());
        // Final state: violated by 'a'.
        InvariantStatus fin = h.invariants().get(0);
        assertEquals("violated", fin.status());
        assertEquals(List.of("a"), fin.offenders());
    }

    @SuppressWarnings("unchecked")
    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void refusalSurfacesAsErrorKeyedByStatementIndexAndRunContinues() throws Exception {
        Path dir = Files.createTempDirectory("l3base-flight");
        Path flight = dir.resolve("flight.use");
        Files.writeString(flight,
                "model FlightPsm\n"
              + "class Flight\n  operations\n    board() begin end\n    depart() begin end\n    land() begin end\n"
              + "  statemachines\n    psm Lifecycle\n      states\n        start : initial\n        planned\n"
              + "        boarding\n        airborne\n        landed : final\n"
              + "      transitions\n        start    -> planned  { create }\n        planned  -> boarding { board() }\n"
              + "        boarding -> airborne { depart() }\n        airborne -> landed   { land() }\n    end\nend\n");
        UseHost h = loaded(flight);
        List<StatementDelta> deltas = new ArrayList<>();
        h.addDeltaListener(deltas::add);
        Map<String, Object> r = h.runSoil("!new Flight('f')\n!f.depart()\n!f.board()\n", false);

        assertFalse(Boolean.TRUE.equals(r.get("ok")), "a refusal makes the run not-ok");
        List<Map<String, Object>> errors = (List<Map<String, Object>>) r.get("errors");
        assertEquals(1, errors.size(), "one PSM refusal in errors");
        assertEquals(2, ((Number) errors.get(0).get("statement_index")).intValue(),
                "refusal is on statement 2 (f.depart())");
        assertTrue(String.valueOf(errors.get(0).get("message"))
                        .contains("No valid transition available in protocol state machine"),
                "USE's refusal text");
        // Run continues: all three statements produced a delta.
        assertEquals(3, deltas.size(), "run continues past the refusal to statement 3");
    }
}
