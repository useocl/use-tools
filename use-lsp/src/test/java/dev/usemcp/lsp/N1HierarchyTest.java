package dev.usemcp.lsp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.eclipse.lsp4j.DefinitionParams;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DidChangeTextDocumentParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.DocumentSymbol;
import org.eclipse.lsp4j.DocumentSymbolParams;
import org.eclipse.lsp4j.Hover;
import org.eclipse.lsp4j.HoverParams;
import org.eclipse.lsp4j.ImplementationParams;
import org.eclipse.lsp4j.InitializeParams;
import org.eclipse.lsp4j.InitializeResult;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.PublishDiagnosticsParams;
import org.eclipse.lsp4j.TextDocumentContentChangeEvent;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentItem;
import org.eclipse.lsp4j.TypeHierarchyItem;
import org.eclipse.lsp4j.TypeHierarchyPrepareParams;
import org.eclipse.lsp4j.TypeHierarchySubtypesParams;
import org.eclipse.lsp4j.TypeHierarchySupertypesParams;
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Task N1: class hierarchy in the index, outline, type hierarchy, implementation,
 * hover and definition. Expectations are written down by hand from the fixtures
 * in {@code src/test/resources/n1/} before the code ran (0-based LSP lines and
 * UTF-16 columns).
 *
 * <p>{@code hierarchy.use} (0-based line: content):
 * <pre>
 *  2 class Keeper                     name col 6; 4 name : String; 5 title : String
 *  8 abstract class Animal            name col 15; 10 name : String; 12 describe() : String
 * 15 class Mammal < Animal            name col 6; parent Animal col 15; 17 legs : Integer
 * 20 class Dog < Mammal               name col 6; parent Mammal col 12; 22 tricks; 24 fetch
 * 27 class Cat < Mammal               name col 6; parent Mammal col 12
 * 30 class Bird < Animal              name col 6; parent Animal col 13
 * 34   Keeper[1] role keeper          role name col 17
 * 39 context Animal inv animalNamed: self.name &lt;&gt; ''
 * 40 context Dog inv dogNamed: self.name &lt;&gt; '' and self.legs &gt;= 0
 *                                     self.name: name cols 31..35, legs cols 51..55
 * 41 context Cat inv catKept: self.keeper.title &lt;&gt; '' and self.describe() &lt;&gt; ''
 *                                     keeper cols 30..36, title cols 37..42, describe cols 58..66
 * </pre>
 * Note that both {@code Keeper} and {@code Animal} declare {@code name} and
 * {@code Keeper} comes first: a name-only lookup would send {@code Dog}'s
 * {@code self.name} to {@code Keeper}.
 *
 * <p>{@code diamond.use}: 9 {@code class Left < Base} (parent col 13), 14
 * {@code class Right < Base}, 19 {@code class Bottom < Left, Right} (name col 6,
 * Left col 15, Right col 21), 2 {@code class Base}.
 */
class N1HierarchyTest {

    private static final Path DIR = Path.of("src", "test", "resources", "n1");
    private static final String H_URI = "file:///hierarchy.use";

    private static String read(String name) throws Exception {
        return Files.readString(DIR.resolve(name));
    }

