package dev.usemcp.lsp;

import static dev.usemcp.lsp.N2Support.ZOO;
import static dev.usemcp.lsp.N2Support.at;
import static dev.usemcp.lsp.N2Support.refs;
import static dev.usemcp.lsp.N2Support.sorted;
import static dev.usemcp.lsp.N2Support.uri;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.eclipse.lsp4j.DocumentHighlight;
import org.eclipse.lsp4j.DocumentHighlightKind;
import org.junit.jupiter.api.Test;

/**
 * References and document highlight (task N2) on {@code n2/zoo}. All positions are
 * 0-based LSP positions written down by hand from the fixture:
 * <pre>
 *  zoo.use  3  enum Diet (name col 5; carnivore col 23)
 *           5  class Keeper (col 6)            7   Keeper.name (col 2)     8  salary
 *           13 Animal.name (col 2)             16  feed    17 weigh        22 class Dog   24 tricks
 *           33 Keeper end, 34 Animal end (role pets col 17; keeper role is line 33 col 17)
 *           38 context Animal inv named: self.name (col 31)
 *           39 context Dog inv: diet 30, carnivore 38, name 57, tricks 83 (after a 😀: 82 code points), feed 104
 *           40 context Keeper inv: salary 30, pets 50, p.name 69 (Animal), self.name 82 (Keeper)
 *           41 context Cat inv: keeper 31, name 38 (Keeper), Dog 101 and 126, tricks 131
 *           42 context Animal::weigh (weigh col 16)   43 post: self.feed col 26
 *  zoo.soil 0-based lines: 3 k1.name, 4 salary, 5 d1.name, 6 tricks, 7 diet := #carnivore (13),
 *           8 c1.name, 12 d1.feed, 13 k1.pets (col 4) and p.name (col 24)
 *  block.soil 3 k.salary := 5, 4 one-line for block (salary col 29), 5 ?'Réx😀'.size() + k.salary (col 20)
 * </pre>
 */
class N2RefsTest {

    static final List<String> ANIMAL_NAME = sorted("zoo.use:13:2", "zoo.use:38:31", "zoo.use:39:57",
            "zoo.use:40:69", "zoo.soil:5:4", "zoo.soil:8:4", "zoo.soil:13:24");
    static final List<String> KEEPER_NAME = sorted("zoo.use:7:2", "zoo.use:40:82", "zoo.use:41:38",
            "zoo.soil:3:4");

    /** The class-aware assertions that a class-blind resolution must break (see N2MutationTest). */
    static void assertClassAwareReferences(RefsWorld w) {
        assertEquals(ANIMAL_NAME, refs(w, "zoo.use", 13, 2, true), "Animal.name, not Keeper.name");
        assertEquals(KEEPER_NAME, refs(w, "zoo.use", 7, 2, true), "Keeper.name, not Animal.name");
        assertEquals(ANIMAL_NAME, refs(w, "zoo.use", 39, 57, true),
                "an inherited use on a Dog is an occurrence of the Animal declaration");
    }

    @Test
    void sameNamedAttributesOfUnrelatedClassesAreSeparate() throws Exception {
        RefsWorld w = N2Support.world(ZOO, "zoo.use");
        assertClassAwareReferences(w);
        assertEquals(ANIMAL_NAME, refs(w, "zoo.soil", 5, 4, true), "from a script, same answer");
    }

    @Test
    void includeDeclarationFalseDropsOnlyTheDeclaration() throws Exception {
        RefsWorld w = N2Support.world(ZOO, "zoo.use");
        assertEquals(sorted("zoo.use:38:31", "zoo.use:39:57", "zoo.use:40:69", "zoo.soil:5:4",
                "zoo.soil:8:4", "zoo.soil:13:24"), refs(w, "zoo.use", 13, 2, false));
    }

    @Test
    void inheritedAttributeOnSubclassAndOwnAttribute() throws Exception {
        RefsWorld w = N2Support.world(ZOO, "zoo.use");
        assertEquals(sorted("zoo.use:24:2", "zoo.use:39:83", "zoo.use:41:131", "zoo.soil:6:4"),
                refs(w, "zoo.use", 24, 2, true), "tricks: UTF-16 column 83 after an emoji");
        assertEquals(sorted("zoo.use:8:2", "zoo.use:40:30", "zoo.soil:4:4", "block.soil:3:3",
                "block.soil:4:29", "block.soil:5:20"), refs(w, "zoo.use", 8, 2, true),
                "salary: model, script, one-line block and a column after an astral character");
    }

    @Test
    void roleUsedInConstraintAndScript() throws Exception {
        RefsWorld w = N2Support.world(ZOO, "zoo.use");
        assertEquals(sorted("zoo.use:34:17", "zoo.use:40:50", "zoo.soil:13:4"),
                refs(w, "zoo.use", 34, 17, true));
        assertEquals(sorted("zoo.use:33:17", "zoo.use:41:31"), refs(w, "zoo.use", 33, 17, true));
        assertEquals(refs(w, "zoo.use", 34, 17, true), refs(w, "zoo.soil", 13, 4, true));
    }

    @Test
    void enumLiteralAndEnumType() throws Exception {
        RefsWorld w = N2Support.world(ZOO, "zoo.use");
        assertEquals(sorted("zoo.use:3:23", "zoo.use:39:38", "zoo.soil:7:13"),
                refs(w, "zoo.use", 3, 23, true));
        assertEquals(sorted("zoo.use:3:5", "zoo.use:14:9"), refs(w, "zoo.use", 3, 5, true));
    }

