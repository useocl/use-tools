package dev.usemcp;

import dev.usemcp.host.HostException;

import java.io.IOException;
import java.nio.file.LinkOption;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Path confinement for the server boundary. Every {@code path}, {@code file} and
 * {@code base_dir} argument a client supplies is passed through
 * {@link #confine} (or {@link #confineDir}) <em>before</em> the host sees it, so
 * the host only ever receives a real, resolved path that lies inside one of the
 * configured roots.
 *
 * <p>The carried-over findings from the earlier Python attempt drive the design:
 * confinement is <strong>component-wise</strong> (a sibling whose name merely
 * shares a prefix, such as {@code /r-other} against root {@code /r}, is
 * <em>not</em> inside the root) and <strong>symlink-aware</strong> (both the
 * candidate and each root are resolved with {@link Path#toRealPath} so a symlink
 * pointing out of a root is refused, not followed into acceptance).
 *
 * <p>A refusal is a {@link HostException} of type
 * {@link HostException#PATH_REFUSED}. Its message names only the offending path
 * and the reason; it <strong>never</strong> contains any file content, so a
 * hostile path can leak nothing about the file it points at.
 */
public final class PathPolicy {

    /** Maximum accepted length of a path string, in characters. */
    public static final int MAX_PATH_CHARS = 4096;

    /** Accepted suffixes for a model/script file. */
    private static final List<String> ALLOWED_SUFFIXES = List.of(".use", ".soil");

    private PathPolicy() {
    }

    /**
     * Confine a file path argument: it must be a non-null string of at most
     * {@value #MAX_PATH_CHARS} characters, free of NUL, carrying a {@code .use}
     * or {@code .soil} suffix, pointing at an existing regular file whose real
     * (symlink-resolved) location lies inside one of {@code roots}.
     *
     * @return the resolved real path, inside a root, safe for the host to open
     * @throws HostException {@code PathRefused} if any condition fails
     */
    public static Path confine(Object pathArg, List<Path> roots) {
        String raw = requireString(pathArg);
        checkSyntax(raw);
        if (!hasAllowedSuffix(raw)) {
            throw refuse(raw, "suffix must be one of " + ALLOWED_SUFFIXES);
        }
        Path real = resolveRealOrMissing(raw, roots);
        if (!Files.isRegularFile(real, LinkOption.NOFOLLOW_LINKS)
                && !Files.isRegularFile(real)) {
            throw refuse(raw, "not a regular file");
        }
        requireInsideRoots(raw, real, roots);
        return real;
    }

    /**
     * Confine a {@code base_dir} argument: the same syntax checks, but the target
     * must be an <em>existing directory</em> (no suffix requirement), and its
     * real location must lie inside a root.
     *
     * @return the resolved real directory path, inside a root
     * @throws HostException {@code PathRefused} if any condition fails
     */
    public static Path confineDir(Object pathArg, List<Path> roots) {
        String raw = requireString(pathArg);
        checkSyntax(raw);
        Path real = resolveReal(raw);
        if (!Files.isDirectory(real)) {
            throw refuse(raw, "base_dir is not an existing directory");
        }
        requireInsideRoots(raw, real, roots);
        return real;
    }

    // ---- individual checks ----------------------------------------------------

    private static String requireString(Object pathArg) {
        if (!(pathArg instanceof String s)) {
            throw new HostException(HostException.PATH_REFUSED,
                    "path argument must be a string");
        }
        return s;
    }

    private static void checkSyntax(String raw) {
        if (raw.indexOf('\0') >= 0) {
            throw new HostException(HostException.PATH_REFUSED,
                    "path contains a NUL character");
        }
        if (raw.length() > MAX_PATH_CHARS) {
            throw new HostException(HostException.PATH_REFUSED,
                    "path longer than " + MAX_PATH_CHARS + " characters");
        }
        if (raw.isBlank()) {
            throw new HostException(HostException.PATH_REFUSED, "path is empty");
        }
    }

    private static boolean hasAllowedSuffix(String raw) {
        String lower = raw.toLowerCase();
        for (String suffix : ALLOWED_SUFFIXES) {
            if (lower.endsWith(suffix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Like {@link #resolveReal} for a file argument, but a path that does not exist is judged by
     * where it WOULD be: the deepest existing ancestor is resolved (symlinks followed) and the
     * missing remainder appended. A missing file inside a root is a {@code FileNotFoundError}
     * (an ordinary mistake); a missing file anywhere else stays a {@code PathRefused}, so the
     * answer never reveals whether something exists outside the roots.
     */
    private static Path resolveRealOrMissing(String raw, List<Path> roots) {
        Path abs = null;
        try {
            abs = Path.of(raw).toAbsolutePath();
            return abs.toRealPath();
        } catch (java.nio.file.NoSuchFileException missing) {
            // fall through to the missing-file decision below
        } catch (IOException e) {
            throw refuse(raw, "cannot resolve path (unreadable)");
        } catch (java.nio.file.InvalidPathException e) {
            throw refuse(raw, "not a valid path");
        }
        Path lexical = abs.normalize();
        Path ancestor = lexical;
        while (ancestor != null && !Files.exists(ancestor)) {
            ancestor = ancestor.getParent();
        }
        if (ancestor == null) {
            throw refuse(raw, "cannot resolve path (does not exist or is unreadable)");
        }
        Path realAncestor;
        try {
            realAncestor = ancestor.toRealPath();
        } catch (IOException e) {
            throw refuse(raw, "cannot resolve path (unreadable)");
        }
        Path wouldBe = realAncestor.resolve(ancestor.relativize(lexical));
        requireInsideRoots(raw, wouldBe, roots); // throws PathRefused when outside
        throw new HostException(HostException.FILE_NOT_FOUND, "model file not found: " + raw);
    }

    /**
     * Resolve {@code raw} to its real path with symbolic links followed. A path
     * that cannot be resolved (does not exist, or a symlink cycle) is refused;
     * the message names only the path, never its target or content.
     */
    private static Path resolveReal(String raw) {
        try {
            return Path.of(raw).toAbsolutePath().toRealPath();
        } catch (IOException e) {
            throw refuse(raw, "cannot resolve path (does not exist or is unreadable)");
        } catch (java.nio.file.InvalidPathException e) {
            throw refuse(raw, "not a valid path");
        }
    }

    /**
     * Component-wise, symlink-aware containment: {@code real} must lie inside the
     * real path of at least one root. {@link Path#startsWith} compares whole name
     * elements, so {@code /r-other} is not inside {@code /r}.
     */
    private static void requireInsideRoots(String raw, Path real, List<Path> roots) {
        for (Path root : roots) {
            Path realRoot;
            try {
                realRoot = root.toAbsolutePath().toRealPath();
            } catch (IOException e) {
                continue; // a root that no longer exists cannot contain anything
            }
            if (real.startsWith(realRoot)) {
                return;
            }
        }
        throw refuse(raw, "outside the configured roots");
    }

    private static HostException refuse(String raw, String reason) {
        // Name only the path and the reason. Never include file content.
        return new HostException(HostException.PATH_REFUSED,
                "path refused: " + reason + ": " + raw);
    }
}
