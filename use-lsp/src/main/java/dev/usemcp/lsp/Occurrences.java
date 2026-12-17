package dev.usemcp.lsp;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The result of scanning one document (a model or a script): every token that was
 * resolved to exactly one declaration, the declarations seen, and, as the
 * fail-safe default, every identifier token nobody classified.
 *
 * <p>A scanner calls {@link #ref} when it knows the symbol, {@link #other} when it
 * knows the token is something else (a keyword, a local variable, a built-in), and
 * does nothing when it cannot tell. {@link #finish} then turns every identifier
 * nobody touched into {@link #unresolved()}. References report only resolved
 * tokens; a rename additionally refuses when an unresolved token has the old text.
 */
final class Occurrences {

    enum Kind { CLASS, ENUM, LITERAL, ATTR, ROLE, OP, INV, ASSOC }

    enum Access { DECL, READ, WRITE }

    /** A declaration's identity: kind, owner (class/enum/position key) and name. */
    record Sym(Kind kind, String owner, String name) {
    }

    record Occ(Sym sym, Tok tok, Access access) {
    }

    private final List<Occ> occs = new ArrayList<>();
    private final Set<Tok> classified = new HashSet<>();
    private final Set<Tok> bare = new HashSet<>();
    private final Set<String> otherTexts = new HashSet<>();
    private final Map<Sym, Tok> decls = new LinkedHashMap<>();
    private List<Tok> unresolved = List.of();
    private Sym scope;
    private Occurrences bodies;
    private final Map<Tok, Sym> scopeOf = new HashMap<>();
    private final Map<Sym, Tok> scopeTok = new LinkedHashMap<>();

    void ref(Sym sym, Tok tok, Access access) {
        if (sym == null || tok == null) {
            return;
        }
        classified.add(tok);
        occs.add(new Occ(sym, tok, access));
        if (scope != null) {
            scopeOf.put(tok, scope);
        }
        if (access == Access.DECL) {
            decls.putIfAbsent(sym, tok);
        }
    }

    /**
     * Declare the construct (an operation, invariant or attribute) whose expressions
     * the scanner is about to walk; {@code at} is the token its call-hierarchy item
     * selects. Null leaves the scope (resolved tokens then have no enclosing construct).
     */
    void scope(Sym s, Tok at) {
        scope = s;
        if (s != null && at != null) {
            scopeTok.putIfAbsent(s, at);
        }
    }

    void setBodies(Occurrences b) {
        bodies = b;
    }

    /**
     * What the model scan resolved inside {@code begin ... end} operation bodies (never
     * merged into this object, so references and rename keep treating bodies as opaque);
     * null for a script or an unscanned model.
     */
    Occurrences bodies() {
        return bodies;
    }

    /** The construct that encloses a resolved token, or null (N3 call hierarchy). */
    Sym scopeOf(Tok tok) {
        return scopeOf.get(tok);
    }

    /** The token that names (or introduces) a scope. */
    Tok scopeTok(Sym s) {
        return scopeTok.get(s);
    }

    void other(Tok tok) {
        if (tok != null) {
            classified.add(tok);
            if (tok.ident()) {
                otherTexts.add(tok.text());
            }
        }
    }

    /** Record that {@code tok} was resolved as an implicit-self name (no {@code self.}). */
    void bare(Tok tok) {
        bare.add(tok);
    }

    boolean isBare(Tok tok) {
        return bare.contains(tok);
    }

    /** True when an identifier of this text was classified as a local name, keyword or built-in. */
    boolean usedAsLocalOrBuiltin(String text) {
        return otherTexts.contains(text);
    }

    /** Turn a READ occurrence of {@code tok} into a WRITE (an assignment target). */
    void markWrite(Tok tok) {
        for (int i = occs.size() - 1; i >= 0; i--) {
            Occ o = occs.get(i);
            if (o.tok().equals(tok)) {
                occs.set(i, new Occ(o.sym(), o.tok(), Access.WRITE));
                return;
            }
        }
    }

    /** Fix the unresolved set: every identifier in {@code all} nobody classified. */
    Occurrences finish(List<Tok> all) {
        List<Tok> un = new ArrayList<>();
        for (Tok t : all) {
            if (t.ident() && !classified.contains(t)) {
                un.add(t);
            }
        }
        unresolved = un;
        return this;
    }

    List<Occ> occs() {
        return occs;
    }

    List<Tok> unresolved() {
        return unresolved;
    }

    Map<Sym, Tok> decls() {
        return decls;
    }

    /** The resolved occurrence at a position (1-based line, 0-based UTF-16 column), or null. */
    Occ at(int line, int col) {
        Occ hit = null;
        for (Occ o : occs) {
            if (o.tok().covers(line, col)) {
                if (col < o.tok().endCol()) {
                    return o;
                }
                hit = o;
            }
        }
        return hit;
    }

    List<Occ> of(Sym sym) {
        List<Occ> out = new ArrayList<>();
        for (Occ o : occs) {
            if (o.sym().equals(sym)) {
                out.add(o);
            }
        }
        return out;
    }
}
