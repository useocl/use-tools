package dev.usemcp;

import dev.usemcp.host.HostException;
import dev.usemcp.host.UseHost;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.spec.McpSchema;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * The eleven MCP tools that expose {@link UseHost}: the ten operations of the
 * Python reference server ({@code src/use_mcp/server.py}) plus the new
 * {@code use_validate_soil}.
 *
 * <p>Every tool forwards to the host through the single {@link UseWorker}.
 * A successful call returns the host result map as the call's
 * {@code structuredContent}. A failure is reported as a tool error (isError
 * true) whose text is the JSON {@code {"type": ..., "message": ...}} — matching
 * the Python server, which raises {@code ToolError(json.dumps(error))}.
 *
 * <p>Tool descriptions are copied verbatim from the interface's own operation
 * doc strings (see {@code vendor/agent-interface/useiface/session.py}).
 */
public final class UseTools {

    /** Interface operation doc strings, copied verbatim from useiface OPERATIONS. */
    static final String DOC_LOAD_MODEL = "Start (or restart) the single USE session on a model.";
    static final String DOC_DESCRIBE_MODEL =
            "Classes, attributes, operations with pre/postconditions, associations, invariants.";
    static final String DOC_RUN_SOIL =
            "Execute SOIL statements one by one. Refused calls are reported as structured refusals; "
            + "the session stays usable. Read-only USE-shell lines (?expr, :expr, check [-d -v -a]) are "
            + "evaluated in place (evaluate_queries, default true) and returned under queries in script "
            + "order; the rest (c, exit/quit, help, info) are skipped and listed under ignored_shell_lines. "
            + "Set evaluate_queries false to skip ? / : / check too (J08 behaviour). "
            + "Bounded at run time: the host deadline is also checked inside a single-line loop (error "
            + "type Timeout), and one call may perform at most 5,000,000 variable assignments (error type "
            + "BudgetExceeded; the executed prefix is kept, ok false).";
    static final String DOC_CHECK = "Check all invariants and multiplicities now.";
    static final String DOC_EVAL = "Evaluate an OCL query on the current state (read-only).";
    static final String DOC_GET_STATE = "Objects (with attribute values) and links of the current state.";
    static final String DOC_RENDER_VIEW =
            "Derive a PlantUML view from real USE state/events; writes .puml and .svg.";
    static final String DOC_SNAPSHOT = "Save the current state under a name.";
    static final String DOC_RESTORE = "Return the session to a snapshot (reset + reload).";
    static final String DOC_CLOSE = "End the USE process.";
    static final String DOC_VALIDATE_SOIL =
            "Syntax-check a SOIL script and estimate its cost without executing anything: parse the whole "
            + "script, report statements/loops/max_nesting and structured errors, and an upper-bound "
            + "cost estimate. USE-shell-only lines (?, :, check, c, exit/quit, help, info) are skipped, not "
            + "counted, and listed under ignored_shell_lines with a note; validate_soil never evaluates "
            + "them (use_run_soil evaluates ? / : / check in place). Use it before use_run_soil.";

    /** A tool: its MCP spec plus the handler mapping args to a host result map. */
    record ToolDef(McpSchema.Tool tool, Function<Map<String, Object>, Map<String, Object>> handler) {
    }

    private final UseWorker worker;
    private final List<Path> roots;
    private final Provenance provenance;
    private final List<ToolDef> defs;

    /**
     * Optional hook run after every tool call (success or error), on the
     * tool-call thread, with the call's exchange. J04 uses it to fire live
     * resource/logging notifications; unit tests leave it unset (no-op).
     */
    private java.util.function.Consumer<McpSyncServerExchange> postCallHook = exchange -> { };

    /** Backwards-compatible constructor used by unit tests: no roots, no provenance. */
    public UseTools(UseWorker worker) {
        this(worker, List.of(), null);
    }

    public UseTools(UseWorker worker, List<Path> roots, Provenance provenance) {
        this.worker = worker;
        this.roots = List.copyOf(roots);
        this.provenance = provenance;
        if (provenance != null) {
            provenance.recordRoots(this.roots);
        }
        this.defs = buildDefs();
    }

    /**
     * Install a hook run after every tool call, on the tool-call thread, with the
     * call's {@link McpSyncServerExchange}. Used by {@link Main} to wire the J04
     * {@link LiveResources} push path. A {@code null} hook is treated as a no-op.
     */
    public void setPostCallHook(java.util.function.Consumer<McpSyncServerExchange> hook) {
        this.postCallHook = (hook == null) ? exchange -> { } : hook;
    }

    /** All eleven tool specifications, in a stable declaration order. */
    public List<McpServerFeatures.SyncToolSpecification> specifications() {
        List<McpServerFeatures.SyncToolSpecification> specs = new ArrayList<>();
        for (ToolDef def : defs) {
            specs.add(toSpec(def));
        }
        return specs;
    }

