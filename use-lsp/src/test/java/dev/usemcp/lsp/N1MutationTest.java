package dev.usemcp.lsp;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * Mutation self-check for the hierarchy code (task N1), in the style of
 * {@link L2MutationTest}: the relation assertions of {@link N1HierarchyTest} pass
 * on the real {@link Hierarchy} and must fail on a copy in which the parent link
 * is dropped. Every other relation (ancestors, subclasses, inherited members,
 * scoped lookups) is derived from {@code parents()}, so dropping that one edge
 * must be enough to break the tests; if it were not, the tests would be checking
 * nothing about inheritance.
 */
class N1MutationTest {

    private static final Path DIR = Path.of("src", "test", "resources", "n1");

    /** The mutant: {@code parents()} never returns anything. */
    private static final class NoParentLink extends Hierarchy {
        NoParentLink(ModelIndex index) {
            super(index);
        }

        @Override
        List<ModelIndex.Cls> parents(ModelIndex.Cls c) {
            return List.of();
        }
    }

    @Test
    void realHierarchyPassesAndParentLessMutantFails() throws Exception {
        ModelIndex h = ModelIndex.of(Files.readString(DIR.resolve("hierarchy.use")), null);
        ModelIndex d = ModelIndex.of(Files.readString(DIR.resolve("diamond.use")), null);

        assertDoesNotThrow(() -> N1HierarchyTest.assertHierarchyRelations(
                new Hierarchy(h), new Hierarchy(d)), "the real hierarchy satisfies the assertions");

        assertThrows(AssertionError.class, () -> N1HierarchyTest.assertHierarchyRelations(
                new NoParentLink(h), new NoParentLink(d)),
                "dropping the parent link must make the hierarchy assertions fail");
    }
}
