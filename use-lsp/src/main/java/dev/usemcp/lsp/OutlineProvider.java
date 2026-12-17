package dev.usemcp.lsp;

import java.util.ArrayList;
import java.util.List;

import org.eclipse.lsp4j.DocumentSymbol;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.SymbolKind;

/**
 * Builds {@code textDocument/documentSymbol} results from a {@link ModelIndex}
 * ({@code .use}) or {@link SoilIndex} ({@code .soil}).
 *
 * <p><b>{@code .use}</b> is hierarchical: a {@code File} (really {@code Module})
 * symbol for the model name, with enumerations ({@code Enum}, literals as
 * {@code EnumMember} children), classes ({@code Class}, attributes as
 * {@code Field}, operations as {@code Method}, state machines as
 * {@code Namespace} with states as {@code EnumMember} children, invariants as
 * {@code Property} named {@code inv <name>}) and associations ({@code Class},
 * ends as {@code Field} children). A declaration's {@code range} is its whole
 * span; its {@code selectionRange} is the name token.
 *
 * <p><b>{@code .soil}</b> is flat: one {@code Object} symbol per created object
 * and one {@code Namespace} symbol per {@code for}/{@code if}/{@code while}
 * block, no children.
 *
 * <p>All USE coordinates are mapped to LSP through the document's
 * {@link PositionMapper}.
 */
final class OutlineProvider {

    private OutlineProvider() {
    }

    // ---- .use ----------------------------------------------------------------

    /** True when the 1-based line of {@code n} lies within the span's first and last lines. */
    private static boolean insideSpan(ModelIndex.Name n, ModelIndex.Span span) {
        return span != null && n.line() >= span.startLine() && n.line() <= span.endLine();
    }