    private static void open(LspTestClient c, String uri, String text) {
        c.server.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(
                new TextDocumentItem(uri, "use", 1, text)));
    }

    private static TypeHierarchyItem prepareOne(LspTestClient c, String uri, int line, int ch)
            throws Exception {
        List<TypeHierarchyItem> items = c.server.getTextDocumentService().prepareTypeHierarchy(
                new TypeHierarchyPrepareParams(new TextDocumentIdentifier(uri),
                        new Position(line, ch))).get();
        assertEquals(1, items.size(), "one item at " + line + ":" + ch);
        return items.get(0);
    }

    private static List<String> names(List<TypeHierarchyItem> items) {
        return items.stream().map(TypeHierarchyItem::getName).collect(Collectors.toList());
    }

    private static List<String> supers(LspTestClient c, TypeHierarchyItem it) throws Exception {
        return names(c.server.getTextDocumentService()
                .typeHierarchySupertypes(new TypeHierarchySupertypesParams(it)).get());
    }

    private static List<String> subs(LspTestClient c, TypeHierarchyItem it) throws Exception {
        return names(c.server.getTextDocumentService()
                .typeHierarchySubtypes(new TypeHierarchySubtypesParams(it)).get());
    }

    private static String hover(LspTestClient c, String uri, int line, int ch) throws Exception {
        Hover h = c.server.getTextDocumentService().hover(
                new HoverParams(new TextDocumentIdentifier(uri), new Position(line, ch))).get();
        return h == null ? null : h.getContents().getRight().getValue();
    }

    @SuppressWarnings("unchecked")
    private static List<Location> definition(LspTestClient c, String uri, int line, int ch)
            throws Exception {
        return (List<Location>) c.server.getTextDocumentService().definition(
                new DefinitionParams(new TextDocumentIdentifier(uri), new Position(line, ch)))
                .get().getLeft();
    }

    private static void assertAt(Location l, int line, int startCh, int endCh) {
        assertEquals(line, l.getRange().getStart().getLine(), "line");
        assertEquals(startCh, l.getRange().getStart().getCharacter(), "start col");
        assertEquals(line, l.getRange().getEnd().getLine(), "end line");
        assertEquals(endCh, l.getRange().getEnd().getCharacter(), "end col");
    }

    // ---- the hierarchy logic, shared with the mutation test --------------------

    /** Every relation the hierarchy must get right on {@code hierarchy.use} and {@code diamond.use}. */
    static void assertHierarchyRelations(Hierarchy h, Hierarchy d) {
        ModelIndex.Cls dog = h.cls("Dog");
        ModelIndex.Cls animal = h.cls("Animal");
        assertEquals(List.of("Mammal"), clsNames(h.parents(dog)));
        assertEquals(List.of("Mammal", "Animal"), clsNames(h.ancestors(dog)));
        assertEquals(List.of("Mammal", "Bird"), clsNames(h.children(animal)));
        assertEquals(List.of("Dog", "Cat"), clsNames(h.children(h.cls("Mammal"))));
        assertEquals(List.of(), clsNames(h.parents(animal)));
        // inherited members of Dog with their defining class
        assertEquals(List.of("legs:Mammal", "name:Animal"), h.inheritedAttributes(dog).stream()
                .map(i -> i.member().name().text() + ":" + i.definedIn().name().text()).toList());
        assertEquals(List.of("describe:Animal"), h.inheritedOperations(dog).stream()
                .map(i -> i.member().name().text() + ":" + i.definedIn().name().text()).toList());
        assertEquals(List.of("animalNamed:Animal"), h.inheritedInvariants(dog).stream()
                .map(i -> i.member().name().text() + ":" + i.definedIn().name().text()).toList());
        // scoped resolution: Dog sees Animal's name, not Keeper's
        assertEquals("Animal", h.attribute(dog, "name").className());
        // diamond: Bottom < Left, Right; Base's id once
        ModelIndex.Cls bottom = d.cls("Bottom");
        assertEquals(List.of("Left", "Right"), clsNames(d.parents(bottom)));
        assertEquals(List.of("Left", "Right", "Base"), clsNames(d.ancestors(bottom)));
        assertEquals(List.of("l:Left", "r:Right", "id:Base"), d.inheritedAttributes(bottom).stream()
                .map(i -> i.member().name().text() + ":" + i.definedIn().name().text()).toList());
        assertEquals(List.of("Left", "Right"), clsNames(d.children(d.cls("Base"))));
        assertEquals(List.of("Bottom"), clsNames(d.children(d.cls("Left"))));
    }

    private static List<String> clsNames(List<ModelIndex.Cls> l) {
        return l.stream().map(c -> c.name().text()).toList();
    }

    @Test
    void hierarchyRelationsOnFixtures() throws Exception {
        Hierarchy h = new Hierarchy(ModelIndex.of(read("hierarchy.use"), null));
        Hierarchy d = new Hierarchy(ModelIndex.of(read("diamond.use"), null));
        assertHierarchyRelations(h, d);
    }

    // ---- 1: index ---------------------------------------------------------------

    @Test
    void indexParsesParentsAndAbstract() throws Exception {
        ModelIndex idx = ModelIndex.of(read("hierarchy.use"), null);
        assertTrue(idx.isGood());
        ModelIndex.Cls animal = idx.classes().stream()
                .filter(c -> c.name().text().equals("Animal")).findFirst().orElseThrow();
        ModelIndex.Cls dog = idx.classes().stream()
                .filter(c -> c.name().text().equals("Dog")).findFirst().orElseThrow();
        assertTrue(animal.isAbstract());
        assertFalse(dog.isAbstract());
        assertTrue(animal.parents().isEmpty());
        // `class Dog < Mammal` is on 1-based line 21, Mammal at col 12.
        assertEquals(1, dog.parents().size());
        assertEquals(new ModelIndex.Name("Mammal", 21, 12), dog.parents().get(0));

        ModelIndex dia = ModelIndex.of(read("diamond.use"), null);
        ModelIndex.Cls bottom = dia.classes().stream()
                .filter(c -> c.name().text().equals("Bottom")).findFirst().orElseThrow();
        // `class Bottom < Left, Right` on 1-based line 20.
        assertEquals(List.of(new ModelIndex.Name("Left", 20, 15), new ModelIndex.Name("Right", 20, 21)),
                bottom.parents());
    }

    @Test
    void cyclicParentsDoNotLoop() {
        // USE rejects this model; the index must still be safe to walk.
        ModelIndex idx = ModelIndex.of("model C\nclass A < B\nend\nclass B < A\nend\n", null);
        Hierarchy h = new Hierarchy(idx);
        assertEquals(List.of("B"), clsNames(h.ancestors(h.cls("A"))), "A itself is never its own ancestor");
        assertEquals(List.of("A"), clsNames(h.ancestors(h.cls("B"))));
    }

    // ---- 2: outline ---------------------------------------------------------------

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void outlineDetailShowsAbstractAndExtendsAndNoInheritedMembers() throws Exception {
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            open(c, H_URI, read("hierarchy.use"));
            var syms = c.server.getTextDocumentService()
                    .documentSymbol(new DocumentSymbolParams(new TextDocumentIdentifier(H_URI))).get();
            DocumentSymbol model = syms.get(0).getRight();
            DocumentSymbol animal = sym(model, "Animal");
            DocumentSymbol mammal = sym(model, "Mammal");
            DocumentSymbol dog = sym(model, "Dog");
            assertEquals("abstract", animal.getDetail());
            assertEquals("extends Animal", mammal.getDetail());
            assertEquals("extends Mammal", dog.getDetail());
            assertNull(sym(model, "Keeper").getDetail(), "no hierarchy, no detail");
            // Dog declares tricks and fetch only; name, legs, describe are inherited.
            assertEquals(List.of("tricks", "fetch"),
                    dog.getChildren().stream().map(DocumentSymbol::getName).toList());
            assertEquals(List.of("legs"),
                    mammal.getChildren().stream().map(DocumentSymbol::getName).toList());
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void outlineDetailForAbstractClassWithMultipleParents() throws Exception {
        String text = "model M\nclass A\nend\nclass B\nend\nabstract class C < A, B\nend\n";
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            open(c, "file:///m.use", text);
            var syms = c.server.getTextDocumentService()
                    .documentSymbol(new DocumentSymbolParams(new TextDocumentIdentifier("file:///m.use"))).get();
            assertEquals("abstract extends A, B", sym(syms.get(0).getRight(), "C").getDetail());
        }
    }

    private static DocumentSymbol sym(DocumentSymbol parent, String name) {
        return parent.getChildren().stream().filter(s -> s.getName().equals(name))
                .findFirst().orElseThrow();
    }

    // ---- 3: type hierarchy and implementation ----------------------------------------

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void capabilitiesAdvertiseTypeHierarchyAndImplementation() throws Exception {
        try (LspTestClient c = new LspTestClient()) {
            InitializeResult r = c.server.initialize(new InitializeParams()).get();
            assertTrue(r.getCapabilities().getTypeHierarchyProvider().getLeft());
            assertTrue(r.getCapabilities().getImplementationProvider().getLeft());
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void typeHierarchyReturnsDirectRelatives() throws Exception {
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            open(c, H_URI, read("hierarchy.use"));
            TypeHierarchyItem dog = prepareOne(c, H_URI, 20, 7);
            assertEquals("Dog", dog.getName());
            assertEquals(20, dog.getSelectionRange().getStart().getLine());
            assertEquals(6, dog.getSelectionRange().getStart().getCharacter());
            assertEquals(9, dog.getSelectionRange().getEnd().getCharacter());
            assertEquals(20, dog.getRange().getStart().getLine());
            assertEquals(25, dog.getRange().getEnd().getLine());
            assertEquals(List.of("Mammal"), supers(c, dog));
            assertEquals(List.of(), subs(c, dog));

            // via the parent token of Mammal's declaration line (Animal at col 15)
            TypeHierarchyItem animal = prepareOne(c, H_URI, 15, 16);
            assertEquals("Animal", animal.getName());
            assertEquals("abstract", animal.getDetail());
            assertEquals(List.of(), supers(c, animal));
            assertEquals(List.of("Mammal", "Bird"), subs(c, animal), "direct only: no Dog, no Cat");

            TypeHierarchyItem mammal = prepareOne(c, H_URI, 15, 8);
            assertEquals(List.of("Animal"), supers(c, mammal));
            assertEquals(List.of("Dog", "Cat"), subs(c, mammal));

            // not on a class: the attribute 'tricks' (line 22, col 2) gives nothing
            assertTrue(c.server.getTextDocumentService().prepareTypeHierarchy(
                    new TypeHierarchyPrepareParams(new TextDocumentIdentifier(H_URI),
                            new Position(22, 3))).get().isEmpty());
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void diamondHasTwoParentsAndSharedBase() throws Exception {
        String uri = "file:///diamond.use";
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            open(c, uri, read("diamond.use"));
            TypeHierarchyItem bottom = prepareOne(c, uri, 19, 8);
            assertEquals(List.of("Left", "Right"), supers(c, bottom));
            TypeHierarchyItem base = prepareOne(c, uri, 2, 8);
            assertEquals(List.of("Left", "Right"), subs(c, base));
            TypeHierarchyItem left = prepareOne(c, uri, 19, 16);
            assertEquals("Left", left.getName());
            assertEquals(List.of("Bottom"), subs(c, left));
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void implementationReturnsDirectSubclassDeclarations() throws Exception {
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            open(c, H_URI, read("hierarchy.use"));
            List<Location> locs = impl(c, H_URI, 8, 17);
            assertEquals(2, locs.size());
            assertAt(locs.get(0), 15, 6, 12); // Mammal
            assertAt(locs.get(1), 30, 6, 10); // Bird
            assertEquals(H_URI, locs.get(0).getUri());
            List<Location> mammal = impl(c, H_URI, 15, 7);
            assertEquals(2, mammal.size());
            assertAt(mammal.get(0), 20, 6, 9); // Dog
            assertAt(mammal.get(1), 27, 6, 9); // Cat
            assertTrue(impl(c, H_URI, 20, 7).isEmpty(), "Dog has no subclass");
            assertTrue(impl(c, H_URI, 22, 3).isEmpty(), "an attribute is not a class");
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Location> impl(LspTestClient c, String uri, int line, int ch) throws Exception {
        return (List<Location>) c.server.getTextDocumentService().implementation(
                new ImplementationParams(new TextDocumentIdentifier(uri), new Position(line, ch)))
                .get().getLeft();
    }

    // ---- 4: hover and definition ----------------------------------------------------

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void classHoverListsParentsSubclassesAndInheritedMembers() throws Exception {
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            open(c, H_URI, read("hierarchy.use"));
            String dog = hover(c, H_URI, 20, 7);
            assertNotNull(dog);
            assertTrue(dog.contains("extends `Mammal`"), dog);
            assertFalse(dog.contains("subclasses:"), dog);
            assertTrue(dog.contains("attribute `legs : Integer` from `Mammal`"), dog);
            assertTrue(dog.contains("attribute `name : String` from `Animal`"), dog);
            assertTrue(dog.contains("operation `describe() : String` from `Animal`"), dog);
            assertTrue(dog.contains("invariant `animalNamed` from `Animal`"), dog);
            assertFalse(dog.contains("tricks"), "own members are not 'inherited': " + dog);

            String animal = hover(c, H_URI, 8, 17);
            assertTrue(animal.contains("(abstract)"), animal);
            assertTrue(animal.contains("subclasses: `Mammal`, `Bird`"), animal);
            assertFalse(animal.contains("inherited:"), animal);

            // hover on a parent token shows that class
            String viaParent = hover(c, H_URI, 15, 16);
            assertTrue(viaParent.startsWith("**class** `Animal`"), viaParent);
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void hoverOnInheritedMembersInSubclassConstraint() throws Exception {
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            open(c, H_URI, read("hierarchy.use"));
            // Dog's `self.name` (line 40, cols 31..35): Animal's, not Keeper's.
            Hover name = c.server.getTextDocumentService().hover(
                    new HoverParams(new TextDocumentIdentifier(H_URI), new Position(40, 33))).get();
            String s = name.getContents().getRight().getValue();
            assertTrue(s.contains("name : String") && s.contains("in class `Animal`"), s);
            assertEquals(31, name.getRange().getStart().getCharacter());
            assertEquals(35, name.getRange().getEnd().getCharacter());
            // `self.legs` (cols 51..55): Mammal's
            String legs = hover(c, H_URI, 40, 52);
            assertTrue(legs.contains("legs : Integer") && legs.contains("in class `Mammal`"), legs);
            // Cat's `self.describe()` (cols 58..66): Animal's operation
            String describe = hover(c, H_URI, 41, 60);
            assertTrue(describe.contains("Animal::describe() : String"), describe);
            // `title` after `keeper.` is not directly after self: no guess
            assertNull(hover(c, H_URI, 41, 39));
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void definitionOfInheritedNamesJumpsToTheSuperclass() throws Exception {
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            open(c, H_URI, read("hierarchy.use"));
            // Dog: self.name -> Animal.name (line 10, cols 2..6), not Keeper.name (line 4)
            List<Location> name = definition(c, H_URI, 40, 33);
            assertEquals(1, name.size());
            assertAt(name.get(0), 10, 2, 6);
            // Dog: self.legs -> Mammal.legs (line 17)
            assertAt(definition(c, H_URI, 40, 52).get(0), 17, 2, 6);
            // Cat: self.keeper -> role end `keeper` (line 34, cols 17..23)
            List<Location> role = definition(c, H_URI, 41, 32);
            assertEquals(1, role.size());
            assertAt(role.get(0), 34, 17, 23);
            // Cat: self.describe() -> Animal.describe (line 12, cols 2..10)
            assertAt(definition(c, H_URI, 41, 60).get(0), 12, 2, 10);
            // Animal's own constraint still resolves to Animal.name (not regressed)
            assertAt(definition(c, H_URI, 39, 38).get(0), 10, 2, 6);
            // type names unchanged: parent token Mammal in `class Dog < Mammal`
            assertAt(definition(c, H_URI, 20, 13).get(0), 15, 6, 12);
        }
    }

    // ---- failure modes -----------------------------------------------------------------

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void unknownParentGivesUsesErrorAndNoCrash() throws Exception {
        // Real USE 7.5.0 on this fixture prints:
        //   unknown_parent.use:3:14: Undefined class `Nope'.
        String uri = "file:///unknown_parent.use";
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            open(c, uri, read("unknown_parent.use"));
            PublishDiagnosticsParams p = c.awaitPublish(uri, 1, 10000);
            assertNotNull(p);
            List<Diagnostic> errs = p.getDiagnostics().stream()
                    .filter(d -> d.getSeverity() == org.eclipse.lsp4j.DiagnosticSeverity.Error).toList();
            assertFalse(errs.isEmpty(), "USE rejects the unknown parent");
            assertTrue(errs.get(0).getMessage().contains("Undefined class `Nope'"), errs.get(0).getMessage());
            assertEquals(2, errs.get(0).getRange().getStart().getLine(), "line 3 of the file");
            // the hierarchy requests answer without error; the unresolved parent is simply not an edge
            TypeHierarchyItem child = prepareOne(c, uri, 2, 7);
            assertEquals(List.of(), supers(c, child));
            assertEquals(List.of(), subs(c, child));
            assertTrue(impl(c, uri, 2, 7).isEmpty());
            assertNull(hover(c, uri, 2, 16), "Nope is not a class: nothing to show");
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void modelThatDoesNotCompileKeepsLastGoodSnapshot() throws Exception {
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            String uri = "file:///edit.use";
            open(c, uri, read("hierarchy.use"));
            assertEquals(List.of("Mammal"), supers(c, prepareOne(c, uri, 20, 7)));
            // Same document, now a syntax error on line 22 that keeps every line where it
            // was (USE: "line N:M missing : at 'Integer'", as for broken.use).
            String bad = read("hierarchy.use").replace("tricks : Integer", "tricks Integer");
            c.server.getTextDocumentService().didChange(new DidChangeTextDocumentParams(
                    new VersionedTextDocumentIdentifier(uri, 2),
                    List.of(new TextDocumentContentChangeEvent(bad))));
            // the last good index still answers, at the old positions
            TypeHierarchyItem dog = prepareOne(c, uri, 20, 7);
            assertEquals("Dog", dog.getName());
            assertEquals(List.of("Mammal"), supers(c, dog));
        }
        // and a model that never compiled has no index: empty answers, no crash
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            String uri = "file:///broken.use";
            open(c, uri, read("broken.use"));
            assertTrue(c.server.getTextDocumentService().prepareTypeHierarchy(
                    new TypeHierarchyPrepareParams(new TextDocumentIdentifier(uri),
                            new Position(7, 7))).get().isEmpty());
            assertTrue(impl(c, uri, 7, 7).isEmpty());
        }
    }
}
