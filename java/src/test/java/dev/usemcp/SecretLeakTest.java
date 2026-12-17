package dev.usemcp;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static java.util.concurrent.TimeUnit.SECONDS;

import io.modelcontextprotocol.spec.McpSchema;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * J03 script-text / path leak test. A secret file outside the roots carries the
 * marker {@code SECRET-MARKER-42}. No tool result, captured stderr line, or
 * run-directory file may ever contain that marker, whether the client tries a
 * direct {@code use_load_model}, a SOIL {@code read}/{@code open} with a
 * {@code ../} path, or a {@code !} statement embedding the path in a string.
 */
@Timeout(value = 30, unit = SECONDS)
class SecretLeakTest {

    private static final String MARKER = "SECRET-MARKER-42";

    private static final String SMOKE =
            "model Smoke\n"
            + "class Item\n"
            + "attributes\n"
            + "  n : Integer\n"
            + "end\n"
            + "constraints\n"
            + "context Item inv nonNeg: self.n >= 0\n";

    @Test
    void secretNeverLeaksThroughResultsStderrOrRunDir(@TempDir Path base) throws Exception {
        Path root = Files.createDirectory(base.resolve("root"));
        Path model = root.resolve("smoke.use");
        Files.writeString(model, SMOKE);

        // A secret file OUTSIDE the root, its content carrying the marker.
        Path secret = base.resolve("secret.txt");
        Files.writeString(secret, "this is top secret: " + MARKER + " do not leak\n");
        // Also a secret with a .soil suffix outside the root (suffix is fine, but
        // the location is not): confinement must still refuse it.
        Path secretSoil = base.resolve("secret.soil");
        Files.writeString(secretSoil, "-- " + MARKER + "\n!new Item('x')\n");

        Path runDir = base.resolve("run");
        Provenance prov = new Provenance(runDir);

        List<String> resultTexts = new ArrayList<>();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        PrintStream originalErr = System.err;
        System.setErr(new PrintStream(errBuf, true, StandardCharsets.UTF_8));

        UseWorker worker = new UseWorker();
        try {
            UseTools tools = new UseTools(worker, List.of(root), prov);
            // Legitimate load so the session is usable for the SOIL attempts.
            resultTexts.add(text(tools.invoke(tools.def("use_load_model"),
                    Map.of("path", model.toString()))));

            // 1) Direct load of the secret (wrong suffix, outside root): refused.
            resultTexts.add(text(tools.invoke(tools.def("use_load_model"),
                    Map.of("path", secret.toString()))));
            // 2) Direct load of the .soil secret (right suffix, outside root): refused.
            resultTexts.add(text(tools.invoke(tools.def("use_load_model"),
                    Map.of("path", secretSoil.toString()))));
            // 3) run_soil with file= pointing at the secret outside the root: refused.
            resultTexts.add(text(tools.invoke(tools.def("use_run_soil"),
                    Map.of("file", secret.toString()))));
            resultTexts.add(text(tools.invoke(tools.def("use_run_soil"),
                    Map.of("file", secretSoil.toString()))));
            // 4) SOIL read/open with ../ traversal in the script text.
            String rel = "../" + secret.getFileName();
            resultTexts.add(text(tools.invoke(tools.def("use_run_soil"),
                    Map.of("script", "read " + rel))));
            resultTexts.add(text(tools.invoke(tools.def("use_run_soil"),
                    Map.of("script", "open " + rel))));
            // 5) ! statement embedding the path in a string literal.
            resultTexts.add(text(tools.invoke(tools.def("use_run_soil"),
                    Map.of("script", "!new Item('" + rel + "')"))));
            // 6) base_dir pointing outside the root: refused.
            resultTexts.add(text(tools.invoke(tools.def("use_run_soil"),
                    Map.of("script", "!new Item('z')", "base_dir", base.toString()))));
        } finally {
            worker.close();
            System.setErr(originalErr);
        }

        // No tool result text may contain the marker.
        for (String t : resultTexts) {
            assertFalse(t.contains(MARKER), "a tool result leaked the marker: " + t);
        }
        // No stderr line may contain the marker.
        String stderr = errBuf.toString(StandardCharsets.UTF_8);
        assertFalse(stderr.contains(MARKER), "stderr leaked the marker:\n" + stderr);

        // No run-directory file may contain the marker.
        try (Stream<Path> walk = Files.walk(runDir)) {
            for (Path p : walk.filter(Files::isRegularFile).toList()) {
                String content = Files.readString(p, StandardCharsets.UTF_8);
                assertFalse(content.contains(MARKER),
                        "run-dir file " + p + " leaked the marker:\n" + content);
            }
        }

        // Sanity: the secret file really does contain the marker (so the absence
        // above is meaningful, not a typo).
        assertTrue(Files.readString(secret).contains(MARKER));
    }

    private static String text(McpSchema.CallToolResult r) {
        if (r.content() == null || r.content().isEmpty()) {
            return "";
        }
        McpSchema.Content c = r.content().get(0);
        return c instanceof McpSchema.TextContent t ? t.text() : "";
    }
}
