package dev.usemcp.lsp;

import dev.usemcp.host.ConstraintMetrics;

import java.util.List;

import org.eclipse.lsp4j.Hover;
import org.eclipse.lsp4j.MarkupContent;
import org.eclipse.lsp4j.MarkupKind;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;

/**
 * Builds {@code textDocument/hover} content from a {@link ModelIndex}
 * ({@code .use}) or {@link SoilIndex} ({@code .soil}). Content is Markdown.
 *
 * <p><b>{@code .use}</b> hovers:
 * <ul>
 *   <li><b>attribute</b> &mdash; {@code name : Type} with the owning class;</li>
 *   <li><b>operation</b> &mdash; its signature and the number of pre- and
 *       postconditions;</li>
 *   <li><b>class</b> &mdash; the number of attributes, operations and invariants
 *       and whether it has a state machine;</li>
 *   <li><b>invariant name</b> &mdash; the invariant's OCL text and the L1 metrics
 *       line ({@code select 0 \u00b7 collect 0 \u00b7 forAll 1 \u00b7 exists 1
 *       \u00b7 depth 2});</li>
 *   <li><b>enum literal</b> &mdash; {@code Enum::literal}.</li>
 * </ul>
 *
 * <p><b>{@code .soil}</b>: on an object name, its class when known from the
 * {@code new}; on a keyword, nothing.
 *
 * <p>A position that resolves to nothing returns {@code null} (no hover), never
 * an error.
 */
final class HoverProvider {

    private HoverProvider() {
    }

    // ---- .use ----------------------------------------------------------------

    static Hover forModel(ModelIndex index, String text, PositionMapper pm, Position pos) {
        if (index == null || !index.isGood()) {
            return null;
        }
        String word = WordAt.word(pm, pos);
        if (word == null || word.isEmpty()) {
            return null;
        }
        int line = pos.getLine() + 1; // USE 1-based line

        // An invariant whose name token is on this line and matches the word.
        for (ModelIndex.Constraint inv : index.invariants()) {
            if (inv.name() != null && inv.name().line() == line
                    && inv.name().text().equals(word)) {
                return invariantHover(inv, text, pm, pos);
            }
        }

        Hierarchy hier = new Hierarchy(index);

        // A class whose name matches (hover on the class name).
        for (ModelIndex.Cls c : index.classes()) {
            if (c.name().text().equals(word) && c.name().line() == line) {
                return classHover(c, hier, pm, pos);
            }
        }

        // A parent name in `class Sub < Parent`: hover as that class.
        ModelIndex.Cls parent = Hierarchy.parentAt(index, hier, line, WordAt.range(pm, pos));
        if (parent != null) {
            return classHover(parent, hier, pm, pos);
        }

        // An attribute whose name token is on this line.
        for (ModelIndex.Cls c : index.classes()) {
            for (ModelIndex.Attr a : c.attributes()) {
                if (a.name().line() == line && a.name().text().equals(word)) {
                    return attributeHover(a, pm, pos);
                }
            }
            for (ModelIndex.Op op : c.operations()) {
                if (op.name().line() == line && op.name().text().equals(word)) {
                    return operationHover(op, pm, pos);
                }
            }
        }

        // An enum literal (or the enum name) on this line.
        for (ModelIndex.Enum en : index.enums()) {
            for (ModelIndex.Name lit : en.literals()) {
                if (lit.line() == line && lit.text().equals(word)) {
                    return md(en.name().text() + "::" + lit.text(), nameRange(lit, pm));
                }
            }
            if (en.name().text().equals(word) && en.name().line() == line) {
                return md("**enumeration** `" + en.name().text() + "` ("
                        + en.literals().size() + " literals)", nameRange(en.name(), pm));
            }
        }

        // `self.name` in a constraint of a subclass: an inherited attribute or operation.
        ModelIndex.Cls scope = hier.scopeAt(line);
        if (scope != null && Hierarchy.afterSelf(pm, pos)) {
            Range wr = WordAt.range(pm, pos);
            ModelIndex.Attr a = hier.attribute(scope, word);
            if (a != null) {
                return attributeHover(a, pm, pos, wr);
            }
            ModelIndex.Op op = hier.operation(scope, word);
            if (op != null) {
                return operationHover(op, pm, pos, wr);
            }
        }
        return null;
    }

