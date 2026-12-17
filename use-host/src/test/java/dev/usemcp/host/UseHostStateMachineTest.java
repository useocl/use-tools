package dev.usemcp.host;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Behavioural tests for protocol state machine support in {@link UseHost}
 * (describe, per-object current state, transition events, state invariants).
 * Expected values are hand-computed in comments before each assertion block.
 *
 * <p>Fixtures live under {@code ../tests/fixtures} relative to the Maven module.
 * Every test has a 30&nbsp;s timeout per the SM2 task.
 */
@Timeout(30)
class UseHostStateMachineTest {

    private static final Path FLIGHT = Path.of("..", "tests", "fixtures", "flight-psm.use");
    private static final Path DISPENSER = Path.of("..", "tests", "fixtures", "dispenser-psm.use");
    private static final Path STATEINV = Path.of("..", "tests", "fixtures", "stateinv-psm.use");
    private static final Path SMOKE = Path.of("..", "tests", "fixtures", "smoke.use");

    private UseHost host;

    @AfterEach
    void tearDown() {
        if (host != null) {
            host.close();
        }
    }

    // ---- describe -------------------------------------------------------------

    @Test
    void describeFlightReportsOneMachineFiveStatesFourTransitions() {
        // flight-psm.use: class Flight, one psm `Lifecycle` with
        //   states: start(initial), planned(normal), boarding(normal),
        //           airborne(normal), landed(final)   -> 5 states
        //   transitions: start->planned (create), planned->boarding (board),
        //                boarding->airborne (depart), airborne->landed (land)
        //                -> 4 transitions, no guards/postconditions.
        host = new UseHost();
        host.loadModel(FLIGHT);
        Map<String, Object> d = host.describeModel(List.of("Flight"));
        @SuppressWarnings("unchecked")
        Map<String, Object> classes = (Map<String, Object>) d.get("classes");
        @SuppressWarnings("unchecked")
        Map<String, Object> flight = (Map<String, Object>) classes.get("Flight");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> sms = (List<Map<String, Object>>) flight.get("statemachines");
        assertEquals(1, sms.size(), "one state machine");
        Map<String, Object> sm = sms.get(0);
        assertEquals("Lifecycle", sm.get("name"));
        assertEquals("protocol", sm.get("kind"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> states = (List<Map<String, Object>>) sm.get("states");
        assertEquals(5, states.size(), "five states");
        // Hand-computed type per state (order follows the model's declaration).
        assertEquals("initial", typeOf(states, "start"));
        assertEquals("normal", typeOf(states, "planned"));
        assertEquals("normal", typeOf(states, "boarding"));
        assertEquals("normal", typeOf(states, "airborne"));
        assertEquals("final", typeOf(states, "landed"));
        // No state invariants in this model.
        for (Map<String, Object> st : states) {
            assertNull(st.get("invariant"), "no state invariant for " + st.get("name"));
        }

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> trans = (List<Map<String, Object>>) sm.get("transitions");
        assertEquals(4, trans.size(), "four transitions");
        assertEquals("create", triggerFor(trans, "start", "planned"));
        assertEquals("board", triggerFor(trans, "planned", "boarding"));
        assertEquals("depart", triggerFor(trans, "boarding", "airborne"));
        assertEquals("land", triggerFor(trans, "airborne", "landed"));
    }

    @Test
    void classWithoutMachineGetsEmptyStatemachinesList() {
        // smoke.use: class Item has no state machine -> empty list.
        host = new UseHost();
        host.loadModel(SMOKE);
        Map<String, Object> d = host.describeModel(List.of("Item"));
        @SuppressWarnings("unchecked")
        Map<String, Object> classes = (Map<String, Object>) d.get("classes");
        @SuppressWarnings("unchecked")
        Map<String, Object> item = (Map<String, Object>) classes.get("Item");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> sms = (List<Map<String, Object>>) item.get("statemachines");
        assertTrue(sms.isEmpty(), "Item has no state machines");
        // And an object of such a class has an empty `states` list.
        host.runSoil("!new Item('a')", false);
        assertEquals(List.of(), statesOf(host, "a"));
    }

    // ---- legal sequence advances state + transition events --------------------

    @Test
    void legalSequenceAdvancesStateAndRecordsTransitionEvents() {
        // After !new Flight('f') the create transition fires: state `planned`.
        // board -> boarding, depart -> airborne, land -> landed.
        // Each operation call records, in order: operation_entered, transition,
        // operation_exited (FINDINGS.md section 6). The `create` event's
        // transition (start->planned) is observed on object creation.
        host = new UseHost();
        host.loadModel(FLIGHT);

        host.runSoil("!new Flight('f')", false);
        assertEquals(List.of(Map.of("machine", "Lifecycle", "state", "planned")),
                statesOf(host, "f"));

        host.runSoil("!f.board()", false);
        assertEquals("boarding", singleState(host, "f"));
        host.runSoil("!f.depart()", false);
        assertEquals("airborne", singleState(host, "f"));
        host.runSoil("!f.land()", false);
        assertEquals("landed", singleState(host, "f"));

        // Transition events: at least the three operation-driven transitions,
        // each lying between its operation_entered and operation_exited.
        List<EventLog.Entry> events = host.events(0);
        assertTransitionBetweenOp(events, "board", "planned", "boarding");
        assertTransitionBetweenOp(events, "depart", "boarding", "airborne");
        assertTransitionBetweenOp(events, "land", "airborne", "landed");

        // Every transition event carries machine/source/target in its detail map.
        List<Map<String, Object>> transitions = transitionDetails(events);
        assertTrue(transitions.size() >= 3,
                "expected at least 3 transition events, got " + transitions);
        for (Map<String, Object> t : transitions) {
            assertEquals("Lifecycle", t.get("machine"));
            assertTrue(t.containsKey("source"));
            assertTrue(t.containsKey("target"));
        }
    }

    // ---- illegal sequences are refused, state unchanged, no transition --------

    @Test
    void departBeforeBoardIsRefusedStateUnchangedNoTransition() {
        // !new Flight('f') -> planned. depart() has no enabled transition from
        // planned -> refused; state stays `planned`; no transition event for it.
        host = new UseHost();
        host.loadModel(FLIGHT);
        host.runSoil("!new Flight('f')", false);
        int before = countTransitionEvents(host);

        Map<String, Object> r = host.runSoil("!f.depart()", false);
        assertCallRefused(r);
        assertEquals("planned", singleState(host, "f"));
        assertEquals(before, countTransitionEvents(host),
                "a refused call must not record a transition event");
    }

    @Test
    void boardTwiceIsRefusedStateUnchanged() {
        // planned -> board -> boarding. A second board() from boarding has no
        // enabled transition -> refused; state stays `boarding`.
        host = new UseHost();
        host.loadModel(FLIGHT);
        host.runSoil("!new Flight('f')\n!f.board()", false);
        assertEquals("boarding", singleState(host, "f"));
        int before = countTransitionEvents(host);

        Map<String, Object> r = host.runSoil("!f.board()", false);
        assertCallRefused(r);
        assertEquals("boarding", singleState(host, "f"));
        assertEquals(before, countTransitionEvents(host));
    }

    @Test
    void operationInFinalStateIsRefused() {
        // Drive to `landed` (final) then board() -> no enabled transition.
        host = new UseHost();
        host.loadModel(FLIGHT);
        host.runSoil("!new Flight('f')\n!f.board()\n!f.depart()\n!f.land()", false);
        assertEquals("landed", singleState(host, "f"));
        int before = countTransitionEvents(host);

        Map<String, Object> r = host.runSoil("!f.board()", false);
        assertCallRefused(r);
        assertEquals("landed", singleState(host, "f"));
        assertEquals(before, countTransitionEvents(host));
    }

    // ---- state invariants -----------------------------------------------------

    @Test
    void set5IsRefusedTargetStateInvariantFalseXStaysZero() {
        // stateinv-psm.use: zero[x=0] -> one[x=1] { set5() }. set5() assigns 5,
        // so the target invariant x=1 is false after the call -> USE refuses the
        // transition ("Target state invariant result: false"), rolls back, x=0,
        // state stays `zero`.
        host = new UseHost();
        host.loadModel(STATEINV);
        host.runSoil("!new T('a')", false);
        assertEquals("zero", singleState(host, "a"));

        Map<String, Object> r = host.runSoil("!a.set5()", false);
        assertCallRefused(r);
        assertTrue(refusalText(r).contains("Target state invariant result: false"),
                "refusal should mention the failed target state invariant: " + refusalText(r));
        assertEquals("0", host.eval("T.allInstances()->any(true).x").get("value"));
        assertEquals("zero", singleState(host, "a"));
    }

    @Test
    void dispenserCheckReportsViolatedStateInvariantAndIncludeFoldsItIn() {
        // dispenser-psm.use: startUp -> noCoins (create), amount 0.
        //   accept(10): i=10,amount=0 -> i+amount=10<100 -> hasCoins, amount 10
        //   accept(100): i=100,amount=10 -> 110>=100 -> enoughCoins, amount 110
        // Then a direct write !d.amount := 5 bypasses the machine (state stays
        // enoughCoins). enoughCoins' invariant amount>=100 is now false.
        host = new UseHost();
        host.loadModel(DISPENSER);
        host.runSoil("!new Dispenser('d')\n!d.accept(10)\n!d.accept(100)", false);
        assertEquals("enoughCoins", singleState(host, "d"));

        host.runSoil("!d.amount := 5", false);
        assertEquals("enoughCoins", singleState(host, "d"));

        // Default check: USE's own verdict is clean (it ignores state invariants)
        // -> ok true; but the state_invariants section lists enoughCoins violated.
        Map<String, Object> def = host.check(false, false);
        assertTrue((Boolean) def.get("ok"), "USE's own check ignores state invariants");
        int baseFailures = ((Number) def.get("failures")).intValue();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> si = (List<Map<String, Object>>) def.get("state_invariants");
        Map<String, Object> entry = si.stream()
                .filter(e -> "d".equals(e.get("object")))
                .findFirst().orElseThrow();
        assertEquals("Usage", entry.get("machine"));
        assertEquals("enoughCoins", entry.get("state"));
        assertEquals(InvariantStatus.VIOLATED, entry.get("status"));
        assertEquals(UseHost.STATE_INVARIANTS_NOTE, def.get("state_invariants_note"));

        // With include_state_invariants: ok false, failures +1, a failed entry
        // with kind state_invariant.
        Map<String, Object> inc = host.check(false, true);
        assertFalse((Boolean) inc.get("ok"));
        assertEquals(baseFailures + 1, ((Number) inc.get("failures")).intValue());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> failed = (List<Map<String, Object>>) inc.get("failed");
        assertTrue(failed.stream().anyMatch(f -> "state_invariant".equals(f.get("kind"))
                        && "enoughCoins".equals(f.get("state"))),
                "a state_invariant failure for enoughCoins should be listed: " + failed);
    }

    @Test
    void singleArgCheckDoesNotCarryStateInvariants() {
        // check(verbose) keeps its result exactly: no state_invariants key.
        host = new UseHost();
        host.loadModel(DISPENSER);
        host.runSoil("!new Dispenser('d')", false);
        Map<String, Object> r = host.check(false);
        assertFalse(r.containsKey("state_invariants"),
                "single-arg check must not add state_invariants");
    }

    @Test
    void invariantsResourceCarriesStateInvariantsList() {
        // The live invariants document gains a state_invariants list; for the
        // dispenser at enoughCoins with amount 5 it lists enoughCoins violated.
        host = new UseHost();
        host.loadModel(DISPENSER);
        host.runSoil("!new Dispenser('d')\n!d.accept(10)\n!d.accept(100)\n!d.amount := 5", false);
        Map<String, Object> doc = host.invariantsResource();
        assertTrue((Boolean) doc.get("loaded"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> si = (List<Map<String, Object>>) doc.get("state_invariants");
        assertTrue(si.stream().anyMatch(e -> "enoughCoins".equals(e.get("state"))
                        && InvariantStatus.VIOLATED.equals(e.get("status"))),
                "state_invariants should list enoughCoins violated: " + si);
    }

    // ---- helpers --------------------------------------------------------------

    private static String typeOf(List<Map<String, Object>> states, String name) {
        return states.stream().filter(s -> name.equals(s.get("name")))
                .map(s -> (String) s.get("type")).findFirst().orElseThrow();
    }

    private static String triggerFor(List<Map<String, Object>> trans, String from, String to) {
        return trans.stream()
                .filter(t -> from.equals(t.get("from")) && to.equals(t.get("to")))
                .map(t -> (String) t.get("trigger")).findFirst().orElseThrow();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> statesOf(UseHost host, String objName) {
        Map<String, Object> st = host.getState(null, List.of(objName));
        List<Map<String, Object>> objs = (List<Map<String, Object>>) st.get("objects");
        return (List<Map<String, Object>>) objs.get(0).get("states");
    }

    private static String singleState(UseHost host, String objName) {
        List<Map<String, Object>> states = statesOf(host, objName);
        assertEquals(1, states.size(), "exactly one machine for " + objName);
        return (String) states.get(0).get("state");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> transitionDetails(List<EventLog.Entry> events) {
        return events.stream()
                .filter(e -> e.kind().equals("transition"))
                .map(e -> (Map<String, Object>) e.detail())
                .toList();
    }

    private static int countTransitionEvents(UseHost host) {
        return (int) host.events(0).stream().filter(e -> e.kind().equals("transition")).count();
    }

    /** Assert that a transition source->target lies between operation_entered/exited of op. */
    private static void assertTransitionBetweenOp(List<EventLog.Entry> events,
            String op, String source, String target) {
        int enter = -1;
        int exit = -1;
        int trans = -1;
        for (int i = 0; i < events.size(); i++) {
            EventLog.Entry e = events.get(i);
            if (e.kind().equals("operation_entered") && op.equals(e.detail())) {
                enter = i;
            } else if (e.kind().equals("operation_exited") && op.equals(e.detail()) && enter >= 0 && exit < 0) {
                exit = i;
            } else if (e.kind().equals("transition") && enter >= 0 && trans < 0) {
                @SuppressWarnings("unchecked")
                Map<String, Object> d = (Map<String, Object>) e.detail();
                if (source.equals(d.get("source")) && target.equals(d.get("target"))) {
                    trans = i;
                }
            }
        }
        assertTrue(enter >= 0, "operation_entered " + op + " missing");
        assertTrue(exit > enter, "operation_exited " + op + " must follow its entry");
        assertTrue(trans > enter && trans < exit,
                "transition " + source + "->" + target + " must lie between "
                        + op + " entry (" + enter + ") and exit (" + exit + "); got " + trans);
    }

    @SuppressWarnings("unchecked")
    private static void assertCallRefused(Map<String, Object> runResult) {
        List<Map<String, Object>> refusals = (List<Map<String, Object>>) runResult.get("refusals");
        List<Map<String, Object>> errors = (List<Map<String, Object>>) runResult.get("errors");
        assertTrue((refusals != null && !refusals.isEmpty()) || (errors != null && !errors.isEmpty()),
                "the call should be refused (a refusal or error entry): " + runResult);
        assertFalse((Boolean) runResult.get("ok"), "a refused run is not ok: " + runResult);
    }

    private static String refusalText(Map<String, Object> runResult) {
        return String.valueOf(runResult.get("refusals")) + " " + String.valueOf(runResult.get("errors"));
    }
}
