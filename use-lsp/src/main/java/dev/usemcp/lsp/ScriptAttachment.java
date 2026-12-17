package dev.usemcp.lsp;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Which model a {@code .soil} script is attached to (task L3; moved out of
 * {@link LiveRunner} in N4b with unchanged behaviour so the live runner and the
 * pull diagnostics share it). First match wins: a first-line
 * {@code -- use-model: <relative path>} header (resolved against the script's
 * directory), else the only {@code *.use} file in that directory, else none. The
 * resolved path must lie within the workspace roots (or, with no roots, within
 * the script's own directory); otherwise the attachment is {@link State#OUTSIDE}.
 */
final class ScriptAttachment {

    enum State { OK, NONE, OUTSIDE }

    /** First-line attachment header: {@code -- use-model: <relative path>}. */
    private static final Pattern MODEL_HEADER =
            Pattern.compile("^\\s*--\\s*use-model:\\s*(.+?)\\s*$");

    final State state;
    /** The attached model (normalised); null unless {@link State#OK}. */
    final Path modelPath;

    private ScriptAttachment(State state, Path modelPath) {
        this.state = state;
        this.modelPath = modelPath;
    }

    static ScriptAttachment none() {
        return new ScriptAttachment(State.NONE, null);
    }

    static ScriptAttachment outside() {
        return new ScriptAttachment(State.OUTSIDE, null);
    }

    static ScriptAttachment ok(Path p) {
        return new ScriptAttachment(State.OK, p.normalize());
    }

    /** Resolve the model of the script at {@code soilUri} with text {@code scriptText}. */
    static ScriptAttachment resolve(String soilUri, String scriptText, List<Path> roots) {
        Path script = uriToPath(soilUri);
        if (script == null) {
            return none();
        }
        Path dir = script.getParent();
        if (dir == null) {
            return none();
        }
        // 1. Header.
        String header = firstNonBlankLine(scriptText);
        if (header != null) {
            Matcher m = MODEL_HEADER.matcher(header);
            if (m.matches()) {
                Path candidate = dir.resolve(m.group(1)).normalize();
                if (!withinRoots(candidate, dir, roots)) {
                    return outside();
                }
                return ok(candidate);
            }
        }
        // 2. The only *.use in the directory.
        List<Path> uses = new ArrayList<>();
        try (var stream = Files.list(dir)) {
            stream.filter(p -> p.getFileName().toString().toLowerCase().endsWith(".use"))
                    .forEach(uses::add);
        } catch (IOException e) {
            return none();
        }
        if (uses.size() == 1) {
            Path candidate = uses.get(0).normalize();
            if (!withinRoots(candidate, dir, roots)) {
                return outside();
            }
            return ok(candidate);
        }
        // 3. None (zero or ambiguous): no live diagnostics, silently.
        return none();
    }

    /**
     * True if {@code candidate} (resolved through symlinks) lies inside any real
     * root, or inside {@code scriptDir} when there are no roots.
     */
    static boolean withinRoots(Path candidate, Path scriptDir, List<Path> roots) {
        if (roots == null || roots.isEmpty()) {
            return isWithinRealRoots(candidate, List.of(scriptDir));
        }
        return isWithinRealRoots(candidate, roots);
    }

    /**
     * True if {@code candidate}, resolved through symlinks, lies inside at least
     * one of {@code roots} (also resolved through symlinks). Rejects symlink
     * escapes whether the target exists or is a dangling link.
     */
    static boolean isWithinRealRoots(Path candidate, List<Path> roots) {
        if (candidate == null || roots == null || roots.isEmpty()) {
            return false;
        }
        Path realCandidate = realOrNormalized(candidate);
        if (realCandidate == null) {
            return false;
        }
        for (Path root : roots) {
            if (root == null) {
                continue;
            }
            Path realRoot = realOrNormalized(root);
            if (realRoot != null && realCandidate.startsWith(realRoot)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Resolve {@code p} via {@link Path#toRealPath}, falling back to resolving
     * the nearest existing ancestor (and any dangling symlink target) so symlink
     * checks still work when the leaf file does not exist.
     */
    static Path realOrNormalized(Path p) {
        if (p == null) {
            return null;
        }
        Path abs = p.toAbsolutePath().normalize();
        try {
            if (Files.exists(abs)) {
                return abs.toRealPath();
            }
            if (Files.isSymbolicLink(abs)) {
                Path target = Files.readSymbolicLink(abs);
                Path parent = abs.getParent();
                Path resolved = parent == null ? target : realOrNormalized(parent).resolve(target);
                return resolved.toAbsolutePath().normalize();
            }
            // Walk up to the nearest existing ancestor and resolve it.
            java.util.Deque<Path> tail = new java.util.ArrayDeque<>();
            Path cur = abs;
            while (cur != null && !Files.exists(cur)) {
                if (Files.isSymbolicLink(cur)) {
                    Path target = Files.readSymbolicLink(cur);
                    Path parent = cur.getParent();
                    Path resolved = (parent == null ? target : realOrNormalized(parent).resolve(target))
                            .toAbsolutePath().normalize();
                    for (Path seg : tail) {
                        resolved = resolved.resolve(seg);
                    }
                    return resolved.normalize();
                }
                if (cur.getFileName() != null) {
                    tail.addFirst(cur.getFileName());
                }
                cur = cur.getParent();
            }
            Path base = cur != null ? cur.toRealPath() : abs;
            for (Path seg : tail) {
                base = base.resolve(seg);
            }
            return base.normalize();
        } catch (IOException e) {
            return null;
        }
    }

    private static String firstNonBlankLine(String text) {
        for (String l : text.split("\r\n|\r|\n", -1)) {
            if (!l.isBlank()) {
                return l;
            }
        }
        return null;
    }

    /** A {@code file:} URI (or a plain path) as a path, or null. */
    static Path uriToPath(String uri) {
        try {
            if (uri.startsWith("file:")) {
                return Paths.get(java.net.URI.create(uri));
            }
            return Paths.get(uri);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
