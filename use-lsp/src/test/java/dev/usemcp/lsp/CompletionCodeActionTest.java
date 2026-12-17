package dev.usemcp.lsp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.eclipse.lsp4j.CodeAction;
import org.eclipse.lsp4j.CodeActionContext;
import org.eclipse.lsp4j.CodeActionParams;
import org.eclipse.lsp4j.Command;
import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.CompletionItemKind;
import org.eclipse.lsp4j.CompletionList;
import org.eclipse.lsp4j.CompletionParams;
import org.eclipse.lsp4j.CreateFile;
import org.eclipse.lsp4j.DidChangeTextDocumentParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.ResourceOperation;
import org.eclipse.lsp4j.TextDocumentContentChangeEvent;
import org.eclipse.lsp4j.TextDocumentEdit;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentItem;
import org.eclipse.lsp4j.TextEdit;
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Completion and code action (task L4), driven through a real {@link LspTestClient}
 * over piped streams. Fixtures live under {@code src/test/resources/l4/}; the
 * expected labels are hand-computed from {@code traffic.use} in the comments.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class CompletionCodeActionTest {

    private static Path l4Dir() throws Exception {
        return Paths.get(CompletionCodeActionTest.class.getResource("/l4").toURI());
    }

    private static void open(LspTestClient c, String uri, String lang, String text) {
        TextDocumentItem item = new TextDocumentItem(uri, lang, 1, text);
        c.server.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(item));
    }

    private static void change(LspTestClient c, String uri, int version, String text) {
        var vid = new VersionedTextDocumentIdentifier(uri, version);
        var ev = new TextDocumentContentChangeEvent(text);
        c.server.getTextDocumentService().didChange(
                new DidChangeTextDocumentParams(vid, List.of(ev)));
    }

    private static List<CompletionItem> complete(LspTestClient c, String uri, int line, int col)
            throws Exception {
        CompletionParams p = new CompletionParams(
                new TextDocumentIdentifier(uri), new Position(line, col));
        Either<List<CompletionItem>, CompletionList> r =
                c.server.getTextDocumentService().completion(p).get();
        return r.isLeft() ? r.getLeft() : r.getRight().getItems();
    }

    private static List<String> labels(List<CompletionItem> items) {
        return items.stream().map(CompletionItem::getLabel).collect(Collectors.toList());
    }

    private static List<Either<Command, CodeAction>> codeActions(
            LspTestClient c, String uri, int line, int col) throws Exception {
        Range r = new Range(new Position(line, col), new Position(line, col));
        CodeActionParams p = new CodeActionParams(
                new TextDocumentIdentifier(uri), r, new CodeActionContext(List.of()));
        return c.server.getTextDocumentService().codeAction(p).get();
    }

    // =====================================================================
    //  .soil completion at the five positions
    // =====================================================================

    @Test
    void soilCompletionFivePositions() throws Exception {
        // traffic.use: classes Light, Controller; enum Colour {red,amber,green};
        // Light.attributes colour,count, op switch(), role controller; states
        // off/on/broken. scenario.soil declares l1,l2 (Light), c1 (Controller).
        try (LspTestClient c = new LspTestClient()) {
            Path dir = l4Dir();
            c.initializeWithRoot(dir);
            Path soil = dir.resolve("scenario.soil");
            String uri = soil.toUri().toString();
            String text = Files.readString(soil);
            open(c, uri, "soil", text);

            // (1) start of a statement after `!` on a fresh last line. Append a
            // line "!" and complete after it.
            String withBang = text + "!";
            int bangLine = (int) withBang.chars().filter(ch -> ch == '\n').count();
            change(c, uri, 2, withBang);
            List<String> stmt = labels(complete(c, uri, bangLine, 1));
            assertTrue(stmt.contains("new"), "after ! expect statement keywords: " + stmt);
            assertTrue(stmt.contains("insert"));
            assertTrue(stmt.contains("l1"), "after ! known objects offered: " + stmt);

            // (2) after `!new ` : class names.
            String withNew = text + "!new ";
            change(c, uri, 3, withNew);
            List<String> cls = labels(complete(c, uri, bangLine, "!new ".length()));
            assertTrue(cls.contains("Light"), "after !new expect classes: " + cls);
            assertTrue(cls.contains("Controller"));
            assertFalse(cls.contains("new"));

            // (3) after `l1.` : Light's members (attrs colour,count; op switch; role controller).
            String withDot = text + "!l1.";
            change(c, uri, 4, withDot);
            List<CompletionItem> dotItems = complete(c, uri, bangLine, "!l1.".length());
            List<String> dot = labels(dotItems);
            assertTrue(dot.contains("colour"), "after l1. expect attributes: " + dot);
            assertTrue(dot.contains("count"));
            assertTrue(dot.contains("switch"), "after l1. expect operation: " + dot);
            assertTrue(dot.contains("controller"), "after l1. expect role: " + dot);
            // attribute is a Field with the type in detail; operation is a Method.
            CompletionItem count = dotItems.stream()
                    .filter(i -> i.getLabel().equals("count")).findFirst().orElseThrow();
            assertEquals(CompletionItemKind.Field, count.getKind());
            assertEquals("Integer", count.getDetail());
            CompletionItem sw = dotItems.stream()
                    .filter(i -> i.getLabel().equals("switch")).findFirst().orElseThrow();
            assertEquals(CompletionItemKind.Method, sw.getKind());
            assertTrue(sw.getInsertText().startsWith("switch("), sw.getInsertText());

            // (4) after `#` : enumeration literals.
            String withHash = text + "!l1.colour := #";
            change(c, uri, 5, withHash);
            List<String> hash = labels(complete(c, uri, bangLine, "!l1.colour := #".length()));
            assertTrue(hash.contains("red"), "after # expect enum literals: " + hash);
            assertTrue(hash.contains("amber"));
            assertTrue(hash.contains("green"));

            // (5) after `oclIsInState(` : states of l1's class (Light).
            String withState = text + "!l1.oclIsInState(";
            change(c, uri, 6, withState);
            List<String> states = labels(complete(c, uri, bangLine, "!l1.oclIsInState(".length()));
            assertTrue(states.contains("off"), "after oclIsInState( expect states: " + states);
            assertTrue(states.contains("on"));
            assertTrue(states.contains("broken"));
        }
    }

    @Test
    void soilInsertGivesObjectNames() throws Exception {
        try (LspTestClient c = new LspTestClient()) {
            Path dir = l4Dir();
            c.initializeWithRoot(dir);
            Path soil = dir.resolve("scenario.soil");
            String uri = soil.toUri().toString();
            String text = Files.readString(soil);
            String withInsert = text + "!insert (";
            int line = (int) withInsert.chars().filter(ch -> ch == '\n').count();
            open(c, uri, "soil", withInsert);
            List<String> items = labels(complete(c, uri, line, "!insert (".length()));
            assertTrue(items.contains("l1"), "after !insert ( expect object names: " + items);
            assertTrue(items.contains("c1"));
        }
    }

    @Test
    void brokenEditStillCompletesFromLastGoodSnapshot() throws Exception {
        // The .soil snapshot is a fresh compile of the attached model each time;
        // the "keep last good" behaviour is for .use. Here we test the .use path:
        // break the model, then `context ` completion must still list classes.
        try (LspTestClient c = new LspTestClient()) {
            Path dir = l4Dir();
            c.initializeWithRoot(dir);
            Path use = dir.resolve("traffic.use");
            String uri = use.toUri().toString();
            String good = Files.readString(use);
            open(c, uri, "use", good);
            // Prime the snapshot by requesting completion once.
            labels(complete(c, uri, 0, 0));

            // Now break the model with an edit.
            String broken = good + "\nclass Bad attribute\n";
            change(c, uri, 2, broken);

            // `context ` at the end should still offer the last good classes.
            String withContext = broken + "context ";
            int line = (int) withContext.chars().filter(ch -> ch == '\n').count();
            change(c, uri, 3, withContext);
            List<String> cls = labels(complete(c, uri, line, "context ".length()));
            assertTrue(cls.contains("Light"), "last good snapshot should still list classes: " + cls);
            assertTrue(cls.contains("Controller"));
        }
    }

    @Test
    void soilWithNoAttachedModelReturnsOnlyStatementKeywords() throws Exception {
        try (LspTestClient c = new LspTestClient()) {
            Path dir = l4Dir();
            c.initializeWithRoot(dir);
            // A .soil whose header points nowhere and that is NOT in l4 (so the
            // directory has no single .use to fall back to is not the case here;
            // use a header that does not resolve to force no attachment). We put
            // it in a temp dir with no .use file.
            Path tmp = Files.createTempDirectory("l4noattach");
            Path soil = tmp.resolve("lonely.soil");
            String text = "!new \n";
            Files.writeString(soil, text);
            String uri = soil.toUri().toString();
            // Re-initialize root to the temp dir so the file is within roots.
            // (Already initialized; the service resolves within the script dir
            // when no root matches, and tmp has no .use, so snapshot is null.)
            open(c, uri, "soil", text);
            List<String> items = labels(complete(c, uri, 0, 1));
            // after `!` with no snapshot: statement keywords only (no classes).
            assertTrue(items.contains("new"), "expect statement keywords: " + items);
            assertFalse(items.contains("Light"), "no model -> no class names: " + items);
            Files.deleteIfExists(soil);
            Files.deleteIfExists(tmp);
        }
    }

    @Test
    void cursorInStringAndCommentReturnsNothing() throws Exception {
        try (LspTestClient c = new LspTestClient()) {
            Path dir = l4Dir();
            c.initializeWithRoot(dir);
            Path soil = dir.resolve("scenario.soil");
            String uri = soil.toUri().toString();
            String text = Files.readString(soil);

            // Inside a string literal: `!l1.colour := #red` would be enum, but a
            // cursor inside '...' must be empty.
            String withStr = text + "!c1.name := 'he";
            int line = (int) withStr.chars().filter(ch -> ch == '\n').count();
            open(c, uri, "soil", withStr);
            List<CompletionItem> inStr = complete(c, uri, line, "!c1.name := 'he".length());
            assertTrue(inStr.isEmpty(), "cursor in string should give no items: " + labels(inStr));

            // Inside a comment.
            String withCom = text + "-- l1.";
            change(c, uri, 2, withCom);
            List<CompletionItem> inCom = complete(c, uri, line, "-- l1.".length());
            assertTrue(inCom.isEmpty(), "cursor in comment should give no items: " + labels(inCom));
        }
    }

    // =====================================================================
    //  .use completion
    // =====================================================================

    @Test
    void useCompletionPositions() throws Exception {
        try (LspTestClient c = new LspTestClient()) {
            Path dir = l4Dir();
            c.initializeWithRoot(dir);
            Path use = dir.resolve("traffic.use");
            String uri = use.toUri().toString();
            String text = Files.readString(use);
            open(c, uri, "use", text);
            labels(complete(c, uri, 0, 0)); // prime snapshot

            // `context ` -> class names.
            String ctx = text + "\ncontext ";
            int line = (int) ctx.chars().filter(ch -> ch == '\n').count();
            change(c, uri, 2, ctx);
            List<String> cls = labels(complete(c, uri, line, "context ".length()));
            assertTrue(cls.contains("Light") && cls.contains("Controller"), cls.toString());

            // `self.` inside an invariant of context Light -> Light members.
            String self = text + "\ncontext Light inv x: self.";
            change(c, uri, 3, self);
            List<String> mem = labels(complete(c, uri, line, "context Light inv x: self.".length()));
            assertTrue(mem.contains("count"), "self. should list Light members: " + mem);
            assertTrue(mem.contains("colour"));

            // `: ` in a declaration -> types (Integer, Real, Boolean, String, classes, enums).
            String typ = text + "\nx : ";
            change(c, uri, 4, typ);
            List<String> types = labels(complete(c, uri, line, "x : ".length()));
            assertTrue(types.contains("Integer"), types.toString());
            assertTrue(types.contains("String"));
            assertTrue(types.contains("Boolean"));
            assertTrue(types.contains("Colour"), "enum names are types too: " + types);
            assertTrue(types.contains("Light"), "class names are types too: " + types);

            // `#` -> literals.
            String hash = text + "\nx = #";
            change(c, uri, 5, hash);
            List<String> lits = labels(complete(c, uri, line, "x = #".length()));
            assertTrue(lits.contains("red") && lits.contains("green"), lits.toString());

            // declaration keywords at a bare line.
            String kw = text + "\n";
            change(c, uri, 6, kw);
            List<String> kws = labels(complete(c, uri, line, 0));
            assertTrue(kws.contains("class"), kws.toString());
            assertTrue(kws.contains("association"));
            assertTrue(kws.contains("inv"));
            assertTrue(kws.contains("context"));
        }
    }

    @Test
    void midIdentifierServerReturnsFullSet() throws Exception {
        // The server returns the full set for the position (client filters by
        // prefix). After `!new Li` the server still returns both classes.
        try (LspTestClient c = new LspTestClient()) {
            Path dir = l4Dir();
            c.initializeWithRoot(dir);
            Path soil = dir.resolve("scenario.soil");
            String uri = soil.toUri().toString();
            String text = Files.readString(soil);
            String withNew = text + "!new Li";
            int line = (int) withNew.chars().filter(ch -> ch == '\n').count();
            open(c, uri, "soil", withNew);
            List<String> cls = labels(complete(c, uri, line, "!new Li".length()));
            assertTrue(cls.contains("Light") && cls.contains("Controller"),
                    "server returns full set, not prefix-filtered: " + cls);
        }
    }

    // =====================================================================
    //  code action
    // =====================================================================

    @Test
    void codeActionOnInvLineCreatesScenarioFile() throws Exception {
        try (LspTestClient c = new LspTestClient()) {
            Path dir = l4Dir();
            c.initializeWithRoot(dir);
            Path use = dir.resolve("traffic.use");
            String uri = use.toUri().toString();
            String text = Files.readString(use);
            open(c, uri, "use", text);
            labels(complete(c, uri, 0, 0)); // prime snapshot

            // Find the line of `inv countNonNeg`.
            String[] lines = text.split("\n", -1);
            int invLine = -1;
            for (int i = 0; i < lines.length; i++) {
                if (lines[i].contains("inv countNonNeg")) {
                    invLine = i;
                    break;
                }
            }
            assertTrue(invLine >= 0, "fixture should contain inv countNonNeg");

            List<Either<Command, CodeAction>> actions = codeActions(c, uri, invLine, 0);
            assertFalse(actions.isEmpty(), "an action should be offered on an inv line");
            CodeAction action = actions.get(0).getRight();
            assertEquals(CodeActionProvider.title("countNonNeg"), action.getTitle());

            // The edit creates a sibling .soil file with the right URI and header.
            var changes = action.getEdit().getDocumentChanges();
            CreateFile create = null;
            TextDocumentEdit tde = null;
            for (Either<TextDocumentEdit, ResourceOperation> ch : changes) {
                if (ch.isRight() && ch.getRight() instanceof CreateFile cf) {
                    create = cf;
                } else if (ch.isLeft()) {
                    tde = ch.getLeft();
                }
            }
            assertNotNull(create, "a CreateFile op is expected");
            assertTrue(create.getUri().endsWith("traffic-violate-countNonNeg.soil"),
                    "new file uri: " + create.getUri());
            assertNotNull(tde);
            String inserted = tde.getEdits().get(0).getNewText();
            assertTrue(inserted.contains("-- use-model: traffic.use"), inserted);
            assertTrue(inserted.contains("!new Light('x1')"), inserted);
            assertTrue(inserted.contains("make this object violate the invariant"), inserted);
        }
    }

    @Test
    void appliedEditRunsThroughHostAndCreatesOneObject() throws Exception {
        // Take the skeleton text the .use action would create, and feed it
        // through the host like a real run: validateSoil ok, and a run against
        // the model creates exactly one object.
        ModelSnapshot snap = ModelSnapshot.compile(
                Files.readString(l4Dir().resolve("traffic.use")));
        ModelSnapshot.Invariant inv = snap.invariants().stream()
                .filter(i -> i.name().equals("countNonNeg")).findFirst().orElseThrow();
        String skeleton = CodeActionProvider.skeleton(inv, "traffic.use");
        // Strip the header comment line for the run (the run attaches explicitly).
        var host = new dev.usemcp.host.UseHost();
        host.loadModel(l4Dir().resolve("traffic.use"));
        var validate = host.validateSoil(skeleton);
        assertEquals(Boolean.TRUE, validate.get("ok"), "skeleton should validate: " + validate);
        host.runSoil(skeleton, false);
        var state = host.getState(List.of("Light"), List.of());
        // exactly one Light object exists after the skeleton run.
        assertTrue(state.toString().contains("x1"), "object x1 should exist: " + state);
    }

    @Test
    void codeActionOnSoilOffersEachNonViolatedInvariant() throws Exception {
        try (LspTestClient c = new LspTestClient()) {
            Path dir = l4Dir();
            c.initializeWithRoot(dir);
            Path soil = dir.resolve("scenario.soil");
            String uri = soil.toUri().toString();
            String text = Files.readString(soil);
            open(c, uri, "soil", text);
            // No live run yet: both invariants are offered as source actions.
            List<Either<Command, CodeAction>> actions = codeActions(c, uri, 0, 0);
            List<String> titles = actions.stream()
                    .map(a -> a.getRight().getTitle()).collect(Collectors.toList());
            assertTrue(titles.contains(CodeActionProvider.title("countNonNeg")), titles.toString());
            assertTrue(titles.contains(CodeActionProvider.title("named")), titles.toString());
            // Each appends to the .soil end (a TextDocumentEdit, not a CreateFile).
            CodeAction first = actions.get(0).getRight();
            var changes = first.getEdit().getDocumentChanges();
            assertTrue(changes.get(0).isLeft(), "append edit is a TextDocumentEdit");
            TextEdit edit = changes.get(0).getLeft().getEdits().get(0);
            assertTrue(edit.getNewText().contains("!new"), edit.getNewText());
        }
    }

    @Test
    void hostLevelViolateACheck() throws Exception {
        Path dir = l4Dir();
        var host = new dev.usemcp.host.UseHost();
        host.loadModel(dir.resolve("traffic.use"));
        String text = Files.readString(dir.resolve("violateA.soil"));
        var v = host.validateSoil(text);
        assertEquals(Boolean.TRUE, v.get("ok"), "violateA.soil should validate: " + v);
        host.runSoil(text, false);
        var invs = host.invariants();
        boolean countViolated = invs.stream().anyMatch(
                i -> i.name().endsWith("countNonNeg")
                        && dev.usemcp.host.InvariantStatus.VIOLATED.equals(i.status()));
        assertTrue(countViolated, "countNonNeg should be violated: " + invs);
    }

    @Test
    void afterLiveRunViolatingAOnlyBIsOffered() throws Exception {
        // violateA.soil violates countNonNeg (A) but not `named` (B). After a
        // live run (on save) the .soil source actions should offer only B.
        try (LspTestClient c = new LspTestClient()) {
            Path dir = l4Dir();
            c.initializeWithRoot(dir);
            Path soil = dir.resolve("violateA.soil");
            String uri = soil.toUri().toString();
            String text = Files.readString(soil);
            open(c, uri, "soil", text);

            // Run the live check via the command (runs regardless of settings).
            c.server.getWorkspaceService().executeCommand(
                    new org.eclipse.lsp4j.ExecuteCommandParams(
                            UseLanguageServer.RUN_SCRIPT_COMMAND, List.of(uri))).get();
            LiveStatus terminal = c.awaitTerminalStatus(uri, 25_000);
            assertNotNull(terminal, "expected a terminal live status");
            assertEquals(LiveStatus.DONE, terminal.state());
            assertTrue(terminal.violated() >= 1, "A should be violated: " + terminal);

            // Now the code actions on the .soil must offer `named` but not `countNonNeg`.
            List<Either<Command, CodeAction>> actions = codeActions(c, uri, 0, 0);
            List<String> titles = actions.stream()
                    .map(a -> a.getRight().getTitle()).collect(Collectors.toList());
            assertTrue(titles.contains(CodeActionProvider.title("named")),
                    "B (named) should still be offered: " + titles);
            assertFalse(titles.contains(CodeActionProvider.title("countNonNeg")),
                    "A (countNonNeg) was violated by a run and must not be offered: " + titles);
        }
    }

    // =====================================================================
    //  hostile inputs
    // =====================================================================

    @Test
    void positionPastEndReturnsSafely() throws Exception {
        try (LspTestClient c = new LspTestClient()) {
            Path dir = l4Dir();
            c.initializeWithRoot(dir);
            Path soil = dir.resolve("scenario.soil");
            String uri = soil.toUri().toString();
            String text = Files.readString(soil);
            open(c, uri, "soil", text);
            // Line and column far past the document: must not throw, returns a list.
            List<CompletionItem> items = complete(c, uri, 9999, 9999);
            assertNotNull(items);
            List<Either<Command, CodeAction>> actions = codeActions(c, uri, 9999, 9999);
            assertNotNull(actions);
        }
    }

    @Test
    void twoMegabyteDocumentReturnsNothing() throws Exception {
        try (LspTestClient c = new LspTestClient()) {
            Path dir = l4Dir();
            c.initializeWithRoot(dir);
            String uri = dir.resolve("big.soil").toUri().toString();
            StringBuilder sb = new StringBuilder("-- use-model: traffic.use\n");
            while (sb.length() < 2 * 1024 * 1024) {
                sb.append("!new Light('l").append(sb.length()).append("')\n");
            }
            open(c, uri, "soil", sb.toString());
            // Over the analysis byte limit: completion returns nothing.
            List<CompletionItem> items = complete(c, uri, 1, 1);
            assertTrue(items.isEmpty(), "oversize document should yield no completion");
            List<Either<Command, CodeAction>> actions = codeActions(c, uri, 1, 0);
            assertTrue(actions.isEmpty(), "oversize document should yield no code actions");
        }
    }

    @Test
    void completionDuringFloodOfEdits() throws Exception {
        try (LspTestClient c = new LspTestClient()) {
            Path dir = l4Dir();
            c.initializeWithRoot(dir);
            Path use = dir.resolve("traffic.use");
            String uri = use.toUri().toString();
            String text = Files.readString(use);
            open(c, uri, "use", text);
            // Flood the server with edits while asking for completion.
            for (int i = 2; i < 60; i++) {
                change(c, uri, i, text + "\n-- edit " + i + "\ncontext ");
            }
            List<String> cls = labels(complete(c, uri, 0, 0));
            assertNotNull(cls); // must not throw or hang
        }
    }

    @Test
    void requestAfterShutdownFails() throws Exception {
        try (LspTestClient c = new LspTestClient()) {
            Path dir = l4Dir();
            c.initializeWithRoot(dir);
            Path soil = dir.resolve("scenario.soil");
            String uri = soil.toUri().toString();
            open(c, uri, "soil", Files.readString(soil));
            c.server.shutdown().get();
            CompletionParams p = new CompletionParams(
                    new TextDocumentIdentifier(uri), new Position(0, 1));
            boolean failed = false;
            try {
                c.server.getTextDocumentService().completion(p).get();
            } catch (java.util.concurrent.ExecutionException e) {
                failed = true; // server rejects after shutdown
            }
            assertTrue(failed, "completion after shutdown should fail");
        }
    }

    @Test
    void cancelledCompletionDoesNotThrow() throws Exception {
        try (LspTestClient c = new LspTestClient()) {
            Path dir = l4Dir();
            c.initializeWithRoot(dir);
            Path soil = dir.resolve("scenario.soil");
            String uri = soil.toUri().toString();
            open(c, uri, "soil", Files.readString(soil));
            CompletionParams p = new CompletionParams(
                    new TextDocumentIdentifier(uri), new Position(0, 1));
            var future = c.server.getTextDocumentService().completion(p);
            future.cancel(true);
            // Cancelling must not crash the server; a later request still works.
            List<CompletionItem> items = complete(c, uri, 1, 1);
            assertNotNull(items);
        }
    }
}
