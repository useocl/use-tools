package dev.usemcp.lsp;

import java.util.ArrayList;
import java.util.List;

import dev.usemcp.lsp.Mdl.Ty;
import dev.usemcp.lsp.Occurrences.Access;
import dev.usemcp.lsp.Occurrences.Kind;
import dev.usemcp.lsp.Occurrences.Sym;

/**
 * Scans a {@code .soil} script against the model it is attached to. A small
 * lexer (the script grammar has no ANTLR parse in this server) feeds the same
 * {@link OclScan} the model uses; statements are cut at the lines the host's own
 * splitter reports. Objects are typed from {@code new}, {@code create} and
 * {@code v := new} so {@code obj.attr := v} (a Write), operation calls, role
 * navigation and class names resolve; an object this walker cannot type leaves its
 * members unresolved.
 */
final class SoilScan {

    private final Mdl m;
    private final Occurrences out;
    private final OclScan.Env root = new OclScan.Env(null);
    private OclScan.Env env = root;
    private final List<OclScan.Env> stack = new ArrayList<>();

    private SoilScan(Mdl m, Occurrences out) {
        this.m = m;
        this.out = out;
    }

    /**
     * Scan the statements of a {@code begin ... end} operation body (the tokens
     * strictly between the keywords) into {@code out}, with {@code vars} (self and
     * the parameters) as the body's variables. Never throws; a body it cannot
     * follow leaves its names unresolved.
     */
    static void scanBody(List<Tok> body, Mdl m, Occurrences out, java.util.Map<String, Ty> vars) {
        if (m == null || body.isEmpty()) {
            return;
        }
        SoilScan s = new SoilScan(m, out);
        s.root.vars.putAll(vars);
        try {
            s.run(body);
        } catch (RuntimeException e) {
            // the rest of the body stays unresolved
        }
    }

    /** Scan {@code text} against model {@code m}; never throws. */
    static Occurrences scan(String text, Mdl m) {
        List<Tok> toks = lex(text);
        if (m == null || toks.isEmpty()) {
            return new Occurrences().finish(toks);
        }
        SoilScan s = new SoilScan(m, new Occurrences());
        try {
            s.run(toks);
        } catch (RuntimeException e) {
            return new Occurrences().finish(toks);
        }
        return s.out.finish(toks);
    }

    private void run(List<Tok> toks) {
        int i = 0;
        while (i < toks.size()) {
            int from = i;
            int depth = 0;
            int line = toks.get(i).line();
            while (i < toks.size() && (toks.get(i).line() == line || depth > 0)) {
                String t = toks.get(i).text();
                depth += t.equals("(") || t.equals("{") || t.equals("[") ? 1 : 0;
                depth -= t.equals(")") || t.equals("}") || t.equals("]") ? 1 : 0;
                line = toks.get(i).line();
                i++;
            }
            sequence(toks.subList(from, i));
        }
    }

    /** Statements separated by {@code ;} at bracket depth 0 (one-line blocks use them). */
    private void sequence(List<Tok> ts) {
        int depth = 0;
        int from = 0;
        for (int i = 0; i <= ts.size(); i++) {
            String s = i < ts.size() ? ts.get(i).text() : ";";
            if (s.equals("(") || s.equals("{") || s.equals("[")) {
                depth++;
            } else if (s.equals(")") || s.equals("}") || s.equals("]")) {
                depth--;
            } else if (s.equals(";") && depth <= 0) {
                if (i > from) {
                    statement(ts.subList(from, i));
                }
                from = i + 1;
            }
        }
    }

    private OclScan walker(List<Tok> ts) {
        OclScan o = new OclScan(ts, m, out);
        o.env = env;
        return o;
    }

