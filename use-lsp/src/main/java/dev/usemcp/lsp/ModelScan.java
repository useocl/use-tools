package dev.usemcp.lsp;

import dev.usemcp.lsp.Mdl.Ty;
import dev.usemcp.lsp.Occurrences.Access;
import dev.usemcp.lsp.Occurrences.Kind;
import dev.usemcp.lsp.Occurrences.Sym;

/**
 * Walks the token stream of a {@code .use} model (from {@link ModelIndex}, the one
 * place that parses) section by section and reports every declaration and every
 * use it can pin to one declaration. Declaration positions and extents come from
 * the index's own spans; expression bodies go through {@link OclScan}. A construct
 * this walker does not understand ({@code associationclass}, state machines,
 * {@code begin ... end} bodies (scanned into {@link Occurrences#bodies()} only), {@code dataType}) is skipped, which leaves its
 * identifiers unresolved: a rename that would have to touch such a name is refused.
 */
final class ModelScan extends ScanBase {

    /** Resolved names inside {@code begin ... end} bodies; only the call hierarchy reads them. */
    private final Occurrences bodies = new Occurrences();

    private ModelScan(ModelIndex ix, Mdl m) {
        super(ix, m);
    }

    static Occurrences scan(ModelIndex ix) {
        return scan(ix, new Mdl(ix));
    }

    static Occurrences scan(ModelIndex ix, Mdl m) {
        if (ix == null || !ix.isGood() || ix.tokens().isEmpty()) {
            return new Occurrences();
        }
        ModelScan s = new ModelScan(ix, m);
        try {
            s.run();
        } catch (RuntimeException e) {
            return new Occurrences().finish(ix.tokens()); // fail safe: nothing resolved
        }
        s.out.setBodies(s.bodies);
        return s.out.finish(s.toks);
    }

    private void run() {
        while (p < toks.size()) {
            Tok c = cur();
            switch (c.text()) {
                case "model":
                    p++;
                    out.other(cur());
                    p++;
                    break;
                case "enum":
                    enumDecl();
                    break;
                case "class":
                    classDecl();
                    break;
                case "association", "composition", "aggregation":
                    assocDecl();
                    break;
                case "constraints":
                    p++;
                    contexts();
                    break;
                case "associationclass", "dataType", "signal":
                    p++;
                    break;
                default:
                    if (c.is("abstract")) {
                        out.other(c);
                    }
                    p++;
            }
        }
    }

    // ---- declarations --------------------------------------------------------------

    private void enumDecl() {
        Tok nameTok = peek(1);
        for (ModelIndex.Enum e : ix.enums()) {
            if (nameTok != null && tokOf(e.name()) == nameTok) {
                String en = e.name().text();
                out.ref(new Sym(Kind.ENUM, null, en), nameTok, Access.DECL);
                for (ModelIndex.Name l : e.literals()) {
                    out.ref(new Sym(Kind.LITERAL, en, l.text()), tokOf(l), Access.DECL);
                }
            }
        }
        while (cur() != null && !at("}")) {
            p++;
        }
        p++;
    }

    private ModelIndex.Cls classAt(Tok nameTok) {
        for (ModelIndex.Cls c : ix.classes()) {
            if (nameTok != null && tokOf(c.name()) == nameTok) {
                return c;
            }
        }
        return null;
    }

    private void classDecl() {
        Tok nameTok = peek(1);
        ModelIndex.Cls c = classAt(nameTok);
        out.other(cur());
        p += 2;
        if (c == null) {
            return;
        }
        String cn = c.name().text();
        if (m.cls(cn) != null) {
            out.ref(new Sym(Kind.CLASS, null, cn), nameTok, Access.DECL);
        }
        if (at("<")) {
            p++;
            while (cur() != null && cur().ident()) {
                if (m.cls(cur().text()) != null) {
                    out.ref(new Sym(Kind.CLASS, null, cur().text()), cur(), Access.READ);
                }
                p++;
                if (at(",")) {
                    p++;
                }
            }
        }
        int end = endIndex(c.span());
        if (end < 0) {
            return;
        }
        while (p < end) {
            String k = cur().text();
            p++;
            switch (k) {
                case "attributes" -> attributes(c);
                case "operations" -> operations(c, end);
                case "constraints" -> classInvariants(c);
                case "statemachines" -> {
                    p = end;
                }
                default -> { }
            }
        }
        p = end + 1;
    }

