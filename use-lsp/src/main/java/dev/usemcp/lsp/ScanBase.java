package dev.usemcp.lsp;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import dev.usemcp.lsp.Mdl.Ty;
import dev.usemcp.lsp.Occurrences.Access;
import dev.usemcp.lsp.Occurrences.Kind;
import dev.usemcp.lsp.Occurrences.Sym;

/**
 * The token cursor and the constraint sections of {@link ModelScan}: expression
 * bodies of invariants, {@code pre}/{@code post} clauses and the top-level
 * {@code context} forms, which hand their tokens to {@link OclScan}.
 */
abstract class ScanBase {

    final ModelIndex ix;
    final Mdl m;
    final List<Tok> toks;
    final Occurrences out = new Occurrences();
    final OclScan ocl;
    private final Map<Long, Tok> byPos = new HashMap<>();
    int p;

    ScanBase(ModelIndex ix, Mdl m) {
        this.ix = ix;
        this.m = m;
        this.toks = ix.tokens();
        this.ocl = new OclScan(toks, m, out);
        for (Tok t : toks) {
            byPos.put(key(t.line(), t.col()), t);
        }
    }

    private static long key(int line, int col) {
        return ((long) line << 20) | col;
    }

    Tok cur() {
        return p < toks.size() ? toks.get(p) : null;
    }

    Tok peek(int k) {
        return p + k < toks.size() ? toks.get(p + k) : null;
    }

    boolean at(String s) {
        Tok c = cur();
        return c != null && c.is(s);
    }

    Tok tokOf(ModelIndex.Name n) {
        return n == null ? null : byPos.get(key(n.line(), n.col()));
    }

    /** Index of the token that ends at the given span end, or -1. */
    int endIndex(ModelIndex.Span s) {
        if (s == null) {
            return -1;
        }
        for (int i = 0; i < toks.size(); i++) {
            Tok t = toks.get(i);
            if (t.line() == s.endLine() && t.endCol() == s.endCol()) {
                return i;
            }
        }
        return -1;
    }

    Ty type() {
        ocl.pos(p);
        Ty r = ocl.type();
        p = ocl.pos();
        return r;
    }

    Ty expr() {
        ocl.pos(p);
        Ty r = ocl.expr();
        p = ocl.pos();
        return r;
    }

    Ty expr(ModelIndex.Cls c) {
        expressionFor(c);
        return expr();
    }

    OclScan expressionFor(ModelIndex.Cls c) {
        ocl.env = new OclScan.Env(null);
        ocl.env.vars.put("self", Ty.of(c));
        ocl.self = c;
        return ocl;
    }

    /** {@code pre|post [name] : expr} clauses in the current scope of {@link #ocl}. */
    void prePost(Ty result) {
        while (at("pre") || at("post")) {
            boolean post = at("post");
            p++;
            if (cur() != null && cur().ident() && peek(1) != null && peek(1).is(":")) {
                out.other(cur());
                p++;
            }
            if (at(":")) {
                p++;
            }
            ocl.push();
            if (post) {
                ocl.env.vars.put("result", result);
            }
            int before = p;
            expr();
            ocl.pop();
            if (p == before) {
                p++;
            }
        }
    }

    void classInvariants(ModelIndex.Cls c) {
        while (at("inv") || at("existential")) {
            p++;
            if (at("inv")) {
                p++;
            }
            invariantBody(c, c.name().text());
        }
    }

    void invariantBody(ModelIndex.Cls c, String owner) {
        Tok kw = p > 0 ? toks.get(p - 1) : null;
        if (cur() != null && cur().ident() && peek(1) != null && peek(1).is(":")) {
            Sym inv = new Sym(Kind.INV, owner, cur().text());
            out.ref(inv, cur(), Access.DECL);
            out.scope(inv, cur());
            p++;
        } else if (kw != null) {
            out.scope(new Sym(Kind.INV, owner, "inv@" + kw.line() + ":" + kw.col()), kw);
        }
        if (at(":")) {
            p++;
        }
        int before = p;
        expr(c);
        out.scope(null, null);
        if (p == before) {
            p++;
        }
    }

    // ---- top-level constraints -------------------------------------------------------

    void contexts() {
        while (at("context")) {
            p++;
            if (cur() != null && peek(1) != null && peek(1).is(":") && cur().ident()) {
                out.other(cur()); // an explicit self variable name: context x : C
                p += 2;
            }
            Tok ct = cur();
            if (ct == null || !ct.ident()) {
                return;
            }
            ModelIndex.Cls c = m.cls(ct.text());
            if (c != null) {
                out.ref(new Sym(Kind.CLASS, null, ct.text()), ct, Access.READ);
            }
            p++;
            if (c == null) {
                return;
            }
            if (at("::")) {
                p++;
                operationContext(c);
            }
            while (at("inv") || at("existential")) {
                p++;
                if (at("inv")) {
                    p++;
                }
                invariantBody(c, c.name().text());
            }
        }
    }

    void operationContext(ModelIndex.Cls c) {
        Tok opTok = cur();
        if (opTok == null) {
            return;
        }
        p++;
        ModelIndex.Op op = m.h.operation(c, opTok.text());
        if (op != null) {
            out.ref(new Sym(Kind.OP, op.className(), opTok.text()), opTok, Access.READ);
            out.scope(new Sym(Kind.OP, op.className(), opTok.text()), null);
        }
        expressionFor(c);
        if (at("(")) {
            p++;
            while (cur() != null && !at(")")) {
                int before = p;
                if (cur().ident()) {
                    Tok prm = cur();
                    out.other(prm);
                    p++;
                    Ty pt = Ty.OTHER;
                    if (at(":")) {
                        p++;
                        pt = type();
                    }
                    ocl.env.vars.put(prm.text(), pt);
                }
                if (at(",")) {
                    p++;
                }
                if (p == before) {
                    p++;
                }
            }
            p++;
        }
        Ty result = Ty.OTHER;
        if (at(":")) {
            p++;
            result = type();
        }
        prePost(result);
        out.scope(null, null);
    }
}
