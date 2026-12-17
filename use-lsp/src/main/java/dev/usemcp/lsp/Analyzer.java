package dev.usemcp.lsp;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import dev.usemcp.host.ConstraintMetrics;
import dev.usemcp.host.ScriptBudget;
import dev.usemcp.host.UseHost;

import org.eclipse.lsp4j.CodeLens;
import org.eclipse.lsp4j.Command;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;

/**
 * Pure analysis: turns a document's text into LSP diagnostics and code lenses.
 * No threading, no I/O, no state &mdash; all of that lives in
 * {@link UseTextDocumentService}. Nothing here executes SOIL statements; it only
 * compiles, parses and measures via {@link UseHost} and {@link ConstraintMetrics}.
 */
final class Analyzer {

    /** Language kind derived from the document's file suffix. */
    enum Kind { MODEL, SCRIPT, OTHER }

    /** The result of analysing one document version. */
    record Result(List<Diagnostic> diagnostics, List<CodeLens> lenses) {
    }

    private static final String SOURCE = "use-lsp";

    // Scan .use text for "inv <name>", "pre <name>", "post <name>" declarations.
    private static final Pattern CONSTRAINT_DECL =
            Pattern.compile("\\b(inv|pre|post)\\s+(\\w+)");

    private Analyzer() {
    }

    static Kind kindForUri(String uri) {
        if (uri == null) {
            return Kind.OTHER;
        }
        String u = uri.toLowerCase();
        if (u.endsWith(".use")) {
            return Kind.MODEL;
        }
        if (u.endsWith(".soil")) {
            return Kind.SCRIPT;
        }
        return Kind.OTHER;
    }

    /** Analyse a document of the given kind. */
    static Result analyze(Kind kind, String text) {
        return switch (kind) {
            case SCRIPT -> analyzeScript(text);
            case MODEL -> analyzeModel(text);
            case OTHER -> new Result(List.of(), List.of());
        };
    }

    // ---- .soil ---------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private static Result analyzeScript(String text) {
        PositionMapper pm = new PositionMapper(text);
        List<Diagnostic> diags = new ArrayList<>();
        Map<String, Object> r = new UseHost().validateSoil(text);

        boolean ok = Boolean.TRUE.equals(r.get("ok"));
        List<Map<String, Object>> errors = (List<Map<String, Object>>) r.get("errors");
        if (errors != null) {
            for (Map<String, Object> e : errors) {
                int line = ((Number) e.get("line")).intValue();
                int col = ((Number) e.get("column")).intValue();
                String msg = String.valueOf(e.get("message"));
                diags.add(tokenDiagnostic(pm, line, col, msg, DiagnosticSeverity.Error));
            }
        }

        int statements = intval(r.get("statements"));
        int nesting = intval(r.get("max_nesting"));
        long cost = longval(((Map<String, Object>) r.get("estimate")).get("cost_units"));

        // Budget diagnostics on line 1 (zero-based 0). Over any limit -> Error;
        // above 50% of a limit -> Information.
        addBudgetDiagnostics(diags, pm, r.get("bytes"), statements, nesting, cost);

