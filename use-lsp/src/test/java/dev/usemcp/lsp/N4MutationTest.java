package dev.usemcp.lsp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import dev.usemcp.host.InvariantStatus;
import dev.usemcp.host.UseHost;

/**
 * Mutation self-checks for N4, in the style of {@link N1MutationTest}: a test is
 * only worth anything if a deliberately broken variant fails it.
 *
 * <ul>
 *   <li><b>Vacuity tag.</b> The real {@link EnrichedDiagnostics#neverFailed} must
 *       <em>exclude</em> an invariant that failed at some point in the run even
 *       though it ended satisfied. A mutant that ignores the {@code everFailed}
 *       history (tags on the final status alone) would tag it — so the real and
 *       mutant results must differ, proving the "only report what a run showed"
 *       rule is actually enforced and not vacuously true.</li>
 *   <li><b>Refactoring.</b> The real move-to-context edit keeps the model
 *       compiling; a mutant edit that corrupts the invariant body must stop it
 *       compiling, proving the test's "still compiles" assertion has teeth.</li>
 * </ul>
 */
class N4MutationTest {

    // ---- vacuity tag ---------------------------------------------------------

    @Test
    void neverFailedExcludesAnInvariantThatFailedDuringTheRun() {
        List<InvariantStatus> finalInv = List.of(
                new InvariantStatus("Account::nonNeg", InvariantStatus.SATISFIED, List.of()),
                new InvariantStatus("Account::capped", InvariantStatus.SATISFIED, List.of()));
        // nonNeg went violated then satisfied again during the run; capped never did.
        Set<String> everFailed = Set.of("nonNeg");

        List<String> real = EnrichedDiagnostics.neverFailed(finalInv, everFailed);
        assertEquals(List.of("capped"), real,
                "a run that exercised nonNeg must not tag it; only the untested capped");
        assertFalse(real.contains("nonNeg"), "nonNeg was exercised and must not be tagged");

        // The mutant: ignore the history and tag on the final status alone.
        List<String> mutant = EnrichedDiagnostics.neverFailed(finalInv, Set.of());
        assertNotEquals(real, mutant,
                "ignoring the failure history would wrongly tag nonNeg; the test catches it");
        assertTrue(mutant.contains("nonNeg"), "the mutant tags a run-exercised invariant");
    }

    // ---- refactoring ---------------------------------------------------------

    @Test
    void realMoveCompilesAndACorruptedMoveDoesNot() throws Exception {
        String model = """
                model Bank
                class Account
                  attributes
                    balance : Integer
                  constraints
                    inv nonNeg: self.balance >= 0
                end
                """;
        // Real refactoring: the invariant relocated to a context clause, verbatim.
        // The now-empty `constraints` block is removed (USE rejects an empty one).
        String real = """
                model Bank
                class Account
                  attributes
                    balance : Integer
                end
                constraints
                context Account inv nonNeg:
                  self.balance >= 0
                """;
        assertEquals(Boolean.TRUE, UseHost.validateModel(real, "real").get("ok"),
                "the real move keeps the model compiling: "
                        + UseHost.validateModel(real, "real").get("errors"));

        // Mutant: the body is corrupted (an unbalanced reference), so USE rejects it.
        String mutant = real.replace("self.balance >= 0", "self.nosuchattr >= 0");
        assertEquals(Boolean.FALSE, UseHost.validateModel(mutant, "mutant").get("ok"),
                "a corrupted move must fail to compile; the compile assertion has teeth");
        // And the original compiles too, so the mutation is the only difference.
        assertEquals(Boolean.TRUE, UseHost.validateModel(model, "model").get("ok"));
    }
}