    static List<DocumentSymbol> forModel(ModelIndex index, PositionMapper pm) {
        List<DocumentSymbol> top = new ArrayList<>();
        if (index == null || !index.isGood()) {
            return top;
        }

        List<DocumentSymbol> children = new ArrayList<>();
        java.util.Set<ModelIndex.Constraint> nested = new java.util.HashSet<>();
        for (ModelIndex.Enum en : index.enums()) {
            DocumentSymbol s = symbol(en.name().text(), SymbolKind.Enum,
                    spanRange(en.span(), pm), nameRange(en.name(), pm));
            List<DocumentSymbol> lits = new ArrayList<>();
            for (ModelIndex.Name lit : en.literals()) {
                lits.add(symbol(lit.text(), SymbolKind.EnumMember,
                        nameRange(lit, pm), nameRange(lit, pm)));
            }
            s.setChildren(lits);
            children.add(s);
        }

        for (ModelIndex.Cls c : index.classes()) {
            DocumentSymbol s = symbol(c.name().text(), SymbolKind.Class,
                    spanRange(c.span(), pm), nameRange(c.name(), pm));
            String detail = classDetail(c);
            if (detail != null) {
                s.setDetail(detail);
            }
            // Inherited members are deliberately not listed: they are declared
            // (and outlined) in the superclass.
            List<DocumentSymbol> members = new ArrayList<>();
            for (ModelIndex.Attr a : c.attributes()) {
                DocumentSymbol as = symbol(a.name().text(), SymbolKind.Field,
                        nameRange(a.name(), pm), nameRange(a.name(), pm));
                as.setDetail(a.type());
                members.add(as);
            }
            for (ModelIndex.Op op : c.operations()) {
                DocumentSymbol os = symbol(op.name().text(), SymbolKind.Method,
                        spanRange(op.span(), pm), nameRange(op.name(), pm));
                os.setDetail(op.signature());
                members.add(os);
            }
            for (ModelIndex.StateMachine sm : c.stateMachines()) {
                DocumentSymbol ss = symbol(sm.name().text(), SymbolKind.Namespace,
                        spanRange(sm.span(), pm), nameRange(sm.name(), pm));
                List<DocumentSymbol> states = new ArrayList<>();
                for (ModelIndex.SmState st : sm.states()) {
                    states.add(symbol(st.name().text(), SymbolKind.EnumMember,
                            nameRange(st.name(), pm), nameRange(st.name(), pm)));
                }
                ss.setChildren(states);
                members.add(ss);
            }
            for (ModelIndex.Constraint inv : index.invariants()) {
                if (inv.name() == null || !c.name().text().equals(inv.owner())
                        || !insideSpan(inv.name(), c.span())) {
                    continue;
                }
                nested.add(inv);
                members.add(symbol("inv " + inv.name().text(), SymbolKind.Property,
                        nameRange(inv.name(), pm), nameRange(inv.name(), pm)));
            }
            s.setChildren(members);
            children.add(s);
        }

        // A context-form invariant (`context C inv name: ...`) is a top-level
        // declaration outside its class's range, so it is listed under the model,
        // not nested in the class: nesting it would break the rule that a child
        // lies inside its parent (L2b section 8) and clamping it would point at the
        // class's first line instead of its own.
        for (ModelIndex.Constraint inv : index.invariants()) {
            if (inv.name() == null || nested.contains(inv)) {
                continue;
            }
            DocumentSymbol is = symbol("inv " + inv.name().text(), SymbolKind.Property,
                    nameRange(inv.name(), pm), nameRange(inv.name(), pm));
            if (inv.owner() != null && !inv.owner().isEmpty()) {
                is.setDetail("context " + inv.owner());
            }
            children.add(is);
        }

        for (ModelIndex.Assoc a : index.associations()) {
            DocumentSymbol s = symbol(a.name().text(), SymbolKind.Class,
                    spanRange(a.span(), pm), nameRange(a.name(), pm));
            List<DocumentSymbol> ends = new ArrayList<>();
            for (ModelIndex.AssocEnd e : a.ends()) {
                DocumentSymbol es = symbol(e.className().text(), SymbolKind.Field,
                        nameRange(e.className(), pm), nameRange(e.className(), pm));
                StringBuilder detail = new StringBuilder();
                if (e.role() != null) {
                    detail.append("role ").append(e.role());
                }
                if (e.multiplicity() != null) {
                    if (detail.length() > 0) {
                        detail.append(' ');
                    }
                    detail.append('[').append(e.multiplicity()).append(']');
                }
                if (detail.length() > 0) {
                    es.setDetail(detail.toString());
                }
                ends.add(es);
            }
            s.setChildren(ends);
            children.add(s);
        }

        // The model node wraps everything; its range spans the whole document.
        ModelIndex.Name mn = index.modelNameToken();
        Range modelName = mn != null ? nameRange(mn, pm) : fullDoc(pm);
        DocumentSymbol model = symbol(
                index.modelName() == null ? "model" : index.modelName(),
                SymbolKind.Module, fullDoc(pm), modelName);
        model.setChildren(children);
        // The LSP protocol requires every child's range to lie inside its
        // parent's range. Model elements can be declared out of place (a
        // context-form invariant written after its class, say), so clamp each
        // child's range into its parent before returning (L2b §8).
        clampChildren(model);
        top.add(model);
        return top;
    }

    // ---- .soil ---------------------------------------------------------------

    static List<DocumentSymbol> forScript(SoilIndex index, PositionMapper pm) {
        List<DocumentSymbol> out = new ArrayList<>();
        if (index == null) {
            return out;
        }
        for (SoilIndex.Obj o : index.objects()) {
            Range r = lineTokenRange(o.line(), o.col(), o.nameLen(), pm);
            DocumentSymbol s = symbol(o.name(), SymbolKind.Object, r, r);
            if (o.className() != null) {
                s.setDetail(o.className());
            }
            out.add(s);
        }
        for (SoilIndex.Block b : index.blocks()) {
            int firstLine = Math.max(0, b.line() - 1);
            int lastLine = Math.max(firstLine, b.endLine() - 1);
            Range r = new Range(
                    new Position(firstLine, 0),
                    new Position(lastLine, pm.lineLengthUtf16(lastLine)));
            DocumentSymbol s = symbol(b.keyword(), SymbolKind.Namespace, r, pm.fullLine(firstLine));
            s.setDetail(b.header());
            out.add(s);
        }
        return out;
    }

    // ---- helpers -------------------------------------------------------------

