package dev.usemcp.lsp;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.CompletionItemKind;
import org.eclipse.lsp4j.InsertTextFormat;
import org.eclipse.lsp4j.Position;

/**
 * Computes {@code textDocument/completion} items for {@code .use} models and
 * {@code .soil} scripts from the <b>last good</b> {@link ModelSnapshot} (task
 * L4). Pure logic: no threading, no I/O, no execution &mdash; given the text,
 * the cursor and a snapshot it returns the items; the document service owns the
 * worker pool, cancellation and the byte bound.
 *
 * <p>Completion keys off the last compiled model because no USE parser recovers
 * from a syntax error (see {@code spike-lsp/FINDINGS.md}). With no snapshot the
 * provider returns only keywords. A cursor inside a string literal or a
 * {@code --} comment returns nothing.
 *
 * <p>The server returns the <em>full</em> set of items valid at a position; the
 * client filters by the already-typed prefix. Items are ranked by assigning a
 * {@code sortText}: exact-class matches (and the primed object's own members)
 * sort before everything else.
 */
final class CompletionProvider {

    // Built-in OCL/USE primitive type names offered at a type position.
    private static final List<String> PRIMITIVE_TYPES =
            List.of("Integer", "Real", "Boolean", "String");

    // Declaration keywords offered in .use at a line start (task L4 list).
    private static final List<String> USE_KEYWORDS = List.of(
            "class", "enum", "association", "attributes", "operations",
            "constraints", "context", "inv", "pre", "post",
            "statemachines", "psm", "states", "transitions", "end", "begin");

    // Statement starters offered in .soil after `!` (and as bare keywords).
    private static final List<String> SOIL_STATEMENT_KEYWORDS = List.of(
            "new", "insert", "delete", "create", "destroy", "set");

    private CompletionProvider() {
    }

    /**
     * Compute completion items for a document.
     *
     * @param kind        MODEL or SCRIPT (OTHER yields nothing)
     * @param text        the full document text
     * @param pos         the 0-based LSP cursor position
     * @param snapshot    the last good model snapshot, or {@code null}
     * @return the items (possibly empty), never {@code null}
     */
    static List<CompletionItem> complete(Analyzer.Kind kind, String text, Position pos,
            ModelSnapshot snapshot) {
        if (text == null || pos == null) {
            return List.of();
        }
        PositionMapper pm = new PositionMapper(text);
        int line = pos.getLine();
        String lineText = pm.lineText(line);
        int col = clamp(pos.getCharacter(), 0, lineText.length());
        String prefix = lineText.substring(0, col); // text on this line up to the cursor

        // A cursor inside a string or a comment: no items at all.
        if (inStringOrComment(prefix)) {
            return List.of();
        }

        return switch (kind) {
            case SCRIPT -> completeSoil(text, line, prefix, snapshot);
            case MODEL -> completeUse(prefix, snapshot);
            case OTHER -> List.of();
        };
    }

    // ---- .soil ---------------------------------------------------------------

    // `!new Class('x')` object declarations earlier in the document.
    private static final Pattern NEW_OBJECT =
            Pattern.compile("!\\s*new\\s+(\\w+)\\s*\\(\\s*'([^']+)'");
    private static final Pattern CREATE_OBJECT =
            Pattern.compile("!\\s*create\\s+(\\w+)\\s*:\\s*(\\w+)");