    private void attributes(ModelIndex.Cls c) {
        while (cur() != null && cur().ident() && peek(1) != null && peek(1).is(":")) {
            Tok a = cur();
            Sym asym = new Sym(Kind.ATTR, c.name().text(), a.text());
            out.ref(asym, a, Access.DECL);
            out.scope(asym, a);
            p += 2;
            type();
            while (true) {
                if (at("derived")) {
                    out.other(cur());
                    p++;
                } else if (at("init") || at("derive")) {
                    p++;
                    if (at(":")) {
                        p++;
                    }
                    expr(c);
                } else if (at("=")) {
                    p++;
                    expr(c);
                } else {
                    break;
                }
            }
            out.scope(null, null);
        }
    }

    private void operations(ModelIndex.Cls c, int classEnd) {
        while (cur() != null && p < classEnd && cur().ident() && peek(1) != null
                && peek(1).is("(")) {
            Tok nameTok = cur();
            ModelIndex.Op op = null;
            for (ModelIndex.Op o : c.operations()) {
                if (tokOf(o.name()) == nameTok) {
                    op = o;
                }
            }
            boolean known = op != null && m.h.operation(c, op.name().text()) != null;
            if (known) {
                out.ref(new Sym(Kind.OP, c.name().text(), nameTok.text()), nameTok, Access.DECL);
                out.scope(new Sym(Kind.OP, c.name().text(), nameTok.text()), nameTok);
            }
            p += 2;
            expressionFor(c);
            Ty result = Ty.OTHER;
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
            if (at(":")) {
                p++;
                result = type();
            }
            if (at("=")) {
                p++;
                expr();
            } else if (at("begin")) {
                int bodyEnd = op == null ? -1 : endIndex(op.span());
                if (bodyEnd > p && known) {
                    // Kept apart from `out`: rename and references still treat a body as opaque (N2).
                    bodies.scope(new Sym(Kind.OP, c.name().text(), nameTok.text()), nameTok);
                    SoilScan.scanBody(toks.subList(p + 1, bodyEnd), m, bodies, ocl.env.vars);
                }
                p = bodyEnd < 0 ? classEnd : bodyEnd + 1;
            }
            prePost(result);
            out.scope(null, null);
        }
    }

    private void assocDecl() {
        Tok nameTok = peek(1);
        for (ModelIndex.Assoc a : ix.associations()) {
            if (nameTok == null || tokOf(a.name()) != nameTok) {
                continue;
            }
            out.other(cur());
            out.ref(new Sym(Kind.ASSOC, null, a.name().text()), nameTok, Access.DECL);
            for (ModelIndex.AssocEnd e : a.ends()) {
                Tok ct = tokOf(e.className());
                if (m.cls(e.className().text()) != null) {
                    out.ref(new Sym(Kind.CLASS, null, e.className().text()), ct, Access.READ);
                }
                if (e.roleName() != null) {
                    out.ref(Mdl.roleSym(a, e), tokOf(e.roleName()), Access.DECL);
                }
            }
            int end = endIndex(a.span());
            for (int i = p; end > 0 && i < end; i++) {
                Tok k = toks.get(i);
                if ((k.is("between") || k.is("role")) && i + 1 < toks.size()
                        && (k.is("between") || toks.get(i + 1).ident())) {
                    out.other(k);
                }
            }
            p = end < 0 ? p + 2 : end + 1;
            return;
        }
        p++;
    }
}
