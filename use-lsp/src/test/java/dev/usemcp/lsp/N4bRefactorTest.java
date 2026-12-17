package dev.usemcp.lsp;

import static dev.usemcp.lsp.N4EnrichedTest.applyEdits;
import static dev.usemcp.lsp.N4EnrichedTest.byTitle;
import static dev.usemcp.lsp.N4EnrichedTest.checkVerdict;
import static dev.usemcp.lsp.N4EnrichedTest.codeActions;
import static dev.usemcp.lsp.N4EnrichedTest.lineOf;
import static dev.usemcp.lsp.N4EnrichedTest.open;
import static dev.usemcp.lsp.N4EnrichedTest.titles;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.eclipse.lsp4j.CodeAction;
import org.eclipse.lsp4j.Command;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import dev.usemcp.host.UseHost;

/**
 * N4b regression tests for the refactoring code actions the independent
 * verification rejected (h1, h5, h7 to h11 and the probing scenario). Every
 * offered edit is applied to a copy of the text, compiled by real USE 7.5.0 (the
 * embedded {@link UseHost}) and, where a script is attached, its invariant
 * verdicts compared before and after; an action that cannot be exact must not be
 * offered at all.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class N4bRefactorTest {

    private static Path dir(String name) throws Exception {
        return Paths.get(N4bRefactorTest.class.getResource("/n4b/" + name).toURI());
    }

    private static boolean compiles(String text) {
        return Boolean.TRUE.equals(UseHost.validateModel(text, "n4b").get("ok"));
    }

    /** The class body of {@code Box} in an edited moves model (up to its closing end). */
    private static String classBody(String text) {
        int start = text.indexOf("class Box");
        int end = text.indexOf("\nend", start);
        return text.substring(start, end);
    }

    private static CodeAction move(LspTestClient c, String uri, String text, String lineNeedle,
            String inv) throws Exception {
        return byTitle(codeActions(c, uri, lineOf(text, lineNeedle), 6),
                RefactorActions.moveToContextTitle(inv));
    }

    // ---- h1 / h11: a multi-line invariant moves whole ----------------------

    @Test
    void multiLineInvariantWithCommentAndBlankLinesMovesWhole() throws Exception {
        Path d = dir("moves");
        String text = Files.readString(d.resolve("moves.use"));
        String script = Files.readString(d.resolve("moves.soil"));
        try (LspTestClient c = new LspTestClient()) {
            c.initializeWithRoot(d);
            String uri = d.resolve("moves.use").toUri().toString();
            open(c, uri, "use", text);
            // Offered anywhere in the clause, also on its last line.
            CodeAction a = move(c, uri, text, "and self.h > 0", "wide");
            assertNotNull(a, "offered on the clause's last line");
            String edited = applyEdits(text, a);
            assertTrue(compiles(edited), edited);
            assertFalse(classBody(edited).contains("inv wide"), "no longer embedded: " + edited);
            assertFalse(classBody(edited).contains("and self.h > 0"), "no body line left behind: " + edited);
            assertTrue(classBody(edited).contains("/* both */"), "the trailing comment stays in place");
            assertTrue(edited.contains("context Box inv wide:\n  self.w > 0 -- width first\n"
                    + "      -- then the height, after a blank line\n\n      and self.h > 0\n"),
                    "the whole expression moved verbatim: " + edited);
            assertEquals(checkVerdict(d, text, script), checkVerdict(d, edited, script),
                    "same invariants, same verdicts");
        }
    }

    // ---- h5: two constraints on one line ------------------------------------

    @Test
    void movingOneOfTwoConstraintsOnALineLeavesTheOther() throws Exception {
        Path d = dir("moves");
        String text = Files.readString(d.resolve("moves.use"));
        String script = Files.readString(d.resolve("moves.soil"));
        try (LspTestClient c = new LspTestClient()) {
            c.initializeWithRoot(d);
            String uri = d.resolve("moves.use").toUri().toString();
            open(c, uri, "use", text);
            for (String[] pair : new String[][]{{"a", "inv b: self.h < 100"}, {"b", "inv a: self.w < 100"}}) {
                CodeAction a = move(c, uri, text, "inv a: self.w < 100", pair[0]);
                assertNotNull(a, "offered for " + pair[0] + " on the shared line");
                String edited = applyEdits(text, a);
                assertTrue(compiles(edited), edited);
                assertTrue(classBody(edited).contains(pair[1]), "the other constraint stays: " + edited);
                assertFalse(classBody(edited).contains("inv " + pair[0] + ":"), "moved: " + edited);
                assertEquals(checkVerdict(d, text, script), checkVerdict(d, edited, script));
            }
        }
    }

    // ---- CRLF and non-ASCII --------------------------------------------------

    @Test
    void crlfModelMovesWithCrlfAndNoBareLineFeeds() throws Exception {
        Path d = dir("moves");
        String text = Files.readString(d.resolve("moves.use")).replace("\n", "\r\n");
        String script = Files.readString(d.resolve("moves.soil"));
        try (LspTestClient c = new LspTestClient()) {
            c.initializeWithRoot(d);
            String uri = d.resolve("moves-crlf.use").toUri().toString();
            open(c, uri, "use", text);
            CodeAction a = move(c, uri, text, "inv wide", "wide");
            assertNotNull(a);
            String edited = applyEdits(text, a);
            assertTrue(compiles(edited), edited);
            assertFalse(edited.replace("\r\n", "").contains("\n"), "only CRLF line breaks");
            assertFalse(edited.replace("\r\n", "").contains("\r"), "no bare CR");
            assertFalse(classBody(edited.replace("\r\n", "\n")).contains("inv wide"));
            assertEquals(checkVerdict(d, text, script), checkVerdict(d, edited, script));
        }
    }

    @Test
    void invariantAfterAstralCharacterOnItsLineMovesExactly() throws Exception {
        Path d = dir("moves");
        String text = Files.readString(d.resolve("moves.use"));
        String script = Files.readString(d.resolve("moves.soil"));
        try (LspTestClient c = new LspTestClient()) {
            c.initializeWithRoot(d);
            String uri = d.resolve("moves.use").toUri().toString();
            open(c, uri, "use", text);
            CodeAction a = move(c, uri, text, "inv u:", "u");
            assertNotNull(a);
            String edited = applyEdits(text, a);
            assertTrue(compiles(edited), edited);
            assertTrue(classBody(edited).contains("    /* \uD83D\uDE00 é */ \n"),
                    "only the clause was cut, the comment before it stays: " + edited);
            assertTrue(edited.contains("context Box inv u:\n  self.s <> 'é\uD83D\uDE00'\n"), edited);
            assertEquals(checkVerdict(d, text, script), checkVerdict(d, edited, script));
        }
    }

    // ---- h7 / h8 / h9 / h10: no pre/post conversion ---------------------------

    @Test
    void noPrePostActionOnInvariantOperationOrExistingPair() throws Exception {
        Path d = dir("pairs");
        String text = Files.readString(d.resolve("pairs.use"));
        try (LspTestClient c = new LspTestClient()) {
            c.initializeWithRoot(d);
            String uri = d.resolve("pairs.use").toUri().toString();
            open(c, uri, "use", text);
            for (String needle : List.of("inv nonNeg", "deposit(amount", "note : String)",
                    "pre nonNegPre", "post nonNegPost", "withdraw(")) {
                List<String> t = titles(codeActions(c, uri, lineOf(text, needle), 8));
                assertTrue(t.stream().noneMatch(x -> x.contains("pre/post")), needle + ": " + t);
            }
            // The exact move is still offered on the invariant.
            assertNotNull(move(c, uri, text, "inv nonNeg", "nonNeg"));
        }
    }

    // ---- h11: transition stubs ---------------------------------------------

    @Test
    void noTransitionStubFromInitialOrFinalState() throws Exception {
        Path d = dir("machine");
        String text = Files.readString(d.resolve("machine.use"));
        try (LspTestClient c = new LspTestClient()) {
            c.initializeWithRoot(d);
            String uri = d.resolve("machine.use").toUri().toString();
            open(c, uri, "use", text);
            for (String needle : List.of("init : initial", "gone : final")) {
                List<String> t = titles(codeActions(c, uri, lineOf(text, needle), 9));
                assertTrue(t.stream().noneMatch(x -> x.contains("transition stub")), needle + ": " + t);
            }
        }
    }

    @Test
    void transitionStubFromAnOrdinaryStateCompiles() throws Exception {
        Path d = dir("machine");
        String text = Files.readString(d.resolve("machine.use"));
        try (LspTestClient c = new LspTestClient()) {
            c.initializeWithRoot(d);
            String uri = d.resolve("machine.use").toUri().toString();
            open(c, uri, "use", text);
            CodeAction a = byTitle(codeActions(c, uri, lineOf(text, "        opened"), 9),
                    RefactorActions.transitionStubTitle("opened"));
            assertNotNull(a, "offered on an ordinary state");
            assertTrue(a.getTitle().contains("changes the machine"), "the title says it changes behaviour");
            String edited = applyEdits(text, a);
            assertTrue(compiles(edited), edited);
            assertTrue(edited.contains("        locked -> gone { [true] close() }\n"
                    + "        opened -> closed { open() }\n"), "inserted after the last transition: " + edited);
            ModelIndex ix = ModelIndex.of(edited, null);
            assertEquals(7, ix.classes().get(0).stateMachines().get(0).transitions().size());
        }
    }

    @Test
    void transitionStubAfterATransitionWithATrailingComment() throws Exception {
        // The last transition ends in a line comment: the stub goes on a new line
        // after it, so the comment stays with its own transition.
        String text = Files.readString(dir("machine").resolve("machine.use"))
                .replace("        locked -> gone { [true] close() }\n", "");
        Path d = dir("machine");
        try (LspTestClient c = new LspTestClient()) {
            c.initializeWithRoot(d);
            String uri = d.resolve("machine-2.use").toUri().toString();
            open(c, uri, "use", text);
            CodeAction a = byTitle(codeActions(c, uri, lineOf(text, "        opened"), 9),
                    RefactorActions.transitionStubTitle("opened"));
            assertNotNull(a);
            String edited = applyEdits(text, a);
            assertTrue(compiles(edited), edited);
            assertTrue(edited.contains("{ unlock() } -- back\n        opened -> closed { open() }\n"), edited);
        }
    }

    // ---- probing scenario -----------------------------------------------------

    @Test
    void probingScenarioRunsAndEveryProbeIsRefusedByTheMachine() throws Exception {
        Path d = dir("machine");
        Path use = d.resolve("machine.use");
        String text = Files.readString(use);
        try (LspTestClient c = new LspTestClient()) {
            c.initializeWithRoot(d);
            String uri = use.toUri().toString();
            open(c, uri, "use", text);
            CodeAction probe = byTitle(codeActions(c, uri, lineOf(text, "psm Life"), 8),
                    RefactorActions.probeScenarioTitle("Life"));
            assertNotNull(probe);
            String content = N4EnrichedTest.probeContent(probe)[1];
            // Declaration order; shortest paths; the first illegal call per state.
            int closed = content.indexOf("-- state closed\n!new Door('p_closed')\n"
                    + "-- no transition from closed is triggered by close()\n!p_closed.close()\n");
            int opened = content.indexOf("-- state opened\n!new Door('p_opened')\n!p_opened.open()\n"
                    + "-- no transition from opened is triggered by open()\n!p_opened.open()\n");
            int locked = content.indexOf("-- state locked\n!new Door('p_locked')\n!p_locked.lock()\n"
                    + "-- no transition from locked is triggered by open()\n!p_locked.open()\n");
            assertTrue(closed >= 0 && closed < opened && opened < locked, content);
            assertFalse(content.contains("p_gone"), "gone is reachable only over a guard: " + content);
            assertFalse(content.contains("oclIsInState(init)"), "the initial pseudostate is never queried");
            assertFalse(content.contains("paint"), "an operation with parameters is not used");
            N4EnrichedTest.assertProbesRefused(use, content, 3);
            // Deterministic: the same request yields the same script.
            CodeAction again = byTitle(codeActions(c, uri, lineOf(text, "psm Life"), 8),
                    RefactorActions.probeScenarioTitle("Life"));
            assertEquals(content, N4EnrichedTest.probeContent(again)[1]);
        }
    }

    @Test
    void probeGeneratorRefusesWhenNoStateHasAnIllegalCall() {
        // The only trigger, o(), has a transition from the only reachable state
        // `a`, so no call is illegal anywhere: no scenario, no action.
        String text = String.join("\n", "model M", "class A", "  operations", "    o() begin end",
                "  statemachines", "    psm L", "      states", "        s : initial", "        a",
                "      transitions", "        s -> a { create }", "        a -> a { o() }", "    end",
                "end", "");
        ModelIndex ix = ModelIndex.of(text, null);
        ModelIndex.Cls cls = ix.classes().get(0);
        assertNull(ProbeScenario.generate(cls, cls.stateMachines().get(0), "m.use"));
    }

    // ---- the action list never offers an inexact edit ------------------------

    @Test
    void annotatedInvariantIsNotMoved() throws Exception {
        String text = String.join("\n", "model M", "class A", "  attributes", "    x : Integer",
                "  constraints", "    @Doc(note=\"kept with its rule\")", "    inv a: self.x > 0",
                "    inv b: self.x < 9", "end", "");
        ModelIndex ix = ModelIndex.of(text, null);
        assertTrue(ix.isGood(), "the annotated model parses");
        assertTrue(ix.classes().get(0).invariants().get(0).annotated(), "the index sees the annotation");
        Path d = dir("moves");
        try (LspTestClient c = new LspTestClient()) {
            c.initializeWithRoot(d);
            String uri = d.resolve("annotated.use").toUri().toString();
            open(c, uri, "use", text);
            assertNull(move(c, uri, text, "inv a:", "a"), "an annotation would be left behind: not offered");
            assertNotNull(move(c, uri, text, "inv b:", "b"), "a plain clause still moves");
        }
    }

    @Test
    void unparsableTextOffersNoRefactoring() throws Exception {
        Path d = dir("moves");
        String text = Files.readString(d.resolve("moves.use"));
        String broken = text.replace("inv c: self.w <> 7", "inv c: self.w <> (");
        try (LspTestClient c = new LspTestClient()) {
            c.initializeWithRoot(d);
            String uri = d.resolve("moves.use").toUri().toString();
            open(c, uri, "use", text);
            // Prime the last-good cache with the good text, then edit to broken.
            codeActions(c, uri, lineOf(text, "inv wide"), 6);
            c.server.getTextDocumentService().didChange(new org.eclipse.lsp4j.DidChangeTextDocumentParams(
                    new org.eclipse.lsp4j.VersionedTextDocumentIdentifier(uri, 2),
                    List.of(new org.eclipse.lsp4j.TextDocumentContentChangeEvent(broken))));
            List<Either<Command, CodeAction>> acts = codeActions(c, uri, lineOf(broken, "inv wide"), 6);
            assertTrue(titles(acts).stream().noneMatch(t -> t.startsWith("Move invariant")),
                    "stale offsets of a last-good index are never used: " + titles(acts));
        }
    }

    @Test
    void existentialInvariantIsNotMoved() throws Exception {
        String text = String.join("\n", "model M", "class A", "  attributes",
                "    x : Integer", "    y : Integer", "  constraints",
                "    existential inv e1: self.x > 0",
                "    inv e2: self.y > 0", "end", "");
        Path d = dir("moves");
        try (LspTestClient c = new LspTestClient()) {
            c.initializeWithRoot(d);
            String uri = d.resolve("existential.use").toUri().toString();
            open(c, uri, "use", text);
            assertNull(move(c, uri, text, "inv e1:", "e1"),
                    "existential inv must never be offered for move");
            assertNotNull(move(c, uri, text, "inv e2:", "e2"),
                    "ordinary inv after existential inv still moves safely");
        }
    }

    @Test
    void probeRejectsBodylessOpsContextPresPostsAmbiguousEdgesAndBadModel() {
        // 1. Body-less (specification-only) operations
        String bodyless = String.join("\n", "model M", "class C", "  operations",
                "    open()", "    close()", "  statemachines", "    psm L", "      states",
                "        s : initial", "        closed", "        opened", "      transitions",
                "        s -> closed { create }", "        closed -> opened { open() }",
                "        opened -> closed { close() }", "    end", "end", "");
        ModelIndex ix1 = ModelIndex.of(bodyless, null);
        assertNull(ProbeScenario.generate(ix1.classes().get(0),
                ix1.classes().get(0).stateMachines().get(0), "m.use"));

        // 2. Context-form precondition on probe op (also verifies M1 context pre extents)
        String ctxPre = String.join("\n", "model M", "class C", "  operations",
                "    open() begin end", "    close() begin end", "  statemachines", "    psm L",
                "      states", "        s : initial", "        closed", "        opened",
                "      transitions", "        s -> closed { create }",
                "        closed -> opened { open() }", "        opened -> closed { close() }",
                "    end", "end", "constraints",
                "context C::open() pre p1: false",
                "context C::close() pre p2: false", "");
        ModelIndex ix2 = ModelIndex.of(ctxPre, null);
        ModelIndex.Op openOp = ix2.classes().get(0).operations().get(0);
        assertEquals(1, openOp.pres().size(), "context-form pre attached to Op");
        assertNotNull(openOp.pres().get(0).clause(), "context-form pre has exact extent");
        assertNull(ProbeScenario.generate(ix2.classes().get(0),
                ix2.classes().get(0).stateMachines().get(0), "m.use"));

        // 3. Failing operation postcondition
        String postFail = String.join("\n", "model M", "class C", "  operations",
                "    open() begin end post bad: false", "    close() begin end post bad2: false",
                "  statemachines", "    psm L", "      states", "        s : initial",
                "        closed", "        opened", "      transitions",
                "        s -> closed { create }", "        closed -> opened { open() }",
                "        opened -> closed { close() }", "    end", "end", "");
        ModelIndex ix3 = ModelIndex.of(postFail, null);
        assertNull(ProbeScenario.generate(ix3.classes().get(0),
                ix3.classes().get(0).stateMachines().get(0), "m.use"));

        // 4. Competing guarded + unguarded transition on same trigger from same state
        String competing = String.join("\n", "model M", "class C", "  attributes",
                "    x : Integer", "  operations", "    a() begin end", "    b() begin end",
                "  statemachines", "    psm L", "      states", "        s : initial",
                "        s1", "        s2", "        s3", "      transitions",
                "        s -> s1 { create }", "        s1 -> s2 { [self.x = 0] a() }",
                "        s1 -> s3 { a() }", "        s3 -> s1 { b() }", "    end", "end", "");
        ModelIndex ix4 = ModelIndex.of(competing, null);
        String sc = ProbeScenario.generate(ix4.classes().get(0),
                ix4.classes().get(0).stateMachines().get(0), "m.use");
        // s1 can still be probed with b(), but s3 must NOT be reached via ambiguous a().
        assertNotNull(sc);
        assertFalse(sc.contains("p_s3"), "must not drive through ambiguous trigger a():\n" + sc);
    }

    @Test
    void probeDecodesPercentEncodedModelFilenameAndChecksCompile() throws Exception {
        String valid = String.join("\n", "model M", "class C", "  operations",
                "    open() begin end", "    close() begin end", "  statemachines", "    psm L",
                "      states", "        s : initial", "        closed", "        opened",
                "      transitions", "        s -> closed { create }",
                "        closed -> opened { open() }", "        opened -> closed { close() }",
                "    end", "end", "");
        Path tmp = Files.createTempDirectory("n4b space");
        try {
            Path spaced = tmp.resolve("my door.use");
            Files.writeString(spaced, valid);
            String uri = spaced.toUri().toString();
            assertTrue(uri.contains("%20"), uri);
            ModelIndex ix = ModelIndex.of(valid, null);
            List<Either<Command, CodeAction>> acts = RefactorActions.forModel(uri, valid,
                    new org.eclipse.lsp4j.Range(new org.eclipse.lsp4j.Position(6, 0),
                            new org.eclipse.lsp4j.Position(6, 0)), ix);
            CodeAction probe = byTitle(acts, RefactorActions.probeScenarioTitle("L"));
            assertNotNull(probe);
            String[] out = N4EnrichedTest.probeContent(probe);
            assertTrue(out[1].startsWith("-- use-model: my door.use\n"),
                    "use-model header must decode %20: " + out[1]);
            assertTrue(out[0].endsWith("my%20door-probe-L.soil"), "URI stays encoded: " + out[0]);

            // Semantically invalid model (query op as transition trigger) must NOT offer probe.
            String badSem = valid.replace("open() begin end", "open() : Integer = 1");
            ModelIndex badIx = ModelIndex.of(badSem, null);
            List<Either<Command, CodeAction>> badActs = RefactorActions.forModel(uri, badSem,
                    new org.eclipse.lsp4j.Range(new org.eclipse.lsp4j.Position(6, 0),
                            new org.eclipse.lsp4j.Position(6, 0)), badIx);
            assertNull(byTitle(badActs, RefactorActions.probeScenarioTitle("L")),
                    "semantically invalid model must not offer probe");
        } finally {
            N4EnrichedTest.deleteTree(tmp);
        }
    }
}
