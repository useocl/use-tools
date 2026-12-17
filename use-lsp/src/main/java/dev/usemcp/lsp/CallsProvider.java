package dev.usemcp.lsp;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.eclipse.lsp4j.CallHierarchyIncomingCall;
import org.eclipse.lsp4j.CallHierarchyItem;
import org.eclipse.lsp4j.CallHierarchyOutgoingCall;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.SymbolKind;

import dev.usemcp.lsp.Occurrences.Kind;
import dev.usemcp.lsp.Occurrences.Occ;
import dev.usemcp.lsp.Occurrences.Sym;

/**
 * {@code textDocument/prepareCallHierarchy}, {@code callHierarchy/incomingCalls} and
 * {@code callHierarchy/outgoingCalls} over a {@link RefsWorld}. It only reads what the
 * N2 scanners already resolved: a call is an occurrence of an operation symbol,
 * resolved by the receiver's class and its ancestors (never by name alone), followed by
 * {@code (} and reached through {@code .} or as an implicit-self name. An unresolved
 * call is not in the graph.
 *
 * <p>A call is attributed to the construct that encloses it: an operation (its query
 * body, {@code begin ... end} body, preconditions and postconditions, whether written
 * in the class or in a {@code context C::op} block), an invariant, or an attribute's
 * derive/init expression. In a script the caller is the script file. Resolution is
 * static: a call on a {@code Dog} that overrides {@code feed} is a call of
 * {@code Dog::feed}; a call on an {@code Animal} is a call of {@code Animal::feed}.
 */
final class CallsProvider {

    private CallsProvider() {
    }

    /** One call site: where, which operation, and the enclosing construct ({@code caller} null in a script). */
    record Call(String uri, Tok tok, Sym callee, Sym caller) {
    }

    // ---- the call sites ----------------------------------------------------------

    static List<Call> calls(RefsWorld w) {
        List<Call> out = new ArrayList<>();
        if (w == null || w.ix == null) {
            return out;
        }
        collect(w.modelUri, w.model, w.ix.tokens(), true, out);
        if (w.model.bodies() != null) {
            collect(w.modelUri, w.model.bodies(), w.ix.tokens(), true, out);
        }
        for (RefsWorld.Script s : w.scripts.values()) {
            collect(s.uri(), s.occ(), SoilScan.lex(s.text()), false, out);
        }
        return out;
    }

    private static void collect(String uri, Occurrences occ, List<Tok> toks, boolean model,
                                List<Call> out) {
        Map<Tok, Integer> index = new HashMap<>();
        for (int i = 0; i < toks.size(); i++) {
            index.putIfAbsent(toks.get(i), i);
        }
        for (Occ o : occ.occs()) {
            if (o.sym().kind() != Kind.OP || o.access() != Occurrences.Access.READ) {
                continue;
            }
            Integer i = index.get(o.tok());
            if (i == null || i + 1 >= toks.size() || !toks.get(i + 1).is("(")) {
                continue;
            }
            Tok prev = i > 0 ? toks.get(i - 1) : null;
            boolean dotted = prev != null && prev.is(".");
            if (!dotted && !(model && occ.isBare(o.tok()))) {
                continue; // `context C::op(`, `openter obj op(`: not a call
            }
            Sym caller = model ? occ.scopeOf(o.tok()) : null;
            if (model && caller == null) {
                continue;
            }
            out.add(new Call(uri, o.tok(), o.sym(), caller));
        }
    }

    // ---- items --------------------------------------------------------------------

    private static final String SEP = "\t";

    private static String key(Sym s) {
        return "SYM" + SEP + s.kind() + SEP + (s.owner() == null ? "" : s.owner()) + SEP + s.name();
    }

    /** The item's {@code data} as the string we put there (over the wire it is a Gson primitive), or null. */
    private static String dataOf(CallHierarchyItem it) {
        Object d = it == null ? null : it.getData();
        if (d instanceof com.google.gson.JsonPrimitive jp && jp.isString()) {
            return jp.getAsString();
        }
        return d instanceof String str ? str : null;
    }

