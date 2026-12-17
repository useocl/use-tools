package dev.usemcp.host;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Tests for {@link ConstraintMetrics#of(String)} against the spike fixture
 * {@code spike-lsp/fixtures/lib.use}.
 *
 * <p>Hand-computed expectations, read from the fixture before writing the test:
 * <ul>
 *   <li>{@code Book::positivePages} = {@code self.pages > 0}: no collection op,
 *       so select 0, collect 0, forAll 0, exists 0, maxNesting 0.</li>
 *   <li>{@code Author::hasLongBook} =
 *       {@code self.books->select(b | b.pages > 100)->size() >= 1}: one select,
 *       so select 1, rest 0, maxNesting 1 (->size() is not one of the four
 *       counted query ops).</li>
 *   <li>{@code Author::everyBookTagged} =
 *       {@code self.books->forAll(b | b.tags->exists(t | t <> ''))}: a forAll
 *       with an exists in its body, so forAll 1, exists 1, select 0, collect 0,
 *       maxNesting 2.</li>
 * </ul>
 */
class ConstraintMetricsTest {

    private static final Path FIXTURE =
            Path.of("..", "tests", "fixtures", "lib.use");

    private static ConstraintMetrics.Entry byName(ConstraintMetrics m, String suffix) {
        return m.entries().stream()
                .filter(e -> e.name().endsWith(suffix))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no constraint named ..." + suffix
                        + " in " + m.entries().stream()
                        .map(ConstraintMetrics.Entry::name)
                        .collect(Collectors.joining(", "))));
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void libFixtureMetrics() throws Exception {
        String text = Files.readString(FIXTURE);
        ConstraintMetrics m = ConstraintMetrics.of(text);
        assertNotNull(m, "lib.use should compile");

        ConstraintMetrics.Entry pos = byName(m, "positivePages");
        assertEquals(0, pos.select());
        assertEquals(0, pos.collect());
        assertEquals(0, pos.forAll());
        assertEquals(0, pos.exists());
        assertEquals(0, pos.maxNesting());

        ConstraintMetrics.Entry longBook = byName(m, "hasLongBook");
        assertEquals(1, longBook.select());
        assertEquals(0, longBook.collect());
        assertEquals(0, longBook.forAll());
        assertEquals(0, longBook.exists());
        assertEquals(1, longBook.maxNesting());

        ConstraintMetrics.Entry tagged = byName(m, "everyBookTagged");
        assertEquals(0, tagged.select());
        assertEquals(0, tagged.collect());
        assertEquals(1, tagged.forAll());
        assertEquals(1, tagged.exists());
        assertEquals(2, tagged.maxNesting());

        // File totals: select 1, collect 0, forAll 1, exists 1, maxNesting 2.
        ConstraintMetrics.Totals t = m.totals();
        assertEquals(1, t.select());
        assertEquals(0, t.collect());
        assertEquals(1, t.forAll());
        assertEquals(1, t.exists());
        assertEquals(2, t.maxNesting());
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void nonCompilingModelReturnsNull() {
        assertNull(ConstraintMetrics.of("model X\nclass A\nattribute\n  x : Integer\nend\n"),
                "a model that does not compile should yield null metrics");
    }
}
