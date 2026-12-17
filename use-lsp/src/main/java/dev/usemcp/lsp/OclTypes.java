package dev.usemcp.lsp;

import java.util.List;

import dev.usemcp.lsp.Mdl.Ty;
import dev.usemcp.lsp.Occurrences.Access;
import dev.usemcp.lsp.Occurrences.Kind;
import dev.usemcp.lsp.Occurrences.Sym;

/** Type expressions ({@code Set(Dog)}, {@code Tuple(a : Integer)}, class names); records class and enum references. */
abstract class OclTypes extends OclBase {

    OclTypes(List<Tok> toks, Mdl m, Occurrences out) {
        super(toks, m, out);
    }

    /** A type expression; records class and enum references. */
    @Override
    Ty type() {
        Tok c = cur();
        if (c == null) {
            return Ty.UNKNOWN;
        }
        String n = c.text();
        if (COLLECTION_WORDS.contains(n)) {
            out.other(c);
            p++;
            if (isTok("(")) {
                p++;
                Ty in = type();
                if (isTok(")")) {
                    p++;
                }
                return in;
            }
            return Ty.OTHER;
        }
        if (n.equals("Tuple")) {
            out.other(c);
            p++;
            if (isTok("(")) {
                p++;
                while (cur() != null && !isTok(")")) {
                    int before = p;
                    if (cur().ident()) {
                        out.other(cur());
                        p++;
                    }
                    if (isTok(":")) {
                        p++;
                        type();
                    }
                    if (isTok(",")) {
                        p++;
                    }
                    if (p == before) {
                        p++;
                    }
                }
                p++;
            }
            return Ty.OTHER;
        }
        if (!c.ident()) {
            return Ty.UNKNOWN;
        }
        p++;
        ModelIndex.Cls k = m.cls(n);
        if (k != null) {
            out.ref(new Sym(Kind.CLASS, null, n), c, Access.READ);
            return Ty.of(k);
        }
        if (m.enumNamed(n) != null) {
            out.ref(new Sym(Kind.ENUM, null, n), c, Access.READ);
            return Ty.OTHER;
        }
        if (Mdl.BUILTIN_TYPES.contains(n)) {
            out.other(c);
            return Ty.OTHER;
        }
        return Ty.UNKNOWN;
    }
}
