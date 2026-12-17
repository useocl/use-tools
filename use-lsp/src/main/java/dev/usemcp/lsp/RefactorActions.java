package dev.usemcp.lsp;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.eclipse.lsp4j.CodeAction;
import org.eclipse.lsp4j.CodeActionKind;
import org.eclipse.lsp4j.Command;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.jsonrpc.messages.Either;

import dev.usemcp.host.UseHost;

/**
 * The N4 code actions on a {@code .use} model, reworked in N4b on the exact
 * source extents {@link ModelIndex} takes from USE's grammar
 * ({@link GrammarSpans}). No text is scanned to find where a construct starts or
 * ends. An action is offered <b>only when its edit is exact</b>: the edited model
 * must also compile in USE 7.5.0 and be re-indexed with the intended shape, or
 * the action is not offered at all.
 *
 * <ol>
 *   <li><b>Move a class-embedded invariant to a model-level context clause</b>
 *       ({@code refactor.rewrite}). The whole clause, from {@code inv} to the last
 *       token of its expression, is removed (whole lines when nothing else is on
 *       them, else only the clause, so a second constraint on the same line
 *       stays); {@code constraints / context C inv name: <expression>} is
 *       appended with the expression's source copied verbatim (inner comments and
 *       line breaks included). USE checks the same invariant, with the same name
 *       and body, in the same context. Not offered for an annotated clause.</li>
 *   <li><b>Generate a probing scenario for the illegal calls of a protocol state
 *       machine</b> ({@code quickfix}): creates a sibling {@code .soil} whose real
 *       calls drive an object into each state and try one call the state does not
 *       allow ({@link ProbeScenario}). No model text changes.</li>
 *   <li><b>Add a transition stub from a state</b> ({@code refactor.rewrite}): an
 *       ordinary (not {@code initial}, not {@code final}) state gets
 *       {@code S -> T { op() }} after the machine's last transition, with an
 *       operation without parameters that has no transition from {@code S} yet.
 *       This <b>changes the machine</b> (the call becomes allowed from {@code S}),
 *       as the title says; {@code check} evaluates class invariants only, so its
 *       verdicts do not change.</li>
 * </ol>
 *
 * <p>N4 also turned an invariant into a pre/post pair on an operation and back.
 * That is not behaviour-neutral (a precondition makes calls fail that succeeded
 * before, and removing one does the reverse), so N4b drops both actions.
 *
 * <p>Pure logic apart from the compile check; the document service owns
 * threading. The L4 {@code Insert violating scenario} action is produced by
 * {@link CodeActionProvider} and is unaffected.
 */
final class RefactorActions {

    private RefactorActions() {
    }

    static String moveToContextTitle(String inv) {
        return "Move invariant " + inv + " to a model-level context clause";
    }

    static String probeScenarioTitle(String machine) {
        return "Generate a probing scenario for the illegal calls of " + machine;
    }

    static String transitionStubTitle(String state) {
        return "Add a transition stub from state " + state + " (changes the machine: allows a new call)";
    }

    /**
     * The actions offered for a {@code .use} request range.
     *
     * @param modelUri the model document URI
     * @param text     the model source
     * @param range    the request range (cursor or selection)
     * @param index    the model's structural index (must be a fresh, good parse of {@code text})
     */
    static List<Either<Command, CodeAction>> forModel(
            String modelUri, String text, Range range, ModelIndex index) {
        List<Either<Command, CodeAction>> out = new ArrayList<>();
        if (text == null || range == null || index == null || !index.isGood()) {
            return out;
        }
        int line1 = range.getStart().getLine() + 1; // 1-based, as ModelIndex spans
        for (ModelIndex.Cls cls : index.classes()) {
            for (ModelIndex.Constraint inv : cls.invariants()) {
                if (covers(inv.clause(), line1)) {
                    add(out, moveToContext(modelUri, text, cls, inv));
                }
            }
            for (ModelIndex.StateMachine sm : cls.stateMachines()) {
                if (sm.span() != null && line1 >= sm.span().startLine() && line1 <= sm.span().endLine()) {
                    add(out, probingScenario(modelUri, text, cls, sm));
                }
                for (ModelIndex.SmState st : sm.states()) {
                    if (covers(st.extent(), line1)) {
                        add(out, transitionStub(modelUri, text, cls, sm, st));
                    }
                }
            }
        }
        return out;
    }

