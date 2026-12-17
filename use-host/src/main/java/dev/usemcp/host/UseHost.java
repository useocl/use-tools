package dev.usemcp.host;

import java.io.ByteArrayInputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.tzi.use.config.Options;
import org.tzi.use.parser.ocl.OCLCompiler;
import org.tzi.use.parser.soil.SoilCompiler;
import org.tzi.use.parser.soil.ast.ASTStatement;
import org.tzi.use.parser.use.USECompiler;
import org.tzi.use.uml.mm.MAssociation;
import org.tzi.use.uml.mm.MAssociationEnd;
import org.tzi.use.uml.mm.MAttribute;
import org.tzi.use.uml.mm.MClass;
import org.tzi.use.uml.mm.MClassInvariant;
import org.tzi.use.uml.mm.MOperation;
import org.tzi.use.uml.mm.MPrePostCondition;
import org.tzi.use.uml.mm.ModelFactory;
import org.tzi.use.uml.mm.MModel;
import org.tzi.use.uml.mm.statemachines.MFinalState;
import org.tzi.use.uml.mm.statemachines.MProtocolStateMachine;
import org.tzi.use.uml.mm.statemachines.MPseudoState;
import org.tzi.use.uml.mm.statemachines.MPseudoStateKind;
import org.tzi.use.uml.mm.statemachines.MRegion;
import org.tzi.use.uml.mm.statemachines.MState;
import org.tzi.use.uml.mm.statemachines.MStateMachine;
import org.tzi.use.uml.mm.statemachines.MTransition;
import org.tzi.use.uml.mm.statemachines.MProtocolTransition;
import org.tzi.use.uml.mm.statemachines.MVertex;
import org.tzi.use.uml.ocl.expr.Evaluator;
import org.tzi.use.uml.ocl.expr.Expression;
import org.tzi.use.uml.ocl.value.BooleanValue;
import org.tzi.use.uml.ocl.value.CollectionValue;
import org.tzi.use.uml.ocl.value.ObjectValue;
import org.tzi.use.uml.ocl.value.Value;
import org.tzi.use.uml.ocl.value.VarBindings;
import org.tzi.use.uml.sys.MLink;
import org.tzi.use.uml.sys.MObject;
import org.tzi.use.uml.sys.MObjectState;
import org.tzi.use.uml.sys.MOperationCall;
import org.tzi.use.uml.sys.MSystem;
import org.tzi.use.uml.sys.MSystemState;
import org.tzi.use.uml.sys.ppcHandling.PPCHandler;
import org.tzi.use.uml.sys.ppcHandling.PostConditionCheckFailedException;
import org.tzi.use.uml.sys.ppcHandling.PreConditionCheckFailedException;
import org.tzi.use.uml.sys.soil.MStatement;
import org.tzi.use.uml.sys.statemachines.MProtocolStateMachineInstance;
import org.tzi.use.util.soil.VariableEnvironment;

/**
 * An in-process USE (UML-based Specification Environment) session. Wraps USE
 * core 7.5.0: compile a {@code .use} model, drive it with SOIL statements,
 * check invariants and multiplicities, evaluate OCL, read state, and
 * snapshot/restore.
 *
 * <p>Every operation returns a {@code Map<String,Object>} whose keys match the
 * Python reference interface ({@code vendor/agent-interface/useiface}); extra
 * keys are allowed. Errors are reported by throwing {@link HostException} with a
 * {@code type} of {@code ValueError}, {@code FileNotFoundError} or
 * {@code UseError}.
 *
 * <p><b>Threading:</b> this class is <b>not thread-safe</b>. All USE access
 * (every method here) must happen on a single thread chosen by the caller. USE
 * core holds mutable state per {@code MSystem}; concurrent calls will corrupt
 * it.
 *
 * <p>This class never writes to {@code stdout} (reserved for MCP stdio) and
 * writes no files except where a method's contract says so (none here). Internal
 * diagnostics go to {@code stderr} via {@link System.Logger}.
 */
public final class UseHost implements AutoCloseable {

    private static final Logger LOG = System.getLogger(UseHost.class.getName());

    private MModel model;
    private MSystem system;
    private EventLog eventLog;
    private Path modelPath;

    /** Snapshots: name -> recorded SOIL history (replayable). */
    private final Map<String, String> snapshots = new LinkedHashMap<>();

    private final List<DeltaListener> deltaListeners = new ArrayList<>();

    /** Status of each invariant (by qualified name) as of the last evaluation. */
    private Map<String, String> lastInvariantStatus = Map.of();

    /** Wall-clock budget for a single {@link #runSoil} call. Default 60 s. */
    private Duration deadline = Duration.ofSeconds(60);

    public UseHost() {
    }

    /**
     * Set the wall-clock budget for a single {@link #runSoil} call. The deadline
     * is checked <em>before</em> each statement; when it is exceeded the run
     * stops, reports {@code ok:false} with error type {@code Timeout}, and keeps
     * the state that the already-executed statements produced. A non-positive or
     * null duration restores the 60&nbsp;s default.
     */
    public void setDeadline(Duration d) {
        this.deadline = (d == null || d.isZero() || d.isNegative())
                ? Duration.ofSeconds(60) : d;
    }

    /**
     * Test-only override: when set, {@link #runSoil} evaluates invariants after
     * every statement regardless of script size, so a benchmark can compare the
     * per-statement path against the coalesced path. Package-private; not part of
     * the public contract.
     */
    boolean forcePerStatementDeltas = false;

    // ---- listeners ------------------------------------------------------------

    /** Register a listener notified after each executed SOIL statement. */
    public void addDeltaListener(DeltaListener listener) {
        deltaListeners.add(listener);
    }

    // ---- load -----------------------------------------------------------------

    /**
     * Load (or reload) a {@code .use} model and start a fresh USE session on it.
     *
     * @throws HostException {@code FileNotFoundError} if the file is missing;
     *                       {@code UseError} if USE cannot compile the model.
     */
    public Map<String, Object> loadModel(Path path) {
        if (path == null) {
            throw new HostException(HostException.VALUE_ERROR, "model path is null");
        }
        Path abs = path.toAbsolutePath().normalize();
        if (!Files.isRegularFile(abs)) {
            throw new HostException(HostException.FILE_NOT_FOUND, "model file not found: " + abs);
        }
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(abs);
        } catch (Exception e) {
            throw new HostException(HostException.FILE_NOT_FOUND, "cannot read model file: " + abs, e);
        }
        StringWriter err = new StringWriter();
        MModel compiled;
        try (ByteArrayInputStream in = new ByteArrayInputStream(bytes)) {
            compiled = USECompiler.compileSpecification(
                    in, abs.getFileName().toString(), abs.toUri(),
                    new PrintWriter(err), new ModelFactory());
        } catch (Exception e) {
            throw new HostException(HostException.USE_ERROR,
                    "failed to compile model: " + e.getMessage(), e);
        }
        if (compiled == null) {
            throw new HostException(HostException.USE_ERROR,
                    "failed to compile model:\n" + err);
        }
        // Switch to the new session only after a successful compile.
        this.model = compiled;
        this.system = new MSystem(compiled);
        this.eventLog = new EventLog();
        this.system.getEventBus().register(this.eventLog);
        this.modelPath = abs;
        this.snapshots.clear();
        this.lastInvariantStatus = evaluateInvariantStatuses(system.state());

