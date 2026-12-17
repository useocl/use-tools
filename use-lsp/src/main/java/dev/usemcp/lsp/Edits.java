package dev.usemcp.lsp;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import org.eclipse.lsp4j.CreateFile;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.ResourceOperation;
import org.eclipse.lsp4j.TextDocumentEdit;
import org.eclipse.lsp4j.TextEdit;
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier;
import org.eclipse.lsp4j.WorkspaceEdit;
import org.eclipse.lsp4j.jsonrpc.messages.Either;

/**
 * Offset-based edit builders for the N4 refactorings ({@link RefactorActions}).
 * A refactoring describes its edit as {@link Change}s over char offsets taken
 * from {@link ModelIndex.Extent}s; the same changes are applied to the text in
 * memory (so the result can be compiled before the action is offered) and turned
 * into LSP {@link TextEdit}s (0-based line, UTF-16 column, with {@code \n},
 * {@code \r\n} and a lone {@code \r} as line breaks, as {@link PositionMapper}).
 */
final class Edits {

    private Edits() {
    }

    /** Replace {@code text[start, end)} by {@code newText} (an insertion when start == end). */
    record Change(int start, int end, String newText) {
    }

    /** Apply non-overlapping changes to {@code text}; null if they overlap or fall outside it. */
    static String apply(String text, List<Change> changes) {
        List<Change> sorted = new ArrayList<>(changes);
        sorted.sort(Comparator.comparingInt(Change::start).thenComparingInt(Change::end).reversed());
        StringBuilder sb = new StringBuilder(text);
        int limit = text.length();
        for (Change c : sorted) {
            if (c.start() < 0 || c.end() < c.start() || c.end() > limit) {
                return null;
            }
            sb.replace(c.start(), c.end(), c.newText());
            limit = c.start();
        }
        return sb.toString();
    }

    /** The LSP position of a char offset. */
    static Position positionAt(String text, int offset) {
        int line = 0;
        int lineStart = 0;
        for (int i = 0; i < offset && i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '\n' || (ch == '\r' && (i + 1 >= text.length() || text.charAt(i + 1) != '\n'))) {
                line++;
                lineStart = i + 1;
            }
        }
        return new Position(line, Math.max(0, Math.min(offset, text.length()) - lineStart));
    }

    /** The document's line break: {@code \r\n} when it uses one, else {@code \n}. */
    static String lineBreak(String text) {
        return text.contains("\r\n") ? "\r\n" : "\n";
    }

    /** Offset of the start of the line holding {@code offset}. */
    static int lineStart(String text, int offset) {
        int i = offset;
        while (i > 0 && text.charAt(i - 1) != '\n' && text.charAt(i - 1) != '\r') {
            i--;
        }
        return i;
    }

    /** Offset of the line break ending the line holding {@code offset} (or the text length). */
    static int lineEnd(String text, int offset) {
        int i = offset;
        while (i < text.length() && text.charAt(i) != '\n' && text.charAt(i) != '\r') {
            i++;
        }
        return i;
    }

    /** Offset just past the line break at {@code lineEnd} (unchanged at the end of the text). */
    static int afterBreak(String text, int lineEnd) {
        if (lineEnd < text.length() && text.charAt(lineEnd) == '\r') {
            lineEnd++;
        }
        if (lineEnd < text.length() && text.charAt(lineEnd) == '\n') {
            lineEnd++;
        }
        return lineEnd;
    }

    /** True when {@code text[from, to)} holds only spaces and tabs. */
    static boolean blank(String text, int from, int to) {
        for (int i = from; i < to; i++) {
            char ch = text.charAt(i);
            if (ch != ' ' && ch != '\t') {
                return false;
            }
        }
        return true;
    }

    /** A single-document {@link WorkspaceEdit} over {@code uri} for changes to {@code text}. */
    static WorkspaceEdit onDocument(String uri, String text, List<Change> changes) {
        List<TextEdit> edits = new ArrayList<>();
        for (Change c : changes) {
            edits.add(new TextEdit(new Range(positionAt(text, c.start()), positionAt(text, c.end())),
                    c.newText()));
        }
        VersionedTextDocumentIdentifier doc = new VersionedTextDocumentIdentifier(uri, null);
        WorkspaceEdit we = new WorkspaceEdit();
        we.setDocumentChanges(List.of(Either.forLeft(new TextDocumentEdit(doc, edits))));
        return we;
    }

    /** A {@link WorkspaceEdit} that creates {@code uri} and inserts {@code content} at its start. */
    static WorkspaceEdit createFile(String uri, String content) {
        List<Either<TextDocumentEdit, ResourceOperation>> changes = new ArrayList<>();
        changes.add(Either.forRight(new CreateFile(uri)));
        TextEdit edit = new TextEdit(new Range(new Position(0, 0), new Position(0, 0)), content);
        VersionedTextDocumentIdentifier doc = new VersionedTextDocumentIdentifier(uri, null);
        changes.add(Either.forLeft(new TextDocumentEdit(doc, List.of(edit))));
        WorkspaceEdit we = new WorkspaceEdit();
        we.setDocumentChanges(changes);
        return we;
    }
}
