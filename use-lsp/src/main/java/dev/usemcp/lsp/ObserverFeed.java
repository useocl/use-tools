package dev.usemcp.lsp;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * The N5 observer-feed hub: a read-only, versioned event stream published to any
 * number of loopback WebSocket observers (and, optionally, mirrored as a
 * {@code use/observerEvent} LSP notification). It is <b>off by default</b>; until
 * {@link #maybeStart} succeeds for an enabled configuration it opens no socket
 * and sends nothing, so LSP and MCP behaviour is byte-identical to a build
 * without the feed.
 *
 * <h2>What it publishes</h2>
 * After each completed live run (the single place the LSP actually loads a model
 * and executes a scenario) {@link #onLiveRun} emits, in order and under one
 * monotonic {@code seq} space:
 * <ul>
 *   <li>{@code modelLoaded} — once per distinct model content hash;</li>
 *   <li>{@code transition} — one per protocol state-machine transition the run
 *       fired (read straight from the host's event log);</li>
 *   <li>{@code objectState} — the current objects, links and hash;</li>
 *   <li>{@code invariantStatus} — each invariant's status and offenders;</li>
 *   <li>{@code scriptRun} — a summary {uri, statements, violated, refused, millis}.</li>
 * </ul>
 * These are the same host resource documents the MCP {@code use://state},
 * {@code use://invariants} and {@code use://events} resources render: one source,
 * two faces.
 *
 * <h2>Snapshot on connect</h2>
 * The hub keeps the latest {@code modelLoaded}, {@code objectState} and
 * {@code invariantStatus} payloads. A newly accepted connection, and any client
 * that sends the literal {@code snapshot} text, receives a single
 * {@code snapshot} envelope carrying all three (and the current seq), so a
 * display that joined late or detected a gap can resynchronise without replaying
 * history.
 */
final class ObserverFeed {

    private final Settings settings;
    private final Consumer<String> log;

    /** Optional sink mirroring each event as an LSP notification (may be null). */
    private volatile Consumer<String> lspSink;

    private final AtomicLong seq = new AtomicLong(0);
    private volatile WsServer server;
    private volatile boolean startAttempted;

    /** Latest payloads, for snapshot-on-connect. Guarded by {@code this}. */
    private String latestHash = "empty";
    private Map<String, Object> latestModelLoaded;
    private Map<String, Object> latestObjectState;
    private Map<String, Object> latestInvariantStatus;

    ObserverFeed(Settings settings, Consumer<String> log) {
        this.settings = settings;
        this.log = log == null ? m -> { } : log;
    }

    /** Attach a sink that mirrors every published envelope as an LSP notification. */
    void setLspSink(Consumer<String> sink) {
        this.lspSink = sink;
    }

    /**
     * Start the WebSocket server if the feed is enabled and not already started.
     * A bind failure is logged and leaves the feed off (no socket, no events).
     * Idempotent and safe to call from any handler.
     */
    synchronized void maybeStart() {
        if (startAttempted || !settings.observerEnabled()) {
            return;
        }
        startAttempted = true;
        WsServer s = new WsServer(settings.observerMaxMessageBytes(), this::onConnect, log);
        try {
            int port = s.start(settings.observerPort());
            this.server = s;
            log.accept("observer feed listening on 127.0.0.1:" + port);
        } catch (IOException e) {
            log.accept("observer feed could not start: " + WsServer.firstLine(e.getMessage()));
            this.server = null;
        }
    }

    /**
     * Reconcile the feed with updated settings (e.g. after
     * {@code workspace/didChangeConfiguration}): start if newly enabled, stop
     * if newly disabled.
     */
    synchronized void reconfigure() {
        if (settings.observerEnabled()) {
            if (!isRunning()) {
                startAttempted = false;
                maybeStart();
            }
        } else if (isRunning()) {
            stop();
        }
    }

    boolean isRunning() {
        WsServer s = server;
        return s != null && s.isRunning();
    }

    int boundPort() {
        WsServer s = server;
        return s == null ? -1 : s.boundPort();
    }

    int connectionCount() {
        WsServer s = server;
        return s == null ? 0 : s.connectionCount();
    }

    // ---- connection lifecycle ------------------------------------------------

    private void onConnect(WsConnection conn) {
        conn.onSnapshotRequest(() -> conn.send(snapshotJson()));
        // Greet a new observer with the current picture.
        conn.send(snapshotJson());
    }

    private synchronized String snapshotJson() {
        long currentSeq = seq.get();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("modelLoaded", latestModelLoaded == null ? Map.of() : latestModelLoaded);
        payload.put("objectState", latestObjectState == null ? Map.of() : latestObjectState);
        payload.put("invariantStatus",
                latestInvariantStatus == null ? Map.of() : latestInvariantStatus);
        payload.put("seq", currentSeq);
        // Do NOT increment global seq for a unicast snapshot: other observers
        // must not see false seq gaps when another peer connects or resyncs.
        return ObserverEvent.json(currentSeq, latestHash,
                ObserverEvent.SNAPSHOT, System.currentTimeMillis(), payload);
    }

    // ---- publishing ----------------------------------------------------------

    /**
     * Publish the event sequence for one completed live run. Called off the LSP
     * request thread (from the live-runner worker) and never throws. When the
     * feed is off this is a cheap no-op (nothing is serialised or sent).
     *
     * @param uri            the {@code .soil} document that ran
     * @param modelName      the attached model's name (may be null)
     * @param stateDoc       the host's {@code stateResource()} map (objects, links, hash)
     * @param invariantsDoc  the host's {@code invariantsResource()} map
     * @param transitions    the {@code transition} event details from the run, in order
     * @param status         the run summary (statements, violated, refused, millis)
     */
    void onLiveRun(String uri, String modelName,
                   Map<String, Object> stateDoc, Map<String, Object> invariantsDoc,
                   List<Object> transitions, LiveStatus status) {
        String fallbackHash = stateDoc == null ? null
                : String.valueOf(stateDoc.getOrDefault("hash", "empty"));
        onLiveRun(uri, modelName, fallbackHash, stateDoc, invariantsDoc, transitions, status);
    }

    /**
     * Publish the event sequence for one completed live run atomically under
     * {@code this}, so concurrent live runs never interleave or mix hashes.
     * {@code modelHash} is the {@code .use} model content hash (falling back to
     * {@code stateDoc.hash} only when omitted).
     */
    synchronized void onLiveRun(String uri, String modelName, String modelHash,
                   Map<String, Object> stateDoc, Map<String, Object> invariantsDoc,
                   List<Object> transitions, LiveStatus status) {
        if (!isRunning() || stateDoc == null) {
            return;
        }
        try {
            String hash = (modelHash != null && !modelHash.isBlank())
                    ? modelHash
                    : String.valueOf(stateDoc.getOrDefault("hash", "empty"));
            boolean modelChanged = !hash.equals(latestHash);
            latestHash = hash;
            latestObjectState = stateDoc;
            latestInvariantStatus = invariantsDoc;
            if (modelChanged) {
                Map<String, Object> ml = new LinkedHashMap<>();
                ml.put("model", modelName);
                ml.put("hash", hash);
                latestModelLoaded = ml;
                emit(hash, ObserverEvent.MODEL_LOADED, latestModelLoaded);
            }
            if (transitions != null) {
                for (Object t : transitions) {
                    emit(hash, ObserverEvent.TRANSITION, t);
                }
            }
            emit(hash, ObserverEvent.OBJECT_STATE, stateDoc);
            emit(hash, ObserverEvent.INVARIANT_STATUS, invariantsDoc == null ? Map.of() : invariantsDoc);
            emit(hash, ObserverEvent.SCRIPT_RUN, runSummary(uri, status));
        } catch (RuntimeException e) {
            // best effort: a feed failure must never affect the live run or LSP
            log.accept("observer publish failed: " + WsServer.firstLine(e.getMessage()));
        }
    }

    private static Map<String, Object> runSummary(String uri, LiveStatus s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("uri", uri);
        if (s != null) {
            m.put("state", s.state());
            m.put("statements", s.statements());
            m.put("violated", s.violated());
            m.put("refused", s.refused());
            m.put("millis", s.millis());
        }
        return m;
    }

    private void emit(String hash, String kind, Object payload) {
        String json = ObserverEvent.json(seq.incrementAndGet(), hash, kind,
                System.currentTimeMillis(), payload);
        WsServer s = server;
        if (s != null) {
            s.broadcast(json);
        }
        Consumer<String> sink = lspSink;
        if (sink != null) {
            try {
                sink.accept(json);
            } catch (RuntimeException ignore) {
                // an LSP sink failure must not break the socket broadcast
            }
        }
    }

    /** Extract the {@code transition} event details from a host events document. */
    @SuppressWarnings("unchecked")
    static List<Object> transitionsFromEvents(Map<String, Object> eventsDoc) {
        List<Object> out = new ArrayList<>();
        if (eventsDoc == null) {
            return out;
        }
        Object events = eventsDoc.get("events");
        if (events instanceof List<?> list) {
            for (Object e : list) {
                if (e instanceof Map<?, ?> m && "transition".equals(m.get("kind"))) {
                    out.add(m.get("detail"));
                }
            }
        }
        return out;
    }

    synchronized void stop() {
        WsServer s = server;
        this.server = null;
        this.startAttempted = false;
        if (s != null) {
            s.stop();
        }
    }
}