    /** The tool definitions (package-private, for unit tests). */
    List<ToolDef> defs() {
        return defs;
    }

    /** Find a tool definition by name (package-private, for unit tests). */
    ToolDef def(String name) {
        for (ToolDef d : defs) {
            if (d.tool().name().equals(name)) {
                return d;
            }
        }
        throw new IllegalArgumentException("no such tool: " + name);
    }

    /**
     * Run a tool definition against the given arguments and map the outcome to a
     * {@link McpSchema.CallToolResult}: success carries the host result as
     * {@code structuredContent}; a {@link HostException} (or any other runtime
     * failure) becomes a tool error whose text is the JSON {@code {type,message}}.
     * Package-private so unit tests can exercise argument/error mapping directly.
     */
    McpSchema.CallToolResult invoke(ToolDef def, Map<String, Object> args) {
        Map<String, Object> callArgs = args == null ? Map.of() : args;
        long t0 = System.nanoTime();
        boolean ok = false;
        try {
            Map<String, Object> result = def.handler().apply(callArgs);
            ok = true;
            return success(result);
        } catch (HostException he) {
            return failure(he.type(), he.getMessage());
        } catch (RuntimeException re) {
            return failure("internal", String.valueOf(re.getMessage()));
        } finally {
            if (provenance != null) {
                long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
                provenance.recordCall(def.tool().name(), prune(callArgs), ok, elapsedMs);
                try {
                    provenance.writeEvents(worker.submit(host -> host.eventsSafe()));
                } catch (RuntimeException dumpFailure) {
                    // best effort: never let a provenance dump break the call
                }
            }
        }
    }