    /**
     * Recursively clamp every child's {@code range} into its parent's
     * {@code range}, then its {@code selectionRange} into the clamped range, so
     * the whole tree satisfies the LSP containment requirement (L2b §8).
     */
    /** {@code abstract}, {@code extends A, B}, both ({@code abstract extends A, B}) or null. */
    static String classDetail(ModelIndex.Cls c) {
        StringBuilder sb = new StringBuilder();
        if (c.isAbstract()) {
            sb.append("abstract");
        }
        // a class naming itself as parent is ignored, as in Hierarchy.parents
        List<String> parents = c.parents().stream().map(ModelIndex.Name::text)
                .filter(t -> !t.equals(c.name().text())).toList();
        if (!parents.isEmpty()) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append("extends ").append(String.join(", ", parents));
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    private static void clampChildren(DocumentSymbol parent) {
        if (parent.getChildren() == null) {
            return;
        }
        for (DocumentSymbol child : parent.getChildren()) {
            Range clamped = clampRangeInside(child.getRange(), parent.getRange());
            child.setRange(clamped);
            child.setSelectionRange(clampInside(child.getSelectionRange(), clamped));
            clampChildren(child);
        }
    }

    /**
     * {@code inner} clamped so it lies entirely within {@code outer}: a start
     * before {@code outer}'s start is pulled to it, an end after {@code outer}'s
     * end is pulled to it. When the clamp would invert the range (all of
     * {@code inner} lies outside {@code outer}) it collapses to {@code outer}'s
     * start, which still satisfies containment.
     */
    private static Range clampRangeInside(Range inner, Range outer) {
        if (inner == null) {
            return new Range(outer.getStart(), outer.getStart());
        }
        Position start = before(inner.getStart(), outer.getStart())
                ? outer.getStart() : inner.getStart();
        Position end = after(inner.getEnd(), outer.getEnd())
                ? outer.getEnd() : inner.getEnd();
        if (after(start, end)) {
            return new Range(outer.getStart(), outer.getStart());
        }
        return new Range(start, end);
    }

    private static DocumentSymbol symbol(String name, SymbolKind kind, Range range, Range selection) {
        DocumentSymbol s = new DocumentSymbol();
        s.setName(name == null ? "?" : name);
        s.setKind(kind);
        s.setRange(range);
        s.setSelectionRange(clampInside(selection, range));
        s.setChildren(new ArrayList<>());
        return s;
    }

    /** A range from a USE span, mapped to LSP directly (0-based line, UTF-16 col). */
    private static Range spanRange(ModelIndex.Span span, PositionMapper pm) {
        if (span == null) {
            return fullDoc(pm);
        }
        Position start = new Position(span.startLine() - 1, span.startCol());
        Position end = new Position(span.endLine() - 1, span.endCol());
        return new Range(start, end);
    }

    /** The range covering a single name token, mapped directly to LSP. */
    private static Range nameRange(ModelIndex.Name n, PositionMapper pm) {
        Position start = new Position(n.line() - 1, n.col());
        Position end = new Position(n.line() - 1, n.endCol());
        return new Range(start, end);
    }

    /** A token range on a .soil line (1-based line, 1-based col, length in chars). */
    private static Range lineTokenRange(int line, int col, int len, PositionMapper pm) {
        return pm.tokenRange(line, col, len);
    }

    /** The whole document as a range (line 0 to the last line's end). */
    private static Range fullDoc(PositionMapper pm) {
        int last = Math.max(0, pm.lineCount() - 1);
        Position start = new Position(0, 0);
        Position end = new Position(last, pm.lineLengthUtf16(last));
        return new Range(start, end);
    }

    /**
     * The LSP spec requires {@code selectionRange} to be contained in
     * {@code range}. When a name token lands outside the computed span (it should
     * not, but be defensive), clamp the selection to the range start.
     */
    private static Range clampInside(Range selection, Range range) {
        if (selection == null) {
            return range;
        }
        if (before(selection.getStart(), range.getStart())
                || after(selection.getEnd(), range.getEnd())) {
            return new Range(range.getStart(), range.getStart());
        }
        return selection;
    }

    private static boolean before(Position a, Position b) {
        return a.getLine() < b.getLine()
                || (a.getLine() == b.getLine() && a.getCharacter() < b.getCharacter());
    }

    private static boolean after(Position a, Position b) {
        return a.getLine() > b.getLine()
                || (a.getLine() == b.getLine() && a.getCharacter() > b.getCharacter());
    }
}
