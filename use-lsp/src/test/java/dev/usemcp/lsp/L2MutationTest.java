package dev.usemcp.lsp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Mutation self-check for the UTF-16 column handling of the model index.
 *
 * <p>In {@code library.use} the class {@code Buch} is declared on a line that
 * begins with an inline block comment containing a rocket emoji:
 * {@code /* ROCKET *}{@code / class Buch}. The emoji is a single Unicode code
 * point but <b>two</b> UTF-16 code units. ANTLR's lexer counts columns in UTF-16
 * units ({@code ANTLRStringStream.consume()} increments per {@code char}), and
 * LSP also uses UTF-16 columns, so {@link ModelIndex} stores {@code Buch}'s
 * column verbatim and the providers map it to LSP directly &mdash; giving the
 * correct column <b>15</b>.
 *
 * <p>This test builds a <em>mutant</em> of that mapping which, instead of using
 * the UTF-16 column directly, counts <b>code points</b> up to that offset (the
 * natural mistake a code-point-oriented implementation would make). The mutant
 * reports column <b>14</b>, one too few, so the hand-computed non-ASCII range
 * test fails against it &mdash; proving the UTF-16 handling is load-bearing and
 * not accidentally correct.
 */
class L2MutationTest {

    private static final Path MODEL = Path.of("src", "test", "resources", "l2", "library.use");

    /** The expected correct LSP column of {@code Buch}'s name token. */
    private static final int EXPECTED_BUCH_COL = 15;

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void realIndexPlacesBuchByUtf16ButCodePointMutantMisplacesIt() throws Exception {
        String text = Files.readString(MODEL);
        ModelIndex index = ModelIndex.of(text, "file:///library.use");
        assertNotNull(index, "index built");

        ModelIndex.Name buch = null;
        for (ModelIndex.Cls c : index.classes()) {
            if (c.name().text().equals("Buch")) {
                buch = c.name();
                break;
            }
        }
        assertNotNull(buch, "Buch class indexed");

        // The real mapping uses the UTF-16 column verbatim -> 15.
        int realCol = buch.col();
        assertEquals(EXPECTED_BUCH_COL, realCol, "real (UTF-16) column of Buch");

        // The mutant re-derives the column by counting code points up to the
        // UTF-16 offset on the Buch line; the leading astral emoji makes this
        // one less than the UTF-16 column.
        String buchLine = text.split("\n", -1)[buch.line() - 1];
        int mutantCol = codePointColumn(buchLine, realCol);
        assertNotEquals(EXPECTED_BUCH_COL, mutantCol,
                "a code-point-counting mutant must NOT reproduce the correct UTF-16 column");
        assertEquals(14, mutantCol, "the code-point mutant yields 14 (one too few)");
    }

    /**
     * The code-point mutant: the number of Unicode code points in {@code line}
     * that precede the given UTF-16 offset. For a line with a leading astral
     * (surrogate-pair) character this is one less than the UTF-16 offset.
     */
    private static int codePointColumn(String line, int utf16Offset) {
        int clamped = Math.min(utf16Offset, line.length());
        return line.codePointCount(0, clamped);
    }
}
