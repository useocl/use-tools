package dev.usemcp.lsp;

import java.util.List;

import dev.usemcp.lsp.Mdl.Member;
import dev.usemcp.lsp.Mdl.Ty;
import dev.usemcp.lsp.Occurrences.Access;
import dev.usemcp.lsp.Occurrences.Kind;
import dev.usemcp.lsp.Occurrences.Sym;

/**
 * A static-typing walker over the tokens of an OCL expression (used for model
 * constraints and for the expressions of scripts). It does not build a tree; it
 * walks the tokens once, tracks the class of every navigation chain and reports
 * each name it can pin to exactly one declaration to {@link Occurrences}.
 *
 * <p>Typing is deliberately partial: bound variables carry their declared or
 * iterated class, {@code self} and implicit-self names the context class,
 * {@code Class.allInstances()} the class, attributes/roles/operations their
 * declared type; {@code if}, {@code iterate} and the like give an unknown type.
 * A member after an unknown receiver is left unclassified (so it is never
 * reported, and a rename that would need it is refused).
 *
 * <p>This class holds the expression layer (operators, literals, names); the
 * layers below it are {@link OclNav} and {@link OclTypes}.
 */
final class OclScan extends OclNav {

    OclScan(List<Tok> toks, Mdl m, Occurrences out) {
        super(toks, m, out);
    }

    @Override
    Ty expr() {
        Ty left = unary();
        boolean bin = false;
        while (cur() != null && BINOPS.contains(cur().text())) {
            p++;
            unary();
            bin = true;
        }
        return bin ? Ty.OTHER : left;
    }

    private Ty unary() {
        Tok c = cur();
        if (c == null) {
            return Ty.UNKNOWN;
        }
        if (c.is("not") || c.is("-") || c.is("+")) {
            out.other(c);
            p++;
            unary();
            return Ty.OTHER;
        }
        return postfix(primary());
    }

    private Ty primary() {
        Tok c = cur();
        if (c == null || c.text().isEmpty()) {
            return Ty.UNKNOWN;
        }
        String s = c.text();
        if (literal(c)) {
            out.other(c);
            p++;
            return Ty.OTHER;
        }
        switch (s) {
            case "(": {
                p++;
                Ty e = expr();
                if (isTok(")")) {
                    p++;
                }
                return e;
            }
            case "#":
                return enumLiteral();
            case "if": {
                out.other(c);
                p++;
                expr();
                skip("then");
                expr();
                skip("else");
                expr();
                skip("endif");
                return Ty.UNKNOWN;
            }
            case "let":
                return let();
            case "Tuple":
                return tupleLiteral();
            case "oclEmpty", "oclUndefined": {
                out.other(c);
                p++;
                Ty ty = Ty.OTHER;
                if (isTok("(")) {
                    p++;
                    ty = type();
                    skip(")");
                }
                return ty;
            }
            default:
                break;
        }
        if (COLLECTION_WORDS.contains(s)) {
            return peek(1) != null && peek(1).is("(") ? type() : collectionLiteral();
        }
        if (c.ident() && !STOP.contains(s)) {
            return nameExpr();
        }
        return Ty.UNKNOWN;
    }

    private void skip(String kw) {
        if (isTok(kw)) {
            out.other(cur());
            p++;
        }
    }

    private Ty enumLiteral() {
        p++;
        Tok l = cur();
        if (l != null && l.ident()) {
            p++;
            List<ModelIndex.Enum> es = m.enumsWithLiteral(l.text());
            if (es.size() == 1) {
                out.ref(new Sym(Kind.LITERAL, es.get(0).name().text(), l.text()), l, Access.READ);
            }
        }
        return Ty.OTHER;
    }

    private Ty let() {
        out.other(cur());
        p++;
        Tok v = cur();
        if (v == null || !v.ident()) {
            return Ty.UNKNOWN;
        }
        out.other(v);
        p++;
        Ty vt = null;
        if (isTok(":")) {
            p++;
            vt = type();
        }
        if (isTok("=")) {
            p++;
        }
        Ty init = expr();
        skip("in");
        push().vars.put(v.text(), vt != null ? vt : init);
        Ty body = expr();
        pop();
        return body;
    }

    private Ty tupleLiteral() {
        out.other(cur());
        p++;
        if (!isTok("{")) {
            return Ty.OTHER;
        }
        p++;
        while (cur() != null && !isTok("}")) {
            int before = p;
            Tok l = cur();
            if (l.ident()) {
                out.other(l);
                p++;
            }
            if (isTok(":")) {
                p++;
                type();
            }
            if (isTok("=")) {
                p++;
            }
            expr();
            if (isTok(",")) {
                p++;
            }
            if (p == before) {
                p++;
            }
        }
        if (isTok("}")) {
            p++;
        }
        return Ty.OTHER;
    }

    private Ty collectionLiteral() {
        out.other(cur());
        p++;
        if (!isTok("{")) {
            return Ty.OTHER;
        }
        p++;
        Ty first = null;
        while (cur() != null && !isTok("}")) {
            int before = p;
            Ty e = expr();
            first = first == null ? e : first;
            if (isTok("..")) {
                p++;
                expr();
            }
            if (isTok(",")) {
                p++;
            }
            if (p == before) {
                p++;
            }
        }
        if (isTok("}")) {
            p++;
        }
        return first == null ? Ty.OTHER : first;
    }

    private Ty nameExpr() {
        Tok c = cur();
        String n = c.text();
        p++;
        Ty v = env.find(n);
        if (v != null) {
            out.other(c);
            return v;
        }
        Member mem = implicitSelf && self != null ? m.member(self, n) : null;
        ModelIndex.Cls k = m.cls(n);
        if (mem != null && k == null) {
            if (mem.sym() != null) {
                out.ref(mem.sym(), c, Access.READ);
                out.bare(c);
                lastMember = c;
            }
            if (isTok("(")) {
                args(n, mem.ty(), false);
            }
            return mem.ty();
        }
        if (mem != null) {
            return Ty.UNKNOWN; // a member and a class share the name: pin neither
        }
        if (k != null) {
            out.ref(new Sym(Kind.CLASS, null, n), c, Access.READ);
            if (isTok(".") && peek(1) != null && peek(1).is("allInstances")) {
                out.other(peek(1));
                p += 2;
                if (isTok("(") && peek(1) != null && peek(1).is(")")) {
                    p += 2;
                }
                return Ty.of(k);
            }
            return Ty.OTHER;
        }
        ModelIndex.Enum e = m.enumNamed(n);
        if (e != null) {
            out.ref(new Sym(Kind.ENUM, null, n), c, Access.READ);
            if (isTok("::") && peek(1) != null && peek(1).ident()) {
                Tok l = peek(1);
                p += 2;
                for (ModelIndex.Name ln : e.literals()) {
                    if (ln.text().equals(l.text())) {
                        out.ref(new Sym(Kind.LITERAL, n, l.text()), l, Access.READ);
                    }
                }
            }
            return Ty.OTHER;
        }
        if (Mdl.BUILTIN_TYPES.contains(n)) {
            out.other(c);
            return Ty.OTHER;
        }
        if (isTok("(")) {
            args(n, Ty.UNKNOWN, false);
        }
        return Ty.UNKNOWN;
    }
}
