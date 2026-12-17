package dev.usemcp.lsp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import com.google.gson.JsonParser;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * {@code re-use lsp --print-settings-schema} (task L5b): Main prints the schema
 * to stdout and returns (exit 0) without starting the server, and the output is
 * valid JSON equal to the published resource.
 */
class MainSchemaTest {

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void printSettingsSchemaWritesTheResourceToStdout() throws Exception {
        PrintStream realOut = System.out;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
            // Must return (not start the server, not call System.exit).
            Main.main(new String[]{"--print-settings-schema"});
        } finally {
            System.setOut(realOut);
        }
        String printed = captured.toString(StandardCharsets.UTF_8);

        // Valid JSON.
        assertTrue(JsonParser.parseString(printed).isJsonObject(),
                "the printed schema must be a JSON object");

        // Equal to the resource on the classpath.
        String resource;
        try (InputStream in = Settings.class.getResourceAsStream(Settings.SCHEMA_RESOURCE)) {
            assertNotNull(in, "schema resource present");
            resource = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertEquals(resource, printed,
                "--print-settings-schema output must equal the resource");
    }
}