    private static Sym symOf(String data) {
        String[] f = data == null ? new String[0] : data.split(SEP, -1);
        if (f.length != 4 || !f[0].equals("SYM")) {
            return null;
        }
        try {
            return new Sym(Kind.valueOf(f[1]), f[2].isEmpty() ? null : f[2], f[3]);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static Range range(Tok t) {
        return new Range(new Position(t.line() - 1, t.col()), new Position(t.line() - 1, t.endCol()));
    }

    private static CallHierarchyItem item(RefsWorld w, Sym s) {
        Tok at = s.kind() == Kind.OP ? w.model.decls().get(s) : w.model.scopeTok(s);
        if (at == null) {
            return null;
        }
        Range sel = range(at);
        Range whole = sel;
        SymbolKind kind = s.kind() == Kind.OP ? SymbolKind.Method
                : s.kind() == Kind.INV ? SymbolKind.Property : SymbolKind.Field;
        String detail = s.owner();
        String name = s.name();
        if (s.kind() == Kind.OP) {
            for (ModelIndex.Cls c : w.ix.classes()) {
                for (ModelIndex.Op op : c.operations()) {
                    if (c.name().text().equals(s.owner()) && op.name().text().equals(s.name())) {
                        detail = c.name().text() + "::" + op.signature();
                        if (op.span() != null) {
                            whole = new Range(new Position(op.span().startLine() - 1, op.span().startCol()),
                                    new Position(op.span().endLine() - 1, op.span().endCol()));
                        }
                    }
                }
            }
        } else if (s.kind() == Kind.INV) {
            name = name.startsWith("inv@") ? "inv (unnamed)" : "inv " + name;
        }
        CallHierarchyItem it = new CallHierarchyItem(name, kind, w.modelUri, whole, sel);
        it.setDetail(detail);
        it.setData(key(s));
        return it;
    }

    private static CallHierarchyItem fileItem(RefsWorld w, String uri) {
        String text = w.textFor(uri);
        if (text == null) {
            return null;
        }
        int lines = 0;
        int last = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                lines++;
                last = i + 1;
            }
        }
        Range whole = new Range(new Position(0, 0), new Position(lines, text.length() - last));
        CallHierarchyItem it = new CallHierarchyItem(uri.substring(uri.lastIndexOf('/') + 1),
                SymbolKind.File, uri, whole, new Range(new Position(0, 0), new Position(0, 0)));
        it.setDetail("script");
        it.setData("FILE" + SEP + uri);
        return it;
    }

    // ---- requests -----------------------------------------------------------------

    /** The operation under the cursor (declaration, call, or {@code context C::op}), else nothing. */
    static List<CallHierarchyItem> prepare(RefsWorld w, String uri, Position pos) {
        List<CallHierarchyItem> out = new ArrayList<>();
        Occ at = RefsProvider.symbolAt(w, uri, pos);
        if (at != null && at.sym().kind() == Kind.OP) {
            CallHierarchyItem it = item(w, at.sym());
            if (it != null) {
                out.add(it);
            }
        }
        return out;
    }

    static List<CallHierarchyIncomingCall> incoming(RefsWorld w, CallHierarchyItem target) {
        List<CallHierarchyIncomingCall> out = new ArrayList<>();
        Sym s = symOf(dataOf(target));
        if (w == null || s == null || s.kind() != Kind.OP) {
            return out;
        }
        Map<String, CallHierarchyIncomingCall> by = new LinkedHashMap<>();
        for (Call c : calls(w)) {
            if (!c.callee().equals(s)) {
                continue;
            }
            String k = c.caller() == null ? "FILE" + SEP + c.uri() : key(c.caller());
            CallHierarchyIncomingCall in = by.get(k);
            if (in == null) {
                CallHierarchyItem from = c.caller() == null ? fileItem(w, c.uri()) : item(w, c.caller());
                if (from == null) {
                    continue;
                }
                in = new CallHierarchyIncomingCall(from, new ArrayList<>());
                by.put(k, in);
            }
            in.getFromRanges().add(range(c.tok()));
        }
        out.addAll(by.values());
        return out;
    }

    static List<CallHierarchyOutgoingCall> outgoing(RefsWorld w, CallHierarchyItem source) {
        List<CallHierarchyOutgoingCall> out = new ArrayList<>();
        String d = dataOf(source);
        if (w == null || source == null || d == null) {
            return out;
        }
        Sym s = symOf(d);
        boolean file = d.startsWith("FILE" + SEP);
        if (s == null && !file) {
            return out;
        }
        Map<Sym, CallHierarchyOutgoingCall> by = new LinkedHashMap<>();
        for (Call c : calls(w)) {
            boolean mine = file ? c.caller() == null && c.uri().equals(source.getUri())
                    : s.equals(c.caller());
            if (!mine) {
                continue;
            }
            CallHierarchyOutgoingCall o = by.get(c.callee());
            if (o == null) {
                CallHierarchyItem to = item(w, c.callee());
                if (to == null) {
                    continue;
                }
                o = new CallHierarchyOutgoingCall(to, new ArrayList<>());
                by.put(c.callee(), o);
            }
            o.getFromRanges().add(range(c.tok()));
        }
        out.addAll(by.values());
        return out;
    }
}
