package dev.usemcp.lsp;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

/**
 * The language server's settings, published as one JSON Schema
 * ({@code re-use-settings.schema.json}) so clients do not each declare their own
 * copy and drift (task L5b; mirror of fsh-lsp/core#2).
 *
 * <p>The schema on the classpath is the single source of truth for the set of
 * keys, their types, their defaults and their numeric bounds. This class loads
 * it once, then reads values from the client's {@code initializationOptions} and
 * from {@code workspace/didChangeConfiguration} (section {@code re-use}),
 * validates each against the schema: a value of the wrong type or outside the
 * declared bounds is <b>replaced by the default and reported once</b> as a
 * {@code window/logMessage} warning. Changes apply without a restart.
 *
 * <p>Every setting the Java code actually reads has a getter here, and
 * {@link #schemaKeys()} lists exactly the keys the schema declares, so a test
 * can prove the two sets agree.
 */
final class Settings {

    /** Classpath location of the published schema. */
    static final String SCHEMA_RESOURCE = "/re-use-settings.schema.json";

    /** The parsed schema (its {@code properties} object), loaded once. */
    private static final JsonObject SCHEMA_PROPERTIES = loadSchemaProperties();

    /** Current, validated values keyed by the schema key (e.g. {@code live.onSave}). */
    private final Map<String, Object> values = new LinkedHashMap<>();

    /** Where warnings about out-of-range values are sent (may be null early on). */
    private volatile Warn warn;

    /** A sink for one-line human-readable warnings (a {@code window/logMessage}). */
    interface Warn {
        void warn(String message);
    }

    Settings() {
        // Start every key at its schema default.
        for (String key : schemaKeys()) {
            values.put(key, defaultFor(key));
        }
    }

    /** Attach (or replace) the warning sink. */
    void setWarn(Warn warn) {
        this.warn = warn;
    }

    // ---- reading values ------------------------------------------------------

    boolean liveOnSave() {
        return (Boolean) values.get("live.onSave");
    }

    long liveDeadlineMs() {
        return ((Number) values.get("live.deadlineMs")).longValue();
    }

    long analysisDebounceMs() {
        return ((Number) values.get("analysis.debounceMs")).longValue();
    }

    long analysisMaxDocumentBytes() {
        return ((Number) values.get("analysis.maxDocumentBytes")).longValue();
    }

    long analysisTimeoutMs() {
        return ((Number) values.get("analysis.timeoutMs")).longValue();
    }

    boolean observerEnabled() {
        return (Boolean) values.get("observer.enabled");
    }

    int observerPort() {
        return ((Number) values.get("observer.port")).intValue();
    }

    int observerMaxMessageBytes() {
        return ((Number) values.get("observer.maxMessageBytes")).intValue();
    }

    // ---- applying client-supplied settings -----------------------------------

    /**
     * Apply a settings object as delivered by the client, either the whole
     * {@code initializationOptions} or the {@code re-use} section of a
     * {@code didChangeConfiguration}. Accepts the two shapes a client may send:
     * flat dotted keys ({@code {"live.onSave": false}}) and the nested object
     * form ({@code {"live": {"onSave": false}}}). Keys not in the schema are
     * ignored. Returns {@code true} if any value changed.
     */
    boolean apply(Object raw) {
        JsonObject obj = asJsonObject(raw);
        if (obj == null) {
            return false;
        }
        boolean changed = false;
        for (String key : schemaKeys()) {
            JsonElement el = lookup(obj, key);
            if (el == null) {
                continue; // absent: keep the current value (default or prior)
            }
            Object validated = validate(key, el);
            if (!equalsValue(values.get(key), validated)) {
                values.put(key, validated);
                changed = true;
            }
        }
        return changed;
    }

    /**
     * Apply the {@code re-use} section of a {@code didChangeConfiguration}
     * payload. The payload may be the settings object itself, or an object with a
     * {@code re-use} property wrapping it.
     */
    boolean applyDidChangeConfiguration(Object settings) {
        JsonObject obj = asJsonObject(settings);
        if (obj != null && obj.has("re-use")) {
            return apply(obj.get("re-use"));
        }
        return apply(settings);
    }

    // ---- validation ----------------------------------------------------------

