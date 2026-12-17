package dev.usemcp.host;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Behavioural tests for {@link UseHost}. Expected values are hand-computed in
 * comments before each assertion block.
 *
 * <p>The fixtures live under {@code ../tests/fixtures} relative to the Maven
 * module ({@code java/}); surefire runs with the module as the working
 * directory.
 */
class UseHostTest {

    private static final Path SMOKE = Path.of("..", "tests", "fixtures", "smoke.use");
    private static final Path SHOP = Path.of("..", "tests", "fixtures", "shop.use");

    private UseHost host;

    @AfterEach
    void tearDown() {
        if (host != null) {
            host.close();
        }
    }

    // ---- load -----------------------------------------------------------------

    @Test
    void loadSmokeReportsModelShape() {
        // smoke.use: model Smoke, 1 class (Item), 1 invariant (Item::nonNeg),
        // 0 operations, 0 associations, empty initial state.
        host = new UseHost();
        Map<String, Object> r = host.loadModel(SMOKE);
        assertEquals("Smoke", r.get("model"));
        assertEquals(1, r.get("classes"));
        assertEquals(0, r.get("associations"));
        assertEquals(1, r.get("invariants"));
        assertEquals(0, r.get("operations"));
        assertEquals("7.5.0", r.get("use_version"));
        @SuppressWarnings("unchecked")
        Map<String, Object> state = (Map<String, Object>) r.get("state");
        assertEquals(0, state.get("objects"));
        assertEquals(0, state.get("links"));
        assertNotNull(state.get("hash"));
    }

    @Test
    void loadMissingFileThrowsFileNotFound() {
        host = new UseHost();
        HostException ex = assertThrows(HostException.class,
                () -> host.loadModel(Path.of("..", "tests", "fixtures", "does-not-exist.use")));
        assertEquals(HostException.FILE_NOT_FOUND, ex.type());
    }

    // ---- calls before load ----------------------------------------------------

    @Test
    void callsBeforeLoadThrowValueError() {
        host = new UseHost();
        assertEquals(HostException.VALUE_ERROR,
                assertThrows(HostException.class, () -> host.check(false)).type());
        assertEquals(HostException.VALUE_ERROR,
                assertThrows(HostException.class, () -> host.eval("1 + 1")).type());
        assertEquals(HostException.VALUE_ERROR,
                assertThrows(HostException.class, () -> host.runSoil("!new Item('a')", false)).type());
        assertEquals(HostException.VALUE_ERROR,
                assertThrows(HostException.class, () -> host.getState(null, null)).type());
        assertEquals(HostException.VALUE_ERROR,
                assertThrows(HostException.class, () -> host.describeModel(null)).type());
    }

    // ---- check across the smoke scenario --------------------------------------

    @Test
    void smokeCheckSequence() {
        host = new UseHost();
        host.loadModel(SMOKE);

        // After !new Item('a'): n is unset; USE's verdict for Item::nonNeg
        // (n >= 0) is VIOLATED with offender 'a' (undefined-for-an-instance is
        // USE's own 'violated', per J01) -> 1 failure, named Item::nonNeg.
        host.runSoil("!new Item('a')", false);
        Map<String, Object> c1 = host.check(false);
        assertFalse((Boolean) c1.get("ok"));
        assertEquals(1, c1.get("failures"));
        assertEquals("Item::nonNeg", firstFailedName(c1));
        assertEquals(List.of("a"), firstFailedOffenders(c1));

        // After !a.n := 5: nonNeg satisfied -> 0 failures.
        host.runSoil("!a.n := 5", false);
        Map<String, Object> c2 = host.check(false);
        assertTrue((Boolean) c2.get("ok"));
        assertEquals(0, c2.get("failures"));

        // After !a.n := -1: violated with offender 'a'.
        host.runSoil("!a.n := -1", false);
        Map<String, Object> c3 = host.check(false);
        assertFalse((Boolean) c3.get("ok"));
        assertEquals(1, c3.get("failures"));
        assertEquals("Item::nonNeg", firstFailedName(c3));
        assertEquals(List.of("a"), firstFailedOffenders(c3));

        // After !a.n := 7: satisfied -> 0 failures.
        host.runSoil("!a.n := 7", false);
        Map<String, Object> c4 = host.check(false);
        assertTrue((Boolean) c4.get("ok"));
        assertEquals(0, c4.get("failures"));
    }