    private static List<CompletionItem> completeSoil(String text, int line, String prefix,
            ModelSnapshot snapshot) {
        // Objects known from earlier `!new`/`!create` statements (name -> class).
        Map<String, String> objects = knownObjects(text, line);

        // after `#` : enumeration literals (works even inside an argument).
        if (endsWithTrigger(prefix, '#')) {
            return snapshot == null ? List.of() : enumLiteralItems(snapshot);
        }

        // after `oclIsInState(` : state names of the receiver object's class.
        Matcher state = Pattern.compile("(\\w+)\\s*\\.\\s*oclIsInState\\s*\\(\\s*$").matcher(prefix);
        if (state.find() && snapshot != null) {
            String obj = state.group(1);
            String cls = objects.get(obj);
            List<CompletionItem> items = new ArrayList<>();
            if (cls != null) {
                for (String s : snapshot.statesOf(cls)) {
                    items.add(simple(s, CompletionItemKind.EnumMember, "state"));
                }
            }
            return items;
        }

        // after `obj.` : members of the object's class.
        Matcher dot = Pattern.compile("(\\w+)\\s*\\.\\s*$").matcher(prefix);
        if (dot.find() && snapshot != null) {
            String obj = dot.group(1);
            String cls = objects.get(obj);
            ModelSnapshot.ClassInfo ci = snapshot.classInfo(cls);
            if (ci != null) {
                return memberItems(ci);
            }
            return List.of();
        }

        // after `!new ` : class names.
        if (Pattern.compile("!\\s*new\\s+\\w*$").matcher(prefix).find()) {
            return snapshot == null ? List.of() : classItems(snapshot);
        }

        // after `!insert (` : object names.
        if (Pattern.compile("!\\s*insert\\s*\\(\\s*[\\w,\\s]*$").matcher(prefix).find()) {
            return objectItems(objects);
        }

        // at the start of a statement after `!` : statement forms + known objects.
        if (Pattern.compile("^\\s*!\\s*\\w*$").matcher(prefix).matches()) {
            List<CompletionItem> items = new ArrayList<>();
            for (String k : SOIL_STATEMENT_KEYWORDS) {
                items.add(simple(k, CompletionItemKind.Keyword, "statement"));
            }
            items.addAll(objectItems(objects));
            return items;
        }

        // Otherwise: no snapshot -> only statement keywords; with a snapshot the
        // same statement keywords (a neutral position).
        List<CompletionItem> items = new ArrayList<>();
        for (String k : SOIL_STATEMENT_KEYWORDS) {
            items.add(simple(k, CompletionItemKind.Keyword, "statement"));
        }
        return items;
    }

    /** Objects declared by `!new`/`!create` before the cursor line. */
    private static Map<String, String> knownObjects(String text, int cursorLine) {
        Map<String, String> objects = new LinkedHashMap<>();
        String[] lines = text.split("\r\n|\r|\n", -1);
        int upto = Math.min(cursorLine + 1, lines.length);
        for (int i = 0; i < upto; i++) {
            String l = lines[i];
            Matcher m = NEW_OBJECT.matcher(l);
            while (m.find()) {
                objects.put(m.group(2), m.group(1)); // name -> class
            }
            Matcher cm = CREATE_OBJECT.matcher(l);
            while (cm.find()) {
                objects.put(cm.group(1), cm.group(2)); // name -> class
            }
        }
        return objects;
    }

    // ---- .use ----------------------------------------------------------------

    private static List<CompletionItem> completeUse(String prefix, ModelSnapshot snapshot) {
        // after `#` : enumeration literals.
        if (endsWithTrigger(prefix, '#')) {
            return snapshot == null ? List.of() : enumLiteralItems(snapshot);
        }

        // after `context ` : class names.
        if (Pattern.compile("\\bcontext\\s+\\w*$").matcher(prefix).find()) {
            return snapshot == null ? List.of() : classItems(snapshot);
        }

        // after `self.` : the context class's members.
        if (Pattern.compile("\\bself\\s*\\.\\s*$").matcher(prefix).find() && snapshot != null) {
            // We do not track which `context Class` we are inside from text alone;
            // offer the union of all class members (the client filters). When a
            // single class dominates this is exact; for multiple classes the
            // ranking still places same-named members together.
            ModelSnapshot.ClassInfo ci = contextClassFor(prefix, snapshot);
            if (ci != null) {
                return memberItems(ci);
            }
            List<CompletionItem> all = new ArrayList<>();
            for (String cn : snapshot.classNames()) {
                all.addAll(memberItems(snapshot.classInfo(cn)));
            }
            return all;
        }

        // after `: ` in a declaration : types (primitives + classes + enums).
        if (Pattern.compile(":\\s*\\w*$").matcher(prefix).find()) {
            return typeItems(snapshot);
        }

        // Declaration keywords at a line/declaration position (default .use).
        List<CompletionItem> items = new ArrayList<>();
        for (String k : USE_KEYWORDS) {
            items.add(simple(k, CompletionItemKind.Keyword, "keyword"));
        }
        if (snapshot != null) {
            // Class names are useful at many .use positions too.
            items.addAll(classItems(snapshot));
        }
        return items;
    }

    /**
     * The {@code context Class} a {@code self.} appears under, found by scanning
     * backwards in the prefix line for a {@code context <Class>}. Returns
     * {@code null} when none is on this line (callers fall back to the union).
     */
    private static ModelSnapshot.ClassInfo contextClassFor(String prefix, ModelSnapshot snapshot) {
        Matcher m = Pattern.compile("\\bcontext\\s+(\\w+)").matcher(prefix);
        ModelSnapshot.ClassInfo found = null;
        while (m.find()) {
            ModelSnapshot.ClassInfo ci = snapshot.classInfo(m.group(1));
            if (ci != null) {
                found = ci;
            }
        }
        return found;
    }