        Map<String, Object> state = stateCounts();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("model", compiled.name());
        result.put("path", abs.toString());
        result.put("use_version", Options.RELEASE_VERSION);
        result.put("classes", compiled.classes().size());
        result.put("associations", compiled.associations().size());
        result.put("invariants", compiled.classInvariants().size());
        result.put("operations", totalOperations(compiled));
        result.put("state", state);
        LOG.log(Level.DEBUG, () -> "loaded model " + compiled.name() + " from " + abs);
        return result;
    }

    private static int totalOperations(MModel m) {
        int n = 0;
        for (MClass c : m.classes()) {
            n += c.allOperations().size();
        }
        return n;
    }

    // ---- describe -------------------------------------------------------------

    /**
     * Describe the model: classes (with attributes and operations incl. pre/post
     * conditions), associations and invariants. An optional {@code classes}
     * filter restricts the classes and invariants returned.
     */
    public Map<String, Object> describeModel(List<String> classes) {
        requireModel();
        boolean all = classes == null || classes.isEmpty();

        Map<String, Object> classMap = new LinkedHashMap<>();
        for (MClass c : model.classes()) {
            if (!all && !classes.contains(c.name())) {
                continue;
            }
            Map<String, Object> cm = new LinkedHashMap<>();
            List<Map<String, Object>> attrs = new ArrayList<>();
            for (MAttribute a : c.allAttributes()) {
                Map<String, Object> am = new LinkedHashMap<>();
                am.put("name", a.name());
                am.put("type", a.type().shortName());
                attrs.add(am);
            }
            cm.put("attributes", attrs);
            List<Map<String, Object>> ops = new ArrayList<>();
            for (MOperation op : c.allOperations()) {
                Map<String, Object> om = new LinkedHashMap<>();
                om.put("name", op.name());
                om.put("signature", op.signature());
                om.put("preconditions", conditions(op.preConditions()));
                om.put("postconditions", conditions(op.postConditions()));
                ops.add(om);
            }
            cm.put("operations", ops);
            cm.put("statemachines", stateMachinesOf(c));
            ClassHierarchyInfo.addTo(cm, c);
            classMap.put(c.name(), cm);
        }

        List<Map<String, Object>> assocs = new ArrayList<>();
        for (MAssociation a : model.associations()) {
            Map<String, Object> am = new LinkedHashMap<>();
            am.put("name", a.name());
            List<Map<String, Object>> ends = new ArrayList<>();
            for (MAssociationEnd e : a.associationEnds()) {
                Map<String, Object> em = new LinkedHashMap<>();
                em.put("class", e.cls().name());
                em.put("role", e.nameAsRolename());
                em.put("multiplicity", e.multiplicity().toString());
                ends.add(em);
            }
            am.put("ends", ends);
            assocs.add(am);
        }

        List<Map<String, Object>> invs = new ArrayList<>();
        for (MClassInvariant inv : model.classInvariants()) {
            if (!all && !classes.contains(inv.cls().name())) {
                continue;
            }
            Map<String, Object> im = new LinkedHashMap<>();
            im.put("name", inv.qualifiedName());
            im.put("expr", String.valueOf(inv.bodyExpression()));
            invs.add(im);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("model", model.name());
        result.put("classes", classMap);
        result.put("associations", assocs);
        result.put("invariants", invs);
        return result;
    }

    private static List<Map<String, Object>> conditions(List<MPrePostCondition> conds) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (MPrePostCondition c : conds) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", c.name());
            m.put("expr", String.valueOf(c.expression()));
            out.add(m);
        }
        return out;
    }

    // ---- state machines (describe) --------------------------------------------

    /**
     * Describe every protocol state machine owned by a class as
     * {@code {name, kind:"protocol", states:[...], transitions:[...]}}; an empty
     * list when the class has none.
     *
     * <p>Each state is {@code {name, type, invariant}} where {@code type} is
     * {@code "initial"} for the initial pseudo-state, {@code "final"} for a final
     * state, and {@code "normal"} otherwise, and {@code invariant} is the OCL text
     * of the state invariant or {@code null} when the state has none.
     *
     * <p>Each transition is {@code {from, to, trigger, guard, postcondition}}
     * where {@code trigger} is the triggering operation's name or {@code "create"}
     * for a creation event, and {@code guard}/{@code postcondition} are OCL text
     * or {@code null}. USE 7.5.0 supports protocol state machines only
     * (behavioural {@code sm} is rejected at parse), so {@code kind} is always
     * {@code "protocol"}.
     */
    private List<Map<String, Object>> stateMachinesOf(MClass c) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (MStateMachine sm : stateMachines(c)) {
            Map<String, Object> smm = new LinkedHashMap<>();
            smm.put("name", sm.name());
            smm.put("kind", "protocol");

            MRegion region = sm.getDefaultRegion();
            List<Map<String, Object>> states = new ArrayList<>();
            List<Map<String, Object>> transitions = new ArrayList<>();
            if (region != null) {
                for (MVertex v : region.getSubvertices()) {
                    Map<String, Object> vm = new LinkedHashMap<>();
                    vm.put("name", v.name());
                    vm.put("type", vertexType(v));
                    vm.put("invariant", stateInvariantText(v));
                    states.add(vm);
                }
                for (MTransition t : region.getTransitions()) {
                    Map<String, Object> tm = new LinkedHashMap<>();
                    tm.put("from", t.getSource() == null ? null : t.getSource().name());
                    tm.put("to", t.getTarget() == null ? null : t.getTarget().name());
                    tm.put("trigger", triggerName(t));
                    tm.put("guard", guardText(t));
                    tm.put("postcondition", postconditionText(t));
                    transitions.add(tm);
                }
            }
            smm.put("states", states);
            smm.put("transitions", transitions);
            out.add(smm);
        }
        return out;
    }

    /**
     * The protocol state machines owned by a class. USE's {@code MClass} exposes
     * these under one of a few accessor names across releases; this resolves the
     * first that returns a non-null collection (see {@code spike-sm/SpikeSm.java}),
     * so the host does not bind to a single name that may change.
     */
    @SuppressWarnings("unchecked")
    private static List<MStateMachine> stateMachines(MClass c) {
        for (String m : new String[]{"getStateMachines",
                "getAllOwnedProtocolStateMachines", "getOwnedProtocolStateMachines"}) {
            try {
                Object r = c.getClass().getMethod(m).invoke(c);
                if (r instanceof Collection<?> col) {
                    List<MStateMachine> list = new ArrayList<>();
                    for (Object o : col) {
                        if (o instanceof MStateMachine sm) {
                            list.add(sm);
                        }
                    }
                    if (!list.isEmpty()) {
                        return list;
                    }
                }
            } catch (ReflectiveOperationException ignore) {
                // try the next candidate accessor
            }
        }
        return List.of();
    }

    /** {@code "initial"} for the initial pseudo-state, {@code "final"} for a final state, else {@code "normal"}. */
    private static String vertexType(MVertex v) {
        if (v instanceof MPseudoState ps && ps.getKind() == MPseudoStateKind.initial) {
            return "initial";
        }
        if (v instanceof MFinalState) {
            return "final";
        }
        return "normal";
    }

    /** The OCL text of a state's invariant, or {@code null} when it has none (or is not an {@link MState}). */
    private static String stateInvariantText(MVertex v) {
        if (v instanceof MState ms) {
            Object inv = ms.getStateInvariant();
            if (inv != null) {
                String text = String.valueOf(inv).strip();
                if (!text.isEmpty()) {
                    return text;
                }
            }
        }
        return null;
    }

    /** The triggering operation's name, or {@code "create"} for a creation event. */
    private static String triggerName(MTransition t) {
        if (t instanceof MProtocolTransition pt) {
            try {
                Object referred = pt.getReferred();
                if (referred instanceof MOperation op) {
                    return op.name();
                }
            } catch (RuntimeException ignore) {
                // fall through to the generic trigger rendering below
            }
        }
        Object trig = t.getTrigger();
        if (trig == null) {
            // No triggering operation on a protocol transition: a creation event.
            return "create";
        }
        String s = String.valueOf(trig).strip();
        return s.isEmpty() ? "create" : s;
    }

    /** The guard (precondition) OCL text of a transition, or {@code null} when there is none. */
    private static String guardText(MTransition t) {
        if (t instanceof MProtocolTransition pt) {
            try {
                Object pre = pt.getPreCondition();
                return nonEmptyText(pre);
            } catch (RuntimeException ignore) {
                // fall through
            }
        }
        return nonEmptyText(t.getGuard());
    }

    /** The postcondition OCL text of a protocol transition, or {@code null} when there is none. */
    private static String postconditionText(MTransition t) {
        if (t instanceof MProtocolTransition pt) {
            try {
                return nonEmptyText(pt.getPostCondition());
            } catch (RuntimeException ignore) {
                // fall through
            }
        }
        return null;
    }

    private static String nonEmptyText(Object o) {
        if (o == null) {
            return null;
        }
        String s = String.valueOf(o).strip();
        return s.isEmpty() ? null : s;
    }

    // ---- validate (syntax pre-flight) -----------------------------------------

    /** ANTLR messages come through the PrintWriter as "...line N:M message". */
    private static final Pattern ANTLR_ERROR =
            Pattern.compile("line\\s+(\\d+):(\\d+)\\s+(.*)");

    /**
     * Syntax pre-flight for a SOIL script: parse the whole text with
     * {@link SoilCompiler#constructAST} (no model, no state, nothing executed)
     * and report shape and an upper-bound cost estimate. Never throws for a
     * malformed script; a parse failure comes back as {@code ok:false} with an
     * {@code errors} list.
     *
     * <p>Result keys: {@code ok}, {@code bytes}, {@code statements},
     * {@code loops}, {@code max_nesting}, {@code errors} (each
     * {@code {line, column, message}}), and {@code estimate}
     * ({@code {cost_units, objects, note}}).
     *
     * <p>{@code statements} counts AST statement nodes recursively (sequence
     * wrappers and empty/else branches excluded); {@code loops} counts iteration
     * nodes; {@code max_nesting} is the deepest nesting of iteration/conditional
     * nodes. {@code cost_units = statements x max(1, objects)^max(1, loopNesting)}
     * is a deliberate <em>upper bound</em>, not a prediction.
     */
    public Map<String, Object> validateSoil(String script) {
        if (script == null) {
            throw new HostException(HostException.VALUE_ERROR, "script is null");
        }
        byte[] bytes = script.getBytes(StandardCharsets.UTF_8);
        // constructAST parses pure SOIL (no USE-shell '!' prefix, statements
        // separated by ';'); normalise the script the same way runSoil does.
        List<SrcStmt> all = splitStatementsWithPositions(script);
        // A compound block with no matching 'end' is reported as a syntax error on its opening line,
        // before anything is parsed or run; validateSoil/runSoil therefore agree that nothing executes.
        // Shell-only lines (J08) are neither errors nor SOIL: they are skipped and reported separately.
        List<Map<String, Object>> blockErrors = new ArrayList<>();
        List<SrcStmt> stmts = new ArrayList<>();
        List<SrcStmt> shellLines = new ArrayList<>();
        for (SrcStmt st : all) {
            if (st.isShell()) {
                shellLines.add(st);
            } else if (st.blockError() != null) {
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("line", st.line());
                e.put("column", st.col() + 1);
                e.put("message", st.blockError());
                blockErrors.add(e);
            } else {
                stmts.add(st);
            }
        }
        StringBuilder joined = new StringBuilder();
        for (int i = 0; i < stmts.size(); i++) {
            if (i > 0) {
                joined.append(";\n");
            }
            joined.append(stmts.get(i).text());
        }
        String soil = joined.toString();

        StringWriter err = new StringWriter();
        ASTStatement ast;
        try (ByteArrayInputStream in =
                     new ByteArrayInputStream(soil.getBytes(StandardCharsets.UTF_8))) {
            ast = SoilCompiler.constructAST(in, "<validate>", new PrintWriter(err), false);
        } catch (Exception e) {
            ast = null;
            err.write("\n" + e.getMessage());
        }

        List<Map<String, Object>> errors = mapErrorsToOriginal(parseErrors(err.toString()), stmts);
        // An unterminated block is a fatal shape error: report it (ahead of any parse error) and nothing
        // runs. constructAST may also have failed to parse the truncated opener; the block error is clearer.
        if (!blockErrors.isEmpty()) {
            blockErrors.addAll(errors);
            errors = blockErrors;
        }
        boolean ok = ast != null && errors.isEmpty();

        Analysis a = ok ? analyze(ast) : new Analysis(0, 0, 0);
        int objects = (system == null) ? 0 : system.state().allObjects().size();
        long costUnits = costUnits(a, objects);

        Map<String, Object> estimate = new LinkedHashMap<>();
        estimate.put("cost_units", costUnits);
        estimate.put("objects", objects);
        estimate.put("note", "upper bound: statements x max(1,objects)^max(1,loopNesting); "
                + "not a prediction (later statements create objects earlier ones do not see)");

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", ok);
        result.put("bytes", bytes.length);
        result.put("statements", a.statements);
        result.put("loops", a.loops);
        result.put("max_nesting", a.maxNesting);
        result.put("errors", errors);
        result.put("estimate", estimate);
        putIgnoredShellLines(result, shellLines);
        return result;
    }

    /**
     * Add the {@code ignored_shell_lines} key (and, when non-empty, a {@code note} and
     * {@code ignored_shell_lines_truncated} flag) to a {@link #validateSoil}/{@link #runSoil} result.
     * The list is <em>always present</em> so clients can rely on it; it is empty when nothing was ignored.
     * Each entry is {@code {line, text, hint}} (1-based original line). The list is capped at
     * {@link #MAX_IGNORED_SHELL_LINES} entries; when more were ignored the extras are dropped and
     * {@code ignored_shell_lines_truncated} is {@code true} (the skip/non-execution of a shell line never
     * depends on whether it was reported). {@code note} is {@link #IGNORED_SHELL_LINES_NOTE}.
     */
    private static void putIgnoredShellLines(Map<String, Object> result, List<SrcStmt> shellLines) {
        List<Map<String, Object>> list = new ArrayList<>();
        int cap = Math.min(shellLines.size(), MAX_IGNORED_SHELL_LINES);
        for (int i = 0; i < cap; i++) {
            SrcStmt st = shellLines.get(i);
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("line", st.line());
            e.put("text", st.text());
            e.put("hint", st.shellHint());
            list.add(e);
        }
        result.put("ignored_shell_lines", list);
        boolean truncated = shellLines.size() > MAX_IGNORED_SHELL_LINES;
        result.put("ignored_shell_lines_truncated", truncated);
        if (!shellLines.isEmpty()) {
            result.put("note", IGNORED_SHELL_LINES_NOTE);
        }
    }

    // ---- validate (model syntax/semantic pre-flight) --------------------------

    /**
     * ANTLR syntax errors from the model compiler: {@code name:line L:C message}.
     * Group 1 = 1-based line, group 2 = 0-based column, group 3 = message.
     */
    private static final Pattern MODEL_SYNTAX_ERROR =
            Pattern.compile("^.*?:line\\s+(\\d+):(\\d+)\\s+(.*)$");

    /**
     * Semantic errors from the model compiler: {@code name:L:C: message.}.
     * Group 1 = 1-based line, group 2 = 1-based column, group 3 = message.
     * The leading {@code name} may itself contain {@code :} on Windows paths,
     * so the line/column pair is anchored to the <em>last</em> {@code :L:C:}
     * run before the message.
     */
    private static final Pattern MODEL_SEMANTIC_ERROR =
            Pattern.compile(":(\\d+):(\\d+):\\s+(.*)$");

    /**
     * Compile a {@code .use} model from in-memory text and report diagnostics
     * only &mdash; no session is created and nothing is executed. Reusable by the
     * MCP server and the LSP alike (no LSP dependency).
     *
     * <p>Result keys: {@code ok} (boolean) and {@code errors}, a list of
     * {@code {line, column, message, severity}} maps. {@code line} and
     * {@code column} are <b>both 1-based</b> and {@code column} points at the
     * offending token.
     *
     * <p>The USE compiler emits two distinct message shapes, which this method
     * normalises to a single 1-based convention:
     * <ul>
     *   <li><b>ANTLR syntax</b> &mdash; {@code name:line L:C message}, where
     *       {@code L} is 1-based but {@code C} is <b>0-based</b>. This method
     *       <b>adds 1</b> to the column so it is 1-based like the line.</li>
     *   <li><b>Semantic</b> &mdash; {@code name:L:C: message.}, where both
     *       {@code L} and {@code C} are already 1-based. This method keeps the
     *       column unchanged.</li>
     * </ul>
     * The raw message text is preserved verbatim. {@code severity} is always
     * {@code "error"} (the USE compiler does not emit warnings). When the model
     * compiles, {@code ok} is {@code true} and {@code errors} is empty.
     *
     * @param text the model source
     * @param name a display name for the source (used only in messages); may be null
     * @return {@code {ok, errors:[{line, column, message, severity}]}}
     */
    public static Map<String, Object> validateModel(String text, String name) {
        if (text == null) {
            throw new HostException(HostException.VALUE_ERROR, "model text is null");
        }
        String modelName = (name == null || name.isBlank()) ? "<validate>" : name;
        StringWriter err = new StringWriter();
        MModel compiled;
        try {
            compiled = USECompiler.compileSpecification(
                    text, modelName, new PrintWriter(err), new ModelFactory());
        } catch (Exception e) {
            compiled = null;
            err.write("\n" + e.getMessage());
        }

        List<Map<String, Object>> errors = parseModelErrors(err.toString());
        boolean ok = compiled != null && errors.isEmpty();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", ok);
        result.put("errors", errors);
        return result;
    }

    /**
     * Parse the model compiler's error text into 1-based {@code {line, column,
     * message, severity}} entries. Tries the semantic shape first (it carries a
     * trailing {@code :} after the column), then the ANTLR syntax shape (whose
     * 0-based column is bumped to 1-based). Unrecognised lines are kept verbatim
     * at line/column 1.
     */
    private static List<Map<String, Object>> parseModelErrors(String text) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return out;
        }
        for (String raw : text.split("\n")) {
            String line = raw.strip();
            if (line.isEmpty() || line.equals("Compilation failed.")) {
                continue;
            }
            Map<String, Object> e = new LinkedHashMap<>();
            Matcher sem = MODEL_SEMANTIC_ERROR.matcher(line);
            Matcher syn = MODEL_SYNTAX_ERROR.matcher(line);
            if (syn.matches()) {
                // ANTLR syntax: column is 0-based -> add 1 for a 1-based column.
                e.put("line", Integer.parseInt(syn.group(1)));
                e.put("column", Integer.parseInt(syn.group(2)) + 1);
                e.put("message", syn.group(3).strip());
            } else if (sem.find()) {
                // Semantic: column already 1-based -> keep it.
                e.put("line", Integer.parseInt(sem.group(1)));
                e.put("column", Integer.parseInt(sem.group(2)));
                e.put("message", sem.group(3).strip());
            } else {
                e.put("line", 1);
                e.put("column", 1);
                e.put("message", line);
            }
            e.put("severity", "error");
            out.add(e);
        }
        return out;
    }

    /** Parsed script metrics (see {@link #analyze}). */
    private record Analysis(int statements, int loops, int maxNesting) {}

    private static long costUnits(Analysis a, int objects) {
        int base = Math.max(1, objects);
        int exp = Math.max(1, a.loops > 0 ? a.maxNesting : 0);
        // Guard against overflow for large populations/exponents.
        double cost = (double) a.statements * Math.pow(base, exp);
        if (cost >= Long.MAX_VALUE) {
            return Long.MAX_VALUE;
        }
        return (long) Math.ceil(cost);
    }

    /** Parse ANTLR "line N:M message" lines into structured error entries. */
    /**
     * The parser sees the normalised source (no {@code !}, no comments, no blank lines, one statement per
     * line), so its (line, column) refer to that text. Map each error back to the 1-based line and 1-based
     * column in the ORIGINAL script. The parser's column is 0-based within the statement text. An error
     * past the last statement (for example an unexpected end) is reported at the end of the last one.
     */
    private static List<Map<String, Object>> mapErrorsToOriginal(List<Map<String, Object>> errors, List<SrcStmt> stmts) {
        if (stmts.isEmpty()) {
            return errors;
        }
        for (Map<String, Object> e : errors) {
            int nl = (Integer) e.get("line");
            int nc = (Integer) e.get("column");
            if (nl < 1) {
                continue; // unparsed message: nothing to map
            }
            SrcStmt st = stmts.get(Math.min(nl, stmts.size()) - 1);
            int within = nl > stmts.size() ? st.text().length() : Math.max(0, Math.min(nc, st.text().length()));
            // For a joined multi-line compound block, map the error to the ORIGINAL line of the inner
            // statement whose span in the joined text contains the error column; else the opening line.
            if (!st.inners().isEmpty()) {
                Inner hit = null;
                for (Inner in : st.inners()) {
                    if (within >= in.start()) {
                        hit = in; // last inner whose text starts at or before the error column
                    } else {
                        break;
                    }
                }
                if (hit != null) {
                    int col = within - hit.start();
                    col = Math.max(0, Math.min(col, hit.text().length()));
                    e.put("line", hit.line());
                    e.put("column", hit.col() + col + 1);
                    continue;
                }
            }
            e.put("line", st.line());
            e.put("column", st.col() + within + 1);
        }
        return errors;
    }

    private static List<Map<String, Object>> parseErrors(String text) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return out;
        }
        for (String raw : text.split("\n")) {
            String line = raw.strip();
            if (line.isEmpty() || line.equals("Compilation failed.")) {
                continue;
            }
            Matcher m = ANTLR_ERROR.matcher(line);
            Map<String, Object> e = new LinkedHashMap<>();
            if (m.find()) {
                e.put("line", Integer.parseInt(m.group(1)));
                e.put("column", Integer.parseInt(m.group(2)));
                e.put("message", m.group(3).strip());
            } else {
                // Keep the raw text if the "line N:M" format does not match.
                e.put("line", 0);
                e.put("column", 0);
                e.put("message", line);
            }
            out.add(e);
        }
        return out;
    }


    /**
     * Count statement/loop/nesting metrics over the AST by walking every field
     * reflectively (the public AST API exposes getters for most, but not all,
     * container nodes). A node counts as a <em>statement</em> if it is an
     * {@link ASTStatement} that is neither a pure sequence wrapper nor an empty
     * statement. Nesting is measured over iteration/conditional nodes only.
     */
    private static Analysis analyze(ASTStatement root) {
        Counter c = new Counter();
        walk(root, 0, c);
        return new Analysis(c.statements, c.loops, c.maxNesting);
    }

    private static final class Counter {
        int statements;
        int loops;
        int maxNesting;
    }

    private static void walk(ASTStatement node, int nesting, Counter c) {
        if (node == null) {
            return;
        }
        String simple = node.getClass().getSimpleName();
        boolean isSequence = simple.equals("ASTSequenceStatement");
        boolean isEmpty = simple.equals("ASTEmptyStatement");
        boolean isLoop = simple.equals("ASTIterationStatement");
        boolean isConditional = simple.equals("ASTConditionalExecutionStatement");

        if (!isSequence && !isEmpty) {
            c.statements++;
        }
        if (isLoop) {
            c.loops++;
        }
        int childNesting = nesting;
        if (isLoop || isConditional) {
            childNesting = nesting + 1;
            c.maxNesting = Math.max(c.maxNesting, childNesting);
        }
        for (ASTStatement child : children(node)) {
            walk(child, childNesting, c);
        }
    }

    /** Collect child {@link ASTStatement}s of any AST node via reflection. */
    private static List<ASTStatement> children(ASTStatement node) {
        List<ASTStatement> out = new ArrayList<>();
        for (Class<?> k = node.getClass(); k != null && k != Object.class; k = k.getSuperclass()) {
            for (Field f : k.getDeclaredFields()) {
                Object v;
                try {
                    f.setAccessible(true);
                    v = f.get(node);
                } catch (RuntimeException | ReflectiveOperationException e) {
                    continue;
                }
                if (v instanceof ASTStatement s) {
                    out.add(s);
                } else if (v instanceof List<?> list) {
                    for (Object o : list) {
                        if (o instanceof ASTStatement s) {
                            out.add(s);
                        }
                    }
                }
            }
        }
        return out;
    }

    /**
     * Run the pre-flight analysis and refuse the script if it fails a budget
     * limit. Returns the {@link Analysis} for a syntactically valid, within-
     * budget script. For a syntax error it returns {@code null} after populating
     * {@code errors}; the caller must then abort without executing anything.
     *
     * @throws HostException {@code ValueError} if a budget limit is exceeded.
     */
    private Analysis preflight(String script, List<Map<String, Object>> errorsOut) {
        Map<String, Object> v = validateSoil(script);
        int bytes = (Integer) v.get("bytes");
        if (bytes > ScriptBudget.MAX_BYTES) {
            throw new HostException(HostException.VALUE_ERROR,
                    "script too large or complex: MAX_BYTES, bytes=" + bytes
                            + " limit=" + ScriptBudget.MAX_BYTES);
        }
        if (!(Boolean) v.get("ok")) {
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> errs = (List<Map<String, Object>>) v.get("errors");
            errorsOut.addAll(errs);
            return null;
        }
        int statements = (Integer) v.get("statements");
        int maxNesting = (Integer) v.get("max_nesting");
        int loops = (Integer) v.get("loops");
        if (statements > ScriptBudget.MAX_STATEMENTS) {
            throw new HostException(HostException.VALUE_ERROR,
                    "script too large or complex: MAX_STATEMENTS, statements=" + statements
                            + " limit=" + ScriptBudget.MAX_STATEMENTS);
        }
        if (maxNesting > ScriptBudget.MAX_NESTING) {
            throw new HostException(HostException.VALUE_ERROR,
                    "script too large or complex: MAX_NESTING, max_nesting=" + maxNesting
                            + " limit=" + ScriptBudget.MAX_NESTING);
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> est = (Map<String, Object>) v.get("estimate");
        long cost = ((Number) est.get("cost_units")).longValue();
        if (cost > ScriptBudget.MAX_COST_UNITS) {
            throw new HostException(HostException.VALUE_ERROR,
                    "script too large or complex: MAX_COST_UNITS, cost_units=" + cost
                            + " limit=" + ScriptBudget.MAX_COST_UNITS);
        }
        return new Analysis(statements, loops, maxNesting);
    }

    // ---- run_soil -------------------------------------------------------------

    /**
     * Execute a SOIL script one statement at a time, bounded in three ways:
     *
     * <ol>
     *   <li><b>Pre-flight.</b> The whole script is parsed and measured first
     *       ({@link #validateSoil}). A script that exceeds any {@link ScriptBudget}
     *       limit is refused with {@link HostException} ({@code ValueError})
     *       <em>before any statement runs</em>. A syntax error yields
     *       {@code ok:false, statements_executed:0} and the {@code errors} list,
     *       again without executing anything.</li>
     *   <li><b>Deadline.</b> {@link #setDeadline} (default 60&nbsp;s) is checked
     *       before each statement; on expiry — or on {@link Thread#interrupt()} —
     *       the run stops, reports {@code ok:false} with error type
     *       {@code Timeout} and {@code statements_executed N}, and keeps the state
     *       the executed prefix produced.</li>
     *   <li><b>Coalesced invariants.</b> Per-statement invariant evaluation (for
     *       {@link StatementDelta}s) happens only while the script has at most
     *       {@link ScriptBudget#PER_STATEMENT_DELTA_LIMIT} statements; above that
     *       invariants are evaluated once after the last statement and the single
     *       delta is marked {@code coalesced}.</li>
     * </ol>
     *
     * <p>A statement refused by a precondition (or whose postcondition fails) is
     * reported as a structured refusal — not an exception — and the session stays
     * usable for the next statement. Compile/evaluation errors are collected per
     * statement.
     *
     * <p>This two-argument form evaluates read-only shell lines in place
     * ({@code evaluate_queries} defaults to {@code true}); see
     * {@link #runSoil(String, boolean, boolean)}.
     */
    public Map<String, Object> runSoil(String script, boolean verbose) {
        return runSoil(script, verbose, true);
    }

    /**
     * Like {@link #runSoil(String, boolean)}, but with explicit control over
     * whether read-only USE-shell lines are <em>evaluated in place</em> (J09).
     *
     * <p>When {@code evaluateQueries} is {@code true} (the default of the
     * two-argument form), a recognised read-only shell line is evaluated at its
     * position in the script and its answer returned under the result's
     * {@code queries} list, in script order:
     * <ul>
     *   <li>{@code ?expr} (kind {@code "query"}) and {@code :expr} (kind
     *       {@code "type"}) are evaluated read-only with the same OCL evaluator as
     *       {@link #eval}, but against the running SOIL variable environment, so a
     *       variable bound by an earlier {@code !new}/{@code !... :=} resolves. The
     *       entry carries {@code expr} and the {@link #eval}-shaped
     *       {@code value}/{@code type}/{@code undefined}, or {@code error} when the
     *       expression does not compile/evaluate (an error never fails the script
     *       and never stops later statements).</li>
     *   <li>{@code check [-d -v -a]} (kind {@code "check"}) runs
     *       {@link #check(boolean)} at that point (no state change); the entry
     *       carries {@code ok}, {@code invariants_total}, {@code failures} and
     *       {@code failed} (with offenders). A check that finds violations is a
     *       normal result, not an error.</li>
     * </ul>
     * Each entry also carries {@code line} (1-based original line) and
     * {@code after_statement} (the 1-based index of the last executed statement
     * before the line, {@code 0} when none). The {@code queries} list is always
     * present (empty when nothing was evaluated) and capped at
     * {@link #MAX_EVALUATED_QUERIES} entries; evaluations beyond the cap are
     * skipped and counted in {@code queries_skipped}. Each evaluation honours the
     * run deadline just like a statement. Evaluated lines are not statements (not
     * counted, no delta) and are not listed under {@code ignored_shell_lines}. The
     * non-evaluable shell lines ({@code c}/{@code exit}/{@code quit}/{@code help}/
     * {@code info}) are still skipped and reported under
     * {@code ignored_shell_lines} exactly as in J08.
     *
     * <p>When {@code evaluateQueries} is {@code false} the behaviour is exactly
     * J08's: no shell line is evaluated, the {@code queries} list is empty, and
     * every recognised shell line (including {@code ?}/{@code :}/{@code check}) is
     * listed under {@code ignored_shell_lines}.
     */
    public Map<String, Object> runSoil(String script, boolean verbose, boolean evaluateQueries) {
        requireModel();
        if (script == null) {
            throw new HostException(HostException.VALUE_ERROR, "script is null");
        }

        List<Map<String, Object>> refusals = new ArrayList<>();
        List<Map<String, Object>> errors = new ArrayList<>();

        // Layer 1 & 2: pre-flight. Throws ValueError for a budget breach; returns
        // null (with errors populated) for a syntax error. Either way, nothing
        // below runs: we never half-execute a script that failed pre-flight.
        Analysis analysis = preflight(script, errors);
        if (analysis == null) {
            Map<String, Object> refused = new LinkedHashMap<>();
            refused.put("run", true);
            refused.put("statements_executed", 0);
            refused.put("ok", false);
            refused.put("refusals", refusals);
            refused.put("errors", errors);
            List<SrcStmt> shell = new ArrayList<>();
            for (SrcStmt st : splitStatementsWithPositions(script)) {
                if (st.isShell()) {
                    shell.add(st);
                }
            }
            putIgnoredShellLines(refused, shell);
            refused.put("queries", new ArrayList<>());
            refused.put("queries_skipped", 0);
            return refused;
        }

        // Layer 4: coalesce invariant evaluation for large scripts.
        boolean coalesce = !forcePerStatementDeltas
                && analysis.statements() > ScriptBudget.PER_STATEMENT_DELTA_LIMIT;

        long deadlineNanos = System.nanoTime() + deadline.toNanos();
        boolean timedOut = false;
        boolean budgetHit = false;
        int executed = 0;
        int index = 0;
        runDeadlineNanos = deadlineNanos;
        runAssignments = 0;
        List<SrcStmt> shellLines = new ArrayList<>();
        List<Map<String, Object>> queries = new ArrayList<>();
        int queriesSkipped = 0;

        try {
        for (SrcStmt src : splitStatementsWithPositions(script)) {
            if (src.isShell()) {
                // A read-only shell line (?, :, check): with evaluate_queries true, evaluate it in place
                // at its position (after_statement = the count of executed statements so far) and return
                // the answer under queries; never counted as a statement, never in ignored_shell_lines.
                // Everything else (c/exit/quit/help/info), and ALL shell lines when evaluate_queries is
                // false, is skipped and reported under ignored_shell_lines exactly as in J08.
                if (evaluateQueries && src.isEvaluableShell()) {
                    // Honour the deadline for an evaluation just like a statement.
                    if (Thread.currentThread().isInterrupted() || System.nanoTime() >= deadlineNanos) {
                        timedOut = true;
                        break;
                    }
                    if (queries.size() >= MAX_EVALUATED_QUERIES) {
                        queriesSkipped++;
                        continue;
                    }
                    queries.add(evaluateShellLine(src, executed, verbose));
                    continue;
                }
                shellLines.add(src);
                continue;
            }
            if (src.blockError() != null) {
                continue; // cannot happen after preflight, but never execute a sentinel
            }
            String statement = src.text();
            // Layer 3: deadline / interrupt check BEFORE each statement.
            if (Thread.currentThread().isInterrupted() || System.nanoTime() >= deadlineNanos) {
                timedOut = true;
                break;
            }
            index++;
            RefusalCapturingHandler handler = new RefusalCapturingHandler();
            system.registerPPCHandlerOverride(handler);
            StringWriter err = new StringWriter();
            MStatement compiled;
            try {
                compiled = SoilCompiler.compileStatement(
                        model, system.state(), system.getVariableEnvironment(),
                        statement, "<run_soil>", new PrintWriter(err), verbose);
            } catch (Exception e) {
                errors.add(blockError(index, src, "compile error: " + firstLine(e.getMessage()), null));
                continue;
            }
            if (compiled == null) {
                String msg = err.toString().strip();
                errors.add(blockError(index, src,
                        msg.isEmpty() ? "statement did not compile" : firstLine(msg), err.toString()));
                continue;
            }
            executed++;
            installInterruptGuard();
            statementChecks = 0;
            try {
                system.execute(compiled);
            } catch (Exception ex) {
                HostInterrupted hi = hostInterrupt(ex);
                if (hi != null) {
                    // The guard ended a loop inside this statement: thread interrupt, host deadline
                    // (reported as Timeout) or the loop-assignment budget (BudgetExceeded).
                    if (hi.budgetExceeded()) {
                        budgetHit = true;
                    } else {
                        timedOut = true;
                    }
                    break;
                }
                // A pre/postcondition refusal is wrapped in an MSystemException by
                // execute(); our PPC handler captured the details and the whole
                // statement was rolled back, so the session stays usable.
                if (handler.refused()) {
                    refusals.add(refusalFrom(index, statement, handler));
                } else {
                    // Keep the full (multi-line) USE message here: a protocol
                    // state machine refusal ("No valid transition ... Target
                    // state invariant result: false") carries its reason on the
                    // lines after the first, which an author needs to see.
                    String msg = ex.getMessage();
                    errors.add(blockError(index, src,
                            msg == null ? "error" : msg.strip(), msg));
                }
            }
            if (!coalesce) {
                emitDelta(index, statement, false, 1);
            }
        }
        } finally {
            runDeadlineNanos = Long.MAX_VALUE;
        }

        if (coalesce && executed > 0) {
            // One coalesced delta after the last executed statement.
            emitDelta(executed, "<coalesced " + executed + " statements>", true, executed);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("run", true);
        result.put("statements_executed", executed);
        result.put("ok", !timedOut && !budgetHit && refusals.isEmpty() && errors.isEmpty());
        result.put("refusals", refusals);
        result.put("errors", errors);
        putIgnoredShellLines(result, shellLines);
        result.put("queries", queries);
        result.put("queries_skipped", queriesSkipped);
        if (timedOut) {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("type", "Timeout");
            e.put("message", "deadline exceeded after " + executed + " statements; "
                    + "state of the executed prefix is kept and the session stays usable");
            e.put("statements_executed", executed);
            result.put("error", e);
        }
        if (budgetHit) {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("type", "BudgetExceeded");
            e.put("message", "script too complex: MAX_LOOP_ASSIGNMENTS, assignments=" + runAssignments
                    + " limit=" + assignmentBudget + " after " + executed + " statements; "
                    + "state of the executed prefix is kept and the session stays usable");
            e.put("statements_executed", executed);
            result.put("error", e);
        }
        return result;
    }

    /**
     * Evaluate one read-only shell line (J09) at its position in the script and build its {@code queries}
     * entry. {@code afterStatement} is the number of SOIL statements executed before this line (its
     * {@code after_statement}). A {@code ?}/{@code :} line is evaluated against the running SOIL variable
     * environment so variables bound by earlier statements resolve; a compile/evaluation failure is
     * recorded under {@code error} (it never throws, never fails the script). A {@code check} line runs
     * {@link #check(boolean)} at this point with no state change.
     */
    private Map<String, Object> evaluateShellLine(SrcStmt src, int afterStatement, boolean verbose) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("line", src.line());
        entry.put("after_statement", afterStatement);
        if (src.shellKind() == ShellKind.CHECK) {
            entry.put("kind", "check");
            try {
                Map<String, Object> c = check(verbose);
                entry.put("ok", c.get("ok"));
                entry.put("invariants_total", c.get("invariants_total"));
                entry.put("failures", c.get("failures"));
                entry.put("failed", c.get("failed"));
            } catch (RuntimeException e) {
                entry.put("error", errorShape(firstLine(e.getMessage())));
            }
            return entry;
        }
        // QUERY (?) or TYPE (:): strip the leading marker and evaluate the OCL expression read-only.
        boolean type = src.shellKind() == ShellKind.TYPE;
        entry.put("kind", type ? "type" : "query");
        String raw = src.text().strip();
        String expr = raw.isEmpty() ? raw : raw.substring(1).strip(); // drop the leading ? or :
        entry.put("expr", expr);
        Map<String, Object> ev = evalInScript(expr);
        if (ev.containsKey("error")) {
            entry.put("error", ev.get("error"));
        } else {
            entry.put("value", ev.get("value"));
            entry.put("type", ev.get("type"));
            entry.put("undefined", ev.get("undefined"));
        }
        return entry;
    }

    /** A {@code {type, message}} error map matching the shape {@link #eval}/tool failures use. */
    private static Map<String, Object> errorShape(String message) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("type", HostException.USE_ERROR);
        e.put("message", message == null ? "error" : message);
        return e;
    }

    /**
     * Evaluate an OCL expression read-only against the current state <em>and the running SOIL variable
     * environment</em> (so a variable bound by an earlier {@code !new a ...}/{@code !a.x := ...} resolves,
     * unlike {@link #eval}, which binds no SOIL variables). Returns an {@link #eval}-shaped
     * {@code {value, type, undefined}} map on success, or {@code {error:{type, message}}} on a
     * compile/evaluation failure. Never throws: a bad query is returned, not raised.
     */
    private Map<String, Object> evalInScript(String ocl) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (ocl == null || ocl.isBlank()) {
            out.put("error", errorShape("empty expression"));
            return out;
        }
        VarBindings vb = system.getVariableEnvironment().constructVarBindings();
        StringWriter err = new StringWriter();
        Expression expr;
        try {
            expr = OCLCompiler.compileExpression(
                    model, system.state(), ocl, "<run_soil_query>", new PrintWriter(err), vb);
        } catch (Exception e) {
            out.put("error", errorShape("OCL compile error: " + firstLine(e.getMessage())));
            return out;
        }
        if (expr == null) {
            out.put("error", errorShape("OCL compile error: " + firstLine(err.toString())));
            return out;
        }
        Value value;
        try {
            value = new Evaluator().eval(expr, system.state(), vb);
        } catch (Exception e) {
            out.put("error", errorShape("OCL evaluation error: " + firstLine(e.getMessage())));
            return out;
        }
        out.put("value", value == null ? "Undefined" : value.toString());
        out.put("type", value == null ? "OclVoid" : value.type().shortName());
        out.put("undefined", value == null || value.isUndefined());
        return out;
    }

    private void emitDelta(int index, String statement, boolean coalesced, int covers) {
        Map<String, String> now = evaluateInvariantStatuses(system.state());
        List<StatementDelta.Change> changes = new ArrayList<>();
        for (Map.Entry<String, String> e : now.entrySet()) {
            String prev = lastInvariantStatus.get(e.getKey());
            if (prev == null || !prev.equals(e.getValue())) {
                changes.add(new StatementDelta.Change(e.getKey(), prev, e.getValue()));
            }
        }
        lastInvariantStatus = now;
        StatementDelta delta = new StatementDelta(index, statement, changes, coalesced, covers);
        for (DeltaListener l : deltaListeners) {
            try {
                l.onDelta(delta);
            } catch (RuntimeException re) {
                LOG.log(Level.WARNING, "delta listener threw", re);
            }
        }
    }

    private Map<String, Object> error(int index, String statement, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("statement_index", index);
        m.put("statement", statement);
        m.put("message", message == null ? "error" : message);
        return m;
    }

    /**
     * Build a run error for one statement, attaching a {@code line} that, for a joined multi-line compound
     * block, points at the ORIGINAL line of the offending inner statement. The inner line is found from the
     * compiler's {@code line N:M} column within the joined one-liner (mapped through the block's recorded
     * inner spans); when no column is available or none matches, it falls back to the block's opening line.
     * For a plain statement {@code line} is simply its source line.
     */
    private Map<String, Object> blockError(int index, SrcStmt src, String message, String rawErrorText) {
        Map<String, Object> m = error(index, src.text(), message);
        int line = src.line();
        int column = src.col() + 1;
        if (!src.inners().isEmpty() && rawErrorText != null) {
            int col = columnWithinJoined(rawErrorText);
            if (col >= 0) {
                Inner hit = null;
                for (Inner in : src.inners()) {
                    if (col >= in.start()) {
                        hit = in;
                    } else {
                        break;
                    }
                }
                if (hit != null) {
                    line = hit.line();
                    int within = Math.max(0, Math.min(col - hit.start(), hit.text().length()));
                    column = hit.col() + within + 1;
                }
            }
        }
        m.put("line", line);
        m.put("column", column);
        return m;
    }

    /** {@code <source>:LINE:COL:} position in a SOIL compile/eval error (COL is a 0-based column). */
    private static final Pattern SOIL_POS = Pattern.compile(":(\\d+):(\\d+):");

    /**
     * Extract the 0-based column within the joined one-liner from a SOIL compile/eval error message. The
     * compiler emits two shapes: ANTLR {@code line N:M ...} and {@code <source>:L:C: ...}. In both the line
     * is always 1 (the joined statement is one physical line), so only the column matters. Returns -1 when
     * no position is present.
     */
    private static int columnWithinJoined(String text) {
        if (text == null) {
            return -1;
        }
        Matcher antlr = ANTLR_ERROR.matcher(text);
        if (antlr.find()) {
            return Integer.parseInt(antlr.group(2));
        }
        Matcher pos = SOIL_POS.matcher(text);
        if (pos.find()) {
            return Integer.parseInt(pos.group(2));
        }
        return -1;
    }

    private Map<String, Object> refusalFrom(int index, String statement, RefusalCapturingHandler h) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("statement_index", index);
        m.put("statement", statement);
        m.put("kind", h.kind);
        m.put("operation", h.operation);
        m.put("conditions", h.failedConditions);
        return m;
    }

    private static String firstLine(String s) {
        if (s == null) {
            return "error";
        }
        int nl = s.indexOf('\n');
        return nl < 0 ? s.strip() : s.substring(0, nl).strip();
    }

    /**
     * Split a SOIL script into statements: one per non-blank, non-comment line.
     * Lines beginning with {@code --} are comments. Block comments
     * ({@code /*...*}{@code /}) are stripped. A single leading {@code !} (the
     * USE <em>shell</em> prefix for state-changing commands) is removed, since
     * the SOIL statement grammar used by {@code SoilCompiler} does not include
     * it. This keeps the memory footprint bounded even for large scripts (each
     * statement is handled, then discarded).
     */
    static List<String> splitStatements(String script) {
        List<String> out = new ArrayList<>();
        for (SrcStmt st : splitStatementsWithPositions(script)) {
            if (st.blockError() == null && !st.isShell()) {
                out.add(st.text());
            }
        }
        return out;
    }

    /**
     * The original 1-based source line of every statement, in the same order as
     * {@link #splitStatements} and therefore as the {@code statementIndex} of the
     * {@link StatementDelta}s emitted by {@link #runSoil} and as the
     * {@code statement_index} of the {@code errors}/{@code refusals} entries in a
     * run result. A delta's {@code statementIndex} is 1-based, so its source line
     * is {@code statementLines(script).get(statementIndex - 1)}.
     *
     * <p>Additive: this exposes, for the LSP, the line information that
     * {@link #splitStatementsWithPositions} already computes for the (package-private)
     * error mapper. It executes nothing and does not touch session state.
     *
     * @param script the SOIL script exactly as it will be passed to {@link #runSoil}
     * @return one 1-based line number per runnable statement, in run order
     * @throws HostException {@code ValueError} if {@code script} is null
     */
    public static List<Integer> statementLines(String script) {
        if (script == null) {
            throw new HostException(HostException.VALUE_ERROR, "script is null");
        }
        List<Integer> out = new ArrayList<>();
        for (SrcStmt st : splitStatementsWithPositions(script)) {
            if (st.blockError() == null && !st.isShell()) {
                out.add(st.line());
            }
        }
        return out;
    }

    /**
     * One normalised statement with where it came from: {@code line} is the 1-based line of the ORIGINAL
     * script and {@code col} the 0-based character offset of {@code text} within that line (after
     * indentation, the leading {@code !} and any space after it).
     *
     * <p>For a multi-line compound block ({@code !for ... do}/.../{@code !end} and friends) joined into
     * the single one-line form USE executes, {@code line}/{@code col} point at the <em>opening</em> line
     * and {@code inners} records each inner statement's text and the original line/col it came from, so an
     * error inside the block can be mapped back to the line the author wrote it on. {@code inners} is empty
     * for a plain statement and for a single-line compound (which is already in the form USE runs).
     *
     * <p>{@code blockError} is non-null only for the sentinel entry produced when a compound block has no
     * matching {@code end}: it carries the message {@code unterminated compound statement} and
     * {@code line}/{@code col} are the opening statement's. A sentinel is not a runnable statement
     * ({@link #splitStatements} and {@link #statementLines} skip it); {@link #validateSoil} turns it into an
     * {@code ok:false} error reported before anything runs.
     *
     * <p>{@code shellHint} is non-null only for a <em>shell-only</em> line (J08): a USE-shell command such
     * as {@code ?expr}, {@code :expr}, {@code check [-d -v -a]}, a bare {@code c}, {@code exit}/{@code quit},
     * {@code help} or {@code info ...}, recognised at compound-block depth 0. It carries the one-sentence
     * hint for the result's {@code ignored_shell_lines}. Such an entry is not SOIL: it is never compiled,
     * executed or counted ({@link #splitStatements} and {@link #statementLines} skip it, {@link #runSoil}
     * does not execute it, and {@link #validateSoil}/{@link #runSoil} report it under
     * {@code ignored_shell_lines}). {@code text} is the original line's text (after indentation), unchanged.
     *
     * <p>{@code shellKind} (J09) classifies a shell line for {@link #runSoil}'s {@code evaluate_queries}
     * mode: {@link ShellKind#QUERY} for {@code ?expr}, {@link ShellKind#TYPE} for {@code :expr},
     * {@link ShellKind#CHECK} for {@code check [...]}, and {@link ShellKind#OTHER} for the rest
     * ({@code c}/{@code exit}/{@code quit}/{@code help}/{@code info}). It is {@code null} for a non-shell
     * entry. {@code validateSoil} ignores {@code shellKind} entirely (it evaluates nothing); {@code runSoil}
     * with {@code evaluate_queries} true evaluates the read-only kinds ({@code QUERY}/{@code TYPE}/
     * {@code CHECK}) in place and leaves only {@link ShellKind#OTHER} under {@code ignored_shell_lines}.
     */
    record SrcStmt(String text, int line, int col, List<Inner> inners, String blockError,
                   String shellHint, ShellKind shellKind) {
        SrcStmt(String text, int line, int col) {
            this(text, line, col, List.of(), null, null, null);
        }

        SrcStmt(String text, int line, int col, List<Inner> inners, String blockError) {
            this(text, line, col, inners, blockError, null, null);
        }

        /** True when this entry is a shell-only line to be skipped and reported, not SOIL. */
        boolean isShell() {
            return shellHint != null;
        }

        /** True when this shell line is one {@link #runSoil} can evaluate in place (query/type/check). */
        boolean isEvaluableShell() {
            return shellKind == ShellKind.QUERY || shellKind == ShellKind.TYPE
                    || shellKind == ShellKind.CHECK;
        }
    }

    /** Classification of a USE-shell-only line for {@link #runSoil}'s {@code evaluate_queries} mode (J09). */
    enum ShellKind {
        /** {@code ?expr}: an OCL query, evaluated read-only. */
        QUERY,
        /** {@code :expr}: the shell's type query, evaluated read-only. */
        TYPE,
        /** {@code check [-d -v -a]}: run all invariants/multiplicities read-only at this point. */
        CHECK,
        /** {@code c}/{@code exit}/{@code quit}/{@code help}/{@code info}: never evaluated, always skipped. */
        OTHER
    }

    /**
     * One inner statement of a joined compound block: its normalised {@code text} (leading {@code !}
     * removed), the 1-based {@code line} and 0-based {@code col} it came from in the ORIGINAL script, and
     * {@code start}, the 0-based offset of this inner statement's text within the joined block
     * {@link SrcStmt#text()}.
     */
    record Inner(String text, int line, int col, int start) {
    }

    /** The compound-opener keywords and their matching terminator; all close with {@code end}. */
    private static boolean opensCompound(String stmt) {
        return startsWithKeyword(stmt, "for") || startsWithKeyword(stmt, "if")
                || startsWithKeyword(stmt, "while");
    }

    /** True if {@code stmt} (already {@code !}-stripped, stripped) begins with keyword {@code kw} as a word. */
    private static boolean startsWithKeyword(String stmt, String kw) {
        if (!stmt.startsWith(kw)) {
            return false;
        }
        if (stmt.length() == kw.length()) {
            return true;
        }
        char next = stmt.charAt(kw.length());
        return !(Character.isLetterOrDigit(next) || next == '_');
    }

    // ---- shell-only line recognition (J08) ------------------------------------

    /** One-sentence hint for an ignored {@code ?}/{@code :} (OCL query) shell line. */
    static final String SHELL_HINT_QUERY = "evaluated by use_run_soil (use use_eval for an ad-hoc query)";
    /** One-sentence hint for an ignored {@code check} shell line. */
    static final String SHELL_HINT_CHECK = "evaluated by use_run_soil (use use_check for an ad-hoc check)";
    /** One-sentence hint for an ignored {@code c}/{@code exit}/{@code quit}/{@code help} shell line. */
    static final String SHELL_HINT_NOT_NEEDED = "not needed through the tools";
    /** One-sentence hint for an ignored {@code info} shell line. */
    static final String SHELL_HINT_INFO = "use use_describe_model or use_get_state";

    /** The note added to a result whose {@code ignored_shell_lines} is non-empty. */
    static final String IGNORED_SHELL_LINES_NOTE =
            "USE-shell-only lines (?, :, check, c, exit/quit, help, info) were skipped, not run as SOIL; "
            + "they are never executed or counted. use_run_soil evaluates ? / : / check in place "
            + "(evaluate_queries, default true) and returns them under queries; use_validate_soil never "
            + "evaluates. Use use_eval for a ? / : query and use_check for a check.";

    /** Maximum number of {@code ignored_shell_lines} entries reported; beyond this the list is truncated. */
    static final int MAX_IGNORED_SHELL_LINES = 200;

    /** Maximum number of read-only shell lines {@link #runSoil} evaluates per script (J09); the rest are counted in {@code queries_skipped}. */
    static final int MAX_EVALUATED_QUERIES = 200;

    /** {@code check} optionally followed only by {@code -d}/{@code -v}/{@code -a} flags, in any combination. */
    private static final Pattern SHELL_CHECK =
            Pattern.compile("check(\\s+-[dva])*\\s*");

    /**
     * The one-sentence hint for a USE-shell-only line, or {@code null} when {@code stripped} is an ordinary
     * SOIL statement. {@code stripped} is a non-blank, non-comment line already trimmed of leading
     * whitespace, with its {@code '...'} strings and trailing {@code --} comment blanked to spaces (so a
     * {@code ?} or {@code check} inside a string or comment never counts) <em>and</em> right-trimmed.
     *
     * <p>Recognised (the whole line, after blanking and trimming, must be one of):
     * <ul>
     *   <li>{@code ?} followed by anything (an OCL query) &mdash; hint {@link #SHELL_HINT_QUERY};</li>
     *   <li>{@code :} followed by anything (the shell's type query) &mdash; hint {@link #SHELL_HINT_QUERY};</li>
     *   <li>{@code check} alone or with only {@code -d}/{@code -v}/{@code -a} flags &mdash;
     *       hint {@link #SHELL_HINT_CHECK};</li>
     *   <li>a bare {@code c}, or {@code exit}/{@code quit}/{@code help} alone &mdash;
     *       hint {@link #SHELL_HINT_NOT_NEEDED};</li>
     *   <li>{@code info} alone or {@code info ...} &mdash; hint {@link #SHELL_HINT_INFO}.</li>
     * </ul>
     * A line that merely <em>starts</em> with {@code check} but carries other text ({@code checkpoint := 1},
     * {@code check.x := 2}) is not a shell line (the {@code check} word must stand alone or be followed by
     * whitespace and flags only); likewise {@code c} must be the whole line ({@code checkpoint}, an object
     * named {@code check1}, or {@code c} inside a statement are all SOIL). This recogniser is only applied
     * to lines that did <em>not</em> carry a leading {@code !} (a {@code !} line is always SOIL) and only at
     * compound-block depth 0 (inside a block every line is part of the SOIL statement).
     */
    static String shellHint(String stripped) {
        String s = stripped;
        if (s.isEmpty()) {
            return null;
        }
        char first = s.charAt(0);
        if (first == '?' || first == ':') {
            return SHELL_HINT_QUERY;
        }
        if (SHELL_CHECK.matcher(s).matches()) {
            return SHELL_HINT_CHECK;
        }
        if (s.equals("c") || s.equals("exit") || s.equals("quit") || s.equals("help")) {
            return SHELL_HINT_NOT_NEEDED;
        }
        if (s.equals("info") || startsWithKeyword(s, "info")) {
            return SHELL_HINT_INFO;
        }
        return null;
    }

    /**
     * Classify a USE-shell-only line (J09), or {@code null} when {@code stripped} is ordinary SOIL. The
     * input is the same string/comment-blanked, trimmed text {@link #shellHint(String)} takes, so this and
     * {@code shellHint} agree on exactly which lines are shell lines. {@link ShellKind#QUERY} for
     * {@code ?expr}, {@link ShellKind#TYPE} for {@code :expr}, {@link ShellKind#CHECK} for a {@code check}
     * line, and {@link ShellKind#OTHER} for {@code c}/{@code exit}/{@code quit}/{@code help}/{@code info}.
     */
    static ShellKind shellKind(String stripped) {
        String s = stripped;
        if (s.isEmpty()) {
            return null;
        }
        char first = s.charAt(0);
        if (first == '?') {
            return ShellKind.QUERY;
        }
        if (first == ':') {
            return ShellKind.TYPE;
        }
        if (SHELL_CHECK.matcher(s).matches()) {
            return ShellKind.CHECK;
        }
        if (s.equals("c") || s.equals("exit") || s.equals("quit") || s.equals("help")) {
            return ShellKind.OTHER;
        }
        if (s.equals("info") || startsWithKeyword(s, "info")) {
            return ShellKind.OTHER;
        }
        return null;
    }

    /**
     * Net compound-block nesting change contributed by a single normalised line:
     * {@code (#for + #if + #while) - #end}. Keywords inside {@code '...'} string literals and after an
     * {@code --} comment do not count (they are blanked first).
     */
    private static int netNesting(String stmt) {
        String s = blankStringsAndComments(stmt);
        int net = 0;
        java.util.regex.Matcher m =
                Pattern.compile("(?<![A-Za-z0-9_])(for|if|while|end)(?![A-Za-z0-9_])").matcher(s);
        while (m.find()) {
            if (m.group(1).equals("end")) {
                net--;
            } else {
                net++;
            }
        }
        return net;
    }

    /**
     * Remove a real trailing {@code --} line comment (and the whitespace before it) from a statement,
     * respecting {@code '...'} string literals so a {@code --} inside quotes is kept. Used only when
     * joining the lines of a multi-line compound block onto one physical line, where an inner line's
     * trailing comment would otherwise comment out the rest of the joined statement (including its
     * closing {@code end}). A {@code --} inside a string is not a comment and is left intact.
     */
    private static String stripTrailingComment(String s) {
        boolean inStr = false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (inStr) {
                if (ch == '\\') {
                    i++;
                } else if (ch == '\'') {
                    inStr = false;
                }
            } else if (ch == '\'') {
                inStr = true;
            } else if (ch == '-' && i + 1 < s.length() && s.charAt(i + 1) == '-') {
                return s.substring(0, i).stripTrailing();
            }
        }
        return s;
    }

    /**
     * an {@code --} line comment to end of string, so a keyword scan never trips on {@code end}/{@code for}
     * inside quotes or a comment. USE SOIL strings use single quotes with {@code \'} escaping.
     */
    private static String blankStringsAndComments(String s) {
        char[] c = s.toCharArray();
        boolean inStr = false;
        for (int i = 0; i < c.length; i++) {
            if (inStr) {
                if (c[i] == '\\' && i + 1 < c.length) {
                    c[i] = ' ';
                    c[i + 1] = ' ';
                    i++;
                } else if (c[i] == '\'') {
                    inStr = false;
                    c[i] = ' ';
                } else {
                    c[i] = ' ';
                }
            } else if (c[i] == '\'') {
                inStr = true;
                c[i] = ' ';
            } else if (c[i] == '-' && i + 1 < c.length && c[i + 1] == '-') {
                for (int j = i; j < c.length; j++) {
                    c[j] = ' ';
                }
                break;
            }
        }
        return new String(c);
    }

    /**
     * Like {@link #splitStatements} but keeps the original line and column of every statement, so that
     * errors found in the normalised source can be reported where the author wrote them. Block comments
     * are blanked (spaces, newlines kept) and not deleted, so line numbers and columns stay true.
     *
     * <p>A compound statement ({@code !for ... do}, {@code !if ... then}, {@code !while ... do}) whose
     * matching {@code end} is on a <em>later</em> line is joined into the single one-line form USE
     * executes: inner statements lose any leading {@code !}, are separated by {@code ;}, and the closing
     * {@code !end}/{@code end} becomes a trailing {@code end}. Nesting is allowed. A single-line compound
     * (its {@code end} on the same line) is left exactly as written, one statement. A compound with no
     * matching {@code end} yields a sentinel {@link SrcStmt} ({@code blockError} set) on the opening line.
     */
    static List<SrcStmt> splitStatementsWithPositions(String script) {
        StringBuilder blanked = new StringBuilder(script.length());
        java.util.regex.Matcher bm = Pattern.compile("(?s)/\\*.*?\\*/").matcher(script);
        int last = 0;
        while (bm.find()) {
            blanked.append(script, last, bm.start());
            for (int i = bm.start(); i < bm.end(); i++) {
                blanked.append(script.charAt(i) == '\n' ? '\n' : ' ');
            }
            last = bm.end();
        }
        blanked.append(script, last, script.length());
        List<SrcStmt> out = new ArrayList<>();
        String[] lines = blanked.toString().split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            Stripped sl = stripLine(lines[i]);
            if (sl == null) {
                continue;
            }
            // Shell-only line (J08): recognised only at compound-block depth 0 (this is the top-level loop,
            // so depth is 0 here) and only when the line carried NO leading '!' (a '!' line is always SOIL).
            // Detection runs on the string/comment-blanked text so a '?' or 'check' inside a string literal
            // or a trailing '--' comment never counts. A shell line is skipped, not SOIL: never compiled,
            // executed or counted; it is reported under the result's ignored_shell_lines. 'text' is the
            // original line (trimmed), so the author sees exactly what they wrote.
            if (!sl.bang) {
                String probe = blankStringsAndComments(sl.text).stripTrailing();
                String hint = shellHint(probe);
                if (hint != null) {
                    out.add(new SrcStmt(sl.raw, i + 1, sl.offset, List.of(), null, hint, shellKind(probe)));
                    continue;
                }
            }
            // A plain line, or a single-line compound (net nesting back to <=0 on this line): one statement.
            if (!opensCompound(sl.text) || netNesting(sl.text) <= 0) {
                out.add(new SrcStmt(sl.text, i + 1, sl.offset));
                continue;
            }
            // Multi-line compound: collect following lines until nesting returns to zero. USE's SOIL
            // statement grammar accepts a ';' before every inner construct (statement, nested opener or
            // 'end'), including redundant ';' right after do/then/else and right before end (verified in
            // USE 7.5.0), so a uniform " ; " join is always well-formed for arbitrary nesting.
            StringBuilder joined = new StringBuilder(stripTrailingComment(sl.text));
            List<Inner> inners = new ArrayList<>();
            int depth = netNesting(sl.text); // > 0 here
            int j = i + 1;
            boolean closed = false;
            for (; j < lines.length; j++) {
                Stripped in = stripLine(lines[j]);
                if (in == null) {
                    continue;
                }
                depth += netNesting(in.text);
                String innerText = stripTrailingComment(in.text);
                int start = joined.length() + 3; // text begins after the " ; " separator
                joined.append(" ; ").append(innerText);
                inners.add(new Inner(innerText, j + 1, in.offset, start));
                if (depth <= 0) {
                    closed = true;
                    break;
                }
            }
            if (closed) {
                out.add(new SrcStmt(joined.toString(), i + 1, sl.offset, inners, null));
                i = j; // skip the consumed lines (loop's i++ moves past the closing 'end')
            } else {
                out.add(new SrcStmt(sl.text, i + 1, sl.offset, List.of(),
                        "unterminated compound statement"));
                // Consume the rest: there is nothing runnable after an unterminated opener.
                i = lines.length;
            }
        }
        return out;
    }

    /** A line after indentation/comment/{@code !} handling: {@code text} is the statement, {@code offset} its 0-based column. Null for blank/comment-only lines. */
    /**
     * A line after indentation/comment/{@code !} handling: {@code text} is the statement (leading {@code !}
     * removed), {@code offset} its 0-based column, {@code bang} whether the line carried a leading {@code !}
     * (such a line is always SOIL, never a shell-only line), and {@code raw} the original line trimmed of
     * surrounding whitespace (what a shell-only line reports as its {@code text}). Null for blank/comment
     * lines.
     */
    private record Stripped(String text, int offset, boolean bang, String raw) {
    }

    private static Stripped stripLine(String raw) {
        int offset = leadingWhitespace(raw);
        String line = raw.strip();
        if (line.isEmpty() || line.startsWith("--")) {
            return null;
        }
        String original = line;
        boolean bang = false;
        if (line.startsWith("!")) {
            bang = true;
            String rest = line.substring(1);
            offset += 1 + leadingWhitespace(rest);
            line = rest.strip();
            if (line.isEmpty()) {
                return null;
            }
        }
        return new Stripped(line, offset, bang, original);
    }

    private static int leadingWhitespace(String s) {
        int n = 0;
        while (n < s.length() && Character.isWhitespace(s.charAt(n))) {
            n++;
        }
        return n;
    }

    // ---- check ----------------------------------------------------------------

    /**
     * Check all invariants and multiplicities against the current state. An
     * invariant that evaluates to {@code undefined} counts as a violation.
     */
    public Map<String, Object> check(boolean verbose) {
        requireModel();
        List<InvariantStatus> statuses = invariants();
        List<Map<String, Object>> failed = new ArrayList<>();
        int failures = 0;
        for (InvariantStatus s : statuses) {
            if (s.isFailure()) {
                failures++;
                Map<String, Object> f = new LinkedHashMap<>();
                f.put("name", s.name());
                f.put("status", s.status());
                f.put("offenders", s.offenders());
                failed.add(f);
            }
        }

        StringWriter sw = new StringWriter();
        boolean structureOk = system.state().checkStructure(new PrintWriter(sw));
        List<String> structureViolations = new ArrayList<>();
        if (!structureOk) {
            for (String line : sw.toString().split("\n")) {
                String l = line.strip();
                if (!l.isEmpty()) {
                    structureViolations.add(l);
                }
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", failures == 0 && structureViolations.isEmpty());
        result.put("invariants_total", statuses.size());
        result.put("failures", failures);
        result.put("failed", failed);
        result.put("structure_violations", structureViolations);
        if (verbose) {
            List<Map<String, Object>> allInv = new ArrayList<>();
            for (InvariantStatus s : statuses) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", s.name());
                m.put("status", s.status());
                m.put("offenders", s.offenders());
                allInv.add(m);
            }
            result.put("invariants", allInv);
        }
        return result;
    }

    /** The label on the {@code state_invariants} section (and its {@code state_invariants_note}). */
    static final String STATE_INVARIANTS_NOTE =
            "evaluated by use-tools; USE's own check does not evaluate state invariants";

    /**
     * Like {@link #check(boolean)} but always reports a {@code state_invariants}
     * section (possibly empty) that use-tools evaluates itself, since USE's own
     * {@code check} ignores protocol state invariants (see
     * {@code spike-sm/FINDINGS.md} §11). Each entry is
     * {@code {object, machine, state, invariant, status}} for the invariant of an
     * object's <em>current</em> state, with {@code status} one of
     * {@code satisfied | violated | undefined} (an undefined body counts as
     * violated, as for class invariants).
     *
     * <p>When {@code includeStateInvariants} is {@code false} (the default), the
     * class-invariant verdict — {@code ok}, {@code failures}, {@code failed} — is
     * exactly what USE reports, and {@code state_invariants} is informational
     * only. When {@code true}, every {@code violated}/{@code undefined} state
     * invariant is additionally counted in {@code failures}, appended to
     * {@code failed} with {@code kind:"state_invariant"}, and forces {@code ok}
     * to {@code false}. A {@code state_invariants_note} documents that this
     * section is use-tools' own, not USE's.
     */
    public Map<String, Object> check(boolean verbose, boolean includeStateInvariants) {
        Map<String, Object> result = check(verbose);
        List<Map<String, Object>> stateInvs = stateInvariants();
        result.put("state_invariants", stateInvs);
        result.put("state_invariants_note", STATE_INVARIANTS_NOTE);

        if (includeStateInvariants) {
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> failed = (List<Map<String, Object>>) result.get("failed");
            int extra = 0;
            for (Map<String, Object> si : stateInvs) {
                String status = String.valueOf(si.get("status"));
                if (InvariantStatus.VIOLATED.equals(status)
                        || InvariantStatus.UNDEFINED.equals(status)) {
                    extra++;
                    Map<String, Object> f = new LinkedHashMap<>();
                    f.put("kind", "state_invariant");
                    f.put("object", si.get("object"));
                    f.put("machine", si.get("machine"));
                    f.put("state", si.get("state"));
                    f.put("invariant", si.get("invariant"));
                    f.put("status", status);
                    failed.add(f);
                }
            }
            if (extra > 0) {
                int failures = ((Number) result.get("failures")).intValue() + extra;
                result.put("failures", failures);
                result.put("ok", false);
            }
        }
        return result;
    }

    // ---- state invariants -----------------------------------------------------

    /**
     * Evaluate the invariant of the <em>current</em> state of every protocol
     * state machine instance of every object, with {@code self} bound to the
     * object, using the same evaluator as for class invariants. Returns one entry
     * {@code {object, machine, state, invariant, status}} per (object, machine)
     * whose current state has an invariant; a state without an invariant (or a
     * machine with no current state) contributes no entry.
     *
     * <p>{@code status} is {@code satisfied} when the invariant evaluates to
     * {@code true}, {@code violated} when it is {@code false}, and
     * {@code undefined} when the body is undefined or fails to evaluate (an
     * undefined body counts as violated for a check, as for class invariants).
     *
     * <p>USE's own {@code check} does not evaluate these (a direct attribute write
     * can break a current state's invariant while {@code oclIsInState} stays true
     * and {@code check} stays clean); this method is use-tools' own evaluation.
     */
    public List<Map<String, Object>> stateInvariants() {
        requireModel();
        MSystemState state = system.state();
        List<Map<String, Object>> out = new ArrayList<>();
        for (MObject o : sortedObjects(state)) {
            MObjectState os = o.state(state);
            for (MProtocolStateMachineInstance inst : os.getProtocolStateMachinesInstances()) {
                MProtocolStateMachine sm = inst.getProtocolStateMachine();
                MRegion region = sm.getDefaultRegion();
                MState current = region == null ? null : inst.getCurrentState(region);
                if (current == null) {
                    continue;
                }
                Object invExpr = current.getStateInvariant();
                if (invExpr == null) {
                    continue;
                }
                String invText = String.valueOf(invExpr).strip();
                if (invText.isEmpty()) {
                    continue;
                }
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("object", o.name());
                entry.put("machine", sm.name());
                entry.put("state", current.name());
                entry.put("invariant", invText);
                entry.put("status", evaluateStateInvariant(o, current.getStateInvariant(), state));
                out.add(entry);
            }
        }
        return out;
    }

    /**
     * Evaluate a state invariant {@link Expression} with {@code self} bound to
     * the given object against the current state. Returns {@code satisfied},
     * {@code violated} or {@code undefined} (an evaluation failure, or an
     * undefined body, yields {@code undefined}). The invariant expression is the
     * one USE compiled for the state ({@link MState#getStateInvariant()}), so no
     * recompilation is needed; only {@code self} is bound at evaluation time.
     */
    private String evaluateStateInvariant(MObject obj, Expression invExpr, MSystemState state) {
        if (invExpr == null) {
            return InvariantStatus.UNDEFINED;
        }
        try {
            VarBindings vb = new VarBindings(state);
            vb.push("self", new ObjectValue(obj.cls(), obj));
            Value v = new Evaluator().eval(invExpr, state, vb);
            if (v == null || v.isUndefined()) {
                return InvariantStatus.UNDEFINED;
            }
            if (v instanceof BooleanValue bv && bv.isTrue()) {
                return InvariantStatus.SATISFIED;
            }
            return InvariantStatus.VIOLATED;
        } catch (Exception e) {
            return InvariantStatus.UNDEFINED;
        }
    }

    // ---- invariants -----------------------------------------------------------

    /** Evaluate every class invariant against the current state right now. */
    public List<InvariantStatus> invariants() {
        requireModel();
        MSystemState state = system.state();
        List<InvariantStatus> out = new ArrayList<>();
        Evaluator evaluator = new Evaluator();
        for (MClassInvariant inv : model.classInvariants()) {
            String status;
            List<String> offenders = List.of();
            try {
                Value v = evaluator.eval(inv.expandedExpression(), state);
                if (v == null || v.isUndefined()) {
                    status = InvariantStatus.UNDEFINED;
                } else if (v instanceof BooleanValue bv && bv.isTrue()) {
                    status = InvariantStatus.SATISFIED;
                } else {
                    status = InvariantStatus.VIOLATED;
                    offenders = offenders(inv, state, evaluator);
                }
            } catch (Exception e) {
                status = InvariantStatus.UNDEFINED;
            }
            out.add(new InvariantStatus(inv.qualifiedName(), status, offenders));
        }
        return out;
    }

    private List<String> offenders(MClassInvariant inv, MSystemState state, Evaluator evaluator) {
        try {
            Expression viol = inv.getExpressionForViolatingInstances();
            if (viol == null) {
                return List.of();
            }
            Value v = evaluator.eval(viol, state);
            List<String> names = new ArrayList<>();
            if (v instanceof CollectionValue cv) {
                for (Value elem : cv) {
                    if (elem instanceof ObjectValue ov) {
                        names.add(((MObject) ov.value()).name());
                    }
                }
            } else if (v instanceof ObjectValue ov) {
                names.add(((MObject) ov.value()).name());
            }
            return names;
        } catch (Exception e) {
            return List.of();
        }
    }

    private Map<String, String> evaluateInvariantStatuses(MSystemState state) {
        Map<String, String> out = new LinkedHashMap<>();
        Evaluator evaluator = new Evaluator();
        for (MClassInvariant inv : model.classInvariants()) {
            String status;
            try {
                Value v = evaluator.eval(inv.expandedExpression(), state);
                if (v == null || v.isUndefined()) {
                    status = InvariantStatus.UNDEFINED;
                } else if (v instanceof BooleanValue bv && bv.isTrue()) {
                    status = InvariantStatus.SATISFIED;
                } else {
                    status = InvariantStatus.VIOLATED;
                }
            } catch (Exception e) {
                status = InvariantStatus.UNDEFINED;
            }
            out.put(inv.qualifiedName(), status);
        }
        return out;
    }

    /**
     * The invariants that hold in the current state only vacuously (N4b): their
     * context class has no instance, or for every instance their top-level
     * {@code forAll} ranges over an empty collection, their {@code implies}
     * premise is false, or their {@code if} guard (with {@code else true}) is
     * false. Qualified name to a one-line reason; invariants whose vacuity the
     * probe cannot decide are absent. Read-only. See {@link Vacuity}.
     */
    public Map<String, String> vacuousInvariants() {
        requireModel();
        return Vacuity.of(model, system.state());
    }

    // ---- eval -----------------------------------------------------------------

    /** Evaluate a read-only OCL expression against the current state. */
    public Map<String, Object> eval(String ocl) {
        requireModel();
        if (ocl == null || ocl.isBlank()) {
            throw new HostException(HostException.VALUE_ERROR, "ocl expression is empty");
        }
        StringWriter err = new StringWriter();
        Expression expr;
        try {
            expr = OCLCompiler.compileExpression(
                    model, system.state(), ocl, "<eval>", new PrintWriter(err),
                    new VarBindings(system.state()));
        } catch (Exception e) {
            throw new HostException(HostException.USE_ERROR,
                    "OCL compile error: " + firstLine(e.getMessage()), e);
        }
        if (expr == null) {
            throw new HostException(HostException.USE_ERROR,
                    "OCL compile error: " + firstLine(err.toString()));
        }
        Value value;
        try {
            value = new Evaluator().eval(expr, system.state());
        } catch (Exception e) {
            throw new HostException(HostException.USE_ERROR,
                    "OCL evaluation error: " + firstLine(e.getMessage()), e);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ocl", ocl);
        result.put("value", value == null ? "Undefined" : value.toString());
        result.put("type", value == null ? "OclVoid" : value.type().shortName());
        result.put("undefined", value == null || value.isUndefined());
        return result;
    }

    // ---- get_state ------------------------------------------------------------

    /**
     * Return the current state: objects (with attribute values) and links,
     * optionally filtered by class names and/or object names.
     */
    public Map<String, Object> getState(List<String> classes, List<String> objects) {
        requireModel();
        boolean allClasses = classes == null || classes.isEmpty();
        boolean allObjects = objects == null || objects.isEmpty();
        MSystemState state = system.state();

        List<Map<String, Object>> objOut = new ArrayList<>();
        for (MObject o : sortedObjects(state)) {
            if (!allClasses && !classes.contains(o.cls().name())) {
                continue;
            }
            if (!allObjects && !objects.contains(o.name())) {
                continue;
            }
            Map<String, Object> om = new LinkedHashMap<>();
            om.put("name", o.name());
            om.put("class", o.cls().name());
            Map<String, Object> attrs = new LinkedHashMap<>();
            MObjectState os = o.state(state);
            for (MAttribute a : o.cls().allAttributes()) {
                Value v = os.attributeValue(a);
                attrs.put(a.name(), v == null ? "Undefined" : v.toString());
            }
            om.put("attributes", attrs);
            om.put("states", currentStates(os));
            objOut.add(om);
        }

        List<Map<String, Object>> linkOut = new ArrayList<>();
        for (MAssociation assoc : model.associations()) {
            for (MLink link : state.linksOfAssociation(assoc).links()) {
                List<String> ends = new ArrayList<>();
                for (MObject o : link.linkedObjects()) {
                    ends.add(o.name());
                }
                if (!allObjects && ends.stream().noneMatch(objects::contains)) {
                    continue;
                }
                if (!allClasses && link.linkedObjects().stream()
                        .noneMatch(o -> classes.contains(o.cls().name()))) {
                    continue;
                }
                Map<String, Object> lm = new LinkedHashMap<>();
                lm.put("association", assoc.name());
                lm.put("ends", ends);
                linkOut.add(lm);
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("objects", objOut);
        result.put("links", linkOut);
        result.put("hash", stateHash(objOut, linkOut));
        return result;
    }

    private List<MObject> sortedObjects(MSystemState state) {
        List<MObject> list = new ArrayList<>(state.allObjects());
        list.sort((a, b) -> a.name().compareTo(b.name()));
        return list;
    }

    /**
     * The current state of each protocol state machine instance of an object, as
     * {@code [{machine, state}]}. Empty when the object's class has no state
     * machine. A machine whose current state is not yet set (no {@code create}
     * transition taken) contributes {@code state:null}.
     */
    private static List<Map<String, Object>> currentStates(MObjectState os) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (MProtocolStateMachineInstance inst : os.getProtocolStateMachinesInstances()) {
            MProtocolStateMachine sm = inst.getProtocolStateMachine();
            MRegion region = sm.getDefaultRegion();
            MState current = region == null ? null : inst.getCurrentState(region);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("machine", sm.name());
            m.put("state", current == null ? null : current.name());
            out.add(m);
        }
        return out;
    }

    private Map<String, Object> stateCounts() {
        MSystemState state = system.state();
        int links = 0;
        for (MAssociation a : model.associations()) {
            links += state.linksOfAssociation(a).size();
        }
        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("objects", state.allObjects().size());
        counts.put("links", links);
        counts.put("hash", stateHashFromLive(state));
        return counts;
    }

    private String stateHashFromLive(MSystemState state) {
        StringBuilder sb = new StringBuilder();
        for (MObject o : sortedObjects(state)) {
            sb.append(o.name()).append(':').append(o.cls().name());
            MObjectState os = o.state(state);
            for (MAttribute a : o.cls().allAttributes()) {
                Value v = os.attributeValue(a);
                sb.append('|').append(a.name()).append('=').append(v == null ? "Undefined" : v.toString());
            }
            sb.append(';');
        }
        for (MAssociation assoc : model.associations()) {
            for (MLink link : state.linksOfAssociation(assoc).links()) {
                sb.append(assoc.name()).append('(');
                for (MObject o : link.linkedObjects()) {
                    sb.append(o.name()).append(',');
                }
                sb.append(")");
            }
        }
        return Integer.toHexString(sb.toString().hashCode());
    }

    private String stateHash(List<Map<String, Object>> objects, List<Map<String, Object>> links) {
        return Integer.toHexString((objects.toString() + links).hashCode());
    }

    // ---- snapshot / restore ---------------------------------------------------

    /**
     * Save the current state under a name. The snapshot is the replayable SOIL
     * history USE records for the executed state-changing statements.
     */
    public Map<String, Object> snapshot(String name) {
        requireModel();
        String snapName = (name == null || name.isBlank())
                ? "snap" + (snapshots.size() + 1) : name;
        StringWriter sw = new StringWriter();
        system.writeSoilStatements(new PrintWriter(sw));
        snapshots.put(snapName, sw.toString());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("name", snapName);
        result.put("state", stateCounts());
        return result;
    }

    /**
     * Restore the session to a previously saved snapshot: reset the system and
     * replay the recorded SOIL history. The resulting state equals the one
     * captured at snapshot time.
     */
    public Map<String, Object> restore(String name) {
        requireModel();
        if (name == null || !snapshots.containsKey(name)) {
            throw new HostException(HostException.VALUE_ERROR,
                    "unknown snapshot: " + name + "; known: " + snapshots.keySet());
        }
        String history = snapshots.get(name);
        system.reset();
        // Re-register the event log on the fresh state (reset keeps the bus).
        for (String statement : splitStatements(history)) {
            StringWriter err = new StringWriter();
            MStatement compiled;
            try {
                compiled = SoilCompiler.compileStatement(
                        model, system.state(), system.getVariableEnvironment(),
                        statement, "<restore>", new PrintWriter(err), false);
                if (compiled != null) {
                    system.execute(compiled);
                }
            } catch (Exception e) {
                throw new HostException(HostException.USE_ERROR,
                        "failed to replay snapshot statement '" + statement + "': "
                                + firstLine(e.getMessage()), e);
            }
        }
        this.lastInvariantStatus = evaluateInvariantStatuses(system.state());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("name", name);
        result.put("restored", true);
        result.put("state", stateCounts());
        return result;
    }

    // ---- events ---------------------------------------------------------------

    /** The last {@code last} recorded events (all if {@code last <= 0}). */
    public List<EventLog.Entry> events(int last) {
        requireModel();
        return last <= 0 ? eventLog.all() : eventLog.last(last);
    }

    /**
     * All recorded events so far, or an empty list when no model is loaded.
     * Unlike {@link #events(int)} this never throws, so the provenance layer can
     * dump the event log after every call, including calls made before (or that
     * fail to) load a model.
     */
    public List<EventLog.Entry> eventsSafe() {
        return eventLog == null ? List.of() : eventLog.all();
    }

    // ---- live resource rendering (J04) ---------------------------------------

    /** The most recent events rendered into a live resource. */
    public static final int EVENTS_RESOURCE_LIMIT = 200;

    /**
     * Render the {@code use://state} live resource: the current objects (with
     * attribute values) and links, plus a {@code hash}. Before any model is
     * loaded this returns a clear empty document ({@code loaded:false}, empty
     * {@code objects}/{@code links}) rather than throwing, so a subscriber can
     * read the resource at any time.
     *
     * <p>The returned map uses insertion-ordered keys and only JSON-native
     * values (maps, lists, strings, booleans, numbers), so {@link dev.usemcp.Json}
     * can serialise it deterministically. Object and link order is stable (objects
     * sorted by name), so two renders of the same state produce byte-identical
     * JSON — the property {@link dev.usemcp.LiveResources} relies on to diff.
     */
    public Map<String, Object> stateResource() {
        Map<String, Object> doc = new LinkedHashMap<>();
        if (system == null || model == null) {
            doc.put("loaded", false);
            doc.put("objects", List.of());
            doc.put("links", List.of());
            doc.put("hash", "empty");
            return doc;
        }
        Map<String, Object> state = getState(null, null);
        doc.put("loaded", true);
        doc.put("objects", state.get("objects"));
        doc.put("links", state.get("links"));
        doc.put("hash", state.get("hash"));
        return doc;
    }

    /**
     * Render the {@code use://invariants} live resource: one entry per class
     * invariant with its qualified {@code name}, {@code status}
     * ({@code satisfied | violated | undefined}) and {@code offenders}. Before any
     * model is loaded this returns a clear empty document ({@code loaded:false},
     * empty {@code invariants}) rather than throwing.
     */
    public Map<String, Object> invariantsResource() {
        Map<String, Object> doc = new LinkedHashMap<>();
        if (system == null || model == null) {
            doc.put("loaded", false);
            doc.put("invariants", List.of());
            doc.put("state_invariants", List.of());
            return doc;
        }
        List<Map<String, Object>> invs = new ArrayList<>();
        for (InvariantStatus s : invariants()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", s.name());
            m.put("status", s.status());
            m.put("offenders", s.offenders());
            invs.add(m);
        }
        doc.put("loaded", true);
        doc.put("invariants", invs);
        doc.put("state_invariants", stateInvariants());
        return doc;
    }

    /**
     * Render the {@code use://events} live resource: the last
     * {@value #EVENTS_RESOURCE_LIMIT} recorded USE events, oldest first, each with
     * {@code seq}, {@code kind}, {@code detail} and {@code timestamp}. Before any
     * model is loaded this returns a clear empty document ({@code loaded:false},
     * empty {@code events}) rather than throwing.
     */
    public Map<String, Object> eventsResource() {
        Map<String, Object> doc = new LinkedHashMap<>();
        List<EventLog.Entry> entries = (eventLog == null)
                ? List.of() : eventLog.last(EVENTS_RESOURCE_LIMIT);
        List<Map<String, Object>> out = new ArrayList<>();
        for (EventLog.Entry e : entries) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("seq", e.seq());
            m.put("kind", e.kind());
            m.put("detail", e.detail());
            m.put("timestamp", e.timestamp());
            out.add(m);
        }
        doc.put("loaded", system != null && model != null);
        doc.put("events", out);
        return doc;
    }

    // ---- lifecycle ------------------------------------------------------------

    @Override
    public void close() {
        if (system != null) {
            try {
                system.getEventBus().unregister(eventLog);
            } catch (RuntimeException e) {
                LOG.log(Level.DEBUG, "event bus already clean", e);
            }
        }
        model = null;
        system = null;
        eventLog = null;
        modelPath = null;
        snapshots.clear();
        lastInvariantStatus = Map.of();
    }

    private void requireModel() {
        if (system == null || model == null) {
            throw new HostException(HostException.VALUE_ERROR,
                    "no model loaded; call load_model first");
        }
    }

    // ---- interrupt guard ------------------------------------------------------

    /**
     * Thrown by {@link InterruptGuardEnv} when the running thread has been interrupted, the run
     * deadline has passed, or (J10) the per-run loop-assignment budget is exhausted
     * ({@link #budgetExceeded()}).
     */
    static final class HostInterrupted extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final boolean budget;

        HostInterrupted(boolean budget) {
            super(budget ? "loop budget exceeded" : "interrupted", null, false, false);
            this.budget = budget;
        }

        boolean budgetExceeded() {
            return budget;
        }
    }

    /** Test hook (J10 mutation test): when false the guard is not installed. */
    static volatile boolean guardEnabled = true;

    /** Deadline of the current runSoil call (System.nanoTime base); read by the guard. */
    private volatile long runDeadlineNanos = Long.MAX_VALUE;
    /** Variable assignments counted so far in the current runSoil call. */
    private long runAssignments;
    /**
     * Guard calls in the current statement. The host deadline is only consulted from the
     * {@link #DEADLINE_CHECK_FROM}th call of one statement on, so an ordinary short statement is
     * never cut in the middle (the between-statement check covers it); only a loop reaches it.
     */
    private long statementChecks;
    private static final long DEADLINE_CHECK_FROM = 1024;
    /** Assignment budget of the current runSoil call. */
    private long assignmentBudget = ScriptBudget.MAX_LOOP_ASSIGNMENTS;

    /** Test hook: override the per-run loop-assignment budget. */
    void setAssignmentBudgetForTest(long n) {
        this.assignmentBudget = n;
    }

    /**
     * A variable environment that ends a running SOIL statement when the thread is
     * interrupted, the run deadline passes, or the per-run assignment budget is spent.
     * USE's {@code while} loop has no check of its own, but it evaluates its condition
     * (which builds the variable bindings) on every iteration and assigns in its body,
     * so a guard here bounds a runaway single-line loop. Without it the loop keeps
     * running, and growing the undo log (about 150 MB/s), until the caller's timeout.
     */
    private final class InterruptGuardEnv extends VariableEnvironment {
        InterruptGuardEnv(VariableEnvironment from, MSystemState state) {
            super(from, state);
        }

        @Override
        public org.tzi.use.uml.ocl.value.VarBindings constructVarBindings() {
            check(false);
            return super.constructVarBindings();
        }

        @Override
        public org.tzi.use.uml.ocl.value.Value assign(String name, org.tzi.use.uml.ocl.value.Value v) {
            check(true);
            return super.assign(name, v);
        }

        private void check(boolean counts) {
            if (Thread.currentThread().isInterrupted()
                    || (++statementChecks >= DEADLINE_CHECK_FROM && System.nanoTime() >= runDeadlineNanos)) {
                throw new HostInterrupted(false);
            }
            if (counts && ++runAssignments > assignmentBudget) {
                throw new HostInterrupted(true);
            }
        }
    }

    /**
     * Replace the session's variable environment by an {@link InterruptGuardEnv} (once;
     * MSystem swaps the environment on reset and variation end, so this is called before
     * each statement). Best effort: if USE's private field cannot be reached the host
     * behaves as before and a runaway loop cannot be interrupted.
     */
    private void installInterruptGuard() {
        if (!guardEnabled) {
            return;
        }
        try {
            VariableEnvironment cur = system.getVariableEnvironment();
            if (cur instanceof InterruptGuardEnv) {
                return;
            }
            java.lang.reflect.Field f = MSystem.class.getDeclaredField("fVariableEnvironment");
            f.setAccessible(true);
            f.set(system, new InterruptGuardEnv(cur, system.state()));
        } catch (ReflectiveOperationException | RuntimeException e) {
            LOG.log(Level.DEBUG, "interrupt guard not installed", e);
        }
    }

    private static HostInterrupted hostInterrupt(Throwable t) {
        for (int i = 0; t != null && i < 10; i++, t = t.getCause()) {
            if (t instanceof HostInterrupted h) {
                return h;
            }
        }
        return null;
    }

    private static boolean isHostInterrupt(Throwable t) {
        for (int i = 0; t != null && i < 10; i++, t = t.getCause()) {
            if (t instanceof HostInterrupted) {
                return true;
            }
        }
        return false;
    }

    // ---- PPC handler ----------------------------------------------------------

    /**
     * A PPC handler that captures the failing operation and its failed
     * pre/postconditions, then throws the standard USE exception so that
     * {@code MSystem.execute} aborts and rolls the statement back cleanly. The
     * session is therefore usable for the next statement.
     */
    private static final class RefusalCapturingHandler implements PPCHandler {
        String kind;
        String operation;
        List<String> failedConditions = List.of();

        boolean refused() {
            return kind != null;
        }

        @Override
        public void handlePreConditions(MSystem system, MOperationCall call)
                throws PreConditionCheckFailedException {
            // USE invokes this handler for EVERY operation call, whether or not
            // the preconditions hold. Only a non-empty failed list is a refusal;
            // otherwise we must return normally so the operation proceeds (a
            // passing deposit must not be reported as a refusal).
            List<MPrePostCondition> failed = call.getFailedPreConditions();
            if (failed == null || failed.isEmpty()) {
                return;
            }
            kind = "precondition";
            operation = call.getOperation().name();
            failedConditions = names(failed);
            throw new PreConditionCheckFailedException(call);
        }

        @Override
        public void handlePostConditions(MSystem system, MOperationCall call)
                throws PostConditionCheckFailedException {
            List<MPrePostCondition> failed = call.getFailedPostConditions();
            if (failed == null || failed.isEmpty()) {
                return;
            }
            kind = "postcondition";
            operation = call.getOperation().name();
            failedConditions = names(failed);
            throw new PostConditionCheckFailedException(call);
        }

        @Override
        public void handleTransitionsPre(MSystem system, MOperationCall call)
                throws PreConditionCheckFailedException {
        }

        @Override
        public void handleTransitionsPost(MSystem system, MOperationCall call)
                throws PostConditionCheckFailedException {
        }

        private static List<String> names(List<MPrePostCondition> conds) {
            List<String> out = new ArrayList<>();
            if (conds != null) {
                for (MPrePostCondition c : conds) {
                    out.add(c.name());
                }
            }
            return out;
        }
    }
}
