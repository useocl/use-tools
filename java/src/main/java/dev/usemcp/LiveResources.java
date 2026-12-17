package dev.usemcp;

import dev.usemcp.host.StatementDelta;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.spec.McpSchema;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Function;

/**
 * The J04 live-resource layer: three MCP resources rendered from the embedded
 * {@link dev.usemcp.host.UseHost}, served with subscription support, plus the
 * push side that fires {@code notifications/resources/updated} and per-statement
 * {@code notifications/message} (logging) after each tool call that changes
 * state.
 *
 * <h2>Resources</h2>
 * <ul>
 *   <li>{@code use://state} — objects (with attribute values), links and a hash;</li>
 *   <li>{@code use://invariants} — per invariant: name, status
 *       ({@code satisfied | violated | undefined}) and offenders;</li>
 *   <li>{@code use://events} — the last 200 recorded USE events.</li>
 * </ul>
 * All three are JSON ({@code application/json}); before a model is loaded each is
 * a clear empty document (not an error), so a subscriber may read at any time.
 *
 * <h2>Diffing and notifications</h2>
 * The read handlers and the push path both render through the single
 * {@link UseWorker} (USE is single-threaded). After a tool call the server
 * invokes {@link #afterToolCall}: it re-renders all three documents, compares the
 * JSON of each with the last one sent for that URI, and fires
 * {@link McpSyncServer#notifyResourcesUpdated} <em>only</em> for a resource whose
 * JSON changed. The SDK gates delivery by subscription and session, so an
 * unchanged resource, or a resource with no subscriber, produces no traffic.
 *
 * <h2>Back-pressure</h2>
 * Rendering and diffing happen on the tool-call (Reactor) thread <em>after</em>
 * {@link UseWorker#submit} has returned, so the USE worker thread is never
 * blocked waiting on a slow client. A resource that changed several times within
 * one tool call (a multi-statement {@code use_run_soil}) coalesces to a single
 * "updated" notification carrying the latest state; the accompanying logging
 * notification says so.
 *
 * <h2>Logging notifications</h2>
 * {@link dev.usemcp.host.UseHost} calls {@link #onDelta} (a
 * {@link dev.usemcp.host.DeltaListener}) once per executed statement during a
 * run; the deltas are buffered per call and, in {@link #afterToolCall}, replayed
 * as one {@code info} logging notification each (statement text, ok flag, and the
 * invariant status changes). {@code loggingNotification} needs the per-call
 * exchange, so it is only emitted when an exchange is available.
 */
public final class LiveResources implements dev.usemcp.host.DeltaListener {

    public static final String STATE_URI = "use://state";
    public static final String INVARIANTS_URI = "use://invariants";
    public static final String EVENTS_URI = "use://events";

    private static final String MIME = "application/json";

    private UseWorker worker;

    /** Set once, after the server is built (the server needs the specs first). */
    private volatile McpSyncServer server;

    /** Last JSON document sent/rendered per URI, for change detection. */
    private final Map<String, String> lastSent = new LinkedHashMap<>();

    /** Deltas buffered during the current tool call (one per executed statement). */
    private final ConcurrentLinkedQueue<StatementDelta> pending = new ConcurrentLinkedQueue<>();

    /** Serialises the notify path so updates keep statement order across calls. */
    private final Object notifyLock = new Object();

    /** No-worker constructor: the worker is bound later via {@link #bindWorker}. */
    public LiveResources() {
    }

    public LiveResources(UseWorker worker) {
        this.worker = worker;
    }

    /** Bind the worker used to render resource documents (USE is single-threaded). */
    public void bindWorker(UseWorker worker) {
        this.worker = worker;
    }

    /** Give the live layer the built server so it can push notifications. */
    public void bindServer(McpSyncServer server) {
        this.server = server;
    }

    // ---- DeltaListener --------------------------------------------------------

    /** Buffer one executed-statement delta for the current tool call. */
    @Override
    public void onDelta(StatementDelta delta) {
        pending.add(delta);
    }

    // ---- resource specs -------------------------------------------------------

    /** The three resource specifications to register on the server builder. */
    public List<McpServerFeatures.SyncResourceSpecification> specifications() {
        List<McpServerFeatures.SyncResourceSpecification> specs = new ArrayList<>();
        specs.add(spec(STATE_URI, "USE state",
                "Live USE state: objects with attribute values, links and a hash. "
                        + "Empty document before a model is loaded.",
                host -> host.stateResource()));
        specs.add(spec(INVARIANTS_URI, "USE invariants",
                "Live invariant statuses: per invariant name, status "
                        + "(satisfied | violated | undefined) and offenders. "
                        + "Empty document before a model is loaded.",
                host -> host.invariantsResource()));
        specs.add(spec(EVENTS_URI, "USE events",
                "The last 200 recorded USE events (object/attribute/link/operation/"
                        + "statement). Empty document before a model is loaded.",
                host -> host.eventsResource()));
        return specs;
    }

