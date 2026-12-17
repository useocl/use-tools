package dev.usemcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static java.util.concurrent.TimeUnit.SECONDS;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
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
import org.junit.jupiter.api.io.TempDir;

/**
 * A test of the test. The path confinement in {@link PathPolicy} depends on two
 * things being correct: a <em>component-wise</em> containment check (not a
 * string prefix), and <em>symlink resolution</em> on the candidate path. This
 * test copies {@code PathPolicy} (and its only dependency {@code HostException})
 * into a temporary source tree, applies one mutation, compiles the mutant, and
 * asserts that the mutant <em>accepts</em> a path the real policy refuses — so
 * the corresponding {@link PathPolicyTest} case genuinely exercises that logic.
 *
 * <ul>
 *   <li>Mutant A replaces the component-wise {@code real.startsWith(realRoot)}
 *       with a string-prefix test: it then wrongly accepts a sibling whose name
 *       merely shares a prefix ({@code /r-other} against root {@code /r}).</li>
 *   <li>Mutant B removes symlink resolution (resolves with
 *       {@code NOFOLLOW_LINKS}): it then wrongly accepts a symlink that lives
 *       inside the root but points outside it.</li>
 * </ul>
 */
@Timeout(value = 30, unit = SECONDS)
class PathPolicyMutationTest {

    @Test
    void componentWiseMutantAcceptsASiblingTheRealPolicyRefuses(@TempDir Path base) throws Exception {
        String mutated = mutate(
                "real.startsWith(realRoot)",
                "real.toString().startsWith(realRoot.toString())");
        Class<?> mutant = compileMutant(base.resolve("mutantA"), mutated);
        Method confine = mutant.getMethod("confine", Object.class, List.class);

        // root = <base>/r ; sibling = <base>/r-other with a model inside it.
        Path root = Files.createDirectory(base.resolve("r"));
        Path sibling = Files.createDirectory(base.resolve("r-other"));
        Path model = sibling.resolve("m.use");
        Files.writeString(model, "model M end");

        // The real policy refuses this (see PathPolicyTest.siblingWithSharedPrefix...).
        // The string-prefix mutant ACCEPTS it, because "<base>/r-other" starts
        // with the string "<base>/r". That difference is exactly what the real
        // test relies on.
        Object result = invoke(confine, model.toRealPath().toString(), List.of(root));
        assertNotNull(result, "string-prefix mutant should wrongly accept the sibling");
    }

    @Test
    void symlinkMutantAcceptsALinkOutOfRootThatTheRealPolicyRefuses(@TempDir Path base) throws Exception {
        Path root = Files.createDirectory(base.resolve("root"));
        Path outside = base.resolve("target.use");
        Files.writeString(outside, "model Secret end");
        Path link = root.resolve("link.use");
        try {
            Files.createSymbolicLink(link, outside);
        } catch (UnsupportedOperationException | IOException noSymlinks) {
            assumeTrue(false, "symlinks not supported on this filesystem");
        }

        String mutated = mutate(".toRealPath()", ".toRealPath(java.nio.file.LinkOption.NOFOLLOW_LINKS)");
        Class<?> mutant = compileMutant(base.resolve("mutantB"), mutated);
        Method confine = mutant.getMethod("confine", Object.class, List.class);

        // Real policy refuses (the link's real target is outside root). The
        // NOFOLLOW mutant keeps the link path inside root and ACCEPTS it.
        Object result = invoke(confine, link.toString(), List.of(root));
        assertNotNull(result, "no-symlink mutant should wrongly accept the escaping link");
    }

    // ---- helpers --------------------------------------------------------------

    private static String mutate(String from, String to) throws IOException {
        Path src = Path.of("src", "main", "java", "dev", "usemcp", "PathPolicy.java");
        assertTrue(Files.isRegularFile(src), "PathPolicy source not found at " + src);
        String original = Files.readString(src, StandardCharsets.UTF_8);
        assertTrue(original.contains(from), "expected '" + from + "' in PathPolicy source");
        return original.replace(from, to);
    }

    private static Class<?> compileMutant(Path tmp, String mutatedPolicy) throws Exception {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "a JDK (not just a JRE) is required to run this test");

        Path pkg = tmp.resolve(Path.of("src", "dev", "usemcp"));
        Path hostPkg = tmp.resolve(Path.of("src", "dev", "usemcp", "host"));
        Files.createDirectories(pkg);
        Files.createDirectories(hostPkg);

        // Copy the dependency HostException verbatim. It moved to the use-host
        // module (task L0), so it is read from the sibling module's sources.
        Path hostSrc = Path.of("..", "use-host", "src", "main", "java", "dev", "usemcp", "host", "HostException.java");
        Files.copy(hostSrc, hostPkg.resolve("HostException.java"));
        // Write the mutated PathPolicy.
        Path policySrc = pkg.resolve("PathPolicy.java");
        Files.writeString(policySrc, mutatedPolicy, StandardCharsets.UTF_8);

        Path classes = tmp.resolve("classes");
        Files.createDirectories(classes);
        int rc = compiler.run(null, null, null,
                "-d", classes.toString(),
                hostPkg.resolve("HostException.java").toString(),
                policySrc.toString());
        assertEquals(0, rc, "mutant must compile");

        URLClassLoader cl = new URLClassLoader(
                new URL[]{classes.toUri().toURL()},
                PathPolicyMutationTest.class.getClassLoader().getParent());
        return Class.forName("dev.usemcp.PathPolicy", true, cl);
    }

    /** Invoke confine reflectively; return the result, or null if it refused. */
    private static Object invoke(Method confine, String path, List<Path> roots) throws Exception {
        try {
            return confine.invoke(null, path, roots);
        } catch (InvocationTargetException ite) {
            // A refusal (HostException) surfaces here: the mutant did NOT accept.
            return null;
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
