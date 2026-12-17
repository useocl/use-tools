package dev.usemcp.lsp;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Function;

import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.Position;

/** Shared helpers of the N2 (references, highlight, rename) JUnit tests. */
final class N2Support {

    static final Path ZOO = Path.of("src", "test", "resources", "n2", "zoo").toAbsolutePath().normalize();

    private N2Support() {
    }

    static String uri(Path p) {
        return p.toAbsolutePath().normalize().toUri().toString();
    }

    /** The world of a request made on the model {@code file} in {@code dir}. */
    static RefsWorld world(Path dir, String file) throws Exception {
        return world(dir, file, null);
    }

    static RefsWorld world(Path dir, String file, Function<ModelIndex, Mdl> factory) throws Exception {
        Path model = dir.resolve(file);
        return RefsWorld.build(uri(model), Files.readString(model), true, List.of(dir), 1 << 20,
                null, factory);
    }

    /** The world of a request made on the script {@code file}. */
    static RefsWorld scriptWorld(Path dir, String file) throws Exception {
        Path s = dir.resolve(file);
        return RefsWorld.build(uri(s), Files.readString(s), false, List.of(dir), 1 << 20, null);
    }

    static Position at(int line, int col) {
        return new Position(line, col);
    }

    /** {@code file:line:col} strings (0-based, as LSP), sorted. */
    static List<String> where(List<Location> locs) {
        List<String> out = new ArrayList<>();
        for (Location l : locs) {
            String u = l.getUri();
            out.add(u.substring(u.lastIndexOf('/') + 1) + ":" + l.getRange().getStart().getLine() + ":"
                    + l.getRange().getStart().getCharacter());
        }
        Collections.sort(out);
        return out;
    }

    static List<String> refs(RefsWorld w, String file, int line, int col, boolean decl) {
        return where(RefsProvider.references(w, uri(w.modelPath.resolveSibling(file)),
                at(line, col), decl));
    }

    static List<String> sorted(String... s) {
        List<String> out = new ArrayList<>(List.of(s));
        Collections.sort(out);
        return out;
    }
}