    // ---- (1) move a class-embedded invariant to a context clause -------------

    private static CodeAction moveToContext(String uri, String text, ModelIndex.Cls cls,
            ModelIndex.Constraint inv) {
        ModelIndex.Extent clause = inv.clause();
        ModelIndex.Extent expr = inv.expr();
        if (clause == null || expr == null || inv.annotated() || clause.end() > text.length()) {
            return null;
        }
        String nl = Edits.lineBreak(text);
        String body = text.substring(expr.start(), expr.end());
        List<Edits.Change> changes = new ArrayList<>();
        changes.add(removal(text, clause));
        String lead = text.isEmpty() || text.endsWith("\n") || text.endsWith("\r") ? "" : nl;
        // A second top-level `constraints` section is valid USE, so one is always
        // opened: the clause never lands inside whatever the model ends with.
        changes.add(new Edits.Change(text.length(), text.length(), lead + "constraints" + nl
                + "context " + cls.name().text() + " inv " + inv.name().text() + ":" + nl
                + "  " + body + nl));
        String edited = Edits.apply(text, changes);
        if (edited == null || !compiles(edited) || !moved(edited, cls, inv, body)) {
            return null;
        }
        return action(moveToContextTitle(inv.name().text()), CodeActionKind.RefactorRewrite,
                uri, text, changes);
    }

    /** True when the edited model has the invariant at model level only, with the same body. */
    private static boolean moved(String edited, ModelIndex.Cls cls, ModelIndex.Constraint inv,
            String body) {
        ModelIndex after = ModelIndex.of(edited, null);
        if (!after.isGood()) {
            return false;
        }
        String c = cls.name().text();
        String n = inv.name().text();
        for (ModelIndex.Cls k : after.classes()) {
            if (k.name().text().equals(c)
                    && k.invariants().stream().anyMatch(i -> i.name().text().equals(n))) {
                return false; // still embedded
            }
        }
        long same = after.invariants().stream()
                .filter(i -> i.name().text().equals(n) && c.equals(i.owner()) && i.expr() != null
                        && edited.substring(i.expr().start(), i.expr().end()).equals(body))
                .count();
        return same == 1;
    }

    // ---- (2) probing scenario -----------------------------------------------

    private static CodeAction probingScenario(String uri, String text, ModelIndex.Cls cls,
            ModelIndex.StateMachine sm) {
        String content = ProbeScenario.generate(cls, sm, fileName(uri));
        if (content == null || !compiles(text)) {
            return null;
        }
        CodeAction a = new CodeAction(probeScenarioTitle(sm.name().text()));
        a.setKind(CodeActionKind.QuickFix);
        a.setEdit(Edits.createFile(scenarioUri(uri, sm.name().text()), content));
        return a;
    }

    // ---- (3) transition stub -------------------------------------------------

    private static CodeAction transitionStub(String uri, String text, ModelIndex.Cls cls,
            ModelIndex.StateMachine sm, ModelIndex.SmState st) {
        if (ProbeScenario.isPseudo(st) || sm.transitions().isEmpty()) {
            return null; // initial: only one outgoing transition allowed; final: none
        }
        String s = st.name().text();
        Set<String> fromS = new HashSet<>();
        for (ModelIndex.SmTransition t : sm.transitions()) {
            if (s.equals(t.source()) && t.trigger() != null) {
                fromS.add(t.trigger());
            }
        }
        String op = null;
        for (ModelIndex.Op o : cls.operations()) {
            if (o.params().isEmpty() && !fromS.contains(o.name().text())) {
                op = o.name().text();
                break;
            }
        }
        ModelIndex.SmTransition last = null;
        for (ModelIndex.SmTransition t : sm.transitions()) {
            if (t.extent() == null) {
                return null;
            }
            if (last == null || t.extent().end() > last.extent().end()) {
                last = t;
            }
        }
        if (op == null || last.extent().end() > text.length()) {
            return null;
        }
        String stub = s + " -> " + target(sm, s) + " { " + op + "() }";
        int at = last.extent().end();
        int eol = Edits.lineEnd(text, at);
        int lineStart = Edits.lineStart(text, last.extent().start());
        String indent = Edits.blank(text, lineStart, last.extent().start())
                ? text.substring(lineStart, last.extent().start()) : "        ";
        String rest = text.substring(at, eol).strip();
        Edits.Change change = rest.isEmpty() || rest.startsWith("--")
                ? new Edits.Change(eol, eol, Edits.lineBreak(text) + indent + stub)
                : new Edits.Change(at, at, " " + stub);
        List<Edits.Change> changes = List.of(change);
        String edited = Edits.apply(text, changes);
        if (edited == null || !compiles(edited) || !stubbed(edited, cls, sm, s, op)) {
            return null;
        }
        return action(transitionStubTitle(s), CodeActionKind.RefactorRewrite, uri, text, changes);
    }