    /** Drop null-valued optional arguments so the recorded call is clean. */
    private static Map<String, Object> prune(Map<String, Object> args) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : args.entrySet()) {
            if (e.getValue() != null) {
                out.put(e.getKey(), e.getValue());
            }
        }
        return out;
    }

    // ---- tool definitions -----------------------------------------------------

    private List<ToolDef> buildDefs() {
        List<ToolDef> list = new ArrayList<>();

        list.add(new ToolDef(
                Schema.named("use_load_model", DOC_LOAD_MODEL)
                        .string("path", "path of a .use model").required("path").build(),
                args -> {
                    Path confined = confineFile(args.get("path"), "path");
                    return worker.submit(host -> host.loadModel(confined));
                }));

        list.add(new ToolDef(
                Schema.named("use_describe_model", DOC_DESCRIBE_MODEL)
                        .array("classes", "optional list of class names", "string").build(),
                args -> worker.submit(host -> host.describeModel(optStringList(args, "classes")))));

        list.add(new ToolDef(
                Schema.named("use_run_soil", DOC_RUN_SOIL)
                        .string("script", "SOIL text")
                        .string("file", "or a path to a .soil file")
                        .string("base_dir", "optional, for relative `read`/`open`")
                        .bool("verbose", "optional bool")
                        .bool("evaluate_queries",
                                "optional bool (default true): evaluate read-only ? / : / check lines in "
                                + "place and return them under queries; false skips them (J08)").build(),
                this::runSoil));

        list.add(new ToolDef(
                Schema.named("use_validate_soil", DOC_VALIDATE_SOIL)
                        .string("script", "SOIL text").required("script").build(),
                args -> worker.submit(host -> host.validateSoil(reqString(args, "script")))));

        list.add(new ToolDef(
                Schema.named("use_check", DOC_CHECK)
                        .bool("verbose", "optional bool")
                        .bool("include_state_invariants",
                                "optional bool (default false): also evaluate protocol state "
                                + "invariants (use-tools' own, since USE's check ignores them) and, "
                                + "when true, count violated/undefined ones as failures").build(),
                args -> worker.submit(host -> host.check(
                        optBool(args, "verbose", false),
                        optBool(args, "include_state_invariants", false)))));

        list.add(new ToolDef(
                Schema.named("use_eval", DOC_EVAL)
                        .string("ocl", "OCL expression").required("ocl").build(),
                args -> worker.submit(host -> host.eval(reqString(args, "ocl")))));

        list.add(new ToolDef(
                Schema.named("use_get_state", DOC_GET_STATE)
                        .array("classes", "optional filter", "string")
                        .array("objects", "optional filter", "string").build(),
                args -> worker.submit(host ->
                        host.getState(optStringList(args, "classes"), optStringList(args, "objects")))));

        list.add(new ToolDef(
                Schema.named("use_snapshot", DOC_SNAPSHOT)
                        .string("name", "optional").build(),
                args -> worker.submit(host -> host.snapshot(optString(args, "name")))));

        list.add(new ToolDef(
                Schema.named("use_restore", DOC_RESTORE)
                        .string("name", "snapshot name").required("name").build(),
                args -> worker.submit(host -> host.restore(reqString(args, "name")))));

        list.add(new ToolDef(
                Schema.named("use_render_view", DOC_RENDER_VIEW)
                        .enumString("kind", "class | object | sequence", "class", "object", "sequence")
                        .string("name", "optional file stem")
                        .string("format", "output format (default svg)").build(),
                UseTools::renderViewNotImplemented));

        list.add(new ToolDef(
                Schema.named("use_close", DOC_CLOSE).build(),
                args -> worker.submit(host -> {
                    host.close();
                    Map<String, Object> result = new LinkedHashMap<>();
                    result.put("closed", true);
                    return result;
                })));

        return list;
    }

    private Map<String, Object> runSoil(Map<String, Object> args) {
        String script = optString(args, "script");
        String file = optString(args, "file");
        if ((script == null) == (file == null)) {
            throw new HostException(HostException.VALUE_ERROR, "give exactly one of 'script' or 'file'");
        }
        // Confine base_dir (if given) to an existing directory inside a root,
        // before anything reads from it.
        if (args.get("base_dir") != null) {
            confineDir(args.get("base_dir"), "base_dir");
        }
        String soil = script;
        if (file != null) {
            Path fp = confineFile(args.get("file"), "file");
            try {
                soil = Files.readString(fp);
            } catch (Exception e) {
                throw new HostException(HostException.FILE_NOT_FOUND, "cannot read SOIL file: " + fp, e);
            }
        }
        boolean verbose = optBool(args, "verbose", false);
        boolean evaluateQueries = optBool(args, "evaluate_queries", true);
        final String finalSoil = soil;
        return worker.submit(host -> host.runSoil(finalSoil, verbose, evaluateQueries));
    }

    // ---- path confinement -----------------------------------------------------

    /**
     * Confine a file-path argument through {@link PathPolicy}. When no roots are
     * configured (the legacy unit-test constructor) the raw path is used as-is.
     */
    private Path confineFile(Object pathArg, String name) {
        if (roots.isEmpty()) {
            return Path.of(String.valueOf(pathArg));
        }
        return PathPolicy.confine(pathArg, roots);
    }

    /** Confine a {@code base_dir} argument through {@link PathPolicy}. */
    private Path confineDir(Object pathArg, String name) {
        if (roots.isEmpty()) {
            return Path.of(String.valueOf(pathArg));
        }
        return PathPolicy.confineDir(pathArg, roots);
    }

    /** No native renderer yet: fail cleanly with NotImplemented rather than crash. */
    private static Map<String, Object> renderViewNotImplemented(Map<String, Object> args) {
        throw new HostException("NotImplemented",
                "render_view is not implemented in the Java host yet "
                + "(kinds: class | object | sequence); use the Python server for views");
    }

    // ---- SDK plumbing ---------------------------------------------------------

    private McpServerFeatures.SyncToolSpecification toSpec(ToolDef def) {
        return McpServerFeatures.SyncToolSpecification.builder()
                .tool(def.tool())
                .callHandler((McpSyncServerExchange exchange, McpSchema.CallToolRequest request) -> {
                    McpSchema.CallToolResult result = invoke(def, request.arguments());
                    // After the call: fire live resource/logging notifications.
                    // Best-effort — a notification failure must not fail the call.
                    try {
                        postCallHook.accept(exchange);
                    } catch (RuntimeException re) {
                        // ignore: notifications are best effort
                    }
                    return result;
                })
                .build();
    }

    private static McpSchema.CallToolResult success(Map<String, Object> result) {
        Map<String, Object> structured = result != null ? result : Map.of();
        return McpSchema.CallToolResult.builder()
                .content(List.of(McpSchema.TextContent.builder(Json.write(structured)).build()))
                .structuredContent(structured)
                .isError(false)
                .build();
    }

    private static McpSchema.CallToolResult failure(String type, String message) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("type", type);
        error.put("message", message == null ? "" : message);
        String json = Json.write(error);
        return McpSchema.CallToolResult.builder()
                .content(List.of(McpSchema.TextContent.builder(json).build()))
                .isError(true)
                .build();
    }

    // ---- argument coercion (package-private for unit tests) -------------------

    static String reqString(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v == null) {
            throw new HostException(HostException.VALUE_ERROR, "missing required argument: " + key);
        }
        return String.valueOf(v);
    }

    static String optString(Map<String, Object> args, String key) {
        Object v = args.get(key);
        return v == null ? null : String.valueOf(v);
    }

    static boolean optBool(Map<String, Object> args, String key, boolean dflt) {
        Object v = args.get(key);
        if (v == null) {
            return dflt;
        }
        if (v instanceof Boolean b) {
            return b;
        }
        return Boolean.parseBoolean(String.valueOf(v));
    }

    @SuppressWarnings("unchecked")
    static List<String> optStringList(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v == null) {
            return null;
        }
        if (v instanceof List<?> list) {
            List<String> out = new ArrayList<>(list.size());
            for (Object o : list) {
                out.add(String.valueOf(o));
            }
            return out;
        }
        throw new HostException(HostException.VALUE_ERROR,
                "argument '" + key + "' must be a list of strings");
    }
}
