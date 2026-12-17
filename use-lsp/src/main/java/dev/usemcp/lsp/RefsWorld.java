package dev.usemcp.lsp;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Everything a references/highlight/rename request needs: the model (parsed once
 * by {@link ModelIndex}, scanned by {@link ModelScan}) and every {@code .soil}
 * script in the workspace that is attached to that model (the same attachment rule
 * as the live runner, via {@link ModelSnapshot#resolveAttachedModel}), each
 * scanned against the model. Open documents win over files on disk.
 */
final class RefsWorld {

    /** The editor's view of open documents (text and the URI the client used). */
    interface Host {
        String openText(Path p);

        String openUri(Path p);
    }

    /** A host over a snapshot of the open documents (URI to text). */
    static Host hostOf(Map<String, String> open) {
        return new Host() {
            private String uriOf(Path p) {
                for (String u : open.keySet()) {
                    if (p.equals(pathOf(u))) {
                        return u;
                    }
                }
                return null;
            }

            @Override
            public String openText(Path p) {
                String u = uriOf(p);
                return u == null ? null : open.get(u);
            }

            @Override
            public String openUri(Path p) {
                return uriOf(p);
            }
        };
    }

    record Script(String uri, Path path, String text, Occurrences occ) {
    }

    final String modelUri;
    final Path modelPath;
    final String modelText;
    final ModelIndex ix;
    final Mdl mdl;
    final Occurrences model;
    final Map<String, Script> scripts = new LinkedHashMap<>();
    /** Attached scripts that could not be read (a rename must not skip them). */
    final List<String> unreadable = new ArrayList<>();

    private RefsWorld(String modelUri, Path modelPath, String modelText, Mdl mdl) {
        this.modelUri = modelUri;
        this.modelPath = modelPath;
        this.modelText = modelText;
        this.ix = mdl == null ? null : mdl.ix;
        this.mdl = mdl;
        this.model = mdl == null ? new Occurrences() : ModelScan.scan(mdl.ix, mdl);
    }

    static Path pathOf(String uri) {
        try {
            if (uri == null) {
                return null;
            }
            return (uri.startsWith("file:") ? Paths.get(URI.create(uri)) : Paths.get(uri))
                    .toAbsolutePath().normalize();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Build the world for a request on {@code uri} (a model when {@code isModel},
     * else a script). Returns null when a script has no attached model or the model
     * cannot be read.
     */
    static RefsWorld build(String uri, String text, boolean isModel, List<Path> roots,
                           long maxBytes, Host host) {
        return build(uri, text, isModel, roots, maxBytes, host, null);
    }

    /** As {@link #build}, with a model-resolution override for tests (class-blind mutants). */
    static RefsWorld build(String uri, String text, boolean isModel, List<Path> roots,
                           long maxBytes, Host host, java.util.function.Function<ModelIndex, Mdl> mdlFactory) {
        Path reqPath = pathOf(uri);
        Path modelPath = isModel ? reqPath : ModelSnapshot.resolveAttachedModel(uri, text, roots);
        if (modelPath == null) {
            return null;
        }
        modelPath = modelPath.toAbsolutePath().normalize();
        String modelText = isModel ? text : read(modelPath, host, maxBytes);
        if (modelText == null) {
            return null;
        }
        ModelIndex ix = ModelIndex.of(modelText, null);
        Mdl mdl = ix.isGood() ? (mdlFactory == null ? new Mdl(ix) : mdlFactory.apply(ix)) : null;
        String modelUri = isModel ? uri : uriOf(modelPath, host);
        RefsWorld w = new RefsWorld(modelUri, modelPath, modelText, mdl);
        if (mdl == null) {
            return w;
        }
        List<Path> search = roots == null || roots.isEmpty()
                ? List.of(modelPath.getParent()) : roots;
        List<Path> found = new ArrayList<>();
        for (Path root : search) {
            files(root, ".soil", found);
        }
        if (!isModel && reqPath != null && !found.contains(reqPath)) {
            found.add(reqPath);
        }
        for (Path sp : found) {
            String suri = sp.equals(reqPath) ? uri : uriOf(sp, host);
            String stext = sp.equals(reqPath) && !isModel ? text : read(sp, host, maxBytes);
            if (stext == null) {
                Path att = unreadableAttached(sp, suri, roots, modelPath);
                if (att != null) {
                    w.unreadable.add(suri);
                }
                continue;
            }
            Path attached = ModelSnapshot.resolveAttachedModel(suri, stext, roots);
            if (attached == null || !attached.toAbsolutePath().normalize().equals(modelPath)) {
                continue;
            }
            w.scripts.put(suri, new Script(suri, sp, stext, SoilScan.scan(stext, mdl)));
        }
        return w;
    }

    /** A script too large or unreadable: count it as attached when its (cheap) header says so. */
    private static Path unreadableAttached(Path sp, String suri, List<Path> roots, Path modelPath) {
        try (var lines = Files.lines(sp, StandardCharsets.UTF_8)) {
            String first = lines.filter(l -> !l.isBlank()).findFirst().orElse("");
            Path a = ModelSnapshot.resolveAttachedModel(suri, first, roots);
            return a != null && a.toAbsolutePath().normalize().equals(modelPath) ? a : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String uriOf(Path p, Host host) {
        String u = host == null ? null : host.openUri(p);
        return u != null ? u : p.toUri().toString();
    }

    private static String read(Path p, Host host, long maxBytes) {
        String open = host == null ? null : host.openText(p);
        if (open != null) {
            return open;
        }
        try {
            if (Files.size(p) > maxBytes) {
                return null;
            }
            return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    /** Regular files with extension {@code ext} under {@code root} (depth 6, no dot-directories, no symlink escapes, at most 500). */
    static void files(Path root, String ext, List<Path> out) {
        if (root == null || !Files.isDirectory(root)) {
            return;
        }
        Path realRoot = ScriptAttachment.realOrNormalized(root);
        if (realRoot == null) {
            return;
        }
        try (Stream<Path> walk = Files.walk(root, 6)) {
            walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase().endsWith(ext))
                    .filter(p -> {
                        for (Path seg : root.relativize(p)) {
                            if (seg.toString().startsWith(".")) {
                                return false;
                            }
                        }
                        Path real = ScriptAttachment.realOrNormalized(p);
                        return real != null && real.startsWith(realRoot);
                    })
                    .limit(500)
                    .map(p -> p.toAbsolutePath().normalize())
                    .forEach(p -> {
                        if (!out.contains(p)) {
                            out.add(p);
                        }
                    });
        } catch (Exception e) {
            // unreadable root: skip
        }
    }

    /**
     * The world of a request that names only a document URI (a call-hierarchy item):
     * a {@code .use} URI is a model, anything else a script. Text comes from the open
     * documents, else from disk. Null when it cannot be read or has no model.
     */
    static RefsWorld fromUri(String uri, List<Path> roots, long maxBytes, Host host) {
        Path p = pathOf(uri);
        if (p == null) {
            return null;
        }
        String text = read(p, host, maxBytes);
        return text == null ? null : build(uri, text, p.toString().toLowerCase().endsWith(".use"),
                roots, maxBytes, host);
    }

    private Boolean compiles;

    /** Whether USE compiles the model text (computed once per world). */
    synchronized boolean compiles() {
        if (compiles == null) {
            compiles = ModelSnapshot.compile(modelText) != null;
        }
        return compiles;
    }

    Occurrences occFor(String uri) {
        if (uri != null && uri.equals(modelUri)) {
            return model;
        }
        Script s = scripts.get(uri);
        return s == null ? null : s.occ();
    }

    String textFor(String uri) {
        if (uri != null && uri.equals(modelUri)) {
            return modelText;
        }
        Script s = scripts.get(uri);
        return s == null ? null : s.text();
    }
}
