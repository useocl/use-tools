package dev.usemcp.lsp;

import java.util.List;

import dev.usemcp.lsp.Mdl.Member;
import dev.usemcp.lsp.Mdl.Ty;
import dev.usemcp.lsp.Occurrences.Access;

/**
 * Postfix navigation: {@code .member}, {@code ->operation}, {@code @pre},
 * argument lists and iterator bindings. A member is reported only when the
 * receiver's class is known and the name denotes exactly one declaration.
 */
abstract class OclNav extends OclTypes {

    OclNav(List<Tok> toks, Mdl m, Occurrences out) {
        super(toks, m, out);
    }

    Ty postfix(Ty ty) {
        while (true) {
            Tok c = cur();
            if (c == null) {
                return ty;
            }
            Tok n = peek(1);
            if (c.is(".") && n != null && word(n) && !STOP.contains(n.text())) {
                p += 2;
                ty = member(ty, n);
            } else if (c.is("->") && n != null) {
                p += 2;
                ty = arrow(ty, n);
            } else if (c.is("@") && n != null && n.is("pre")) {
                p += 2;
            } else {
                return ty;
            }
        }
    }

    private Ty member(Ty recv, Tok n) {
        String name = n.text();
        boolean call = isTok("(");
        if (TYPE_ARG_OPS.contains(name)) {
            out.other(n);
            return typeArg(name);
        }
        if (recv.unknown()) {
            if (call) {
                args(name, recv, false);
            }
            return Ty.UNKNOWN;
        }
        Member mem = recv.cls() == null ? null : m.member(recv.cls(), name);
        if (mem == null) {
            if (DOT_BUILTINS.contains(name)) {
                out.other(n); // a built-in; any other name stays unresolved
            }
            if (call) {
                args(name, recv, false);
            }
            return Ty.OTHER;
        }
        if (mem.sym() != null) {
            out.ref(mem.sym(), n, Access.READ);
            lastMember = n;
        }
        if (call) {
            args(name, mem.ty(), false);
        }
        return mem.ty();
    }

    private Ty arrow(Ty recv, Tok n) {
        String name = n.text();
        out.other(n);
        if (TYPE_ARG_OPS.contains(name)) {
            Ty ty = typeArg(name);
            return name.startsWith("select") ? ty : Ty.OTHER;
        }
        if (!isTok("(")) {
            return Ty.OTHER;
        }
        Ty body = args(name, recv, true);
        if (KEEP_ELEMENT.contains(name)) {
            return recv;
        }
        if (name.equals("collect") || name.equals("collectNested") || name.equals("closure")) {
            return body;
        }
        return name.equals("iterate") ? Ty.UNKNOWN : Ty.OTHER;
    }

    Ty typeArg(String name) {
        Ty ty = Ty.OTHER;
        if (isTok("(")) {
            p++;
            ty = type();
            if (isTok(")")) {
                p++;
            }
        }
        return name.equals("oclAsType") || name.startsWith("select") ? ty : Ty.OTHER;
    }

    /** The argument list at {@code (}; returns the type of the last (body) expression. */
    Ty args(String op, Ty recv, boolean arrow) {
        p++;
        Env saved = env;
        boolean savedImplicit = implicitSelf;
        Ty last = Ty.OTHER;
        if (arrow && ITERATORS.contains(op)) {
            push();
            if (!bindIterators(recv)) {
                implicitSelf = false;
            }
            last = expr();
        } else if (!isTok(")")) {
            last = expr();
            while (isTok(",")) {
                p++;
                last = expr();
            }
        }
        if (isTok(")")) {
            p++;
        }
        env = saved;
        implicitSelf = savedImplicit;
        return last;
    }

    /** Bind {@code x [: T] {, y} [; acc : U = e] |} if a bar follows at this level. */
    private boolean bindIterators(Ty recv) {
        int depth = 0;
        boolean bar = false;
        for (int q = p; q < t.size(); q++) {
            String s = t.get(q).text();
            if (s.equals("(")) {
                depth++;
            } else if (s.equals(")")) {
                if (--depth < 0) {
                    break;
                }
            } else if (s.equals("|") && depth == 0) {
                bar = true;
                break;
            }
        }
        if (!bar) {
            return false;
        }
        boolean acc = false;
        boolean expectVar = true;
        while (cur() != null && !isTok("|")) {
            Tok v = cur();
            if (v.ident() && expectVar) {
                out.other(v);
                p++;
                Ty vt = acc ? Ty.UNKNOWN : (recv.unknown() ? Ty.UNKNOWN : recv);
                if (isTok(":")) {
                    p++;
                    vt = type();
                }
                if (isTok("=")) {
                    p++;
                    expr();
                }
                env.vars.put(v.text(), vt);
                expectVar = false;
            } else {
                // `,` and `;` separate binders; anything else is not binder syntax and is
                // skipped unclassified (so a rename that needs it is refused).
                acc |= v.is(";");
                expectVar |= v.is(",") || v.is(";");
                p++;
            }
        }
        if (isTok("|")) {
            p++;
        }
        return true;
    }
}
