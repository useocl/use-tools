package dev.usemcp;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Unit tests for {@link Config#fromEnv(Map)} environment parsing. */
final class ConfigTest {

    @Test
    void defaults_when_env_empty() {
        Config c = Config.fromEnv(Map.of());
        Path cwd = Paths.get("").toAbsolutePath().normalize();
        assertEquals(1, c.roots().size());
        assertEquals(cwd, c.roots().get(0));
        assertEquals(Duration.ofSeconds(120), c.timeout());
        assertTrue(c.runDir().startsWith(cwd.resolve("runs")), c.runDir().toString());
    }

    @Test
    void roots_are_split_on_colon_and_made_absolute() {
        Config c = Config.fromEnv(Map.of("USE_MCP_ROOTS", "/tmp/a:/tmp/b"));
        assertEquals(2, c.roots().size());
        assertEquals(Path.of("/tmp/a"), c.roots().get(0));
        assertEquals(Path.of("/tmp/b"), c.roots().get(1));
    }

    @Test
    void run_dir_is_honoured() {
        Config c = Config.fromEnv(Map.of("USE_MCP_RUN_DIR", "/tmp/myrun"));
        assertEquals(Path.of("/tmp/myrun"), c.runDir());
    }

    @Test
    void timeout_seconds_parse_to_duration() {
        assertEquals(Duration.ofSeconds(30),
                Config.fromEnv(Map.of("USE_MCP_TIMEOUT", "30")).timeout());
        assertEquals(Duration.ofMillis(1500),
                Config.fromEnv(Map.of("USE_MCP_TIMEOUT", "1.5")).timeout());
    }
}
