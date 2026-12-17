package dev.usemcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import dev.usemcp.host.UseHost;

/**
 * Unit tests for the J04 live-resource layer: the resource documents rendered by
 * {@link UseHost} and the change-detection in {@link LiveResources}. Expected
 * values are hand-computed in comments before each assertion.
 *
 * <p>These tests exercise the rendering and diff logic directly (no MCP server,
 * no subscriptions); the end-to-end subscribe/notify path is covered by the
 * Python black-box test {@code tests/test_live.py}.
 */
class LiveResourcesTest {

    private static final Path SMOKE = Path.of("..", "tests", "fixtures", "smoke.use");

    private UseHost host;
    private UseWorker worker;

    @AfterEach
    void tearDown() {
        if (worker != null) {
            worker.close();
        }
    }

    // ---- empty documents before load -----------------------------------------

    @Test
    void resourcesBeforeLoadAreEmptyDocumentsNotErrors() {
        host = new UseHost();
        // No model loaded: every resource is a clear empty document, loaded:false.
        Map<String, Object> state = host.stateResource();
        assertEquals(false, state.get("loaded"));
        assertTrue(((List<?>) state.get("objects")).isEmpty());
        assertTrue(((List<?>) state.get("links")).isEmpty());

        Map<String, Object> inv = host.invariantsResource();
        assertEquals(false, inv.get("loaded"));
        assertTrue(((List<?>) inv.get("invariants")).isEmpty());

        Map<String, Object> ev = host.eventsResource();
        assertEquals(false, ev.get("loaded"));
        assertTrue(((List<?>) ev.get("events")).isEmpty());

        host.close();
        host = null;
    }

    // ---- invariants resource reflects status across the smoke sequence --------

    @Test
    @SuppressWarnings("unchecked")
    void invariantsResourceReflectsHandComputedStatuses() {
        host = new UseHost();
        host.loadModel(SMOKE);

        // smoke.use: context Item inv nonNeg: self.n >= 0.
        // Empty population: forall over no instances -> satisfied.
        List<Map<String, Object>> invs0 =
                (List<Map<String, Object>>) host.invariantsResource().get("invariants");
        assertEquals(1, invs0.size());
        assertEquals("Item::nonNeg", invs0.get(0).get("name"));
        assertEquals("satisfied", invs0.get(0).get("status"));

        // After !new Item('a'): n unset -> USE verdict for nonNeg is VIOLATED
        // with offender 'a' (J01 semantics: undefined-for-an-instance is violated).
        host.runSoil("!new Item('a')", false);
        Map<String, Object> inv1 =
                ((List<Map<String, Object>>) host.invariantsResource().get("invariants")).get(0);
        assertEquals("violated", inv1.get("status"));
        assertEquals(List.of("a"), inv1.get("offenders"));

        // After !a.n := 5: nonNeg satisfied, no offenders.
        host.runSoil("!a.n := 5", false);
        Map<String, Object> inv2 =
                ((List<Map<String, Object>>) host.invariantsResource().get("invariants")).get(0);
        assertEquals("satisfied", inv2.get("status"));
        assertTrue(((List<String>) inv2.get("offenders")).isEmpty());

        // After !a.n := -1: violated with offender 'a'.
        host.runSoil("!a.n := -1", false);
        Map<String, Object> inv3 =
                ((List<Map<String, Object>>) host.invariantsResource().get("invariants")).get(0);
        assertEquals("violated", inv3.get("status"));
        assertEquals(List.of("a"), inv3.get("offenders"));
    }

    // ---- state resource changes on every assignment ---------------------------

    @Test
    void stateResourceHashChangesOnEachAssignment() {
        host = new UseHost();
        host.loadModel(SMOKE);
        String h0 = (String) host.stateResource().get("hash");
        host.runSoil("!new Item('a')", false);
        String h1 = (String) host.stateResource().get("hash");
        host.runSoil("!a.n := 5", false);
        String h2 = (String) host.stateResource().get("hash");
        host.runSoil("!a.n := -1", false);
        String h3 = (String) host.stateResource().get("hash");
        // Each state-changing statement yields a distinct state hash.
        assertFalse(h0.equals(h1), "create changes state");
        assertFalse(h1.equals(h2), "n:=5 changes state");
        assertFalse(h2.equals(h3), "n:=-1 changes state");
    }

    // ---- LiveResources diff logic ---------------------------------------------

    @Test
    void liveResourcesReportsOnlyChangedUris() {
        host = new UseHost();
        LiveResources live = wire();
        host.loadModel(SMOKE);

        // First refresh after load: all three resources moved from the empty
        // (loaded:false) document to the loaded one -> all three changed.
        List<String> afterLoad = live.changedSinceLastSent();
        assertTrue(afterLoad.contains(LiveResources.STATE_URI));
        assertTrue(afterLoad.contains(LiveResources.INVARIANTS_URI));
        assertTrue(afterLoad.contains(LiveResources.EVENTS_URI));

        // Re-render with no intervening change: nothing changed.
        assertTrue(live.changedSinceLastSent().isEmpty(),
                "a second refresh with no state change must report no changes");

        // !new Item('a'): invariants (satisfied->violated), state (new object) and
        // events (object_created) all change.
        host.runSoil("!new Item('a')", false);
        List<String> afterCreate = live.changedSinceLastSent();
        assertTrue(afterCreate.contains(LiveResources.INVARIANTS_URI));
        assertTrue(afterCreate.contains(LiveResources.STATE_URI));
        assertTrue(afterCreate.contains(LiveResources.EVENTS_URI));

        // !a.n := 5: invariants (violated->satisfied) and state change; so does
        // events (attribute_assigned). Invariants URI must be among the changes.
        host.runSoil("!a.n := 5", false);
        assertTrue(live.changedSinceLastSent().contains(LiveResources.INVARIANTS_URI));
    }

    @Test
    void noOpAssignmentDoesNotChangeInvariantsResource() {
        host = new UseHost();
        LiveResources live = wire();
        host.loadModel(SMOKE);
        host.runSoil("!new Item('a')\n!a.n := 7", false);
        // Baseline: capture current rendered docs.
        live.changedSinceLastSent();

        // Re-assigning the same value 7 leaves nonNeg satisfied and the invariant
        // document byte-identical -> the invariants URI is NOT in the change set.
        host.runSoil("!a.n := 7", false);
        List<String> changed = live.changedSinceLastSent();
        assertFalse(changed.contains(LiveResources.INVARIANTS_URI),
                "a no-op same-value assignment must not change the invariants resource");
    }

    @Test
    void deltasAreBufferedPerStatementThenDrained() {
        host = new UseHost();
        LiveResources live = wire();
        host.loadModel(SMOKE);
        // Four statements -> four per-statement deltas buffered.
        host.runSoil("!new Item('a')\n!a.n := 5\n!a.n := -1\n!a.n := 7", false);
        assertEquals(4, live.pendingCount());
        // afterToolCall(null) drains them (no exchange -> no logging emitted, but
        // the buffer is cleared) and does not throw.
        live.afterToolCall(null);
        assertEquals(0, live.pendingCount());
    }

    // ---- helpers --------------------------------------------------------------

    /** Wire a LiveResources over a worker driving {@link #host}, as a delta listener. */
    private LiveResources wire() {
        worker = new UseWorker(host);
        LiveResources live = new LiveResources(worker);
        host.addDeltaListener(live);
        return live;
    }
}
