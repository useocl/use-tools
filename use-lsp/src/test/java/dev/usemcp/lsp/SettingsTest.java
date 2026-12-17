package dev.usemcp.lsp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Settings and the published schema (task L5b): the set of keys the Java code
 * reads matches the schema, out-of-range values are rejected to the default and
 * warned once, {@code --print-settings-schema} prints exactly the resource, and
 * a run-time change applies without a restart.
 */
class SettingsTest {

    /**
     * Every setting the server code actually consumes. Each entry is a getter on
     * {@link Settings} that reads one key; the key it reads is named here. If a
     * future getter reads a new key, add it here and to the schema &mdash; this
     * test fails until the two agree.
     */
    private static final List<String> KEYS_READ_BY_CODE = List.of(
            "live.onSave",            // Settings.liveOnSave(), gates didSave's live run
            "live.deadlineMs",        // Settings.liveDeadlineMs(), LiveRunner deadline
            "analysis.debounceMs",    // Settings.analysisDebounceMs(), didChange debounce
            "analysis.maxDocumentBytes", // Settings.analysisMaxDocumentBytes(), size gate
            "analysis.timeoutMs",     // Settings.analysisTimeoutMs(), analysis budget
            "observer.enabled",       // Settings.observerEnabled(), gates the observer feed
            "observer.port",          // Settings.observerPort(), loopback WebSocket port
            "observer.maxMessageBytes"); // Settings.observerMaxMessageBytes(), feed size cap

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void everySettingReadByTheCodeIsInTheSchema() {
        Set<String> codeKeys = new TreeSet<>(KEYS_READ_BY_CODE);
        Set<String> schemaKeys = new TreeSet<>(Settings.schemaKeys());
        assertEquals(schemaKeys, codeKeys,
                "the keys the code reads must exactly match the schema's keys");
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void defaultsMatchTheSchema() {
        Settings s = new Settings();
        assertEquals(true, s.liveOnSave());
        assertEquals(5000L, s.liveDeadlineMs());
        assertEquals(250L, s.analysisDebounceMs());
        assertEquals(1048576L, s.analysisMaxDocumentBytes());
        assertEquals(2000L, s.analysisTimeoutMs());
        assertEquals(false, s.observerEnabled());
        assertEquals(0, s.observerPort());
        assertEquals(262144, s.observerMaxMessageBytes());
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void outOfRangeValueIsReplacedByDefaultAndWarnedOnce() {
        Settings s = new Settings();
        List<String> warnings = new ArrayList<>();
        s.setWarn(warnings::add);
        // live.deadlineMs bounds are [500, 60000]; 10 is below the minimum.
        JsonObject opts = new JsonObject();
        opts.addProperty("live.deadlineMs", 10);
        boolean changed = s.apply(opts);
        assertFalse(changed, "an out-of-range value must leave the value at its default");
        assertEquals(5000L, s.liveDeadlineMs(), "stays at the default");
        assertEquals(1, warnings.size(), "exactly one warning for the one bad value");
        assertTrue(warnings.get(0).contains("live.deadlineMs"), warnings.get(0));
        assertTrue(warnings.get(0).contains("out of range"), warnings.get(0));
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void inRangeValueIsAcceptedAndApplied() {
        Settings s = new Settings();
        JsonObject opts = new JsonObject();
        opts.addProperty("live.deadlineMs", 1234);
        opts.addProperty("live.onSave", false);
        boolean changed = s.apply(opts);
        assertTrue(changed, "a valid, differing value changes the setting");
        assertEquals(1234L, s.liveDeadlineMs());
        assertEquals(false, s.liveOnSave());
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void nestedAndWrappedConfigurationShapesAreAccepted() {
        // didChangeConfiguration wrapped in a "re-use" section, nested object form.
        Settings s = new Settings();
        JsonObject inner = new JsonObject();
        JsonObject live = new JsonObject();
        live.addProperty("onSave", false);
        inner.add("live", live);
        JsonObject wrapper = new JsonObject();
        wrapper.add("re-use", inner);
        s.applyDidChangeConfiguration(wrapper);
        assertEquals(false, s.liveOnSave(), "nested + wrapped form must apply");
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void printSettingsSchemaIsValidJsonAndEqualsTheResource() throws Exception {
        String printed = Settings.schemaText();
        // Valid JSON.
        JsonElement parsed = JsonParser.parseString(printed);
        assertTrue(parsed.isJsonObject(), "the schema is a JSON object");
        JsonObject root = parsed.getAsJsonObject();
        assertEquals("https://json-schema.org/draft/2020-12/schema",
                root.get("$schema").getAsString(), "JSON Schema 2020-12");
        assertNotNull(root.getAsJsonObject("properties"), "has a properties object");

        // Equals the resource byte-for-byte.
        String resource;
        try (InputStream in = Settings.class.getResourceAsStream(Settings.SCHEMA_RESOURCE)) {
            assertNotNull(in, "the schema resource must be on the classpath");
            resource = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertEquals(resource, printed,
                "--print-settings-schema must print exactly the resource");
    }
}
