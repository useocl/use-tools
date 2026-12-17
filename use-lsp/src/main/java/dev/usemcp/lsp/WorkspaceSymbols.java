package dev.usemcp.lsp;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import org.eclipse.lsp4j.DocumentSymbol;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.MessageParams;
import org.eclipse.lsp4j.MessageType;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.SymbolInformation;
import org.eclipse.lsp4j.SymbolKind;
import org.eclipse.lsp4j.services.LanguageClient;

/**
 * {@code workspace/symbol}: the document outlines (the one source of symbols,
 * {@link OutlineProvider}) of every {@code .use} model and every attached
 * {@code .soil} script under the workspace folders and of the open documents,
 * flattened, filtered by the query and ranked. Open text wins over disk. A model
 * with a syntax error has no outline and contributes nothing.
 *
 * <p>Matching is case-insensitive: the whole name, a prefix, a substring, or a
 * camel-case abbreviation (the query's letters are prefixes of successive words of
 * the name, {@code fD} for {@code feedDog}). Results are sorted exact, prefix,
 * substring, camel-case, then by name and place, and capped at {@link #LIMIT}.
 */
final class WorkspaceSymbols {

    static final int LIMIT = 200;

    private WorkspaceSymbols() {
    }

    private record Hit(int rank, SymbolInformation info) {
    }

    /** Symbols matching {@code query}; {@code log} gets a line when the result was cut at the cap. */
    static List<SymbolInformation> search(String query, List<Path> roots, Map<String, String> openDocs,
                                          long maxBytes, LanguageClient client) {
        RefsWorld.Host host = RefsWorld.hostOf(openDocs);
        Consumer<String> log = msg -> {
            if (client != null) {
                client.logMessage(new MessageParams(MessageType.Log, msg));
            }
        };
        List<Path> open = new ArrayList<>();
        for (String u : openDocs.keySet()) {
            Path op = RefsWorld.pathOf(u);
            if (op != null) {
                open.add(op);
            }
        }
        String q = query == null ? "" : query.strip();
        Set<Path> models = new LinkedHashSet<>();
        Set<Path> scripts = new LinkedHashSet<>();
        for (Path root : roots == null ? List.<Path>of() : roots) {
            List<Path> found = new ArrayList<>();
            RefsWorld.files(root, ".use", found);
            models.addAll(found);
            found.clear();
            RefsWorld.files(root, ".soil", found);
            scripts.addAll(found);
        }
        for (Path p : open) {
            (p.toString().toLowerCase(Locale.ROOT).endsWith(".use") ? models : scripts).add(p);
        }
        List<Hit> hits = new ArrayList<>();
        for (Path p : models) {
            String text = read(p, host, maxBytes);
            if (text != null) {
                String uri = uriOf(p, host);
                ModelIndex ix = ModelIndex.of(text, null);
                flatten(OutlineProvider.forModel(ix, new PositionMapper(text)), null, uri, q, false, hits);
                roles(ix, uri, q, hits);
            }
        }
        for (Path p : scripts) {
            String text = read(p, host, maxBytes);
            String uri = uriOf(p, host);
            if (text != null && ModelSnapshot.resolveAttachedModel(uri, text, roots) != null) {
                flatten(OutlineProvider.forScript(SoilIndex.of(text), new PositionMapper(text)),
                        p.getFileName().toString(), uri, q, true, hits);
            }
        }
        hits.sort(Comparator.<Hit>comparingInt(Hit::rank)
                .thenComparing(h -> h.info().getName().toLowerCase(Locale.ROOT))
                .thenComparing(h -> h.info().getLocation().getUri())
                .thenComparingInt(h -> h.info().getLocation().getRange().getStart().getLine()));
        List<SymbolInformation> out = new ArrayList<>();
        for (Hit h : hits) {
            if (out.size() == LIMIT) {
                log.accept("workspace/symbol: " + hits.size() + " matches for '" + q
                        + "', truncated to " + LIMIT);
                break;
            }
            out.add(h.info());
        }
        return out;
    }