    private static Hover classHover(ModelIndex.Cls c, Hierarchy hier, PositionMapper pm, Position pos) {
        boolean hasSm = !c.stateMachines().isEmpty();
        StringBuilder body = new StringBuilder("**class** `" + c.name().text() + "`");
        if (c.isAbstract()) {
            body.append(" (abstract)");
        }
        body.append("\n\n");
        List<ModelIndex.Cls> parents = hier.parents(c);
        if (!parents.isEmpty()) {
            body.append("extends ").append(names(parents)).append("\n\n");
        }
        List<ModelIndex.Cls> subs = hier.children(c);
        if (!subs.isEmpty()) {
            body.append("subclasses: ").append(names(subs)).append("\n\n");
        }
        body.append(c.attributes().size() + " attribute(s), "
                + c.operations().size() + " operation(s), "
                + c.invariants().size() + " invariant(s)"
                + (hasSm ? "; has a state machine" : "; no state machine"));
        StringBuilder inh = new StringBuilder();
        for (Hierarchy.Inherited<ModelIndex.Attr> i : hier.inheritedAttributes(c)) {
            inh.append("\n- attribute `").append(i.member().name().text()).append(" : ")
                    .append(i.member().type()).append("` from `")
                    .append(i.definedIn().name().text()).append('`');
        }
        for (Hierarchy.Inherited<ModelIndex.Op> i : hier.inheritedOperations(c)) {
            inh.append("\n- operation `").append(i.member().signature()).append("` from `")
                    .append(i.definedIn().name().text()).append('`');
        }
        for (Hierarchy.Inherited<ModelIndex.Constraint> i : hier.inheritedInvariants(c)) {
            inh.append("\n- invariant `").append(i.member().name().text()).append("` from `")
                    .append(i.definedIn().name().text()).append('`');
        }
        if (inh.length() > 0) {
            body.append("\n\ninherited:").append(inh);
        }
        return md(body.toString(), nameRange(c.name(), pm));
    }