    @Test
    void smokeDeltaLogShowsStatusChangesAtEachStatement() {
        host = new UseHost();
        host.loadModel(SMOKE);
        List<StatementDelta> deltas = new ArrayList<>();
        host.addDeltaListener(deltas::add);

        // Initial status on the empty population is satisfied (forall over no
        // instances). After !new Item('a'), n is unset; USE's verdict for
        // Item::nonNeg (n >= 0) over the instance 'a' is VIOLATED with offender
        // 'a' (undefined-for-an-instance is USE's own 'violated', per J01).
        // Expected transitions:
        //   stmt 1 (!new Item('a')): satisfied -> violated   (changed)
        //   stmt 2 (!a.n := 5):      violated  -> satisfied  (changed)
        //   stmt 3 (!a.n := -1):     satisfied -> violated   (changed)
        //   stmt 4 (!a.n := 7):      violated  -> satisfied  (changed)
        host.runSoil("!new Item('a')\n!a.n := 5\n!a.n := -1\n!a.n := 7", false);

        assertEquals(4, deltas.size());
        for (int i = 0; i < 4; i++) {
            assertEquals(i + 1, deltas.get(i).statementIndex());
            assertEquals(1, deltas.get(i).changes().size(),
                    "statement " + (i + 1) + " should change exactly one invariant");
            assertEquals("Item::nonNeg", deltas.get(i).changes().get(0).invariant());
        }
        assertEquals(InvariantStatus.VIOLATED, deltas.get(0).changes().get(0).to());
        assertEquals(InvariantStatus.SATISFIED, deltas.get(1).changes().get(0).to());
        assertEquals(InvariantStatus.VIOLATED, deltas.get(2).changes().get(0).to());
        assertEquals(InvariantStatus.SATISFIED, deltas.get(3).changes().get(0).to());
    }

    // ---- eval -----------------------------------------------------------------

    @Test
    void evalCountsInstances() {
        host = new UseHost();
        host.loadModel(SMOKE);
        host.runSoil("!new Item('a')", false);
        Map<String, Object> r = host.eval("Item.allInstances()->size()");
        assertEquals("1", r.get("value"));
        assertFalse((Boolean) r.get("undefined"));
    }

    // ---- snapshot / restore ---------------------------------------------------

    @Test
    void snapshotMutateRestoreReturnsToSnapshotState() {
        host = new UseHost();
        host.loadModel(SMOKE);
        host.runSoil("!new Item('a')\n!a.n := 5", false);

        Map<String, Object> before = host.getState(null, null);
        host.snapshot("s1");

        // Mutate away from the snapshot.
        host.runSoil("!new Item('b')\n!b.n := 99\n!a.n := -7", false);
        Map<String, Object> mutated = host.getState(null, null);
        assertFalse(before.get("hash").equals(mutated.get("hash")),
                "state should differ after mutation");

        host.restore("s1");
        Map<String, Object> after = host.getState(null, null);
        assertEquals(before.get("hash"), after.get("hash"),
                "restored state hash must equal the snapshot's");
        assertEquals(before.get("objects"), after.get("objects"));
        assertEquals(before.get("links"), after.get("links"));
    }

    @Test
    void restoreUnknownSnapshotThrowsValueError() {
        host = new UseHost();
        host.loadModel(SMOKE);
        assertEquals(HostException.VALUE_ERROR,
                assertThrows(HostException.class, () -> host.restore("nope")).type());
    }

    // ---- shop: precondition refusal -------------------------------------------

    @Test
    void preconditionRefusalIsStructuredAndSessionStaysUsable() {
        host = new UseHost();
        host.loadModel(SHOP);

        // Set up an account with balance 10.
        host.runSoil("!new Account('acc')\n!acc.owner := 'Ada'\n!acc.balance := 10", false);

        // withdraw(100) is refused by sufficientFunds (amount <= balance); the
        // NEXT statement deposit(5) must still run and increase the balance to 15.
        Map<String, Object> r = host.runSoil("!acc.withdraw(100)\n!acc.deposit(5)", false);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> refusals = (List<Map<String, Object>>) r.get("refusals");
        assertEquals(1, refusals.size(), "withdraw(100) should be refused");
        Map<String, Object> refusal = refusals.get(0);
        assertEquals("precondition", refusal.get("kind"));
        assertEquals("withdraw", refusal.get("operation"));
        @SuppressWarnings("unchecked")
        List<String> conds = (List<String>) refusal.get("conditions");
        assertTrue(conds.contains("sufficientFunds"),
                "failed condition should name sufficientFunds, was " + conds);

        // The deposit after the refusal ran: balance is 10 + 5 = 15.
        Map<String, Object> bal = host.eval("Account.allInstances()->any(true).balance");
        assertEquals("15", bal.get("value"));
    }

    // ---- hostile inputs -------------------------------------------------------