    @Test
    void operationWithPrePostAndContextClause() throws Exception {
        RefsWorld w = N2Support.world(ZOO, "zoo.use");
        assertEquals(sorted("zoo.use:16:2", "zoo.use:39:104", "zoo.use:43:26", "zoo.soil:12:4"),
                refs(w, "zoo.use", 16, 2, true), "feed: inherited call on a Dog, post clause, script");
        assertEquals(sorted("zoo.use:17:2", "zoo.use:42:16"), refs(w, "zoo.use", 17, 2, true),
                "weigh: declaration and the context Animal::weigh clause");
    }

    @Test
    void classesAndInvariants() throws Exception {
        RefsWorld w = N2Support.world(ZOO, "zoo.use");
        assertEquals(sorted("zoo.use:22:6", "zoo.use:39:8", "zoo.use:41:101", "zoo.use:41:126",
                "zoo.soil:1:5"), refs(w, "zoo.use", 22, 6, true));
        assertEquals(sorted("zoo.use:5:6", "zoo.use:33:2", "zoo.use:40:8", "zoo.soil:0:5",
                "block.soil:2:5"), refs(w, "zoo.use", 5, 6, true));
        assertEquals(sorted("zoo.use:38:19"), refs(w, "zoo.use", 38, 19, true));
        assertTrue(refs(w, "zoo.use", 0, 0, true).isEmpty(), "the `model` keyword is no symbol");
        assertTrue(refs(w, "zoo.use", 2, 5, true).isEmpty(), "a comment is no symbol");
    }

    @Test
    void highlightKindsInScriptAndModel() throws Exception {
        RefsWorld w = N2Support.world(ZOO, "zoo.use");
        List<DocumentHighlight> s = RefsProvider.highlights(w, uri(ZOO.resolve("zoo.soil")), at(5, 4));
        assertEquals(3, s.size());
        assertEquals(DocumentHighlightKind.Write, s.get(0).getKind(), "an assignment target is a Write");
        assertEquals(5, s.get(0).getRange().getStart().getLine());
        assertEquals(8, s.get(1).getRange().getStart().getLine());
        assertEquals(DocumentHighlightKind.Read, s.get(2).getKind(), "p.name in a query is a Read");
        assertEquals(24, s.get(2).getRange().getStart().getCharacter());

        List<DocumentHighlight> m = RefsProvider.highlights(w, uri(ZOO.resolve("zoo.use")), at(13, 2));
        assertEquals(List.of(DocumentHighlightKind.Text, DocumentHighlightKind.Read,
                DocumentHighlightKind.Read, DocumentHighlightKind.Read),
                m.stream().map(DocumentHighlight::getKind).toList());

        List<DocumentHighlight> b = RefsProvider.highlights(
                N2Support.scriptWorld(ZOO, "block.soil"), uri(ZOO.resolve("block.soil")), at(5, 20));
        assertEquals(List.of(DocumentHighlightKind.Write, DocumentHighlightKind.Write,
                DocumentHighlightKind.Read), b.stream().map(DocumentHighlight::getKind).toList());
        assertEquals(20, b.get(2).getRange().getStart().getCharacter(), "UTF-16 column after 😀");
        assertEquals(26, b.get(2).getRange().getEnd().getCharacter());
    }

    @Test
    void multiLineBlocksWithBangOnEveryLineAreScanned() throws Exception {
        Path dir = Files.createTempDirectory("n2-multiline");
        Files.copy(ZOO.resolve("zoo.use"), dir.resolve("zoo.use"));
        Files.writeString(dir.resolve("multi.soil"), String.join("\n",
                "-- use-model: zoo.use", "!new Keeper('k')", "!for p in k.pets do", "!  p.name := 'x'",
                "!end", "!if k.salary > 0 then", "!  k.salary := 1", "!end", ""));
        RefsWorld w = N2Support.world(dir, "zoo.use");
        assertTrue(refs(w, "zoo.use", 13, 2, true).contains("multi.soil:3:5"), "p.name: p is an Animal");
        assertEquals(List.of("multi.soil:5:6", "multi.soil:6:5"),
                refs(w, "zoo.use", 8, 2, true).stream().filter(x -> x.startsWith("multi.soil")).toList());
        List<DocumentHighlight> h = RefsProvider.highlights(w, uri(dir.resolve("multi.soil")), at(6, 5));
        assertEquals(DocumentHighlightKind.Write, h.get(h.size() - 1).getKind());
    }

    @Test
    void scriptWithoutAttachedModelYieldsNothing() throws Exception {
        Path dir = Files.createTempDirectory("n2-nomodel");
        Files.writeString(dir.resolve("a.soil"), "!new X('x')\n");
        assertEquals(null, RefsWorld.build(uri(dir.resolve("a.soil")), "!new X('x')\n", false,
                List.of(dir), 1 << 20, null));
    }

    @Test
    void undeterminedStaticTypeIsNotReported() throws Exception {
        Path dir = Files.createTempDirectory("n2-unknown");
        String text = Files.readString(ZOO.resolve("zoo.use")).replace(
                "context Animal inv named: self.name <> ''",
                "context Animal inv named: self.name <> ''\n"
                        + "context Keeper inv guess: (if self.salary > 0 then self.pets else self.pets endif)"
                        + "->forAll(q | q.name <> '')");
        Files.writeString(dir.resolve("zoo.use"), text);
        RefsWorld w = RefsWorld.build(uri(dir.resolve("zoo.use")), text, true, List.of(dir), 1 << 20, null);
        assertNotNull(w.ix);
        List<String> animalName = refs(w, "zoo.use", 13, 2, true);
        assertFalse(animalName.stream().anyMatch(s -> s.startsWith("zoo.use:39:")),
                "q.name behind an `if` has no static class, so it is not an occurrence: " + animalName);
        assertEquals(4, animalName.size(), "decl, three resolved reads (self.name on Animal and Dog, p.name)");
    }
}
