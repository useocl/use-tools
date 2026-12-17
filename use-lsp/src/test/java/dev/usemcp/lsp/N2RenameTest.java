package dev.usemcp.lsp;

import static dev.usemcp.lsp.N2Support.ZOO;
import static dev.usemcp.lsp.N2Support.at;
import static dev.usemcp.lsp.N2Support.uri;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.TextEdit;
import org.eclipse.lsp4j.WorkspaceEdit;
import org.junit.jupiter.api.Test;

/** prepareRename and rename (task N2): successes, refusals and the compile-after check. */
class N2RenameTest {

    private static RefsWorld zoo() throws Exception {
        return N2Support.world(ZOO, "zoo.use");
    }

    private static WorkspaceEdit rename(RefsWorld w, int line, int col, String to) {
        return RefsProvider.rename(w, w.modelUri, at(line, col), to);
    }

    private static String refusal(RefsWorld w, int line, int col, String to) {
        return assertThrows(Rename.Refused.class, () -> rename(w, line, col, to)).getMessage();
    }

    private static Map<String, Integer> counts(WorkspaceEdit e) {
        Map<String, Integer> out = new java.util.TreeMap<>();
        e.getChanges().forEach((u, l) -> out.put(u.substring(u.lastIndexOf('/') + 1), l.size()));
        return out;
    }

    /** Apply the edit to the model text and compile the result with USE. */
    private static String applied(RefsWorld w, WorkspaceEdit e, String old) {
        String text = Rename.apply(w.modelText, e.getChanges().get(w.modelUri), old);
        assertNotNull(text);
        assertNotNull(ModelSnapshot.compile(text), "the renamed model compiles in USE");
        return text;
    }

    @Test
    void attributeRenameTouchesOnlyThatClassesNameAcrossModelAndScripts() throws Exception {
        RefsWorld w = zoo();
        WorkspaceEdit e = rename(w, 13, 2, "label");
        assertEquals(Map.of("zoo.use", 4, "zoo.soil", 3), counts(e));
        String text = applied(w, e, "name");
        assertTrue(text.contains("self.label <> ''") && text.contains("p.label <> self.name"),
                "Animal.name renamed, Keeper's self.name untouched");
        List<TextEdit> soil = e.getChanges().get(uri(ZOO.resolve("zoo.soil")));
        assertEquals(List.of(5, 8, 13), soil.stream().map(t -> t.getRange().getStart().getLine()).toList());
    }

    @Test
    void roleLiteralOperationClassAndInvariantRename() throws Exception {
        RefsWorld w = zoo();
        assertEquals(Map.of("zoo.use", 2, "zoo.soil", 1), counts(rename(w, 34, 17, "herd")));
        applied(w, rename(w, 34, 17, "herd"), "pets");
        assertEquals(Map.of("zoo.use", 2, "zoo.soil", 1), counts(rename(w, 3, 23, "flesh")));
        applied(w, rename(w, 3, 23, "flesh"), "carnivore");
        assertEquals(Map.of("zoo.use", 3, "zoo.soil", 1), counts(rename(w, 16, 2, "nourish")));
        applied(w, rename(w, 16, 2, "nourish"), "feed");
        assertEquals(Map.of("zoo.use", 4, "zoo.soil", 1), counts(rename(w, 22, 6, "Hound")));
        applied(w, rename(w, 22, 6, "Hound"), "Dog");
        assertEquals(Map.of("zoo.use", 1), counts(rename(w, 38, 19, "labelled")));
        applied(w, rename(w, 38, 19, "labelled"), "named");
    }

    @Test
    void renameFromAScriptEditsTheSameFiles() throws Exception {
        RefsWorld sw = N2Support.scriptWorld(ZOO, "zoo.soil");
        WorkspaceEdit e = RefsProvider.rename(sw, uri(ZOO.resolve("zoo.soil")), at(5, 4), "label");
        assertEquals(Map.of("zoo.use", 4, "zoo.soil", 3), counts(e));
    }

    @Test
    void prepareRenameIsNullOffSymbolsAndOnTheUnresolvable() throws Exception {
        RefsWorld w = zoo();
        assertNotNull(RefsProvider.prepareRename(w, w.modelUri, at(13, 2)));
        assertNull(RefsProvider.prepareRename(w, w.modelUri, at(0, 0)), "keyword");
        assertNull(RefsProvider.prepareRename(w, w.modelUri, at(2, 5)), "comment");
        assertNull(RefsProvider.prepareRename(w, w.modelUri, at(32, 12)), "associations are not renamable");
    }

    @Test
    void refusesInvalidAndReservedNames() throws Exception {
        RefsWorld w = zoo();
        for (String bad : new String[]{"1x", "a-b", "", "x y", "über"}) {
            assertTrue(refusal(w, 13, 2, bad).contains("not a valid USE identifier"), bad);
        }
        for (String word : new String[]{"and", "self", "end", "Integer", "context", "inv", "new",
                "result", "Set", "oclIsKindOf"}) {
            assertTrue(refusal(w, 13, 2, word).contains("reserved word"), word);
        }
        assertTrue(refusal(w, 13, 2, "name").contains("same as the old"));
    }

