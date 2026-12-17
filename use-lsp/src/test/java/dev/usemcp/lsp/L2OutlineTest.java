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

import org.eclipse.lsp4j.DocumentSymbol;
import org.eclipse.lsp4j.DocumentSymbolParams;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.SymbolInformation;
import org.eclipse.lsp4j.SymbolKind;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentItem;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * {@code textDocument/documentSymbol} for {@code .use} and {@code .soil}, driven
 * through a real LSP4J client over piped streams.
 *
 * <p>Expectations are hand-computed from {@code src/test/resources/l2/library.use}
 * (read before writing). The fixture (all positions 0-based LSP, UTF-16):
 * <ul>
 *   <li>model {@code Library} name at line 0, chars 6..13;</li>
 *   <li>enum {@code Genre} name at line 2, chars 5..10; literal {@code fiction}
 *       at line 2, chars 13..20;</li>
 *   <li>class {@code Member} name at line 4, chars 6..12, whole span lines 4..9;
 *       </li>
 *   <li>class {@code Buch} is declared on line 16 ({@code /* ROCKET *}{@code /
 *       class Buch}); the rocket emoji is one code point but <b>two</b> UTF-16
 *       units, so {@code Buch}'s name is at line 15 (0-based), char <b>15</b>
 *       (a code-point counter would wrongly say 14 &mdash; see
 *       {@link L2MutationTest}).</li>
 * </ul>
 */
class L2OutlineTest {

    private static final Path MODEL = Path.of("src", "test", "resources", "l2", "library.use");
    private static final Path RANGES = Path.of("src", "test", "resources", "l2", "ranges.use");
    private static final Path SCRIPT = Path.of("src", "test", "resources", "l2", "scenario.soil");

    private static List<Either<SymbolInformation, DocumentSymbol>> outline(
            LspTestClient c, String uri, String langId, String text) throws Exception {
        TextDocumentItem item = new TextDocumentItem(uri, langId, 1, text);
        c.server.getTextDocumentService().didOpen(
                new org.eclipse.lsp4j.DidOpenTextDocumentParams(item));
        return c.server.getTextDocumentService()
                .documentSymbol(new DocumentSymbolParams(new TextDocumentIdentifier(uri))).get();
    }

    private static DocumentSymbol child(DocumentSymbol parent, String name) {
        for (DocumentSymbol s : parent.getChildren()) {
            if (s.getName().equals(name)) {
                return s;
            }
        }
        return null;
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void modelOutlineIsTheExactSymbolTree() throws Exception {
        String text = Files.readString(MODEL);
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            var syms = outline(c, "file:///library.use", "use", text);
            assertEquals(1, syms.size(), "one top-level model symbol");
            DocumentSymbol model = syms.get(0).getRight();
            assertEquals("Library", model.getName());
            assertEquals(SymbolKind.Module, model.getKind());
            // model name selection range: line 0, chars 6..13
            assertEquals(new Range(new Position(0, 6), new Position(0, 13)),
                    model.getSelectionRange(), "model name selection range");

            // enum Genre with literals as children
            DocumentSymbol genre = child(model, "Genre");
            assertNotNull(genre, "enum Genre present");
            assertEquals(SymbolKind.Enum, genre.getKind());
            assertEquals(new Range(new Position(2, 5), new Position(2, 10)),
                    genre.getSelectionRange(), "Genre name range");
            DocumentSymbol fiction = child(genre, "fiction");
            assertNotNull(fiction, "literal fiction present");
            assertEquals(SymbolKind.EnumMember, fiction.getKind());
            assertEquals(new Range(new Position(2, 13), new Position(2, 20)),
                    fiction.getSelectionRange(), "fiction literal range");

            // class Member: Field name, Field limit, Method borrow
            DocumentSymbol member = child(model, "Member");
            assertNotNull(member, "class Member present");
            assertEquals(SymbolKind.Class, member.getKind());
            assertEquals(new Range(new Position(4, 6), new Position(4, 12)),
                    member.getSelectionRange(), "Member name range");
            // L2b: the class RANGE covers the whole declaration, `class` (line 4,
            // char 0) to the closing `end` (line 12, chars 0..3).
            assertEquals(new Range(new Position(4, 0), new Position(12, 3)),
                    member.getRange(), "Member whole-declaration range");
            assertEquals(SymbolKind.Field, child(member, "name").getKind());
            assertEquals(SymbolKind.Field, child(member, "limit").getKind());
            assertEquals(SymbolKind.Method, child(member, "borrow").getKind());
            // L2b: a body-less operation's range spans its signature, from the
            // name (line 9, char 2) to the end of `Boolean` (char 35).
            assertEquals(new Range(new Position(9, 2), new Position(9, 35)),
                    child(member, "borrow").getRange(), "borrow signature range");

            // class Buch: the symbol AFTER the non-ASCII (astral) comment line.
            // UTF-16 column is 15 (a code-point counter would say 14).
            DocumentSymbol buch = child(model, "Buch");
            assertNotNull(buch, "class Buch present");
            assertEquals(new Range(new Position(15, 15), new Position(15, 19)),
                    buch.getSelectionRange(), "Buch name range (UTF-16 after astral emoji)");
            // L2b: Buch's whole range runs from `class` (line 15, char 9 — UTF-16
            // after the two-unit rocket emoji) to the closing `end` (line 31).
            assertEquals(new Range(new Position(15, 9), new Position(31, 3)),
                    buch.getRange(), "Buch whole-declaration range (UTF-16 start)");
            // state machine as Namespace with states as children
            DocumentSymbol sm = child(buch, "shelfLife");
            assertNotNull(sm, "state machine shelfLife present");
            assertEquals(SymbolKind.Namespace, sm.getKind());
            // L2b: the psm range runs from `psm` (line 22, char 2) to its `end`
            // (line 30, chars 2..5).
            assertEquals(new Range(new Position(22, 2), new Position(30, 5)),
                    sm.getRange(), "shelfLife psm whole range");
            assertNotNull(child(sm, "created"), "state created present");
            assertNotNull(child(sm, "onLoan"), "state onLoan present");

            // L2b: enum range runs from `enum` (line 2, char 0) to the closing
            // `}` (char 40).
            assertEquals(new Range(new Position(2, 0), new Position(2, 40)),
                    genre.getRange(), "Genre enum whole range");

            // invariants as Property named 'inv <name>'
            // A context-form invariant (`context Member inv notOverLimit:` on line 40)
            // is declared outside the class, so it is a model-level symbol, not a child
            // of the class (a child must lie inside its parent: L2b section 8), and its
            // own line is reported: the name starts at char 19 and ends at char 31.
            assertNull(child(member, "inv notOverLimit"),
                    "a context-form invariant is not nested in the class");
            DocumentSymbol inv = child(model, "inv notOverLimit");
            assertNotNull(inv, "invariant symbol 'inv notOverLimit' present at model level");
            assertEquals(SymbolKind.Property, inv.getKind());
            assertEquals("context Member", inv.getDetail(), "owner shown as detail");
            assertEquals(new Range(new Position(40, 19), new Position(40, 31)),
                    inv.getSelectionRange(), "invariant name on its own line, not the class line");

            // association Borrows with ends as children
            DocumentSymbol borrows = child(model, "Borrows");
            assertNotNull(borrows, "association Borrows present");
            // L2b: association range runs from `association` (line 33, char 0) to
            // its closing `end` (line 36, chars 0..3).
            assertEquals(new Range(new Position(33, 0), new Position(36, 3)),
                    borrows.getRange(), "Borrows association whole range");
            assertNotNull(child(borrows, "Member"), "association end Member present");
            assertNotNull(child(borrows, "Buch"), "association end Buch present");
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void syntaxErrorReturnsTheLastGoodOutline() throws Exception {
        String good = Files.readString(MODEL);
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            String uri = "file:///library.use";
            // First open the good model so a last-good index is cached.
            outline(c, uri, "use", good);
            // Now change it to a broken version (misspelt keyword).
            String broken = good.replaceFirst("class Member", "clazz Member");
            var item = new org.eclipse.lsp4j.VersionedTextDocumentIdentifier(uri, 2);
            var change = new org.eclipse.lsp4j.TextDocumentContentChangeEvent(broken);
            c.server.getTextDocumentService().didChange(
                    new org.eclipse.lsp4j.DidChangeTextDocumentParams(item, List.of(change)));
            var syms = c.server.getTextDocumentService()
                    .documentSymbol(new DocumentSymbolParams(new TextDocumentIdentifier(uri))).get();
            assertEquals(1, syms.size(), "last good outline is still returned");
            assertEquals("Library", syms.get(0).getRight().getName());
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void neverGoodModelReturnsEmptyOutline() throws Exception {
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            var syms = outline(c, "file:///bad.use", "use", "clazz Nope\nend\n");
            assertTrue(syms.isEmpty(), "a never-good document returns an empty outline");
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void soilOutlineIsFlatObjectsAndBlocks() throws Exception {
        String text = Files.readString(SCRIPT);
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            var syms = outline(c, "file:///scenario.soil", "soil", text);
            assertFalse(syms.isEmpty(), "soil outline is non-empty");
            boolean hasAlice = false;
            boolean hasB1 = false;
            boolean hasFor = false;
            boolean hasIf = false;
            for (var e : syms) {
                DocumentSymbol s = e.getRight();
                // flat: no object/block symbol has children
                assertTrue(s.getChildren() == null || s.getChildren().isEmpty(),
                        "soil symbols are flat: " + s.getName());
                switch (s.getName()) {
                    case "alice" -> { hasAlice = true; assertEquals(SymbolKind.Object, s.getKind()); }
                    case "b1" -> { hasB1 = true; assertEquals(SymbolKind.Object, s.getKind()); }
                    case "for" -> { hasFor = true; assertEquals(SymbolKind.Namespace, s.getKind()); }
                    case "if" -> { hasIf = true; assertEquals(SymbolKind.Namespace, s.getKind()); }
                    default -> { }
                }
            }
            assertTrue(hasAlice, "object alice present");
            assertTrue(hasB1, "object b1 present");
            assertTrue(hasFor, "for block present");
            assertTrue(hasIf, "if block present");
        }
    }

    /**
     * L2b §7: a {@code for}/{@code if}/{@code while} block's range covers its
     * opening line to the line of its matching {@code end}. In {@code scenario.soil}
     * the {@code for} block is lines 6..8 and the {@code if} block lines 9..11
     * (1-based), i.e. LSP lines 5..7 and 8..10.
     */
    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void soilBlockRangesCoverWholeBlock() throws Exception {
        String text = Files.readString(SCRIPT);
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            var syms = outline(c, "file:///scenario.soil", "soil", text);
            DocumentSymbol forBlock = null;
            DocumentSymbol ifBlock = null;
            for (var e : syms) {
                DocumentSymbol s = e.getRight();
                if ("for".equals(s.getName())) {
                    forBlock = s;
                }
                if ("if".equals(s.getName())) {
                    ifBlock = s;
                }
            }
            assertNotNull(forBlock, "for block present");
            assertNotNull(ifBlock, "if block present");
            // The for-block ends on LSP line 7 (`!end`, 4 UTF-16 units).
            assertEquals(new Position(5, 0), forBlock.getRange().getStart(),
                    "for block starts on its opening line");
            assertEquals(new Position(7, 4), forBlock.getRange().getEnd(),
                    "for block ends on its matching end line");
            // The if-block ends on LSP line 10 (`!end`).
            assertEquals(new Position(8, 0), ifBlock.getRange().getStart(),
                    "if block starts on its opening line");
            assertEquals(new Position(10, 4), ifBlock.getRange().getEnd(),
                    "if block ends on its matching end line");
            // Containment: the selection range sits inside the whole-block range.
            assertTrue(contains(forBlock.getRange(), forBlock.getSelectionRange()),
                    "for block selection inside range");
        }
    }

    /**
     * L2b §1/§4/§5: the {@code ranges.use} fixture exercises a class whose
     * closing {@code end} carries trailing text, an operation with a multi-line
     * {@code begin ... end} body, a nested state machine, and a class after a
     * non-ASCII (astral) inline comment whose UTF-16 columns differ from
     * code-point columns.
     */
    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void rangesFixtureCoversWholeDeclarations() throws Exception {
        String text = Files.readString(RANGES);
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            var syms = outline(c, "file:///ranges.use", "use", text);
            DocumentSymbol model = syms.get(0).getRight();

            // class Account: `class` (line 2, char 0) to the closing `end`
            // (line 11, chars 0..3). The trailing "-- ..." text after `end` on
            // line 11 is NOT part of the range.
            DocumentSymbol account = child(model, "Account");
            assertNotNull(account, "class Account present");
            assertEquals(new Range(new Position(2, 0), new Position(11, 3)),
                    account.getRange(), "Account range ends at `end`, not the trailing comment");

            // operation withdraw has a begin..end body spanning lines 7..10; its
            // range runs from the name (line 6, char 2) to the body `end`
            // (line 10, chars 2..5).
            DocumentSymbol withdraw = child(account, "withdraw");
            assertNotNull(withdraw, "operation withdraw present");
            assertEquals(new Range(new Position(6, 2), new Position(10, 5)),
                    withdraw.getRange(), "withdraw body range (multi-line begin..end)");

            // class Probe follows `/* 🛰 */ ` on line 13; the satellite emoji is
            // one code point but two UTF-16 units, so `class` starts at char 9
            // (a code-point counter would say 8). Its range ends at the class
            // `end` on line 26.
            DocumentSymbol probe = child(model, "Probe");
            assertNotNull(probe, "class Probe present");
            assertEquals(new Range(new Position(13, 9), new Position(26, 3)),
                    probe.getRange(), "Probe range (UTF-16 start column after astral emoji)");

            // nested state machine `psm life` (line 19, char 2) to its `end`
            // (line 25, chars 2..5), strictly inside the class range.
            DocumentSymbol life = child(probe, "life");
            assertNotNull(life, "state machine life present");
            assertEquals(new Range(new Position(19, 2), new Position(25, 5)),
                    life.getRange(), "nested psm life range");
            assertTrue(contains(probe.getRange(), life.getRange()),
                    "psm range nested inside its class range");
        }
    }

    /**
     * L2b §8 (protocol requirement): for every symbol in every fixture, the
     * selection range is contained in the range and each child's range is
     * contained in its parent's range.
     */
    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void everySymbolRangeContainsItsSelectionAndChildren() throws Exception {
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            checkContainment(outline(c, "file:///library.use", "use", Files.readString(MODEL)));
            checkContainment(outline(c, "file:///ranges.use", "use", Files.readString(RANGES)));
            checkContainment(outline(c, "file:///scenario.soil", "soil", Files.readString(SCRIPT)));
        }
    }

    /**
     * L2b range mutation self-check: a declaration's range must reach the real
     * closing {@code end}, not stop at its last member. The pre-L2b behaviour
     * (the "broken copy") ended the class range at the last member's line; this
     * asserts the real range extends well past it, so a regression to the old
     * last-member computation fails here.
     */
    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void classRangeReachesClosingEndNotLastMember() throws Exception {
        String text = Files.readString(MODEL);
        try (LspTestClient c = new LspTestClient()) {
            c.initialize();
            var syms = outline(c, "file:///library.use", "use", text);
            DocumentSymbol model = syms.get(0).getRight();
            DocumentSymbol member = child(model, "Member");
            assertNotNull(member, "class Member present");
            // The last member (operation borrow) is on LSP line 9; the broken
            // copy stopped the range there. The real range reaches the closing
            // `end` on line 12.
            int lastMemberLine = child(member, "borrow").getRange().getStart().getLine();
            assertEquals(9, lastMemberLine, "borrow is the last member, on line 9");
            assertEquals(12, member.getRange().getEnd().getLine(),
                    "the real class range reaches the closing `end` on line 12");
            assertTrue(member.getRange().getEnd().getLine() > lastMemberLine,
                    "range must extend past the last member (broken copy would not)");
        }
    }

    // ---- containment helpers -------------------------------------------------

    /** True when {@code inner} lies within {@code outer} (inclusive). */
    private static boolean contains(Range outer, Range inner) {
        return !before(inner.getStart(), outer.getStart())
                && !after(inner.getEnd(), outer.getEnd());
    }

    private static boolean before(Position a, Position b) {
        return a.getLine() < b.getLine()
                || (a.getLine() == b.getLine() && a.getCharacter() < b.getCharacter());
    }

    private static boolean after(Position a, Position b) {
        return a.getLine() > b.getLine()
                || (a.getLine() == b.getLine() && a.getCharacter() > b.getCharacter());
    }

    /** Assert containment for every symbol in the tree (and its children). */
    private static void checkContainment(
            List<Either<SymbolInformation, DocumentSymbol>> syms) {
        for (var e : syms) {
            checkContainment(e.getRight());
        }
    }

    private static void checkContainment(DocumentSymbol s) {
        assertTrue(contains(s.getRange(), s.getSelectionRange()),
                "selectionRange inside range for " + s.getName());
        if (s.getChildren() != null) {
            for (DocumentSymbol ch : s.getChildren()) {
                assertTrue(contains(s.getRange(), ch.getRange()),
                        "child '" + ch.getName() + "' range inside parent '"
                                + s.getName() + "' range");
                checkContainment(ch);
            }
        }
    }
}
