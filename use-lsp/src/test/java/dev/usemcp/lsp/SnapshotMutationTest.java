package dev.usemcp.lsp;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.Position;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Mutation self-check for the &ldquo;keep the last good model&rdquo; rule
 * ({@link ModelSnapshot.Cache#updateFromModelText}). The real cache keeps the
 * previous snapshot when a later edit stops compiling; a mutated copy that drops
 * that behaviour (overwriting with whatever the new text compiles to, i.e.
 * {@code null}) loses completion after a breaking edit. This test fails the
 * mutant and passes the real one, pinning that the behaviour matters.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class SnapshotMutationTest {

    private static String traffic() throws Exception {
        Path p = Paths.get(SnapshotMutationTest.class.getResource("/l4/traffic.use").toURI());
        return Files.readString(p);
    }

    /** A mutant of the cache that does NOT keep the last good snapshot. */
    private static final class MutantCache {
        private final Map<String, ModelSnapshot> byUri = new ConcurrentHashMap<>();

        void updateFromModelText(String uri, String text) {
            // BUG (the mutation): store whatever compile returns, even null.
            ModelSnapshot s = ModelSnapshot.compile(text);
            if (s == null) {
                byUri.remove(uri); // loses the last good one
            } else {
                byUri.put(uri, s);
            }
        }

        ModelSnapshot forModelUri(String uri) {
            return byUri.get(uri);
        }
    }

    @Test
    void realCacheKeepsLastGoodButMutantDoesNot() throws Exception {
        String good = traffic();
        String broken = good + "\nclass Bad attribute\n"; // does not compile

        // Real cache: after a breaking edit the last good snapshot survives.
        ModelSnapshot.Cache real = new ModelSnapshot.Cache();
        real.updateFromModelText("file:///t.use", good);
        real.updateFromModelText("file:///t.use", broken);
        ModelSnapshot kept = real.forModelUri("file:///t.use");
        assertNotNull(kept, "real cache must keep the last good snapshot");
        List<String> realClasses = CompletionProvider.complete(
                Analyzer.Kind.MODEL, good + "\ncontext ",
                endContextPos(good), kept).stream()
                .map(CompletionItem::getLabel).collect(Collectors.toList());
        assertTrue(realClasses.contains("Light"),
                "real cache still completes classes after a broken edit: " + realClasses);

        // Mutant cache: the breaking edit drops the snapshot entirely.
        MutantCache mutant = new MutantCache();
        mutant.updateFromModelText("file:///t.use", good);
        mutant.updateFromModelText("file:///t.use", broken);
        assertNull(mutant.forModelUri("file:///t.use"),
                "the mutant loses the snapshot (that is the dropped behaviour)");
        List<CompletionItem> mutantItems = CompletionProvider.complete(
                Analyzer.Kind.MODEL, good + "\ncontext ",
                endContextPos(good), mutant.forModelUri("file:///t.use"));
        List<String> mutantClasses = mutantItems.stream()
                .map(CompletionItem::getLabel).collect(Collectors.toList());
        assertFalse(mutantClasses.contains("Light"),
                "the mutant cannot complete classes after a broken edit: " + mutantClasses);
    }

    /** Position at the end of a `context ` appended after the model text. */
    private static Position endContextPos(String good) {
        String full = good + "\ncontext ";
        int line = (int) full.chars().filter(ch -> ch == '\n').count();
        return new Position(line, "context ".length());
    }
}