    private static String names(List<ModelIndex.Cls> classes) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < classes.size(); i++) {
            sb.append(i > 0 ? ", " : "").append('`').append(classes.get(i).name().text()).append('`');
        }
        return sb.toString();
    }

    private static Hover attributeHover(ModelIndex.Attr a, PositionMapper pm, Position pos) {
        return attributeHover(a, pm, pos, nameRange(a.name(), pm));
    }

    private static Hover attributeHover(ModelIndex.Attr a, PositionMapper pm, Position pos, Range range) {
        String body = "`" + a.name().text() + " : " + a.type() + "`\n\nin class `"
                + a.className() + "`";
        return md(body, range);
    }

    private static Hover operationHover(ModelIndex.Op op, PositionMapper pm, Position pos) {
        return operationHover(op, pm, pos, nameRange(op.name(), pm));
    }

    private static Hover operationHover(ModelIndex.Op op, PositionMapper pm, Position pos, Range range) {
        String body = "`" + op.className() + "::" + op.signature() + "`\n\n"
                + op.pres().size() + " precondition(s), "
                + op.posts().size() + " postcondition(s)";
        return md(body, range);
    }

    private static Hover invariantHover(ModelIndex.Constraint inv, String text,
                                        PositionMapper pm, Position pos) {
        StringBuilder sb = new StringBuilder();
        sb.append("**inv ").append(inv.name().text()).append("**");
        if (inv.owner() != null) {
            sb.append(" (context ").append(inv.owner()).append(')');
        }
        String ocl = inv.oclText();
        if (ocl == null || ocl.isEmpty() || ocl.contains("no string representation")) {
            ocl = bodyFromSource(inv, text);
        }
        if (ocl != null && !ocl.isEmpty()) {
            sb.append("\n\n```\n").append(ocl).append("\n```");
        }
        String metricsLine = metricsFor(inv, text);
        if (metricsLine != null) {
            sb.append("\n\n").append(metricsLine);
        }
        return md(sb.toString(), nameRange(inv.name(), pm));
    }

    /**
     * Extract an invariant's body OCL text from the source when the parser left
     * no string representation: read from after the {@code :} that follows the
     * invariant name, across following lines, until a line that opens a new
     * top-level section or a blank line.
     */
    private static String bodyFromSource(ModelIndex.Constraint inv, String text) {
        if (inv.name() == null || text == null) {
            return null;
        }
        String[] lines = text.split("\n", -1);
        int idx = inv.name().line() - 1; // 0-based
        if (idx < 0 || idx >= lines.length) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        String first = lines[idx];
        int colon = first.indexOf(':', Math.max(0, inv.name().col()));
        if (colon >= 0 && colon + 1 < first.length()) {
            String rest = first.substring(colon + 1).strip();
            if (!rest.isEmpty()) {
                sb.append(rest);
            }
        }
        for (int i = idx + 1; i < lines.length; i++) {
            String ln = lines[i].strip();
            if (ln.isEmpty() || opensSection(ln)) {
                break;
            }
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(ln);
        }
        String out = sb.toString().strip();
        return out.isEmpty() ? null : out;
    }

    private static boolean opensSection(String line) {
        for (String kw : new String[]{"context", "class", "association", "associationclass",
                "constraints", "enum", "end", "model", "abstract"}) {
            if (line.equals(kw) || line.startsWith(kw + " ")) {
                return true;
            }
        }
        return false;
    }

    /** The L1 lens metrics line for an invariant, or null when unavailable. */
    private static String metricsFor(ModelIndex.Constraint inv, String text) {
        ConstraintMetrics metrics = ConstraintMetrics.of(text);
        if (metrics == null) {
            return null;
        }
        String simple = inv.name() == null ? null : inv.name().text();
        if (simple == null) {
            return null;
        }
        for (ConstraintMetrics.Entry e : metrics.entries()) {
            if (simpleName(e.name()).equals(simple)) {
                return metricText(e.select(), e.collect(), e.forAll(), e.exists(), e.maxNesting());
            }
        }
        return null;
    }

    private static String simpleName(String qualified) {
        String s = qualified;
        int colon = s.lastIndexOf("::");
        if (colon >= 0) {
            s = s.substring(colon + 2);
        }
        int space = s.lastIndexOf(' ');
        if (space >= 0) {
            s = s.substring(space + 1);
        }
        return s;
    }

    private static String metricText(int select, int collect, int forAll, int exists, int depth) {
        return "select " + select + " \u00b7 collect " + collect + " \u00b7 forAll " + forAll
                + " \u00b7 exists " + exists + " \u00b7 depth " + depth;
    }

    // ---- .soil ---------------------------------------------------------------

    static Hover forScript(SoilIndex index, PositionMapper pm, Position pos) {
        if (index == null) {
            return null;
        }
        String word = WordAt.word(pm, pos);
        if (word == null || word.isEmpty()) {
            return null;
        }
        SoilIndex.Obj obj = index.creationOf(word);
        if (obj != null && obj.className() != null) {
            Range r = WordAt.range(pm, pos);
            return md("`" + obj.name() + "` : `" + obj.className() + "`", r);
        }
        return null;
    }

    // ---- helpers -------------------------------------------------------------

    private static Hover md(String markdown, Range range) {
        Hover h = new Hover();
        h.setContents(new MarkupContent(MarkupKind.MARKDOWN, markdown));
        if (range != null) {
            h.setRange(range);
        }
        return h;
    }

    private static Range nameRange(ModelIndex.Name n, PositionMapper pm) {
        Position start = new Position(n.line() - 1, n.col());
        Position end = new Position(n.line() - 1, n.endCol());
        return new Range(start, end);
    }
}