    @Test
    void soilSyntaxErrorReturnsErrorAndSessionStaysUsable() {
        host = new UseHost();
        host.loadModel(SMOKE);
        Map<String, Object> r = host.runSoil("!this is not valid soil @@@", false);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> errors = (List<Map<String, Object>>) r.get("errors");
        assertFalse(errors.isEmpty(), "a syntax error should produce an error entry");
        assertFalse((Boolean) r.get("ok"));

        // Session still usable: a valid statement runs.
        Map<String, Object> ok = host.runSoil("!new Item('a')", false);
        assertEquals(1, ok.get("statements_executed"));
        assertEquals("1", host.eval("Item.allInstances()->size()").get("value"));
    }

    @Test
    void largeScriptIsRefusedWithoutHanging() {
        host = new UseHost();
        host.loadModel(SMOKE);
        // Build a ~2 MB script of valid statements. Per J01b this is refused by
        // the pre-flight byte budget (MAX_BYTES) before anything executes — a
        // structured ValueError, not a hang.
        StringBuilder sb = new StringBuilder(2_200_000);
        int n = 0;
        while (sb.length() < 2_000_000) {
            sb.append("!new Item('i").append(n).append("')\n");
            sb.append("!i").append(n).append(".n := ").append(n).append('\n');
            n++;
        }
        HostException ex = assertThrows(HostException.class,
                () -> host.runSoil(sb.toString(), false));
        assertEquals(HostException.VALUE_ERROR, ex.type());
        assertTrue(ex.getMessage().contains("MAX_BYTES"), ex.getMessage());
        // Nothing executed: the session is unchanged and still usable.
        assertEquals(0, ((List<?>) host.getState(null, null).get("objects")).size());
        assertEquals(1, host.runSoil("!new Item('ok')", false).get("statements_executed"));
    }

    @Test
    void unicodeStringValuesAreHandled() {
        host = new UseHost();
        host.loadModel(SMOKE);
        host.runSoil("!new Item('x')\n!x.n := 3", false);
        Map<String, Object> r = host.eval("'h\u00e9llo-\u00fc-\u4e16\u754c'");
        assertFalse((Boolean) r.get("undefined"));
        assertTrue(r.get("value").toString().contains("\u4e16\u754c"));
    }

    @Test
    void readEtcPasswdAsScriptProducesErrorWithoutLeakingContents() {
        host = new UseHost();
        host.loadModel(SMOKE);
        // 'read /etc/passwd' is a USE shell command, not a SOIL statement; the
        // host does not implement shell commands, so it must be reported as an
        // error and must NOT read or echo the file's contents.
        Map<String, Object> r = host.runSoil("read /etc/passwd", false);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> errors = (List<Map<String, Object>>) r.get("errors");
        assertFalse(errors.isEmpty(), "shell 'read' is not a SOIL statement; expect an error");
        String rendered = r.toString();
        assertFalse(rendered.contains("root:"),
                "the response must not contain /etc/passwd contents");
    }

    // ---- events ---------------------------------------------------------------

    @Test
    void eventsRecordObjectCreationAndAttributeAssignment() {
        host = new UseHost();
        host.loadModel(SMOKE);
        host.runSoil("!new Item('a')\n!a.n := 5", false);
        List<EventLog.Entry> all = host.events(0);
        assertTrue(all.stream().anyMatch(e -> e.kind().equals("object_created")));
        assertTrue(all.stream().anyMatch(e -> e.kind().equals("attribute_assigned")));
        // last(1) returns exactly one entry.
        assertEquals(1, host.events(1).size());
    }

    // ---- describe -------------------------------------------------------------

    @Test
    void describeShopReportsOperationsWithConditions() {
        host = new UseHost();
        host.loadModel(SHOP);
        Map<String, Object> d = host.describeModel(List.of("Account"));
        @SuppressWarnings("unchecked")
        Map<String, Object> classes = (Map<String, Object>) d.get("classes");
        assertTrue(classes.containsKey("Account"));
        assertFalse(classes.containsKey("Order"), "filter should exclude Order");
        @SuppressWarnings("unchecked")
        Map<String, Object> account = (Map<String, Object>) classes.get("Account");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> ops = (List<Map<String, Object>>) account.get("operations");
        assertEquals(2, ops.size());
        Map<String, Object> withdraw = ops.stream()
                .filter(o -> o.get("name").equals("withdraw")).findFirst().orElseThrow();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> pre = (List<Map<String, Object>>) withdraw.get("preconditions");
        assertEquals(2, pre.size());
    }

    // ---- helpers --------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private static String firstFailedName(Map<String, Object> check) {
        List<Map<String, Object>> failed = (List<Map<String, Object>>) check.get("failed");
        return (String) failed.get(0).get("name");
    }

    @SuppressWarnings("unchecked")
    private static List<String> firstFailedOffenders(Map<String, Object> check) {
        List<Map<String, Object>> failed = (List<Map<String, Object>>) check.get("failed");
        return (List<String>) failed.get(0).get("offenders");
    }
}
