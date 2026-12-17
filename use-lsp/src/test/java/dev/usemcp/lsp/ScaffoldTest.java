package dev.usemcp.lsp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Scaffold-level checks for the use-lsp module (task L0):
 * the LSP entry point exists, and the reusable USE host library is on this
 * module's classpath so a later task can embed it.
 */
class ScaffoldTest {

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void lspMainClassExists() throws ClassNotFoundException {
        Class<?> main = Class.forName("dev.usemcp.lsp.Main");
        assertNotNull(main, "dev.usemcp.lsp.Main should exist");
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void useHostIsLoadableFromClasspath() throws ClassNotFoundException {
        Class<?> host = Class.forName("dev.usemcp.host.UseHost");
        assertNotNull(host, "dev.usemcp.host.UseHost should be loadable from the use-lsp classpath");
        assertEquals("dev.usemcp.host", host.getPackageName());
        assertTrue(host.getName().endsWith("UseHost"));
    }
}
