package dev.usemcp.lsp;

import java.util.ArrayList;
import java.util.List;

import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;

/**
 * Converts between USE source positions and LSP positions for one document.
 *
 * <p><b>USE positions</b> (as the USE/SOIL/OCL compilers report them) are
 * <em>1-based line</em> and <em>1-based character column</em>, where a
 * &ldquo;character&rdquo; is a Unicode code point. (The USE host normalises the
 * compilers' 0-based ANTLR columns to 1-based; see
 * {@code UseHost.validateModel} and {@code validateSoil}.)
 *
 * <p><b>LSP positions</b> are <em>0-based line</em> and a <em>0-based character
 * offset counted in UTF-16 code units</em> (LSP's default position encoding).
 * A code point outside the Basic Multilingual Plane (an emoji, say) is one USE
 * character but <b>two</b> UTF-16 code units, so the LSP column advances by two.
 *
 * <p>Lines are split on {@code \n}, {@code \r\n} and a lone {@code \r}; the line
 * terminator is not part of the line content, so a trailing {@code \r} before a
 * {@code \n} never shifts a column. Positions are clamped to the document so a
 * compiler-reported column past the end of a short line still yields a valid
 * range.
 *
 * <p>Instances are immutable and cheap: the per-line UTF-16 lengths and
 * code-point counts are computed once in the constructor.
 */
public final class PositionMapper {

    /** One source line, without its terminator. */
    private final List<String> lines;

    /**
     * Build a mapper for the given document text. CRLF, LF and lone CR are all
     * recognised as line separators.
     */
    public PositionMapper(String text) {
        this.lines = splitLines(text == null ? "" : text);
    }

    private static List<String> splitLines(String text) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        int i = 0;
        int n = text.length();
        while (i < n) {
            char c = text.charAt(i);
            if (c == '\n') {
                out.add(cur.toString());
                cur.setLength(0);
                i++;
            } else if (c == '\r') {
                out.add(cur.toString());
                cur.setLength(0);
                i++;
                if (i < n && text.charAt(i) == '\n') {
                    i++; // consume the LF of a CRLF pair
                }
            } else {
                cur.append(c);
                i++;
            }
        }
        // The text after the last terminator is the final line (possibly empty
        // only if the text ended exactly on a terminator and had content before).
        out.add(cur.toString());
        return out;
    }

    /** Number of lines in the document (always at least one). */
    public int lineCount() {
        return lines.size();
    }

    /**
     * Convert a 1-based USE line and 1-based USE character column to an LSP
     * {@link Position} (0-based line, 0-based UTF-16 code-unit column).
     *
     * <p>The USE column counts code points; the returned LSP column counts the
     * UTF-16 code units of the code points that precede it, so a leading emoji
     * contributes two. Out-of-range lines and columns are clamped to the
     * document.
     */
    public Position toLsp(int useLine, int useColumn) {
        int lineIdx = clamp(useLine - 1, 0, lines.size() - 1);
        String line = lines.get(lineIdx);
        int cpCount = line.codePointCount(0, line.length());
        // USE column is 1-based; a column of 1 means "before the first char".
        int cpIndex = clamp(useColumn - 1, 0, cpCount);
        int utf16 = (cpIndex >= cpCount)
                ? line.length()
                : line.offsetByCodePoints(0, cpIndex);
        return new Position(lineIdx, utf16);
    }

    /**
     * A range starting at the given USE position and covering the token that
     * begins there. The token's length is given in UTF-16 code units
     * ({@code tokenLenUtf16}); it is clamped so the range never runs past the
     * end of the line, and is at least one code unit wide (so an empty or
     * end-of-line token is still visible).
     */
    public Range tokenRange(int useLine, int useColumn, int tokenLenUtf16) {
        Position start = toLsp(useLine, useColumn);
        int lineIdx = start.getLine();
        int lineLenUtf16 = lines.get(lineIdx).length();
        int len = Math.max(1, tokenLenUtf16);
        int endUtf16 = Math.min(start.getCharacter() + len, Math.max(lineLenUtf16, start.getCharacter() + 1));
        Position end = new Position(lineIdx, endUtf16);
        return new Range(start, end);
    }

    /**
     * The whole of the given 0-based LSP line as a range (start of line to its
     * UTF-16 length). Used for the line-1 budget/complexity diagnostics.
     */
    public Range fullLine(int lspLine) {
        int lineIdx = clamp(lspLine, 0, lines.size() - 1);
        int lenUtf16 = lines.get(lineIdx).length();
        return new Range(new Position(lineIdx, 0), new Position(lineIdx, lenUtf16));
    }

    /** UTF-16 length of the given 0-based LSP line (0 if out of range). */
    public int lineLengthUtf16(int lspLine) {
        if (lspLine < 0 || lspLine >= lines.size()) {
            return 0;
        }
        return lines.get(lspLine).length();
    }

    /** Raw content of the given 0-based LSP line (terminator stripped), or "". */
    public String lineText(int lspLine) {
        if (lspLine < 0 || lspLine >= lines.size()) {
            return "";
        }
        return lines.get(lspLine);
    }

    private static int clamp(int v, int lo, int hi) {
        if (hi < lo) {
            return lo;
        }
        return Math.max(lo, Math.min(v, hi));
    }
}
