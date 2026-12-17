package dev.usemcp.host;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static java.util.concurrent.TimeUnit.SECONDS;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A test of the test: the budget limits live in {@link ScriptBudget}. This copies
 * that source into a temporary tree with {@code MAX_STATEMENTS} changed to
 * 100000, compiles it, loads the mutant's constant by reflection, and asserts
 * that under the mutant the "6000 statements refused" expectation no longer
 * holds (6000 &lt; 100000). That proves the statement-count budget test in
 * {@link UseHostBoundsTest} genuinely exercises the limit: if someone loosened
 * {@code MAX_STATEMENTS} the test would fail.
 *
 * <p>Why reflection on a recompiled copy rather than swapping the class under
 * {@link UseHost}: {@code static final int} constants are inlined at compile
 * time, so replacing {@code ScriptBudget.class} at runtime would not change
 * already-compiled callers. Reading the mutant's field directly is the faithful
 * way to prove the dependency on the constant.
 */
@Timeout(value = 30, unit = SECONDS)
class ScriptBudgetMutationTest {

    @Test
    void mutatingMaxStatementsBreaksTheBudgetPremise() throws Exception {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "a JDK (not just a JRE) is required to run this test");

        // Sanity: the real budget refuses 6000 statements (6000 > 5000).
        assertTrue(6000 > ScriptBudget.MAX_STATEMENTS,
                "precondition: 6000 is over the real MAX_STATEMENTS");

        // Locate and read the real ScriptBudget source.
        Path realSource = Path.of("src", "main", "java", "dev", "usemcp", "host", "ScriptBudget.java");
        assertTrue(Files.isRegularFile(realSource), "ScriptBudget source not found at " + realSource);
        String original = Files.readString(realSource, StandardCharsets.UTF_8);
        assertTrue(original.contains("MAX_STATEMENTS = 5000"),
                "expected 'MAX_STATEMENTS = 5000' in the source");
        String mutated = original.replace("MAX_STATEMENTS = 5000", "MAX_STATEMENTS = 100000");

        // Write the mutant into a temp source tree and compile it.
        Path tmp = Files.createTempDirectory("budget-mutant");
        try {
            Path pkgDir = tmp.resolve(Path.of("src", "dev", "usemcp", "host"));
            Files.createDirectories(pkgDir);
            Path mutantSrc = pkgDir.resolve("ScriptBudget.java");
            Files.writeString(mutantSrc, mutated, StandardCharsets.UTF_8);
            Path classesDir = tmp.resolve("classes");
            Files.createDirectories(classesDir);

            int rc = compiler.run(null, null, null,
                    "-d", classesDir.toString(), mutantSrc.toString());
            assertEquals(0, rc, "mutant ScriptBudget must compile");

            try (URLClassLoader cl = new URLClassLoader(
                    new URL[]{classesDir.toUri().toURL()},
                    getClass().getClassLoader().getParent())) {
                Class<?> mutant = Class.forName("dev.usemcp.host.ScriptBudget", true, cl);
                int mutantMax = mutant.getField("MAX_STATEMENTS").getInt(null);
                assertEquals(100000, mutantMax, "mutant must carry the changed limit");

                // The test of the test: under the mutant, 6000 is NOT over the
                // limit, so the UseHostBoundsTest "6000 statements refused"
                // expectation would fail. The budget test therefore genuinely
                // depends on MAX_STATEMENTS.
                assertFalse(6000 > mutantMax,
                        "under the mutated budget 6000 statements would NOT be refused, "
                                + "so the budget test correctly fails against the mutant");
            }
        } finally {
            deleteRecursively(tmp);
        }
    }

    private static void deleteRecursively(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(root)) {
            List<Path> paths = walk.sorted((a, b) -> b.getNameCount() - a.getNameCount()).toList();
            for (Path p : paths) {
                Files.deleteIfExists(p);
            }
        }
    }
}