    // ---- item builders -------------------------------------------------------

    private static List<CompletionItem> classItems(ModelSnapshot snapshot) {
        List<CompletionItem> items = new ArrayList<>();
        for (String c : snapshot.classNames()) {
            items.add(simple(c, CompletionItemKind.Class, "class"));
        }
        return items;
    }

    private static List<CompletionItem> typeItems(ModelSnapshot snapshot) {
        List<CompletionItem> items = new ArrayList<>();
        for (String t : PRIMITIVE_TYPES) {
            items.add(simple(t, CompletionItemKind.Keyword, "type"));
        }
        if (snapshot != null) {
            for (String c : snapshot.classNames()) {
                items.add(simple(c, CompletionItemKind.Class, "class"));
            }
            for (ModelSnapshot.EnumInfo e : snapshot.enums()) {
                items.add(simple(e.name(), CompletionItemKind.Enum, "enum"));
            }
        }
        return items;
    }

    private static List<CompletionItem> enumLiteralItems(ModelSnapshot snapshot) {
        List<CompletionItem> items = new ArrayList<>();
        for (ModelSnapshot.EnumInfo e : snapshot.enums()) {
            for (String lit : e.literals()) {
                items.add(simple(lit, CompletionItemKind.EnumMember, e.name()));
            }
        }
        return items;
    }

    private static List<CompletionItem> objectItems(Map<String, String> objects) {
        List<CompletionItem> items = new ArrayList<>();
        for (Map.Entry<String, String> e : objects.entrySet()) {
            items.add(simple(e.getKey(), CompletionItemKind.Variable, e.getValue()));
        }
        return items;
    }

    /**
     * Member items for a class: attributes as {@link CompletionItemKind#Field}
     * with the type in {@code detail}; operations as {@link CompletionItemKind#Method}
     * with a {@code name($1)} snippet; roles as {@link CompletionItemKind#Field}.
     * Members of the class itself rank first ({@code sortText} "0").
     */
    private static List<CompletionItem> memberItems(ModelSnapshot.ClassInfo ci) {
        List<CompletionItem> items = new ArrayList<>();
        for (ModelSnapshot.Member a : ci.attributes()) {
            CompletionItem it = simple(a.name(), CompletionItemKind.Field, a.detail());
            it.setSortText("0-attr-" + a.name());
            items.add(it);
        }
        for (ModelSnapshot.Member op : ci.operations()) {
            CompletionItem it = new CompletionItem(op.name());
            it.setKind(CompletionItemKind.Method);
            it.setDetail(op.detail());
            it.setInsertText(op.name() + "($1)");
            it.setInsertTextFormat(InsertTextFormat.Snippet);
            it.setSortText("0-op-" + op.name());
            items.add(it);
        }
        for (ModelSnapshot.Member role : ci.roles()) {
            CompletionItem it = simple(role.name(), CompletionItemKind.Field, role.detail());
            it.setSortText("0-role-" + role.name());
            items.add(it);
        }
        return items;
    }

    private static CompletionItem simple(String label, CompletionItemKind kind, String detail) {
        CompletionItem it = new CompletionItem(label);
        it.setKind(kind);
        if (detail != null) {
            it.setDetail(detail);
        }
        return it;
    }

    // ---- lexical helpers -----------------------------------------------------

    /** True if the cursor (end of {@code prefix}) sits in a string or a comment. */
    static boolean inStringOrComment(String prefix) {
        boolean inString = false;
        for (int i = 0; i < prefix.length(); i++) {
            char c = prefix.charAt(i);
            if (c == '\'') {
                inString = !inString;
            } else if (!inString && c == '-' && i + 1 < prefix.length()
                    && prefix.charAt(i + 1) == '-') {
                return true; // `--` starts a line comment; cursor is after it
            }
        }
        return inString;
    }

    /** True if the last non-identifier character before the cursor is {@code trigger}. */
    private static boolean endsWithTrigger(String prefix, char trigger) {
        int i = prefix.length() - 1;
        while (i >= 0 && (Character.isLetterOrDigit(prefix.charAt(i)) || prefix.charAt(i) == '_')) {
            i--;
        }
        return i >= 0 && prefix.charAt(i) == trigger;
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(v, hi));
    }
}
