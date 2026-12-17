package dev.usemcp.host;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Tests for {@link UseHost#validateModel(String, String)}.
 *
 * <p>The USE model compiler emits two error shapes; this suite pins the 1-based
 * line/column convention for each:
 * <ul>
 *   <li>ANTLR syntax {@code name:line L:C msg} &mdash; column is 0-based in the
 *       raw message, so {@code validateModel} reports {@code C + 1}.</li>
 *   <li>Semantic {@code name:L:C: msg.} &mdash; column is already 1-based, so it
 *       is reported unchanged.</li>
 * </ul>
 */
class UseHostValidateModelTest {

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> errors(Map<String, Object> r) {
        return (List<Map<String, Object>>) r.get("errors");
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void validModelHasNoErrors() {
        String src = "model V\nclass A\nattributes\n  x : Integer\nend\n";
        Map<String, Object> r = UseHost.validateModel(src, "valid.use");
        assertTrue((Boolean) r.get("ok"), "a valid model should compile");
        assertTrue(errors(r).isEmpty(), "a valid model should have no errors");
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void syntaxErrorColumnIsBumpedToOneBased() {
        // Hand-computed: 'attribute' (misspelt 'attributes') sits at the start of
        // line 3, ANTLR column 0 (0-based). validateModel must report 1-based
        // line 3, column 1.
        String src = "model S\nclass A\nattribute\n  x : Integer\nend\n";
        Map<String, Object> r = UseHost.validateModel(src, "syntax.use");
        assertFalse((Boolean) r.get("ok"), "a syntax error must make ok=false");
        List<Map<String, Object>> errs = errors(r);
        assertFalse(errs.isEmpty(), "a syntax error must be reported");
        Map<String, Object> e = errs.get(0);
        assertEquals(3, e.get("line"), "1-based line");
        assertEquals(1, e.get("column"), "0-based ANTLR column 0 -> 1-based column 1");
        assertEquals("error", e.get("severity"));
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void semanticErrorColumnKeptOneBased() {
        // Hand-computed: the unknown type 'Nonesuch' is on line 4; the USE
        // semantic message 'semantic.use:4:6: Expected type name...' reports
        // column 6 already 1-based, so validateModel keeps column 6.
        String src = "model M\nclass A\nattributes\n  x : Nonesuch\nend\n";
        Map<String, Object> r = UseHost.validateModel(src, "semantic.use");
        assertFalse((Boolean) r.get("ok"), "a semantic error must make ok=false");
        List<Map<String, Object>> errs = errors(r);
        assertFalse(errs.isEmpty(), "a semantic error must be reported");
        Map<String, Object> e = errs.get(0);
        assertEquals(4, e.get("line"), "1-based line");
        assertEquals(6, e.get("column"), "semantic column already 1-based, kept");
        assertEquals("error", e.get("severity"));
        assertTrue(((String) e.get("message")).length() > 0, "raw message preserved");
    }
}
