package dev.usemcp.lsp;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import dev.usemcp.host.UseHost;

/**
 * A flat outline of a {@code .soil} script: the objects it creates and the
 * {@code for}/{@code if}/{@code while} blocks it runs. The 1-based source line of
 * every runnable statement comes from the host's splitter
 * ({@link UseHost#statementLines(String)}), so the positions agree with the J07
 * budget lens and the run errors; the statement's text is read from that line of
 * the script and scanned here (the host's statement-text splitter is
 * package-private, so this re-reads the opener line rather than depending on it).
 *
 * <p>Object creations are recognised from the line text: a
 * {@code new Class('name')} form (optionally {@code v := new Class('name')}),
 * which the SOIL grammar's {@code objCreateStat} produces, after stripping an
 * optional leading {@code !} (the USE-shell prefix). A loop/conditional is
 * recognised by its leading keyword ({@code for}/{@code if}/{@code while}); one
 * symbol stands for the whole block (flat outline, no children). Nothing is
 * executed.
 *
 * <p>Instances are immutable and never throw: a malformed script simply yields
 * fewer entries.
 */
final class SoilIndex {

    /** A created object: its name, optional class, and 1-based source line/col. */
    record Obj(String name, String className, int line, int col, int nameLen) {
    }

    /** A control block: its keyword, header text and 1-based source start/end line. */
    record Block(String keyword, String header, int line, int col, int endLine) {
    }

    private final List<Obj> objects;
    private final List<Block> blocks;
    /** Object name -> its creation (first wins), for definition lookup. */
    private final Map<String, Obj> byName;

    private SoilIndex(List<Obj> objects, List<Block> blocks, Map<String, Obj> byName) {
        this.objects = objects;
        this.blocks = blocks;
        this.byName = byName;
    }

    List<Obj> objects() {
        return objects;
    }

    List<Block> blocks() {
        return blocks;
    }

    /** The creation of a named object (or variable), or null. */
    Obj creationOf(String name) {
        return name == null ? null : byName.get(name);
    }

    // v := new Class('objname')   |   new Class('objname')
    private static final Pattern NEW_OBJ = Pattern.compile(
            "^\\s*(?:(\\w+)\\s*:=\\s*)?new\\s+(\\w+)\\s*\\(\\s*'([^']*)'");
    // A plain variable assignment: v := <rhs>
    private static final Pattern VAR_ASSIGN = Pattern.compile(
            "^\\s*(\\w+)\\s*:=\\s*(.*)$");

    /** Build an index for the given SOIL script. Never throws. */
    static SoilIndex of(String text) {
        List<Obj> objects = new ArrayList<>();
        List<Block> blocks = new ArrayList<>();
        Map<String, Obj> byName = new LinkedHashMap<>();
        if (text == null || text.isBlank()) {
            return new SoilIndex(objects, blocks, byName);
        }
        List<Integer> lines;
        try {
            lines = UseHost.statementLines(text);
        } catch (RuntimeException e) {
            return new SoilIndex(objects, blocks, byName);
        }
        PositionMapper pm = new PositionMapper(text);
        for (int lineNo : lines) {
            int idx = lineNo - 1; // 0-based
            String raw = pm.lineText(idx);
            if (raw == null) {
                continue;
            }
            String stmt = stripBang(raw);
            if (stmt.isEmpty()) {
                continue;
            }
            String kw = leadingKeyword(stmt);
            if (kw != null) {
                int endLine = blockEndLine(pm, lineNo);
                blocks.add(new Block(kw, stmt.strip(), lineNo, 1, endLine));
                continue;
            }
            Matcher m = NEW_OBJ.matcher(stmt);
            if (m.find()) {
                String var = m.group(1);
                String cls = m.group(2);
                String objName = m.group(3);
                String display = objName.isEmpty() ? (var == null ? cls : var) : objName;
                Obj obj = new Obj(display, cls, lineNo, 1, Math.max(1, display.length()));
                objects.add(obj);
                if (!objName.isEmpty()) {
                    byName.putIfAbsent(objName, obj);
                }
                if (var != null) {
                    byName.putIfAbsent(var, obj);
                }
                continue;
            }
            Matcher va = VAR_ASSIGN.matcher(stmt);
            if (va.find()) {
                String var = va.group(1);
                byName.putIfAbsent(var, new Obj(var, null, lineNo, 1, var.length()));
            }
        }
        return new SoilIndex(objects, blocks, byName);
    }

    /** Strip a leading {@code !} (USE-shell prefix) and surrounding whitespace. */
    private static String stripBang(String raw) {
        String s = raw.strip();
        if (s.startsWith("!")) {
            s = s.substring(1).strip();
        }
        return s;
    }

    /** The leading {@code for}/{@code if}/{@code while} keyword of a statement, or null. */
    private static String leadingKeyword(String stmt) {
        String s = stmt.stripLeading();
        for (String kw : new String[]{"for", "if", "while"}) {
            if (s.startsWith(kw) && (s.length() == kw.length()
                    || !isWordChar(s.charAt(kw.length())))) {
                return kw;
            }
        }
        return null;
    }

    /**
     * The 1-based line of the {@code end} that closes the {@code for}/{@code if}/
     * {@code while} block opening on {@code openLine} (1-based). Nested blocks are
     * balanced; an unterminated block falls back to its own opening line so its
     * range never runs past the document (L2b §7).
     */
    private static int blockEndLine(PositionMapper pm, int openLine) {
        int depth = 0;
        int last = pm.lineCount();
        for (int ln = openLine; ln <= last; ln++) {
            String stmt = stripBang(pm.lineText(ln - 1));
            if (stmt.isEmpty()) {
                continue;
            }
            if (leadingKeyword(stmt) != null) {
                depth++;
            } else if (isBlockEnd(stmt)) {
                depth--;
                if (depth == 0) {
                    return ln;
                }
            }
        }
        return openLine;
    }

    /** True when a statement is the {@code end} that closes a SOIL block. */
    private static boolean isBlockEnd(String stmt) {
        String s = stmt.stripLeading();
        return s.equals("end") || (s.startsWith("end")
                && (s.length() == 3 || !isWordChar(s.charAt(3))));
    }

    private static boolean isWordChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }
}