    @Test
    void refusesClashesIncludingInheritedOnes() throws Exception {
        RefsWorld w = zoo();
        assertTrue(refusal(w, 13, 2, "diet").contains("already has"), "sibling attribute of Animal");
        assertTrue(refusal(w, 24, 2, "name").contains("already has"),
                "Dog.tricks to `name`: Dog inherits Animal.name");
        assertTrue(refusal(w, 13, 2, "tricks").contains("already has"),
                "Animal.name to `tricks`: the subclass Dog declares tricks");
        assertTrue(refusal(w, 13, 2, "feed").contains("already has"), "an operation of Animal");
        assertTrue(refusal(w, 13, 2, "keeper").contains("already has"),
                "a role navigable from Animal");
        assertTrue(refusal(w, 34, 17, "keeper").contains("already has an end"), "the other end");
        assertTrue(refusal(w, 22, 6, "Cat").contains("already exists"));
        assertTrue(refusal(w, 3, 23, "herbivore").contains("already exists"));
        assertTrue(refusal(w, 38, 19, "dogDiet").contains("already exists"), "invariant in a related class");
    }

    @Test
    void refusesWhenAnOccurrenceCannotBeResolved() throws Exception {
        Path dir = N2Support.ZOO.resolveSibling("body");
        RefsWorld w = N2Support.world(dir, "body.use");
        String why = refusal(w, 4, 2, "total");
        assertTrue(why.contains("cannot resolve `count`") && why.contains("body.use:10"), why);
        assertNull(RefsProvider.prepareRename(w, w.modelUri, at(4, 2)));
        // ...while a name that never occurs in the opaque body is renamable.
        WorkspaceEdit e = rename(w, 5, 2, "title");
        assertEquals(Map.of("body.use", 1, "body.soil", 1), counts(e));
        assertEquals(Map.of("body.use", 1, "body.soil", 1), counts(rename(w, 7, 2, "inc")));
    }

    @Test
    void refusesWhenTheTypeOfANavigationIsUnknown() throws Exception {
        Path dir = Files.createTempDirectory("n2-unknown-rename");
        String text = Files.readString(ZOO.resolve("zoo.use")).replace(
                "context Animal inv named: self.name <> ''",
                "context Animal inv named: self.name <> ''\n"
                        + "context Keeper inv guess: (if self.salary > 0 then self.pets else self.pets endif)"
                        + "->forAll(q | q.name <> '')");
        Files.writeString(dir.resolve("zoo.use"), text);
        RefsWorld w = RefsWorld.build(uri(dir.resolve("zoo.use")), text, true, List.of(dir), 1 << 20, null);
        assertTrue(refusal(w, 13, 2, "label").contains("cannot resolve `name`"));
        assertTrue(refusal(w, 7, 2, "label").contains("cannot resolve `name`"), "Keeper.name too");
        assertNotNull(rename(w, 24, 2, "stunts"), "tricks has no unresolved occurrence");
    }

    @Test
    void bareNamesAreRenamedButNeverCapturedByLocalsOrTypeNames() throws Exception {
        Path dir = Files.createTempDirectory("n2-capture");
        String text = String.join("\n", "model Cap", "class C", "attributes", "  count : Integer",
                "operations", "  twice() : Integer = count * 2", "end", "constraints",
                "context C inv i: Set{1,2}->forAll(x | x > count)", "");
        Files.writeString(dir.resolve("cap.use"), text);
        RefsWorld w = RefsWorld.build(uri(dir.resolve("cap.use")), text, true, List.of(dir), 1 << 20, null);
        assertTrue(refusal(w, 3, 2, "x").contains("local variable"), "x is an iterator variable");
        assertTrue(refusal(w, 3, 2, "C").contains("class or enum"));
        WorkspaceEdit e = rename(w, 3, 2, "total");
        assertEquals(Map.of("cap.use", 3), counts(e), "declaration plus two implicit-self uses");
        String edited = applied(w, e, "count");
        assertTrue(edited.contains("= total * 2") && edited.contains("x > total"));
    }

    @Test
    void classRenameIsRefusedWhileAnImplicitRoleNameIsInUse() throws Exception {
        Path dir = Files.createTempDirectory("n2-implicit");
        String text = String.join("\n", "model Imp", "class Employee", "end", "class Department", "end",
                "association WorksIn between", "  Employee[*]", "  Department[1]", "end", "constraints",
                "context Department inv i: self.employee->size() >= 0", "");
        Files.writeString(dir.resolve("imp.use"), text);
        RefsWorld w = RefsWorld.build(uri(dir.resolve("imp.use")), text, true, List.of(dir), 1 << 20, null);
        assertTrue(refusal(w, 1, 6, "Worker").contains("implicit role name `employee`"));
        assertNotNull(rename(w, 3, 6, "Dept"), "Department's implicit role `department` is not used");
    }

    @Test
    void refusesWhenTheModelDoesNotCompile() throws Exception {
        Path dir = Files.createTempDirectory("n2-broken");
        String text = Files.readString(ZOO.resolve("zoo.use")).replace("Animal[*]", "Nope[*]");
        RefsWorld w = RefsWorld.build(uri(dir.resolve("zoo.use")), text, true, List.of(dir), 1 << 20, null);
        assertNotNull(w);
        Position none = at(13, 2);
        assertNull(RefsProvider.prepareRename(w, w.modelUri, none));
    }
}
