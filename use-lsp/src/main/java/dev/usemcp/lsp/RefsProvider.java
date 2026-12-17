package dev.usemcp.lsp;

import java.util.ArrayList;
import java.util.List;

import org.eclipse.lsp4j.DocumentHighlight;
import org.eclipse.lsp4j.DocumentHighlightKind;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.WorkspaceEdit;

import dev.usemcp.lsp.Occurrences.Access;
import dev.usemcp.lsp.Occurrences.Occ;

/**
 * {@code textDocument/references}, {@code documentHighlight},
 * {@code prepareRename} and {@code rename} over a {@link RefsWorld}. Only tokens
 * that were resolved to one declaration are ever reported.
 */
final class RefsProvider {

    private RefsProvider() {
    }

    private static Range range(Tok t) {
        return new Range(new Position(t.line() - 1, t.col()), new Position(t.line() - 1, t.endCol()));
    }

    /** The resolved occurrence under the cursor in document {@code uri}, or null. */
    static Occ symbolAt(RefsWorld w, String uri, Position pos) {
        Occurrences occ = w == null || pos == null ? null : w.occFor(uri);
        return occ == null ? null : occ.at(pos.getLine() + 1, pos.getCharacter());
    }

    static List<Location> references(RefsWorld w, String uri, Position pos, boolean includeDecl) {
        List<Location> out = new ArrayList<>();
        Occ at = symbolAt(w, uri, pos);
        if (at == null) {
            return out;
        }
        List<String> uris = new ArrayList<>();
        uris.add(w.modelUri);
        uris.addAll(w.scripts.keySet());
        for (String u : uris) {
            for (Occ o : w.occFor(u).of(at.sym())) {
                if (includeDecl || o.access() != Access.DECL) {
                    out.add(new Location(u, range(o.tok())));
                }
            }
        }
        return out;
    }

    static List<DocumentHighlight> highlights(RefsWorld w, String uri, Position pos) {
        List<DocumentHighlight> out = new ArrayList<>();
        Occ at = symbolAt(w, uri, pos);
        if (at == null) {
            return out;
        }
        for (Occ o : w.occFor(uri).of(at.sym())) {
            DocumentHighlightKind k = switch (o.access()) {
                case DECL -> DocumentHighlightKind.Text;
                case READ -> DocumentHighlightKind.Read;
                case WRITE -> DocumentHighlightKind.Write;
            };
            out.add(new DocumentHighlight(range(o.tok()), k));
        }
        return out;
    }

    /** The range to rename, or null when the position is not on a renamable symbol. */
    static Range prepareRename(RefsWorld w, String uri, Position pos) {
        Occ at = symbolAt(w, uri, pos);
        if (at == null || Rename.blocker(w, at.sym()) != null) {
            return null;
        }
        return range(at.tok());
    }

    /** The edit, or a {@link Rename.Refused} carrying the reason. */
    static WorkspaceEdit rename(RefsWorld w, String uri, Position pos, String newName) {
        Occ at = symbolAt(w, uri, pos);
        if (at == null) {
            throw new Rename.Refused("the position is not on a symbol of the model that can be"
                    + " resolved to one declaration");
        }
        return Rename.plan(w, at.sym(), newName);
    }
}