        // Code lens on line 1 summarising the script shape, only when it parsed.
        List<CodeLens> lenses = new ArrayList<>();
        if (ok) {
            String title = statements + " statements, nesting " + nesting + ", cost ~" + cost;
            lenses.add(new CodeLens(pm.fullLine(0), lensCommand(title), null));
        }
        return new Result(diags, lenses);
    }

    private static void addBudgetDiagnostics(List<Diagnostic> diags, PositionMapper pm,
            Object bytesObj, int statements, int nesting, long cost) {
        int bytes = intval(bytesObj);
        Range line1 = pm.fullLine(0);

        // Hard limits -> Error naming the limit and the numbers.
        if (bytes > ScriptBudget.MAX_BYTES) {
            diags.add(diag(line1, "script size " + bytes + " bytes exceeds the limit of "
                    + ScriptBudget.MAX_BYTES + " bytes", DiagnosticSeverity.Error));
        }
        if (statements > ScriptBudget.MAX_STATEMENTS) {
            diags.add(diag(line1, "statement count " + statements + " exceeds the limit of "
                    + ScriptBudget.MAX_STATEMENTS, DiagnosticSeverity.Error));
        }
        if (nesting > ScriptBudget.MAX_NESTING) {
            diags.add(diag(line1, "nesting depth " + nesting + " exceeds the limit of "
                    + ScriptBudget.MAX_NESTING, DiagnosticSeverity.Error));
        }
        if (cost > ScriptBudget.MAX_COST_UNITS) {
            diags.add(diag(line1, "estimated cost " + cost + " units exceeds the limit of "
                    + ScriptBudget.MAX_COST_UNITS + " units", DiagnosticSeverity.Error));
        }

        // Soft warnings at >50% of a limit (only when not already over it).
        if (bytes <= ScriptBudget.MAX_BYTES && bytes * 2 >= ScriptBudget.MAX_BYTES) {
            diags.add(diag(line1, "script size " + bytes + " bytes is over 50% of the "
                    + ScriptBudget.MAX_BYTES + "-byte limit", DiagnosticSeverity.Information));
        }
        if (statements <= ScriptBudget.MAX_STATEMENTS
                && statements * 2 >= ScriptBudget.MAX_STATEMENTS) {
            diags.add(diag(line1, "statement count " + statements + " is over 50% of the "
                    + ScriptBudget.MAX_STATEMENTS + " limit", DiagnosticSeverity.Information));
        }
        if (nesting <= ScriptBudget.MAX_NESTING && nesting * 2 >= ScriptBudget.MAX_NESTING
                && nesting > 0) {
            diags.add(diag(line1, "nesting depth " + nesting + " is over 50% of the "
                    + ScriptBudget.MAX_NESTING + " limit", DiagnosticSeverity.Information));
        }
        if (cost <= ScriptBudget.MAX_COST_UNITS && cost * 2 >= ScriptBudget.MAX_COST_UNITS
                && cost > 0) {
            diags.add(diag(line1, "estimated cost " + cost + " units is over 50% of the "
                    + ScriptBudget.MAX_COST_UNITS + "-unit limit", DiagnosticSeverity.Information));
        }
    }

    // ---- .use ----------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private static Result analyzeModel(String text) {
        PositionMapper pm = new PositionMapper(text);
        List<Diagnostic> diags = new ArrayList<>();
        Map<String, Object> r = UseHost.validateModel(text, "<lsp>");

        boolean ok = Boolean.TRUE.equals(r.get("ok"));
        List<Map<String, Object>> errors = (List<Map<String, Object>>) r.get("errors");
        if (errors != null) {
            for (Map<String, Object> e : errors) {
                int line = ((Number) e.get("line")).intValue();
                int col = ((Number) e.get("column")).intValue();
                String msg = String.valueOf(e.get("message"));
                diags.add(tokenDiagnostic(pm, line, col, msg, DiagnosticSeverity.Error));
            }
        }

        List<CodeLens> lenses = new ArrayList<>();
        if (ok) {
            ConstraintMetrics metrics = ConstraintMetrics.of(text);
            if (metrics != null) {
                placeConstraintLenses(text, pm, metrics, lenses);
                // File-total lens on line 1.
                ConstraintMetrics.Totals t = metrics.totals();
                String total = "file totals: " + metricText(
                        t.select(), t.collect(), t.forAll(), t.exists(), t.maxNesting());
                lenses.add(new CodeLens(pm.fullLine(0), lensCommand(total), null));
            }
        }
        return new Result(diags, lenses);
    }

    /**
     * Place one lens per constraint, above the matching {@code inv/pre/post
     * <name>} line found by scanning the text. When a constraint's simple name
     * matches several declaration sites each gets a lens; when none is found the
     * lens goes on line 1 and includes the constraint name.
     */
    private static void placeConstraintLenses(String text, PositionMapper pm,
            ConstraintMetrics metrics, List<CodeLens> lenses) {
        // Map simple constraint name -> list of zero-based declaration lines.
        List<int[]> decls = new ArrayList<>(); // [lineZeroBased], paired with names below
        List<String> declNames = new ArrayList<>();
        String[] srcLines = splitForScan(text);
        for (int i = 0; i < srcLines.length; i++) {
            Matcher m = CONSTRAINT_DECL.matcher(srcLines[i]);
            while (m.find()) {
                declNames.add(m.group(2));
                decls.add(new int[]{i});
            }
        }

        for (ConstraintMetrics.Entry e : metrics.entries()) {
            String simple = simpleName(e.name());
            String title = metricText(e.select(), e.collect(), e.forAll(), e.exists(), e.maxNesting());
            boolean placed = false;
            for (int i = 0; i < declNames.size(); i++) {
                if (declNames.get(i).equals(simple)) {
                    int ln = decls.get(i)[0];
                    lenses.add(new CodeLens(pm.fullLine(ln), lensCommand(title), null));
                    placed = true;
                }
            }
            if (!placed) {
                lenses.add(new CodeLens(pm.fullLine(0),
                        lensCommand(e.name() + ": " + title), null));
            }
        }
    }

    /** Split text into lines for scanning only (terminators stripped). */
    private static String[] splitForScan(String text) {
        return text.split("\r\n|\r|\n", -1);
    }

    /** The simple constraint name: the part after the last "::" or space. */
    private static String simpleName(String qualified) {
        String s = qualified;
        int colon = s.lastIndexOf("::");
        if (colon >= 0) {
            s = s.substring(colon + 2);
        }
        int space = s.lastIndexOf(' ');
        if (space >= 0) {
            s = s.substring(space + 1);
        }
        return s;
    }

    private static String metricText(int select, int collect, int forAll, int exists, int depth) {
        return "select " + select + " \u00b7 collect " + collect + " \u00b7 forAll " + forAll
                + " \u00b7 exists " + exists + " \u00b7 depth " + depth;
    }

    // ---- shared helpers ------------------------------------------------------

    /**
     * A diagnostic whose range covers the token starting at the (1-based)
     * {@code useLine}/{@code useColumn}: from that column to the end of the word
     * token there, at least one character, clamped to the line length.
     */
    static Diagnostic tokenDiagnostic(PositionMapper pm, int useLine, int useColumn,
            String message, DiagnosticSeverity severity) {
        Position start = pm.toLsp(useLine, useColumn);
        int tokenLen = tokenLengthAt(pm, start);
        Range range = pm.tokenRange(useLine, useColumn, tokenLen);
        return diag(range, message, severity);
    }

    /**
     * Length (in UTF-16 units) of the token that begins at the given LSP
     * position. A word token (identifier or number) runs while characters are
     * letters, digits or {@code _}; otherwise the token is the single character
     * at the position. The result is at least 1 and never runs past the line.
     */
    private static int tokenLengthAt(PositionMapper pm, Position start) {
        String line = pm.lineText(start.getLine());
        int col = start.getCharacter();
        if (col >= line.length()) {
            return 1;
        }
        char c0 = line.charAt(col);
        if (!isWordChar(c0)) {
            return 1;
        }
        int end = col;
        while (end < line.length() && isWordChar(line.charAt(end))) {
            end++;
        }
        return Math.max(1, end - col);
    }

    private static boolean isWordChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    private static Diagnostic diag(Range range, String message, DiagnosticSeverity severity) {
        Diagnostic d = new Diagnostic(range, message);
        d.setSeverity(severity);
        d.setSource(SOURCE);
        return d;
    }

    private static Command lensCommand(String title) {
        // A title-only command (no executable command id) so clients render the
        // lens as a non-interactive annotation.
        return new Command(title, "");
    }

    private static int intval(Object o) {
        return o instanceof Number n ? n.intValue() : 0;
    }

    private static long longval(Object o) {
        return o instanceof Number n ? n.longValue() : 0L;
    }
}
