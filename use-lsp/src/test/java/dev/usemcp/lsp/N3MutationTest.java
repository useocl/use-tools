package dev.usemcp.lsp;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/**
 * Mutation self-check for the call hierarchy (task N3), in the style of
 * {@link N2MutationTest}: the class-aware assertions pass with the real
 * {@link Mdl} and must fail when a member name is looked up in any class instead of
 * the receiver's class and its ancestors.
 */
class N3MutationTest {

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
        assertDoesNotThrow(() -> N3CallsTest.assertClassAwareCalls(N3Support.shop()));
        assertThrows(AssertionError.class,
                () -> N3CallsTest.assertClassAwareCalls(N3Support.shop(ClassBlind::new)),
                "a class-blind resolution must put Order.total's callers on Item.total");
    }
}
