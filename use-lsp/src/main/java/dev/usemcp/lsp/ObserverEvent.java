package dev.usemcp.lsp;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * The versioned envelope every observer-feed message carries (N5). A display
 * plugin can detect gaps by watching {@code seq}, and tell which model a message
 * is about by watching {@code hash}; the design note names these three fields
 * explicitly.
 *
 * <p>JSON shape:
 * <pre>{@code
 * { "version": 1,
 *   "seq": 7,
 *   "hash": "ab12…",      // the model's content hash, or "empty" before load
 *   "kind": "invariantStatus",
 *   "timestamp": 1730930000000,
 *   "payload": { … } }    // kind-specific, always a JSON object
 * }</pre>
 *
 * <p>{@code kind} is one of {@code modelLoaded}, {@code invariantStatus},
 * {@code objectState}, {@code transition}, {@code scriptRun} (the feed vocabulary
 * from the design note), or {@code snapshot} for the reply to a client's
 * {@code snapshot} request.
 */
final class ObserverEvent {

    /** The on-the-wire protocol version. Bumped if the envelope shape changes. */
    static final int VERSION = 1;

    static final String MODEL_LOADED = "modelLoaded";
    static final String INVARIANT_STATUS = "invariantStatus";
    static final String OBJECT_STATE = "objectState";
    static final String TRANSITION = "transition";
    static final String SCRIPT_RUN = "scriptRun";
    static final String SNAPSHOT = "snapshot";

    private static final Gson GSON = new Gson();

    private ObserverEvent() {
    }

    /**
     * Serialise one envelope to compact JSON. {@code payload} is any value the
     * host produced (a {@link java.util.Map} or {@link java.util.List} of
     * JSON-native values); it is converted with Gson so the host's resource maps
     * serialise unchanged.
     */
    static String json(long seq, String hash, String kind, long timestamp, Object payload) {
        JsonObject o = new JsonObject();
        o.addProperty("version", VERSION);
        o.addProperty("seq", seq);
        o.addProperty("hash", hash == null ? "empty" : hash);
        o.addProperty("kind", kind);
        o.addProperty("timestamp", timestamp);
        JsonElement p = GSON.toJsonTree(payload == null ? new JsonObject() : payload);
        o.add("payload", p);
        return o.toString();
    }
}
