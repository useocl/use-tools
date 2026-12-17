package dev.usemcp.lsp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Direct tests of {@link ModelSnapshot} against the {@code l4/traffic.use}
 * fixture: the model compiles, and classes, attributes, operations, roles,
 * enumeration literals, invariants and state names are all exposed (the enum
 * and state-machine accessors are resolved reflectively, so these pin that they
 * work against USE 7.5.0).
 */
class ModelSnapshotTest {

    private static String traffic() throws Exception {
        Path p = Paths.get(ModelSnapshotTest.class.getResource("/l4/traffic.use").toURI());
        return Files.readString(p);
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void compilesAndExposesEverything() throws Exception {
        ModelSnapshot s = ModelSnapshot.compile(traffic());
        assertNotNull(s, "fixture should compile");
        assertEquals("Traffic", s.modelName());

        // Two classes.
        assertTrue(s.classNames().contains("Light"));
        assertTrue(s.classNames().contains("Controller"));

        // Light attributes (colour, count), operation switch, role lights? no:
        // Light's navigable end is 'controller'.
        ModelSnapshot.ClassInfo light = s.classInfo("Light");
        assertNotNull(light);
        assertTrue(light.attributes().stream().anyMatch(m -> m.name().equals("colour")));
        assertTrue(light.attributes().stream().anyMatch(m -> m.name().equals("count")));
        assertTrue(light.operations().stream().anyMatch(m -> m.name().equals("switch")));
        assertTrue(light.roles().stream().anyMatch(m -> m.name().equals("controller")),
                "Light should navigate to 'controller'; roles=" + light.roles());

        ModelSnapshot.ClassInfo ctrl = s.classInfo("Controller");
        assertTrue(ctrl.roles().stream().anyMatch(m -> m.name().equals("lights")),
                "Controller should navigate to 'lights'; roles=" + ctrl.roles());

        // Enumeration literals.
        List<String> lits = s.allEnumLiterals();
        assertTrue(lits.contains("red"), "enum literals=" + lits);
        assertTrue(lits.contains("amber"));
        assertTrue(lits.contains("green"));

        // State names of Light's protocol machine.
        List<String> states = s.statesOf("Light");
        assertTrue(states.contains("off"), "states=" + states);
        assertTrue(states.contains("on"));
        assertTrue(states.contains("broken"));

        // Two invariants, each with a context class.
        assertEquals(2, s.invariants().size());
        assertTrue(s.invariants().stream()
                .anyMatch(i -> i.name().equals("countNonNeg") && "Light".equals(i.contextClass())));
        assertTrue(s.invariants().stream()
                .anyMatch(i -> i.name().equals("named") && "Controller".equals(i.contextClass())));
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void brokenTextDoesNotCompile() {
        assertEquals(null, ModelSnapshot.compile("model X\nclass A\nattribute\nend"));
    }
}
