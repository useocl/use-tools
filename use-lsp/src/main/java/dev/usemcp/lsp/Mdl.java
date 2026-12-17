package dev.usemcp.lsp;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import dev.usemcp.lsp.Occurrences.Kind;
import dev.usemcp.lsp.Occurrences.Sym;

/**
 * The declarations of a {@link ModelIndex} as the scanners need them: classes,
 * enums, the static type of a name and the one declaration a member name denotes
 * on a class (through {@link Hierarchy}, so an inherited member is the
 * superclass's declaration). Everything that cannot be pinned to exactly one
 * declaration yields an ambiguous member ({@code sym == null}), never a guess.
 */
class Mdl {

    /** A static type: a model class, a non-class type ({@link #OTHER}) or {@link #UNKNOWN}. */
    record Ty(ModelIndex.Cls cls, boolean unknown) {
        static final Ty OTHER = new Ty(null, false);
        static final Ty UNKNOWN = new Ty(null, true);

        static Ty of(ModelIndex.Cls c) {
            return c == null ? UNKNOWN : new Ty(c, false);
        }
    }

    /** A member found on a class; {@code sym == null} means ambiguous. */
    record Member(Sym sym, Ty ty) {
    }

    private static final Set<String> COLLECTIONS =
            Set.of("Set", "Bag", "Sequence", "OrderedSet", "Collection");
    static final Set<String> BUILTIN_TYPES = Set.of("Integer", "Real", "String", "Boolean",
            "UnlimitedNatural", "OclAny", "OclVoid", "OclType", "OclMessage", "Tuple",
            "Set", "Bag", "Sequence", "OrderedSet", "Collection");

    final ModelIndex ix;
    final Hierarchy h;

    Mdl(ModelIndex ix) {
        this.ix = ix;
        this.h = new Hierarchy(ix);
    }

    ModelIndex.Cls cls(String name) {
        return h.cls(name);
    }

    ModelIndex.Enum enumNamed(String name) {
        ModelIndex.Enum hit = null;
        for (ModelIndex.Enum e : ix.enums()) {
            if (e.name().text().equals(name)) {
                if (hit != null) {
                    return null;
                }
                hit = e;
            }
        }
        return hit;
    }

    /** Enums that declare a literal of this name. */
    List<ModelIndex.Enum> enumsWithLiteral(String lit) {
        List<ModelIndex.Enum> out = new ArrayList<>();
        for (ModelIndex.Enum e : ix.enums()) {
            for (ModelIndex.Name l : e.literals()) {
                if (l.text().equals(lit)) {
                    out.add(e);
                    break;
                }
            }
        }
        return out;
    }

    /** The static type named by declared type text such as {@code Set(Dog)}. */
    Ty tyOf(String typeText) {
        if (typeText == null) {
            return Ty.OTHER;
        }
        String s = typeText.strip();
        while (true) {
            int paren = s.indexOf('(');
            if (paren > 0 && s.endsWith(")") && COLLECTIONS.contains(s.substring(0, paren).strip())) {
                s = s.substring(paren + 1, s.length() - 1).strip();
            } else {
                break;
            }
        }
        if (s.startsWith("Tuple") || BUILTIN_TYPES.contains(s) || enumNamed(s) != null) {
            return Ty.OTHER;
        }
        ModelIndex.Cls c = cls(s);
        return c == null ? Ty.UNKNOWN : Ty.of(c);
    }

    /** The class and all its ancestors and descendants. */
    Set<ModelIndex.Cls> family(ModelIndex.Cls c) {
        Set<ModelIndex.Cls> out = new LinkedHashSet<>();
        out.add(c);
        out.addAll(h.ancestors(c));
        List<ModelIndex.Cls> queue = new ArrayList<>(h.children(c));
        for (int i = 0; i < queue.size(); i++) {
            ModelIndex.Cls d = queue.get(i);
            if (out.add(d)) {
                queue.addAll(h.children(d));
            }
        }
        return out;
    }

    /** The role name of an end: explicit, else the class name with its first letter lower-cased. */
    static String roleText(ModelIndex.AssocEnd e) {
        if (e.roleName() != null) {
            return e.roleName().text();
        }
        String c = e.className().text();
        return Character.toLowerCase(c.charAt(0)) + c.substring(1);
    }

    /** The symbol of an association end's role (explicit: keyed by its token position). */
    static Sym roleSym(ModelIndex.Assoc a, ModelIndex.AssocEnd e) {
        if (e.roleName() != null) {
            return new Sym(Kind.ROLE, e.roleName().line() + ":" + e.roleName().col(),
                    e.roleName().text());
        }
        return new Sym(Kind.ROLE, "implicit:" + a.name().text() + ":" + e.className().text(),
                roleText(e));
    }

    /**
     * The member {@code name} of class {@code c} (own or inherited attribute,
     * operation, or role reachable from {@code c}). Null when nothing of the model
     * has that name there (a built-in such as {@code oclIsKindOf}); a member with a
     * null symbol when the name is declared but not unique.
     */
    Member member(ModelIndex.Cls c, String name) {
        List<Member> hits = new ArrayList<>();
        boolean declared = false;
        List<ModelIndex.Cls> chain = new ArrayList<>();
        chain.add(c);
        chain.addAll(h.ancestors(c));
        Set<String> names = new LinkedHashSet<>();
        for (ModelIndex.Cls k : chain) {
            names.add(k.name().text());
            for (ModelIndex.Attr a : k.attributes()) {
                declared |= a.name().text().equals(name);
            }
            for (ModelIndex.Op o : k.operations()) {
                declared |= o.name().text().equals(name);
            }
        }
        ModelIndex.Attr attr = h.attribute(c, name);
        if (attr != null) {
            hits.add(new Member(new Sym(Kind.ATTR, attr.className(), name), tyOf(attr.type())));
        }
        ModelIndex.Op op = h.operation(c, name);
        if (op != null) {
            hits.add(new Member(new Sym(Kind.OP, op.className(), name),
                    op.resultType() == null ? Ty.OTHER : tyOf(op.resultType())));
        }
        int roleHits = 0;
        Member role = null;
        for (ModelIndex.Assoc a : ix.associations()) {
            for (ModelIndex.AssocEnd e : a.ends()) {
                if (!roleText(e).equals(name)) {
                    continue;
                }
                for (ModelIndex.AssocEnd other : a.ends()) {
                    if (other != e && names.contains(other.className().text())) {
                        roleHits++;
                        role = new Member(roleSym(a, e), tyOf(e.className().text()));
                        break;
                    }
                }
            }
        }
        if (roleHits == 1) {
            hits.add(role);
        }
        if (hits.size() == 1 && roleHits <= 1 && (attr != null || op != null || roleHits == 1)) {
            return hits.get(0);
        }
        if (declared || roleHits > 0 || !hits.isEmpty()) {
            return new Member(null, Ty.UNKNOWN);
        }
        return null;
    }
}