    private void statement(List<Tok> ts) {
        int skip = 0;
        while (skip < ts.size() && (ts.get(skip).is("!") || ts.get(skip).is("?"))) {
            skip++;
        }
        List<Tok> st = ts.subList(skip, ts.size());
        if (st.isEmpty()) {
            return;
        }
        OclScan o = walker(st);
        Tok first = st.get(0);
        switch (first.text()) {
            case "new" -> newObject(o, null);
            case "create" -> create(o);
            case "insert" -> link(o, "into");
            case "delete" -> link(o, "from");
            case "destroy", "opexit", "check" -> {
                out.other(first);
                o.pos(1);
                if (st.size() > 1) {
                    o.expr();
                }
            }
            case "set" -> {
                out.other(first);
                o.pos(1);
                assignment(o);
            }
            case "openter" -> openter(o);
            case "for", "if", "while" -> block(o, first);
            case "end" -> {
                out.other(first);
                if (!stack.isEmpty()) {
                    env = stack.remove(stack.size() - 1);
                }
            }
            case "else" -> {
                out.other(first);
                sequence(st.subList(1, st.size()));
            }
            default -> {
                if (first.ident() && st.size() > 1 && st.get(1).is(":=")) {
                    varAssign(o, first);
                } else {
                    assignment(o);
                }
            }
        }
    }

    /** {@code target [:= expr]}; the target's last member is a Write when assigned. */
    private void assignment(OclScan o) {
        o.expr();
        if (o.isTok(":=")) {
            out.markWrite(o.lastMember());
            o.pos(o.pos() + 1);
            o.expr();
        }
    }

    private void varAssign(OclScan o, Tok v) {
        out.other(v);
        o.pos(2);
        Ty ty;
        if (o.isTok("new")) {
            ty = newObject(o, v.text());
        } else {
            ty = o.expr();
        }
        root.vars.put(v.text(), ty);
    }

    /** {@code new Class('name')} at the walker's position; returns the object's type. */
    private Ty newObject(OclScan o, String var) {
        out.other(o.cur());
        o.pos(o.pos() + 1);
        Tok c = o.cur();
        Ty ty = Ty.UNKNOWN;
        if (c != null && c.ident()) {
            ModelIndex.Cls k = m.cls(c.text());
            if (k != null) {
                out.ref(new Sym(Kind.CLASS, null, c.text()), c, Access.READ);
                ty = Ty.of(k);
            }
            o.pos(o.pos() + 1);
        }
        if (o.isTok("(")) {
            o.pos(o.pos() + 1);
            Tok s = o.cur();
            if (s != null && s.text().length() >= 2 && s.text().startsWith("'")) {
                root.vars.put(s.text().substring(1, s.text().length() - 1), ty);
                o.pos(o.pos() + 1);
            }
            if (o.isTok(")")) {
                o.pos(o.pos() + 1);
            }
        }
        if (var != null) {
            root.vars.put(var, ty);
        }
        return ty;
    }

    private void create(OclScan o) {
        out.other(o.cur());
        o.pos(1);
        List<Tok> names = new ArrayList<>();
        while (o.cur() != null && !o.isTok(":")) {
            if (o.cur().ident()) {
                names.add(o.cur());
                out.other(o.cur());
            }
            o.pos(o.pos() + 1);
        }
        o.pos(o.pos() + 1);
        Ty ty = o.type();
        for (Tok n : names) {
            root.vars.put(n.text(), ty);
        }
        if (o.isTok("between")) {
            out.other(o.cur());
            o.pos(o.pos() + 1);
            objects(o);
        }
    }

    private void objects(OclScan o) {
        if (o.isTok("(")) {
            o.pos(o.pos() + 1);
            while (o.cur() != null && !o.isTok(")")) {
                int before = o.pos();
                if (o.cur().ident()) {
                    o.expr();
                }
                if (o.pos() == before) {
                    o.pos(before + 1);
                }
            }
            o.pos(o.pos() + 1);
        }
    }

    /** {@code insert (a, b) into Assoc} and {@code delete (a, b) from Assoc}. */
    private void link(OclScan o, String word) {
        out.other(o.cur());
        o.pos(1);
        objects(o);
        if (o.isTok(word)) {
            out.other(o.cur());
            o.pos(o.pos() + 1);
        }
        Tok a = o.cur();
        if (a != null && a.ident()) {
            for (ModelIndex.Assoc as : m.ix.associations()) {
                if (as.name().text().equals(a.text())) {
                    out.ref(new Sym(Kind.ASSOC, null, a.text()), a, Access.READ);
                    break;
                }
            }
        }
    }

