package dev.usemcp.lsp;

import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;

/**
 * Resolves the identifier word under an LSP {@link Position} within a document,
 * using the document's {@link PositionMapper} for line content. A word is a
 * maximal run of letters, digits and {@code _}. Positions past the end of a line
 * or of the file resolve to no word (empty string), never an error.
 */
final class WordAt {

    private WordAt() {
    }

    /** The word under {@code pos} (0-based LSP line + UTF-16 column), or "". */
    static String word(PositionMapper pm, Position pos) {
        if (pm == null || pos == null) {
            return "";
        }
        int lineIdx = pos.getLine();
        if (lineIdx < 0 || lineIdx >= pm.lineCount()) {
            return "";
        }
        String line = pm.lineText(lineIdx);
        int col = pos.getCharacter();
        if (col < 0 || col > line.length()) {
            return "";
        }
        // When the cursor sits just after the last char of a word, step back one.
        int probe = col;
        if (probe == line.length() || (probe < line.length() && !isWordChar(line.charAt(probe)))) {
            if (probe > 0 && isWordChar(line.charAt(probe - 1))) {
                probe = probe - 1;
            } else {
                return "";
            }
        }
        if (!isWordChar(line.charAt(probe))) {
            return "";
        }
        int start = probe;
        while (start > 0 && isWordChar(line.charAt(start - 1))) {
            start--;
        }
        int end = probe;
        while (end < line.length() && isWordChar(line.charAt(end))) {
            end++;
        }
        return line.substring(start, end);
    }

    /** The LSP range of the word under {@code pos}, or a zero-width range there. */
    static Range range(PositionMapper pm, Position pos) {
        if (pm == null || pos == null) {
            return new Range(new Position(0, 0), new Position(0, 0));
        }
        int lineIdx = pos.getLine();
        if (lineIdx < 0 || lineIdx >= pm.lineCount()) {
            return new Range(pos, pos);
        }
        String line = pm.lineText(lineIdx);
        int col = pos.getCharacter();
        if (col < 0 || col > line.length()) {
            return new Range(pos, pos);
        }
        int probe = col;
        if (probe == line.length() || (probe < line.length() && !isWordChar(line.charAt(probe)))) {
            if (probe > 0 && isWordChar(line.charAt(probe - 1))) {
                probe = probe - 1;
            } else {
                return new Range(pos, pos);
            }
        }
        if (!isWordChar(line.charAt(probe))) {
            return new Range(pos, pos);
        }
        int start = probe;
        while (start > 0 && isWordChar(line.charAt(start - 1))) {
            start--;
        }
        int end = probe;
        while (end < line.length() && isWordChar(line.charAt(end))) {
            end++;
        }
        return new Range(new Position(lineIdx, start), new Position(lineIdx, end));
    }

    private static boolean isWordChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }
}
