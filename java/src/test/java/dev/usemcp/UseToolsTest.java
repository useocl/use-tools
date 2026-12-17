package dev.usemcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.usemcp.host.HostException;

import io.modelcontextprotocol.spec.McpSchema;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * Unit tests for the argument-mapping and error-mapping logic of {@link UseTools}.
 *
 * <p>The argument coercers are pure static helpers. The error/success mapping is
 * exercised through {@link UseTools#invoke} with tool handlers that either throw
 * a {@link HostException} (no model loaded, or {@code use_render_view}) or return
 * a result map — none of which require a running USE model, so the tests are fast
 * and deterministic.
 */
class UseToolsTest {

    // ---- argument coercion ----------------------------------------------------

    @Test
    void reqStringReturnsValue() {
        assertEquals("x.use", UseTools.reqString(Map.of("path", "x.use"), "path"));
    }

    @Test
    void reqStringMissingThrowsValueError() {
        HostException e = assertThrows(HostException.class,
                () -> UseTools.reqString(Map.of(), "path"));
        assertEquals(HostException.VALUE_ERROR, e.type());
        assertTrue(e.getMessage().contains("path"));
    }

    @Test
    void optStringAbsentIsNull() {
        assertNull(UseTools.optString(Map.of(), "script"));
    }

    @Test
    void optStringPresentReturnsValue() {
        assertEquals("!new Item('a')",
                UseTools.optString(Map.of("script", "!new Item('a')"), "script"));
    }

    @Test
    void optBoolDefaultsWhenAbsent() {
        assertFalse(UseTools.optBool(Map.of(), "verbose", false));
        assertTrue(UseTools.optBool(Map.of(), "verbose", true));
    }

    @Test
    void optBoolReadsBooleanAndString() {
        assertTrue(UseTools.optBool(Map.of("verbose", true), "verbose", false));
        assertTrue(UseTools.optBool(Map.of("verbose", "true"), "verbose", false));
        assertFalse(UseTools.optBool(Map.of("verbose", false), "verbose", true));
    }

    @Test
    void optStringListAbsentIsNull() {
        assertNull(UseTools.optStringList(Map.of(), "classes"));
    }

    @Test
    void optStringListCoercesElementsToStrings() {
        List<String> out = UseTools.optStringList(Map.of("classes", List.of("Item", "Order")), "classes");
        assertEquals(List.of("Item", "Order"), out);
    }

    @Test
    void optStringListWrongTypeThrowsValueError() {
        HostException e = assertThrows(HostException.class,
                () -> UseTools.optStringList(Map.of("classes", "Item"), "classes"));
        assertEquals(HostException.VALUE_ERROR, e.type());
    }

    // ---- error mapping (via invoke) -------------------------------------------

    @Test
    void hostExceptionBecomesToolErrorWithTypeAndMessageJson() {
        UseTools tools = new UseTools(new UseWorker());
        // A handler that throws exactly like the host would for a bad request.
        UseTools.ToolDef def = new UseTools.ToolDef(
                Schema.named("x_throws", "test").build(),
                args -> {
                    throw new HostException(HostException.FILE_NOT_FOUND, "no such file");
                });
        McpSchema.CallToolResult r = tools.invoke(def, Map.of());
        assertTrue(r.isError());
        String text = firstText(r);
        // The text content is the JSON object {"type":...,"message":...} verbatim.
        assertTrue(text.contains("\"type\":\"FileNotFoundError\""), text);
        assertTrue(text.contains("\"message\":\"no such file\""), text);
    }

    @Test
    void renderViewReturnsNotImplementedToolError() {
        UseTools tools = new UseTools(new UseWorker());
        McpSchema.CallToolResult r = tools.invoke(tools.def("use_render_view"), Map.of("kind", "class"));
        assertTrue(r.isError());
        assertTrue(firstText(r).contains("\"type\":\"NotImplemented\""), firstText(r));
    }

    @Test
    void callBeforeLoadIsValueError() {
        // use_check with no model loaded -> host throws ValueError -> tool error.
        UseTools tools = new UseTools(new UseWorker());
        McpSchema.CallToolResult r = tools.invoke(tools.def("use_check"), Map.of());
        assertTrue(r.isError());
        assertTrue(firstText(r).contains("\"type\":\"ValueError\""), firstText(r));
    }

    // ---- success mapping (via invoke) -----------------------------------------

    @Test
    void successResultSetsStructuredContentAndIsNotError() {
        UseTools tools = new UseTools(new UseWorker());
        Map<String, Object> payload = Map.of("model", "Smoke", "classes", 1);
        UseTools.ToolDef def = new UseTools.ToolDef(
                Schema.named("x_ok", "test").build(),
                args -> payload);
        McpSchema.CallToolResult r = tools.invoke(def, Map.of());
        assertFalse(r.isError());
        assertEquals(payload, r.structuredContent());
        String text = firstText(r);
        assertTrue(text.contains("\"model\":\"Smoke\""), text);
        assertTrue(text.contains("\"classes\":1"), text);
    }

    // ---- tool surface ---------------------------------------------------------

    @Test
    void registersElevenToolsIncludingTheTenPythonNames() {
        UseTools tools = new UseTools(new UseWorker());
        List<String> names = tools.specifications().stream()
                .map(s -> s.tool().name())
                .toList();
        assertEquals(11, names.size(), names.toString());
        for (String required : List.of(
                "use_load_model", "use_describe_model", "use_run_soil", "use_check",
                "use_eval", "use_get_state", "use_snapshot", "use_restore",
                "use_render_view", "use_close")) {
            assertTrue(names.contains(required), "missing " + required + " in " + names);
        }
        assertTrue(names.contains("use_validate_soil"), names.toString());
    }

    private static String firstText(McpSchema.CallToolResult r) {
        McpSchema.Content c = r.content().get(0);
        return ((McpSchema.TextContent) c).text();
    }
}