    private void openter(OclScan o) {
        out.other(o.cur());
        o.pos(1);
        Tok obj = o.cur();
        Ty ty = obj == null ? Ty.UNKNOWN : env.find(obj.text()) == null ? Ty.UNKNOWN
                : env.find(obj.text());
        if (obj != null && env.find(obj.text()) != null) {
            out.other(obj);
        }
        o.pos(o.pos() + 1);
        Tok op = o.cur();
        if (op != null && op.ident() && ty.cls() != null) {
            Mdl.Member mem = m.member(ty.cls(), op.text());
            if (mem != null && mem.sym() != null) {
                out.ref(mem.sym(), op, Access.READ);
            }
            o.pos(o.pos() + 1);
            o.expr();
        }
    }

    private void block(OclScan o, Tok first) {
        out.other(first);
        o.pos(1);
        stack.add(env);
        env = new OclScan.Env(env);
        o.env = env;
        if (first.is("for")) {
            Tok v = o.cur();
            Ty elem = Ty.UNKNOWN;
            if (v != null && v.ident()) {
                out.other(v);
                o.pos(o.pos() + 1);
                Ty declared = null;
                if (o.isTok(":")) {
                    o.pos(o.pos() + 1);
                    declared = o.type();
                }
                if (o.isTok("in")) {
                    out.other(o.cur());
                    o.pos(o.pos() + 1);
                }
                Ty coll = o.expr();
                elem = declared != null ? declared : coll;
                env.vars.put(v.text(), elem);
            }
        } else {
            o.expr();
        }
        if (o.cur() != null && (o.cur().is("do") || o.cur().is("then"))) {
            out.other(o.cur());
            sequence(o.rest(1));
        }
    }

    // ---- lexer ---------------------------------------------------------------------

    private static final String[] TWO = {":=", "->", "::", "<>", "<=", ">=", ".."};

    /** Tokens of a script: identifiers, numbers, strings and punctuation; comments dropped. */
    static List<Tok> lex(String text) {
        List<Tok> out = new ArrayList<>();
        int line = 1;
        int lineStart = 0;
        int i = 0;
        int n = text == null ? 0 : text.length();
        while (i < n) {
            char c = text.charAt(i);
            if (c == '\n') {
                line++;
                i++;
                lineStart = i;
            } else if (Character.isWhitespace(c)) {
                i++;
            } else if (c == '-' && i + 1 < n && text.charAt(i + 1) == '-') {
                while (i < n && text.charAt(i) != '\n') {
                    i++;
                }
            } else if (c == '/' && i + 1 < n && text.charAt(i + 1) == '*') {
                int end = text.indexOf("*/", i + 2);
                int stop = end < 0 ? n : end + 2;
                while (i < stop) {
                    if (text.charAt(i) == '\n') {
                        line++;
                        lineStart = i + 1;
                    }
                    i++;
                }
            } else if (c == '\'') {
                int j = i + 1;
                while (j < n && text.charAt(j) != '\'' && text.charAt(j) != '\n') {
                    j += text.charAt(j) == '\\' ? 2 : 1;
                }
                j = Math.min(n, j + 1);
                out.add(new Tok(text.substring(i, j), line, i - lineStart, false));
                i = j;
            } else if (Character.isLetter(c) || c == '_') {
                int j = i + 1;
                while (j < n && (Character.isLetterOrDigit(text.charAt(j)) || text.charAt(j) == '_')) {
                    j++;
                }
                out.add(new Tok(text.substring(i, j), line, i - lineStart, true));
                i = j;
            } else if (Character.isDigit(c)) {
                int j = i + 1;
                while (j < n && Character.isDigit(text.charAt(j))) {
                    j++;
                }
                if (j + 1 < n && text.charAt(j) == '.' && Character.isDigit(text.charAt(j + 1))) {
                    j++;
                    while (j < n && Character.isDigit(text.charAt(j))) {
                        j++;
                    }
                }
                out.add(new Tok(text.substring(i, j), line, i - lineStart, false));
                i = j;
            } else {
                String two = i + 1 < n ? text.substring(i, i + 2) : "";
                String tok = String.valueOf(c);
                for (String t : TWO) {
                    if (t.equals(two)) {
                        tok = t;
                    }
                }
                out.add(new Tok(tok, line, i - lineStart, false));
                i += tok.length();
            }
        }
        return out;
    }
}