    private McpServerFeatures.SyncResourceSpecification spec(
            String uri, String name, String description,
            Function<dev.usemcp.host.UseHost, Map<String, Object>> render) {
        McpSchema.Resource resource = McpSchema.Resource.builder(uri, name)
                .description(description)
                .mimeType(MIME)
                .build();
        return new McpServerFeatures.SyncResourceSpecification(
                resource,
                (McpSyncServerExchange exchange, McpSchema.ReadResourceRequest request) -> {
                    String json = renderJson(uri, render);
                    return new McpSchema.ReadResourceResult(List.of(
                            new McpSchema.TextResourceContents(uri, MIME, json)));
                });
    }

    /** Render one resource's JSON on the worker thread and remember it as sent. */
    private String renderJson(String uri, Function<dev.usemcp.host.UseHost, Map<String, Object>> render) {
        String json = Json.write(worker.submit(render::apply));
        synchronized (notifyLock) {
            lastSent.put(uri, json);
        }
        return json;
    }

    // ---- push after a tool call ----------------------------------------------

    /**
     * After a tool call returns: re-render all three resources, fire
     * {@code resources/updated} for each that changed since it was last sent, and
     * emit one {@code info} logging notification per statement that ran during the
     * call. Rendering is a single worker hop; everything else runs on the calling
     * (Reactor) thread, so the worker is never blocked on the client.
     *
     * <p>Never throws: a notification failure must not turn a successful tool call
     * into an error.
     */
    public void afterToolCall(McpSyncServerExchange exchange) {
        List<StatementDelta> deltas = drainPending();
        synchronized (notifyLock) {
            try {
                for (String uri : refreshChanged()) {
                    notifyUpdated(uri);
                }
            } catch (RuntimeException re) {
                // best effort: never let a notification break a working call
            }
            emitLogging(exchange, deltas);
        }
    }

    /**
     * Re-render all three resources (one worker hop), update {@link #lastSent} for
     * each, and return the URIs whose JSON changed since the last render. Must be
     * called while holding {@link #notifyLock}. Package-private test seam.
     */
    List<String> refreshChanged() {
        Map<String, String> now = worker.submit(host -> {
            Map<String, String> m = new LinkedHashMap<>();
            m.put(STATE_URI, Json.write(host.stateResource()));
            m.put(INVARIANTS_URI, Json.write(host.invariantsResource()));
            m.put(EVENTS_URI, Json.write(host.eventsResource()));
            return m;
        });
        List<String> changed = new ArrayList<>();
        for (Map.Entry<String, String> e : now.entrySet()) {
            String uri = e.getKey();
            String json = e.getValue();
            String prev = lastSent.get(uri);
            if (prev == null || !prev.equals(json)) {
                lastSent.put(uri, json);
                changed.add(uri);
            }
        }
        return changed;
    }

    /** Compute changed URIs under the notify lock (test seam). */
    List<String> changedSinceLastSent() {
        synchronized (notifyLock) {
            return refreshChanged();
        }
    }

    private List<StatementDelta> drainPending() {
        List<StatementDelta> out = new ArrayList<>();
        StatementDelta d;
        while ((d = pending.poll()) != null) {
            out.add(d);
        }
        return out;
    }

    private void notifyUpdated(String uri) {
        McpSyncServer s = this.server;
        if (s == null) {
            return;
        }
        try {
            s.notifyResourcesUpdated(new McpSchema.ResourcesUpdatedNotification(uri));
        } catch (RuntimeException re) {
            // best effort
        }
    }

    /**
     * Emit one {@code info} logging notification per executed statement. A
     * coalesced delta (large multi-statement run) is reported as a single
     * message that says it was coalesced to the latest state.
     */
    private void emitLogging(McpSyncServerExchange exchange, List<StatementDelta> deltas) {
        if (exchange == null || deltas.isEmpty()) {
            return;
        }
        for (StatementDelta delta : deltas) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("statement_index", delta.statementIndex());
            data.put("statement", delta.statement());
            // A statement that reached the delta stage executed without an
            // exception; refusals/compile errors never produce a delta.
            data.put("ok", true);
            data.put("coalesced", delta.coalesced());
            if (delta.coalesced()) {
                data.put("covers", delta.covers());
                data.put("note", "coalesced to the latest state (back-pressure)");
            }
            List<Map<String, Object>> changes = new ArrayList<>();
            for (StatementDelta.Change c : delta.changes()) {
                Map<String, Object> cm = new LinkedHashMap<>();
                cm.put("invariant", c.invariant());
                cm.put("from", c.from());
                cm.put("to", c.to());
                changes.add(cm);
            }
            data.put("invariants_changed", changes);

            try {
                exchange.loggingNotification(McpSchema.LoggingMessageNotification.builder()
                        .level(McpSchema.LoggingLevel.INFO)
                        .logger("use.statement")
                        .data(Json.write(data))
                        .build());
            } catch (RuntimeException re) {
                // best effort
            }
        }
    }

    // ---- test seams -----------------------------------------------------------

    /** The last JSON document rendered/sent for a URI (test seam). */
    String lastSent(String uri) {
        synchronized (notifyLock) {
            return lastSent.get(uri);
        }
    }

    /** Number of deltas currently buffered (test seam). */
    int pendingCount() {
        return pending.size();
    }
}
