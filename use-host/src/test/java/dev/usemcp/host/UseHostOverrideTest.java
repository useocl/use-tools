package dev.usemcp.host;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** N1 fix: an overridden operation is listed once in inherited_operations (the nearest). */
class UseHostOverrideTest {

    @TempDir
    Path dir;

    @Test
    @SuppressWarnings("unchecked")
    void overriddenOperationIsListedOnceFromTheNearestClass() throws Exception {
        Path f = dir.resolve("o.use");
        Files.writeString(f, "model O\nclass A\noperations\n  g(a : Integer) : Integer = a\nend\n"
                + "class B < A\noperations\n  g(a : Integer) : Integer = a + 1\nend\n"
                + "class C < B\nend\n");
        UseHost host = new UseHost();
        host.loadModel(f);
        Map<String, Object> classes = (Map<String, Object>) host.describeModel(null).get("classes");
        Map<String, Object> c = (Map<String, Object>) classes.get("C");
        List<Map<String, Object>> ops = (List<Map<String, Object>>) c.get("inherited_operations");
        assertEquals(1, ops.size(), ops.toString());
        assertEquals("B", ops.get(0).get("defined_in"));
    }
}
