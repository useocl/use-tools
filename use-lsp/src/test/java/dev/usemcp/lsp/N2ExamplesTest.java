package dev.usemcp.lsp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

/**
 * Robustness and soundness of the scanners on models they were not written for:
 * every {@code .use} of the USE 7.5.0 distribution's examples (skipped when the
 * install is absent) plus the repository fixtures, and mangled variants. For each
 * compiling model, every declared symbol is renamed in turn: the result is either a
 * refusal or an edit that makes USE compile the renamed model, and never a
 * refusal because the edit would break the model (that would be a missed or wrong
 * occurrence that only the final compile check caught).
 */
class N2ExamplesTest {

    /** {@code N2_EXHAUSTIVE=1} renames every symbol (about 15 minutes); the default samples about 25 per model. */
    private static final boolean EXHAUSTIVE = System.getenv("N2_EXHAUSTIVE") != null;

    private static List<Path> examples() throws Exception {
        String home = System.getenv("USE_HOME");
        Path root = home != null ? Path.of(home) : Path.of(System.getProperty("user.home"), "tools", "use-7.5.0");
        assumeTrue(Files.isDirectory(root.resolve("examples")), "USE install with examples not found");
        try (Stream<Path> w = Files.walk(root.resolve("examples"))) {
            return w.filter(p -> p.toString().endsWith(".use")).sorted().toList();
        }
    }

    @Test
    void everyOccurrenceSpellsItsSymbolAndRenamesNeverBreakAModel() throws Exception {
        int models = 0;
        int renamed = 0;
        int refused = 0;
        int symbols = 0;
        List<String> broken = new ArrayList<>();
        for (Path model : examples()) {
            String text;
            try {
                text = Files.readString(model);
            } catch (java.nio.charset.CharacterCodingException e) {
                continue; // not UTF-8: the server reads UTF-8 only
            }
            if (ModelSnapshot.compile(text) == null) {
                continue;
            }
            models++;
            Path dir = model.toAbsolutePath().getParent();
            RefsWorld w = assertTimeoutPreemptively(Duration.ofSeconds(30), () ->
                    RefsWorld.build(N2Support.uri(model), text, true, List.of(dir), 1 << 20, null));
            for (Occurrences.Occ o : w.model.occs()) {
                assertEquals(o.sym().name(), o.tok().text(), model + ": " + o);
            }
            List<Occurrences.Sym> all = new ArrayList<>(w.model.decls().keySet());
            int stride = EXHAUSTIVE ? 1 : Math.max(1, all.size() / 25);
            for (int i = 0; i < all.size(); i += stride) {
                Occurrences.Sym sym = all.get(i);
                symbols++;
                try {
                    Rename.plan(w, sym, "zzRenamed");
                    renamed++;
                } catch (Rename.Refused r) {
                    refused++;
                    if (r.getMessage().contains("would not compile")) {
                        broken.add(model.getFileName() + ": " + sym);
                    }
                }
            }
        }
        System.out.println("N2 examples: " + models + " models, " + symbols + " symbols, "
                + renamed + " renames produced, " + refused + " refused");
        assertTrue(broken.isEmpty(), "renames the final compile check had to stop: " + broken);
        assertTrue(models == 0 || renamed > 0);
    }

    @Test
    void mangledInputNeverHangsOrThrows() throws Exception {
        List<String> texts = new ArrayList<>();
        for (String f : new String[]{"zoo.use", "zoo.soil", "block.soil"}) {
            texts.add(Files.readString(N2Support.ZOO.resolve(f)));
        }
        RefsWorld w = N2Support.world(N2Support.ZOO, "zoo.use");
        assertTimeoutPreemptively(Duration.ofSeconds(60), () -> {
            for (String t : texts) {
                for (int cut = 0; cut <= t.length(); cut += 7) {
                    String prefix = t.substring(0, cut);
                    SoilScan.scan(prefix, w.mdl);
                    ModelScan.scan(ModelIndex.of(prefix, null));
                    SoilScan.scan(t.substring(cut), w.mdl);
                }
                SoilScan.scan(t.replace("(", "").replace(")", ""), w.mdl);
                SoilScan.scan(t.replace(":=", "").replace(".", ""), w.mdl);
            }
        });
    }
}