    /** Explicit role names (the outline lists association ends by class name, not by role). */
    private static void roles(ModelIndex ix, String uri, String q, List<Hit> out) {
        for (ModelIndex.Assoc a : ix.isGood() ? ix.associations() : List.<ModelIndex.Assoc>of()) {
            for (ModelIndex.AssocEnd e : a.ends()) {
                ModelIndex.Name r = e.roleName();
                int rank = r == null ? -1 : rank(r.text(), q);
                if (rank >= 0) {
                    Range range = new Range(new Position(r.line() - 1, r.col()),
                            new Position(r.line() - 1, r.endCol()));
                    out.add(new Hit(rank, new SymbolInformation(r.text(), SymbolKind.Field,
                            new Location(uri, range), a.name().text())));
                }
            }
        }
    }

    private static void flatten(List<DocumentSymbol> syms, String container, String uri, String q,
                                boolean script, List<Hit> out) {
        for (DocumentSymbol s : syms) {
            String name = s.getName().startsWith("inv ") ? s.getName().substring(4) : s.getName();
            String owner = container;
            if (owner == null && s.getDetail() != null && s.getDetail().startsWith("context ")) {
                owner = s.getDetail().substring("context ".length()); // a context-form invariant
            }
            if (!script || s.getKind() == SymbolKind.Object) {
                int rank = rank(name, q);
                if (rank >= 0) {
                    SymbolInformation si = new SymbolInformation(name, s.getKind(),
                            new Location(uri, s.getSelectionRange()), owner);
                    out.add(new Hit(rank, si));
                }
            }
            // an association's children are its ends listed by class name; roles are added by roles()
            boolean assocEnds = s.getKind() == SymbolKind.Class && s.getDetail() == null
                    && s.getChildren() != null && !s.getChildren().isEmpty()
                    && s.getChildren().stream().allMatch(c -> c.getKind() == SymbolKind.Field
                            && c.getDetail() != null && (c.getDetail().startsWith("role ")
                            || c.getDetail().startsWith("[")))
                    && s.getChildren().size() >= 2;
            if (s.getChildren() != null && !assocEnds) {
                flatten(s.getChildren(), s.getKind() == SymbolKind.Module ? null : name, uri, q,
                        script, out);
            }
        }
    }

    /** 0 exact, 1 prefix, 2 substring, 3 camel-case abbreviation, -1 no match. */
    static int rank(String name, String q) {
        if (q.isEmpty()) {
            return 2;
        }
        String n = name.toLowerCase(Locale.ROOT);
        String l = q.toLowerCase(Locale.ROOT);
        if (n.equals(l)) {
            return 0;
        }
        if (n.startsWith(l)) {
            return 1;
        }
        if (n.contains(l)) {
            return 2;
        }
        return camel(words(name), 0, l, 0, true) ? 3 : -1;
    }

    private static List<String> words(String name) {
        List<String> out = new ArrayList<>();
        int from = 0;
        for (int i = 1; i <= name.length(); i++) {
            boolean cut = i == name.length() || name.charAt(i) == '_'
                    || Character.isUpperCase(name.charAt(i)) && !Character.isUpperCase(name.charAt(i - 1));
            if (cut) {
                String w = name.substring(from, i).replace("_", "");
                if (!w.isEmpty()) {
                    out.add(w.toLowerCase(Locale.ROOT));
                }
                from = i;
            }
        }
        return out;
    }

    private static boolean camel(List<String> ws, int wi, String q, int qi, boolean first) {
        if (qi == q.length()) {
            return true;
        }
        if (wi == ws.size()) {
            return false;
        }
        String w = ws.get(wi);
        for (int k = Math.min(w.length(), q.length() - qi); k >= 1; k--) {
            if (w.startsWith(q.substring(qi, qi + k)) && camel(ws, wi + 1, q, qi + k, false)) {
                return true;
            }
        }
        return !first && camel(ws, wi + 1, q, qi, false);
    }

    private static String uriOf(Path p, RefsWorld.Host host) {
        String u = host == null ? null : host.openUri(p);
        return u != null ? u : p.toUri().toString();
    }

    private static String read(Path p, RefsWorld.Host host, long maxBytes) {
        String open = host == null ? null : host.openText(p);
        if (open != null) {
            return open;
        }
        try {
            return Files.size(p) > maxBytes ? null
                    : new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }
}
