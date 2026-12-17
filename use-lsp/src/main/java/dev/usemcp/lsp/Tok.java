package dev.usemcp.lsp;

/**
 * A lexical token with its position: 1-based {@code line}, 0-based UTF-16
 * {@code col} (the convention of {@link ModelIndex.Name}). {@code ident} is true
 * for identifier tokens (the only ones a rename can touch).
 */
record Tok(String text, int line, int col, boolean ident) {

    int endCol() {
        return col + text.length();
    }

    boolean is(String s) {
        return text.equals(s);
    }

    /** True when the 1-based line and 0-based column fall in this token (end inclusive). */
    boolean covers(int atLine, int atCol) {
        return atLine == line && atCol >= col && atCol <= endCol();
    }
}
