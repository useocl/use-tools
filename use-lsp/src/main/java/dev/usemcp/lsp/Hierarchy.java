package dev.usemcp.lsp;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The generalization relation of a {@link ModelIndex}: direct parents, direct
 * subclasses, transitive ancestors and the members a class inherits. It is a
 * pure function of the index (the one place that parses {@code .use} stays
 * {@code ModelIndex}).
 *
 * <p><b>Precision over recall.</b> A parent name is resolved only when exactly
 * one class has that name. An unknown or duplicated name is ignored here (USE
 * itself rejects such a model: {@code Undefined class `Nope'}), and a member name
 * that matches several declarations yields {@code null} rather than a guess.
 * Cycles cannot make the walks loop: every walk keeps a visited set.
 */
class Hierarchy {

    private final ModelIndex index;
    private final Map<String, ModelIndex.Cls> byName = new HashMap<>();
    private final Set<String> duplicated = new HashSet<>();

    /** A member together with the class that declares it. */
    record Inherited<T>(T member, ModelIndex.Cls definedIn) {
    }

    Hierarchy(ModelIndex index) {
        this.index = index;
        for (ModelIndex.Cls c : index.classes()) {
            if (byName.putIfAbsent(c.name().text(), c) != null) {
                duplicated.add(c.name().text());
            }
        }
    }

    /** The class with this name, or null when unknown or declared more than once. */
    ModelIndex.Cls cls(String name) {
        return name == null || duplicated.contains(name) ? null : byName.get(name);
    }

    /** Direct parents that resolve to one class, in declaration order. */
    List<ModelIndex.Cls> parents(ModelIndex.Cls c) {
        List<ModelIndex.Cls> out = new ArrayList<>();
        for (ModelIndex.Name p : c.parents()) {
            ModelIndex.Cls pc = cls(p.text());
            if (pc != null && pc != c && !out.contains(pc)) {
                out.add(pc);
            }
        }
        return out;
    }

    /** Direct subclasses (classes naming {@code c} as a parent), in declaration order. */
    List<ModelIndex.Cls> children(ModelIndex.Cls c) {
        List<ModelIndex.Cls> out = new ArrayList<>();
        for (ModelIndex.Cls k : index.classes()) {
            if (k != c && parents(k).contains(c)) {
                out.add(k);
            }
        }
        return out;
    }

    /** All ancestors, nearest first (breadth first), each once, never {@code c} itself. */
    List<ModelIndex.Cls> ancestors(ModelIndex.Cls c) {
        Set<ModelIndex.Cls> seen = new LinkedHashSet<>();
        List<ModelIndex.Cls> queue = new ArrayList<>(parents(c));
        for (int i = 0; i < queue.size(); i++) {
            ModelIndex.Cls a = queue.get(i);
            if (a != c && seen.add(a)) {
                queue.addAll(parents(a));
            }
        }
        return new ArrayList<>(seen);
    }

    List<Inherited<ModelIndex.Attr>> inheritedAttributes(ModelIndex.Cls c) {
        List<Inherited<ModelIndex.Attr>> out = new ArrayList<>();
        for (ModelIndex.Cls a : ancestors(c)) {
            for (ModelIndex.Attr at : a.attributes()) {
                out.add(new Inherited<>(at, a));
            }
        }
        return out;
    }

    /** Inherited operations that are not overridden (same signature) by a nearer class. */
    List<Inherited<ModelIndex.Op>> inheritedOperations(ModelIndex.Cls c) {
        List<Inherited<ModelIndex.Op>> all = new ArrayList<>();
        for (ModelIndex.Cls a : ancestors(c)) {
            for (ModelIndex.Op op : a.operations()) {
                all.add(new Inherited<>(op, a));
            }
        }
        List<Inherited<ModelIndex.Op>> out = new ArrayList<>();
        for (Inherited<ModelIndex.Op> i : all) {
            boolean overriddenInSelf = false;
            for (ModelIndex.Op own : c.operations()) {
                overriddenInSelf |= own.signature().equals(i.member().signature());
            }
            if (!overriddenInSelf && !overridden(i, all)) {
                out.add(i);
            }
        }
        return out;
    }

    /** True when another candidate with the same signature is declared in a subclass of {@code i}'s class. */
    private boolean overridden(Inherited<ModelIndex.Op> i, List<Inherited<ModelIndex.Op>> all) {
        for (Inherited<ModelIndex.Op> o : all) {
            if (o != i && o.member().signature().equals(i.member().signature())
                    && ancestors(o.definedIn()).contains(i.definedIn())) {
                return true;
            }
        }
        return false;
    }

    /** Invariants declared on ancestors (class-local or context form) that have a name. */
    List<Inherited<ModelIndex.Constraint>> inheritedInvariants(ModelIndex.Cls c) {
        List<Inherited<ModelIndex.Constraint>> out = new ArrayList<>();
        for (ModelIndex.Cls a : ancestors(c)) {
            for (ModelIndex.Constraint inv : index.invariants()) {
                if (inv.name() != null && a.name().text().equals(inv.owner())) {
                    out.add(new Inherited<>(inv, a));
                }
            }
        }
        return out;
    }

    // ---- name resolution in the scope of a class ------------------------------

    /** The class itself followed by its ancestors. */
    private List<ModelIndex.Cls> chain(ModelIndex.Cls scope) {
        List<ModelIndex.Cls> out = new ArrayList<>();
        out.add(scope);
        out.addAll(ancestors(scope));
        return out;
    }

    /**
     * The attribute {@code name} as seen from {@code scope}: its own declaration,
     * else the single inherited one; null when none or when several ancestors
     * declare it.
     */
    ModelIndex.Attr attribute(ModelIndex.Cls scope, String name) {
        List<ModelIndex.Attr> hits = new ArrayList<>();
        for (ModelIndex.Cls k : chain(scope)) {
            for (ModelIndex.Attr a : k.attributes()) {
                if (a.name().text().equals(name)) {
                    hits.add(a);
                }
            }
            if (k == scope && !hits.isEmpty()) {
                return hits.size() == 1 ? hits.get(0) : null;
            }
        }
        return hits.size() == 1 ? hits.get(0) : null;
    }

    /** The operation {@code name} as seen from {@code scope}, same rules as {@link #attribute}. */
    ModelIndex.Op operation(ModelIndex.Cls scope, String name) {
        for (ModelIndex.Op o : scope.operations()) {
            if (o.name().text().equals(name)) {
                return unique(scope.operations(), name);
            }
        }
        List<Inherited<ModelIndex.Op>> hits = new ArrayList<>();
        for (Inherited<ModelIndex.Op> i : inheritedOperations(scope)) {
            if (i.member().name().text().equals(name)) {
                hits.add(i);
            }
        }
        return hits.size() == 1 ? hits.get(0).member() : null;
    }

    private static ModelIndex.Op unique(List<ModelIndex.Op> ops, String name) {
        ModelIndex.Op hit = null;
        for (ModelIndex.Op o : ops) {
            if (o.name().text().equals(name)) {
                if (hit != null) {
                    return null;
                }
                hit = o;
            }
        }
        return hit;
    }

    /**
     * The association end that gives the role name {@code role} to navigation from
     * {@code scope} or one of its ancestors (an end of an association that has
     * another end at one of those classes). Null when none or not unique.
     */
    ModelIndex.AssocEnd role(ModelIndex.Cls scope, String role) {
        Set<String> names = new HashSet<>();
        for (ModelIndex.Cls k : chain(scope)) {
            names.add(k.name().text());
        }
        List<ModelIndex.AssocEnd> hits = new ArrayList<>();
        for (ModelIndex.Assoc a : index.associations()) {
            for (ModelIndex.AssocEnd e : a.ends()) {
                if (!role.equals(e.role()) || e.roleName() == null) {
                    continue;
                }
                for (ModelIndex.AssocEnd other : a.ends()) {
                    if (other != e && other.className() != null
                            && names.contains(other.className().text())) {
                        hits.add(e);
                        break;
                    }
                }
            }
        }
        return hits.size() == 1 ? hits.get(0) : null;
    }

    // ---- cursor helpers ----------------------------------------------------------

    /**
     * The class named by a parent token ({@code Parent} in {@code class Sub < Parent})
     * under the cursor word, or null. {@code word} is the range of the word at the cursor.
     */
    static ModelIndex.Cls parentAt(ModelIndex index, Hierarchy hier, int line,
                                   org.eclipse.lsp4j.Range word) {
        if (word == null) {
            return null;
        }
        for (ModelIndex.Cls c : index.classes()) {
            for (ModelIndex.Name p : c.parents()) {
                if (p.line() == line && p.col() == word.getStart().getCharacter()) {
                    return hier.cls(p.text());
                }
            }
        }
        return null;
    }

    /** True when the word at the cursor is written directly after {@code self.}. */
    static boolean afterSelf(PositionMapper pm, org.eclipse.lsp4j.Position pos) {
        org.eclipse.lsp4j.Range r = WordAt.range(pm, pos);
        if (r == null) {
            return false;
        }
        String line = pm.lineText(r.getStart().getLine());
        int col = r.getStart().getCharacter();
        return line != null && col >= 5 && col <= line.length()
                && line.startsWith("self.", col - 5)
                && (col == 5 || !isIdentChar(line.charAt(col - 6)));
    }

    private static boolean isIdentChar(char ch) {
        return Character.isLetterOrDigit(ch) || ch == '_' || ch == '.';
    }

    // ---- positions -------------------------------------------------------------

    /**
     * The class whose declaration encloses the 1-based {@code line} or, for a
     * context-form invariant (declared outside any class), the context class of the
     * nearest preceding {@code context} invariant when no other declaration lies in
     * between. Null when the line is in no class scope.
     */
    ModelIndex.Cls scopeAt(int line) {
        for (ModelIndex.Cls c : index.classes()) {
            if (c.span() != null && line >= c.span().startLine() && line <= c.span().endLine()) {
                return c;
            }
        }
        ModelIndex.Constraint best = null;
        for (ModelIndex.Constraint inv : index.invariants()) {
            if (inv.owner() != null && inv.declLine() <= line && cls(inv.owner()) != null
                    && !insideAnyClass(inv.declLine())
                    && (best == null || inv.declLine() >= best.declLine())) {
                best = inv;
            }
        }
        // An operation context (`context C::op() ... pre/post`) is scoped to C and
        // is nearer than an earlier invariant context.
        for (ModelIndex.Constraint oc : index.opContexts()) {
            if (oc.declLine() <= line && !insideAnyClass(oc.declLine())
                    && (best == null || oc.declLine() >= best.declLine())) {
                best = oc;
            }
        }
        if (best == null || inOtherDeclaration(best.declLine(), line)) {
            return null;
        }
        return cls(best.owner());
    }

    private boolean insideAnyClass(int line) {
        for (ModelIndex.Cls c : index.classes()) {
            if (c.span() != null && line >= c.span().startLine() && line <= c.span().endLine()) {
                return true;
            }
        }
        return false;
    }

    /** True when an enum, association or class span starts after {@code from} and not after {@code to}. */
    private boolean inOtherDeclaration(int from, int to) {
        for (ModelIndex.Cls c : index.classes()) {
            if (c.span() != null && c.span().startLine() > from && c.span().startLine() <= to) {
                return true;
            }
        }
        for (ModelIndex.Assoc a : index.associations()) {
            if (a.span() != null && a.span().startLine() > from && a.span().startLine() <= to) {
                return true;
            }
        }
        for (ModelIndex.Enum e : index.enums()) {
            if (e.span() != null && e.span().startLine() > from && e.span().startLine() <= to) {
                return true;
            }
        }
        return false;
    }
}
