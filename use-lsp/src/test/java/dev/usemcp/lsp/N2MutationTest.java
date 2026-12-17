package dev.usemcp.lsp;

import static dev.usemcp.lsp.N2Support.ZOO;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/**
 * Mutation self-check for the resolution (task N2), in the style of
 * {@link N1MutationTest}: the class-aware assertions pass with the real
 * {@link Mdl} and must fail with a copy that looks a member name up in any class
 * (the first class that has it) instead of in the receiver's class and its
 * ancestors. If they still passed, the tests would not be checking class-awareness.
 */
class N2MutationTest {

    /** The mutant: a member name resolves to the first declaration of that name anywhere. */
    private static final class ClassBlind extends Mdl {
        ClassBlind(ModelIndex ix) {
            super(ix);
        }

        @Override
        Member member(ModelIndex.Cls c, String name) {
            for (ModelIndex.Cls k : ix.classes()) {
                Member m = super.member(k, name);
                if (m != null && m.sym() != null) {
                    return m;
                }
            }
            return super.member(c, name);
        }
    }

    @Test
    void realResolutionPassesAndClassBlindMutantFails() throws Exception {
        assertDoesNotThrow(() -> N2RefsTest.assertClassAwareReferences(N2Support.world(ZOO, "zoo.use")));
        assertThrows(AssertionError.class, () -> N2RefsTest.assertClassAwareReferences(
                N2Support.world(ZOO, "zoo.use", ClassBlind::new)),
                "a class-blind resolution must break the same-name attribute assertions");
    }
}