    /** The first ordinary state other than {@code from} (declaration order), else {@code from}. */
    private static String target(ModelIndex.StateMachine sm, String from) {
        for (ModelIndex.SmState st : sm.states()) {
            if (!ProbeScenario.isPseudo(st) && !st.name().text().equals(from)) {
                return st.name().text();
            }
        }
        return from;
    }

    /** True when the edited machine has exactly one more transition, the stub from {@code s}. */
    private static boolean stubbed(String edited, ModelIndex.Cls cls, ModelIndex.StateMachine sm,
            String s, String op) {
        ModelIndex after = ModelIndex.of(edited, null);
        for (ModelIndex.Cls k : after.isGood() ? after.classes() : List.<ModelIndex.Cls>of()) {
            for (ModelIndex.StateMachine m : k.name().text().equals(cls.name().text())
                    ? k.stateMachines() : List.<ModelIndex.StateMachine>of()) {
                if (m.name().text().equals(sm.name().text())) {
                    return m.transitions().size() == sm.transitions().size() + 1
                            && m.transitions().stream().anyMatch(
                                    t -> s.equals(t.source()) && op.equals(t.trigger()));
                }
            }
        }
        return false;
    }

    // ---- helpers -------------------------------------------------------------

    /**
     * The removal of a clause: its whole lines (line breaks included) when only
     * blanks surround it on them, otherwise exactly the clause's characters.
     */
    private static Edits.Change removal(String text, ModelIndex.Extent e) {
        int ls = Edits.lineStart(text, e.start());
        int le = Edits.lineEnd(text, e.end());
        if (Edits.blank(text, ls, e.start()) && Edits.blank(text, e.end(), le)) {
            return new Edits.Change(ls, Edits.afterBreak(text, le), "");
        }
        return new Edits.Change(e.start(), e.end(), "");
    }

    /** True when USE 7.5.0 compiles the model text. */
    private static boolean compiles(String modelText) {
        try {
            Map<String, Object> r = UseHost.validateModel(modelText, "refactor-check");
            return Boolean.TRUE.equals(r.get("ok"));
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static boolean covers(ModelIndex.Extent e, int line1) {
        return e != null && line1 >= e.span().startLine() && line1 <= e.span().endLine();
    }

    private static void add(List<Either<Command, CodeAction>> out, CodeAction a) {
        if (a != null) {
            out.add(Either.forRight(a));
        }
    }

    private static CodeAction action(String title, String kind, String uri, String text,
            List<Edits.Change> changes) {
        CodeAction a = new CodeAction(title);
        a.setKind(kind);
        a.setEdit(Edits.onDocument(uri, text, changes));
        return a;
    }

    private static String scenarioUri(String modelUri, String machine) {
        java.nio.file.Path p = ScriptAttachment.uriToPath(modelUri);
        if (p != null && p.getFileName() != null) {
            String file = p.getFileName().toString();
            String stem = file.toLowerCase().endsWith(".use") ? file.substring(0, file.length() - 4) : file;
            return p.resolveSibling(stem + "-probe-" + machine + ".soil").toUri().toString();
        }
        int slash = modelUri.lastIndexOf('/');
        String dir = slash >= 0 ? modelUri.substring(0, slash + 1) : "";
        String file = slash >= 0 ? modelUri.substring(slash + 1) : modelUri;
        String stem = file.toLowerCase().endsWith(".use") ? file.substring(0, file.length() - 4) : file;
        return dir + stem + "-probe-" + machine + ".soil";
    }

    private static String fileName(String uri) {
        java.nio.file.Path p = ScriptAttachment.uriToPath(uri);
        if (p != null && p.getFileName() != null) {
            return p.getFileName().toString();
        }
        int slash = uri.lastIndexOf('/');
        return slash >= 0 ? uri.substring(slash + 1) : uri;
    }
}