    /**
     * Validate one value against the schema for {@code key}: the right type and,
     * for integers, within {@code [minimum, maximum]}. On any failure, warn once
     * and return the default.
     */
    private Object validate(String key, JsonElement el) {
        JsonObject spec = SCHEMA_PROPERTIES.getAsJsonObject(key);
        String type = spec.get("type").getAsString();
        Object dflt = defaultFor(key);
        if (!el.isJsonPrimitive()) {
            return reject(key, el, dflt);
        }
        JsonPrimitive p = el.getAsJsonPrimitive();
        if ("boolean".equals(type)) {
            if (!p.isBoolean()) {
                return reject(key, el, dflt);
            }
            return p.getAsBoolean();
        }
        // integer
        if (!p.isNumber()) {
            return reject(key, el, dflt);
        }
        double d = p.getAsDouble();
        if (d != Math.rint(d)) {
            return reject(key, el, dflt);
        }
        long v = p.getAsLong();
        long min = spec.has("minimum") ? spec.get("minimum").getAsLong() : Long.MIN_VALUE;
        long max = spec.has("maximum") ? spec.get("maximum").getAsLong() : Long.MAX_VALUE;
        if (v < min || v > max) {
            warnOnce(key + " = " + v + " is out of range [" + min + ", " + max
                    + "]; using the default " + dflt);
            return dflt;
        }
        return v;
    }

    private Object reject(String key, JsonElement el, Object dflt) {
        warnOnce(key + " = " + el + " is not a valid "
                + SCHEMA_PROPERTIES.getAsJsonObject(key).get("type").getAsString()
                + "; using the default " + dflt);
        return dflt;
    }

    private void warnOnce(String message) {
        Warn w = warn;
        if (w != null) {
            w.warn(message);
        }
    }

    // ---- schema access -------------------------------------------------------

    /** The schema keys, in declaration order (e.g. {@code live.onSave}). */
    static List<String> schemaKeys() {
        return new ArrayList<>(SCHEMA_PROPERTIES.keySet());
    }

    /** The schema default for a key, as a {@link Boolean} or {@link Long}. */
    static Object defaultFor(String key) {
        JsonObject spec = SCHEMA_PROPERTIES.getAsJsonObject(key);
        JsonElement def = spec.get("default");
        String type = spec.get("type").getAsString();
        if ("boolean".equals(type)) {
            return def.getAsBoolean();
        }
        return def.getAsLong();
    }

    /** The raw schema text as shipped on the classpath (for {@code --print-settings-schema}). */
    static String schemaText() {
        try (InputStream in = Settings.class.getResourceAsStream(SCHEMA_RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("missing resource " + SCHEMA_RESOURCE);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // ---- helpers -------------------------------------------------------------

    private static JsonObject loadSchemaProperties() {
        JsonObject root = JsonParser.parseString(schemaText()).getAsJsonObject();
        return root.getAsJsonObject("properties");
    }

    /**
     * Look up a schema key in a payload, accepting both the flat dotted form
     * ({@code "live.onSave"}) and the nested form ({@code "live": {"onSave": …}}).
     */
    private static JsonElement lookup(JsonObject obj, String dottedKey) {
        if (obj.has(dottedKey)) {
            return obj.get(dottedKey);
        }
        String[] parts = dottedKey.split("\\.");
        JsonElement cur = obj;
        for (String part : parts) {
            if (cur == null || !cur.isJsonObject() || !cur.getAsJsonObject().has(part)) {
                return null;
            }
            cur = cur.getAsJsonObject().get(part);
        }
        return cur;
    }

    /** Coerce an lsp4j/Gson value (or a plain {@link Map}) into a {@link JsonObject}. */
    private static JsonObject asJsonObject(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof JsonObject jo) {
            return jo;
        }
        if (raw instanceof JsonElement je) {
            return je.isJsonObject() ? je.getAsJsonObject() : null;
        }
        // A plain Map (e.g. from a test) -> serialise and re-parse.
        JsonElement el = new Gson().toJsonTree(raw);
        return el.isJsonObject() ? el.getAsJsonObject() : null;
    }

    private static boolean equalsValue(Object a, Object b) {
        if (a instanceof Number na && b instanceof Number nb) {
            return na.longValue() == nb.longValue();
        }
        return a == null ? b == null : a.equals(b);
    }
}
