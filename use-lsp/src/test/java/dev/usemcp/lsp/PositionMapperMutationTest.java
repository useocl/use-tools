package dev.usemcp.lsp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Mutation self-check for {@link PositionMapper}. Copies the real source into a
 * temporary tree, replaces its UTF-16 offset computation with naive code-point
 * counting, compiles the mutant, and proves that the surrogate-pair expectation
 * (an emoji before the column counts as two UTF-16 units) <b>fails</b> against
 * the mutant &mdash; demonstrating that the test genuinely exercises UTF-16
 * handling rather than passing by accident.
 */
class PositionMapperMutationTest {

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void surrogatePairTestFailsAgainstCodePointCountingMutant() throws Exception {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "a JDK (not just a JRE) is required to run the mutation self-check");

        // Read the real source.
        Path realSrc = Path.of("src", "main", "java", "dev", "usemcp", "lsp", "PositionMapper.java");
        String source = Files.readString(realSrc);

        // The correct code converts a code-point index to a UTF-16 offset:
        //   utf16 = line.offsetByCodePoints(0, cpIndex)
        // The mutant uses the code-point index directly (code-point counting),
        // so a leading surrogate pair no longer advances the column by two.
        String mutated = source.replace(
                "int utf16 = (cpIndex >= cpCount)\n"
                        + "                ? line.length()\n"
                        + "                : line.offsetByCodePoints(0, cpIndex);",
                "int utf16 = cpIndex; // MUTANT: code-point counting, not UTF-16 units");
        assertNotEquals(source, mutated, "the mutation pattern must match the real source");

        // Write the mutant into a temp source tree and compile it.
        Path tmp = Files.createTempDirectory("pm-mutation");
        Path pkgDir = tmp.resolve(Path.of("dev", "usemcp", "lsp"));
        Files.createDirectories(pkgDir);
        Path mutantSrc = pkgDir.resolve("PositionMapper.java");
        Files.writeString(mutantSrc, mutated);

        Path classes = tmp.resolve("classes");
        Files.createDirectories(classes);

        // Compile against the current classpath (for the LSP4J Position/Range types).
        String cp = System.getProperty("java.class.path");
        int rc = compiler.run(null, null, null,
                "-classpath", cp,
                "-d", classes.toString(),
                mutantSrc.toString());
        assertEquals(0, rc, "the mutant source must compile");

        // Load the mutant via a child-first loader so our mutant class is used
        // even though the real PositionMapper is on the parent classpath; LSP4J
        // types still resolve through the parent.
        byte[] bytes = Files.readAllBytes(classes.resolve(
                Path.of("dev", "usemcp", "lsp", "PositionMapper.class")));
        ChildFirstLoader cf = new ChildFirstLoader(
                PositionMapperMutationTest.class.getClassLoader(),
                "dev.usemcp.lsp.PositionMapper", bytes);
        Class<?> mutantClass = cf.loadClass("dev.usemcp.lsp.PositionMapper");
        assertEquals(cf, mutantClass.getClassLoader(),
                "the mutant class must come from the child-first loader");

        Object mutant = mutantClass.getConstructor(String.class).newInstance("\uD83D\uDE00 x");
        Method toLsp = mutantClass.getMethod("toLsp", int.class, int.class);
        Object pos = toLsp.invoke(mutant, 1, 3);
        Method getCharacter = pos.getClass().getMethod("getCharacter");
        int mutantChar = (Integer) getCharacter.invoke(pos);

        // The correct value (asserted by PositionMapperTest) is 3; the mutant,
        // counting code points, yields 2. So the surrogate-pair expectation
        // FAILS against the mutant: that is exactly what this self-check proves.
        assertNotEquals(3, mutantChar,
                "the code-point-counting mutant must NOT produce the correct UTF-16 column 3");
        assertEquals(2, mutantChar, "the mutant counts code points -> column 2");
    }

    /**
     * A minimal child-first class loader for a single named class: it serves the
     * given bytes for that one class and delegates everything else to the parent,
     * so the mutant {@code PositionMapper} is used even though the real one is on
     * the parent classpath.
     */
    private static final class ChildFirstLoader extends ClassLoader {
        private final String target;
        private final byte[] bytes;

        ChildFirstLoader(ClassLoader parent, String target, byte[] bytes) {
            super(parent);
            this.target = target;
            this.bytes = bytes;
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.equals(target)) {
                synchronized (getClassLoadingLock(name)) {
                    Class<?> c = findLoadedClass(name);
                    if (c == null) {
                        c = defineClass(name, bytes, 0, bytes.length);
                    }
                    if (resolve) {
                        resolveClass(c);
                    }
                    return c;
                }
            }
            return super.loadClass(name, resolve);
        }
    }
}
