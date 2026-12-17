package dev.usemcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static java.util.concurrent.TimeUnit.SECONDS;

import dev.usemcp.host.HostException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * J03 path-confinement tests. {@link PathPolicy} is component-wise and
 * symlink-aware; every hostile case must be refused with {@link
 * HostException#PATH_REFUSED}, and a valid path inside a root must be accepted.
 */
@Timeout(value = 30, unit = SECONDS)
class PathPolicyTest {

    private static Path mkFile(Path dir, String name, String content) throws Exception {
        Path p = dir.resolve(name);
        Files.writeString(p, content);
        return p.toRealPath();
    }

    private static HostException refused(Runnable r) {
        HostException e = assertThrows(HostException.class, r::run);
        assertEquals(HostException.PATH_REFUSED, e.type(), e.getMessage());
        return e;
    }

    @Test
    void validPathInsideRootIsAccepted(@TempDir Path root) throws Exception {
        Path model = mkFile(root, "m.use", "model M end");
        List<Path> roots = List.of(root);
        Path confined = PathPolicy.confine(model.toString(), roots);
        assertEquals(model.toRealPath(), confined);
    }

    @Test
    void relativeTraversalOutsideRootIsRefused(@TempDir Path base) throws Exception {
        Path root = Files.createDirectory(base.resolve("root"));
        Path outside = mkFile(base, "secret.use", "model X end");
        // A ../ traversal from inside root that climbs out must be refused.
        String traversal = root.resolve("..").resolve("secret.use").toString();
        refused(() -> PathPolicy.confine(traversal, List.of(root)));
        // Sanity: the file does exist (so the refusal is about location, not absence).
        assertTrue(Files.isRegularFile(outside));
    }

    @Test
    void absolutePathOutsideRootIsRefused(@TempDir Path base) throws Exception {
        Path root = Files.createDirectory(base.resolve("root"));
        Path outside = mkFile(base, "outside.use", "model X end");
        refused(() -> PathPolicy.confine(outside.toString(), List.of(root)));
    }

    @Test
    void siblingWithSharedPrefixIsNotInsideRoot(@TempDir Path base) throws Exception {
        // root = <base>/r ; sibling = <base>/r-other. "/r-other" shares the
        // textual prefix "/r" but is NOT inside it component-wise.
        Path root = Files.createDirectory(base.resolve("r"));
        Path sibling = Files.createDirectory(base.resolve("r-other"));
        Path model = mkFile(sibling, "m.use", "model M end");
        refused(() -> PathPolicy.confine(model.toString(), List.of(root)));
    }

    @Test
    void symlinkPointingOutOfRootIsRefused(@TempDir Path base) throws Exception {
        Path root = Files.createDirectory(base.resolve("root"));
        Path outside = mkFile(base, "target.use", "model Secret end");
        Path link = root.resolve("link.use");
        try {
            Files.createSymbolicLink(link, outside);
        } catch (UnsupportedOperationException | java.io.IOException noSymlinks) {
            assumeTrue(false, "symlinks not supported on this filesystem");
        }
        // The link lives inside root, but its real target is outside: refuse.
        refused(() -> PathPolicy.confine(link.toString(), List.of(root)));
    }

    @Test
    void wrongSuffixIsRefused(@TempDir Path root) throws Exception {
        Path txt = mkFile(root, "model.txt", "model M end");
        refused(() -> PathPolicy.confine(txt.toString(), List.of(root)));
    }

    @Test
    void directoryGivenAsFileIsRefused(@TempDir Path root) throws Exception {
        // A directory named like a model file: not a regular file.
        Path dir = Files.createDirectory(root.resolve("notafile.use"));
        refused(() -> PathPolicy.confine(dir.toString(), List.of(root)));
    }

    @Test
    void nulCharacterIsRefused(@TempDir Path root) {
        refused(() -> PathPolicy.confine(root + "/a\u0000b.use", List.of(root)));
    }

    @Test
    void overLongPathIsRefused(@TempDir Path root) {
        StringBuilder sb = new StringBuilder(root.toString());
        sb.append('/');
        while (sb.length() <= PathPolicy.MAX_PATH_CHARS) {
            sb.append('a');
        }
        sb.append(".use");
        refused(() -> PathPolicy.confine(sb.toString(), List.of(root)));
    }

    @Test
    void nonStringPathIsRefused(@TempDir Path root) {
        refused(() -> PathPolicy.confine(42, List.of(root)));
        refused(() -> PathPolicy.confine(null, List.of(root)));
    }

    @Test
    void confineDirRequiresExistingDirectoryInsideRoot(@TempDir Path root) throws Exception {
        Path sub = Files.createDirectory(root.resolve("sub"));
        assertEquals(sub.toRealPath(), PathPolicy.confineDir(sub.toString(), List.of(root)));
        // A file is not a directory.
        Path file = mkFile(root, "x.use", "model M end");
        refused(() -> PathPolicy.confineDir(file.toString(), List.of(root)));
        // A non-existent directory is refused.
        refused(() -> PathPolicy.confineDir(root.resolve("nope").toString(), List.of(root)));
    }

    @Test
    void refusalMessageNeverContainsFileContent(@TempDir Path base) throws Exception {
        Path root = Files.createDirectory(base.resolve("root"));
        // Secret content with the marker; the file is outside the root.
        Path secret = mkFile(base, "secret.use", "model SECRET-MARKER-42 end");
        HostException e = refused(() -> PathPolicy.confine(secret.toString(), List.of(root)));
        assertTrue(!e.getMessage().contains("SECRET-MARKER-42"),
                "refusal must not echo file content: " + e.getMessage());
    }

    @org.junit.jupiter.api.Test
    void missingFileInsideTheRootIsFileNotFoundNotPathRefused(@org.junit.jupiter.api.io.TempDir Path base) throws Exception {
        // Found by the black-box suite on J03: the spec says a missing model file inside the roots is a
        // FileNotFoundError; a missing file outside the roots must not reveal that it is missing.
        Path root = java.nio.file.Files.createDirectory(base.resolve("root"));
        Path outside = java.nio.file.Files.createDirectory(base.resolve("outside"));
        // inside, missing
        dev.usemcp.host.HostException inside = org.junit.jupiter.api.Assertions.assertThrows(
                dev.usemcp.host.HostException.class,
                () -> PathPolicy.confine(root.resolve("nope.use").toString(), java.util.List.of(root)));
        org.junit.jupiter.api.Assertions.assertEquals(dev.usemcp.host.HostException.FILE_NOT_FOUND, inside.type());
        // outside, missing: refused, not 'not found'
        dev.usemcp.host.HostException out = org.junit.jupiter.api.Assertions.assertThrows(
                dev.usemcp.host.HostException.class,
                () -> PathPolicy.confine(outside.resolve("nope.use").toString(), java.util.List.of(root)));
        org.junit.jupiter.api.Assertions.assertEquals(dev.usemcp.host.HostException.PATH_REFUSED, out.type());
        // missing file below a symlinked directory that points outside the root: refused
        java.nio.file.Files.createSymbolicLink(root.resolve("linkdir"), outside);
        dev.usemcp.host.HostException viaLink = org.junit.jupiter.api.Assertions.assertThrows(
                dev.usemcp.host.HostException.class,
                () -> PathPolicy.confine(root.resolve("linkdir").resolve("nope.use").toString(), java.util.List.of(root)));
        org.junit.jupiter.api.Assertions.assertEquals(dev.usemcp.host.HostException.PATH_REFUSED, viaLink.type());
        // sibling-prefix directory, missing file: refused
        Path sibling = java.nio.file.Files.createDirectory(base.resolve("root-other"));
        dev.usemcp.host.HostException sib = org.junit.jupiter.api.Assertions.assertThrows(
                dev.usemcp.host.HostException.class,
                () -> PathPolicy.confine(sibling.resolve("nope.use").toString(), java.util.List.of(root)));
        org.junit.jupiter.api.Assertions.assertEquals(dev.usemcp.host.HostException.PATH_REFUSED, sib.type());
    }
}
