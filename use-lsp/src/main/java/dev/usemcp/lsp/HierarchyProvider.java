package dev.usemcp.lsp;

import java.util.ArrayList;
import java.util.List;

import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.SymbolKind;
import org.eclipse.lsp4j.TypeHierarchyItem;

/**
 * {@code textDocument/prepareTypeHierarchy}, {@code typeHierarchy/supertypes},
 * {@code typeHierarchy/subtypes} and {@code textDocument/implementation} for a
 * {@code .use} model. Only direct relatives are returned (the client closes the
 * transitive hull). Anything that does not resolve to one class returns an empty
 * list, never an error.
 *
 * <p>A class is addressed by the cursor on its declaration name or on a parent name
 * in {@code class Sub < Parent}. An item's {@code name} is the class name and its
 * {@code uri} says which document to look in.
 */
final class HierarchyProvider {

    private HierarchyProvider() {
    }

    /** The class under the cursor (declaration name or parent token), or null. */
    private static ModelIndex.Cls classAt(ModelIndex index, Hierarchy hier, PositionMapper pm,
                                          Position pos) {
        String word = WordAt.word(pm, pos);
        if (word == null || word.isEmpty()) {
            return null;
        }
        Range wr = WordAt.range(pm, pos);
        int line = pos.getLine() + 1;
        for (ModelIndex.Cls c : index.classes()) {
            if (c.name().line() == line && c.name().col() == wr.getStart().getCharacter()
                    && c.name().text().equals(word)) {
                return hier.cls(word);
            }
        }
        return Hierarchy.parentAt(index, hier, line, wr);
    }

    static List<TypeHierarchyItem> prepare(ModelIndex index, String uri, PositionMapper pm,
                                           Position pos) {
        List<TypeHierarchyItem> out = new ArrayList<>();
        if (index == null || !index.isGood()) {
            return out;
        }
        ModelIndex.Cls c = classAt(index, new Hierarchy(index), pm, pos);
        if (c != null) {
            out.add(item(c, uri));
        }
        return out;
    }

    /** Direct parents of the class an item names. */
    static List<TypeHierarchyItem> supertypes(ModelIndex index, TypeHierarchyItem item) {
        List<TypeHierarchyItem> out = new ArrayList<>();
        ModelIndex.Cls c = resolve(index, item);
        if (c != null) {
            Hierarchy hier = new Hierarchy(index);
            for (ModelIndex.Cls p : hier.parents(c)) {
                out.add(item(p, item.getUri()));
            }
        }
        return out;
    }

    /** Direct subclasses of the class an item names. */
    static List<TypeHierarchyItem> subtypes(ModelIndex index, TypeHierarchyItem item) {
        List<TypeHierarchyItem> out = new ArrayList<>();
        ModelIndex.Cls c = resolve(index, item);
        if (c != null) {
            Hierarchy hier = new Hierarchy(index);
            for (ModelIndex.Cls k : hier.children(c)) {
                out.add(item(k, item.getUri()));
            }
        }
        return out;
    }

    /** The declarations (name tokens) of the direct subclasses of the class under the cursor. */
    static List<Location> implementations(ModelIndex index, String uri, PositionMapper pm,
                                          Position pos) {
        List<Location> out = new ArrayList<>();
        if (index == null || !index.isGood()) {
            return out;
        }
        Hierarchy hier = new Hierarchy(index);
        ModelIndex.Cls c = classAt(index, hier, pm, pos);
        if (c != null) {
            for (ModelIndex.Cls k : hier.children(c)) {
                out.add(new Location(uri, nameRange(k.name())));
            }
        }
        return out;
    }

    private static ModelIndex.Cls resolve(ModelIndex index, TypeHierarchyItem item) {
        if (index == null || !index.isGood() || item == null) {
            return null;
        }
        return new Hierarchy(index).cls(item.getName());
    }

    private static TypeHierarchyItem item(ModelIndex.Cls c, String uri) {
        Range sel = nameRange(c.name());
        Range range = c.span() == null ? sel : new Range(
                new Position(c.span().startLine() - 1, c.span().startCol()),
                new Position(c.span().endLine() - 1, c.span().endCol()));
        TypeHierarchyItem it = new TypeHierarchyItem(c.name().text(), SymbolKind.Class, uri,
                range, sel);
        String detail = OutlineProvider.classDetail(c);
        if (detail != null) {
            it.setDetail(detail);
        }
        return it;
    }

    private static Range nameRange(ModelIndex.Name n) {
        return new Range(new Position(n.line() - 1, n.col()), new Position(n.line() - 1, n.endCol()));
    }
}
