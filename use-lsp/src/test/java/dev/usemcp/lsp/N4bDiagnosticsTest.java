package dev.usemcp.lsp;

import static dev.usemcp.lsp.N4EnrichedTest.lineOf;
import static dev.usemcp.lsp.N4EnrichedTest.open;
import static dev.usemcp.lsp.N4EnrichedTest.save;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.DiagnosticTag;
import org.eclipse.lsp4j.DocumentDiagnosticParams;
import org.eclipse.lsp4j.DocumentDiagnosticReport;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.WorkspaceDiagnosticParams;
import org.eclipse.lsp4j.WorkspaceDiagnosticReport;
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException;
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import dev.usemcp.host.UseHost;

/**
 * N4b: the vacuity tag is earned only by a probe-proven vacuous invariant, and
 * pull diagnostics answer for documents that are not open.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class N4bDiagnosticsTest {

    private static Path dir(String name) throws Exception {
        return Paths.get(N4bDiagnosticsTest.class.getResource("/n4b/" + name).toURI());
    }

    // ---- vacuity --------------------------------------------------------------

    @Test
    void hostProbeNamesOnlyVacuousInvariants() throws Exception {
        UseHost h = new UseHost();
        h.loadModel(dir("held").resolve("held.use"));
        h.runSoil(Files.readString(dir("held").resolve("held.soil")), false);
        Map<String, String> v = h.vacuousInvariants();
        assertEquals(java.util.Set.of("Item::premise", "Item::emptyRange", "Item::guarded", "Ghost::ghostly"),
                v.keySet(),
                "positive held over a real object and is not vacuous: " + v);
        assertTrue(v.get("Item::premise").contains("premise"), v.toString());
        assertTrue(v.get("Item::emptyRange").contains("empty collection"), v.toString());
        assertTrue(v.get("Item::guarded").contains("if-guard"), v.toString());
        assertTrue(v.get("Ghost::ghostly").contains("no Ghost exists"), v.toString());
    }

    @Test
    void onlyProbeProvenVacuityIsTaggedUnnecessary() throws Exception {
        Path d = dir("held");
        Path use = d.resolve("held.use");
        Path soil = d.resolve("held.soil");
        String modelText = Files.readString(use);
        try (LspTestClient c = new LspTestClient()) {
            c.initializeWithRoot(d);
            String modelUri = use.toUri().toString();
            String soilUri = soil.toUri().toString();
            open(c, modelUri, "use", modelText);
            open(c, soilUri, "soil", Files.readString(soil));
            save(c, soilUri, Files.readString(soil));
            LiveStatus done = c.awaitTerminalStatus(soilUri, 30000);
            assertNotNull(done);
            assertEquals(LiveStatus.DONE, done.state());
            Thread.sleep(300);
            List<Diagnostic> md = c.latestFor(modelUri).getDiagnostics().stream()
                    .filter(x -> LiveRunner.SOURCE.equals(x.getSource())).toList();

            Diagnostic positive = onLine(md, lineOf(modelText, "inv positive"));
            assertNotNull(positive, "a hint for the never-failed invariant: " + md);
            assertEquals(DiagnosticSeverity.Hint, positive.getSeverity());
            assertTrue(positive.getTags() == null || positive.getTags().isEmpty(),
                    "held over a real object: NO Unnecessary tag: " + positive);
            assertTrue(positive.getMessage().contains(EnrichedDiagnostics.HELD_TEXT)
                    && positive.getMessage().contains("not shown to fail"), positive.getMessage());

            for (String inv : List.of("premise", "emptyRange", "guarded", "ghostly")) {
                Diagnostic t = onLine(md, lineOf(modelText, "inv " + inv));
                assertNotNull(t, inv + ": " + md);
                assertEquals(List.of(DiagnosticTag.Unnecessary), t.getTags(), inv + ": " + t);
                assertTrue(t.getMessage().contains(EnrichedDiagnostics.VACUOUS_TEXT), t.getMessage());
            }
        }
    }

    private static Diagnostic onLine(List<Diagnostic> ds, int line) {
        return ds.stream().filter(x -> x.getRange().getStart().getLine() == line).findFirst().orElse(null);
    }

    // ---- pull diagnostics -----------------------------------------------------

    @Test
    void missingTextDocumentIsInvalidParams() throws Exception {
        try (LspTestClient c = new LspTestClient()) {
            c.initializeWithRoot(dir("held"));
            ExecutionException ex = org.junit.jupiter.api.Assertions.assertThrows(ExecutionException.class,
                    () -> c.server.getTextDocumentService().diagnostic(new DocumentDiagnosticParams()).get());
            Throwable cause = ex.getCause();
            assertTrue(cause instanceof ResponseErrorException, String.valueOf(cause));
            assertEquals(ResponseErrorCode.InvalidParams.getValue(),
                    ((ResponseErrorException) cause).getResponseError().getCode());
        }
    }

    @Test
    void unopenedDocumentIsAnalysedFromDisk() throws Exception {
        Path tmp = Files.createTempDirectory("n4b-pull");
        try (LspTestClient c = new LspTestClient()) {
            Path broken = tmp.resolve("broken.use");
            Files.writeString(broken, "model M\nclass A\n  attributes\n    x : Nope\nend\n");
            Path good = tmp.resolve("good.use");
            Files.writeString(good, "model M\nclass A\nend\n");
            c.initializeWithRoot(tmp);
            List<Diagnostic> b = pull(c, broken.toUri().toString());
            assertTrue(b.stream().anyMatch(x -> x.getSeverity() == DiagnosticSeverity.Error),
                    "the unopened broken model is analysed from disk: " + b);
            assertTrue(pull(c, good.toUri().toString()).stream()
                    .noneMatch(x -> x.getSeverity() == DiagnosticSeverity.Error));
            // Not on disk: a full report that says it was not analysed (never "clean").
            List<Diagnostic> missing = pull(c, tmp.resolve("nowhere.use").toUri().toString());
            assertEquals(1, missing.size(), missing.toString());
            assertTrue(missing.get(0).getMessage().contains("not analysed"), missing.toString());
            // Outside the workspace folders: not read.
            Path outside = Files.createTempFile("n4b-outside", ".use");
            try {
                List<Diagnostic> o = pull(c, outside.toUri().toString());
                assertTrue(o.size() == 1 && o.get(0).getMessage().contains("outside the workspace"), o.toString());
            } finally {
                Files.deleteIfExists(outside);
            }
            // Over the analysis size limit: not read.
            Path big = tmp.resolve("big.use");
            Files.writeString(big, "-- " + "x".repeat(UseTextDocumentService.MAX_DOC_BYTES) + "\nmodel M\n");
            List<Diagnostic> g = pull(c, big.toUri().toString());
            assertTrue(g.size() == 1 && g.get(0).getMessage().contains("not analysed")
                    && g.get(0).getMessage().contains("limit"), g.toString());
        } finally {
            N4EnrichedTest.deleteTree(tmp);
        }
    }

    private static List<Diagnostic> pull(LspTestClient c, String uri) throws Exception {
        DocumentDiagnosticReport r = c.server.getTextDocumentService()
                .diagnostic(new DocumentDiagnosticParams(new TextDocumentIdentifier(uri))).get();
        assertTrue(r.isLeft(), "a full report");
        return r.getLeft().getItems();
    }

    @Test
    void workspacePullReportsUnopenedAttachedScripts() throws Exception {
        Path tmp = Files.createTempDirectory("n4b-ws");
        try (LspTestClient c = new LspTestClient()) {
            Files.writeString(tmp.resolve("m.use"), "model M\nclass A\nend\n");
            Files.writeString(tmp.resolve("open.soil"), "!new A('a')\n");
            Files.writeString(tmp.resolve("closed.soil"), "!new A('b')\n!b.nope := 1\n");
            Path sub = Files.createDirectories(tmp.resolve("sub"));
            Files.writeString(sub.resolve("orphan.soil"), "!new A('c')\n"); // no model: not attached
            c.initializeWithRoot(tmp);
            String openUri = tmp.resolve("open.soil").toUri().toString();
            open(c, openUri, "soil", "!new A('a')\n");
            WorkspaceDiagnosticReport r = c.server.getWorkspaceService()
                    .diagnostic(new WorkspaceDiagnosticParams(List.of())).get();
            List<String> uris = r.getItems().stream()
                    .map(i -> i.getWorkspaceFullDocumentDiagnosticReport().getUri()).toList();
            assertTrue(uris.contains(openUri), uris.toString());
            assertTrue(uris.stream().anyMatch(u -> u.endsWith("/closed.soil")),
                    "the unopened attached script is reported: " + uris);
            assertFalse(uris.stream().anyMatch(u -> u.endsWith("/orphan.soil")),
                    "a script attached to no model is not: " + uris);
            assertEquals(2, uris.size(), uris.toString());
        } finally {
            N4EnrichedTest.deleteTree(tmp);
        }
    }

    @Test
    void vacuityUsesQualifiedNamesAndNeverTagsCommentsOrOtherClasses() throws Exception {
        Path tmp = Files.createTempDirectory("n4b-qual");
        try (LspTestClient c = new LspTestClient()) {
            String model = String.join("\n",
                    "model Collide",
                    "class A",
                    "  attributes",
                    "    x : Integer",
                    "  constraints",
                    "    -- inv pos mentioned in a comment!",
                    "    inv pos: self.x.isUndefined() or self.x > 0",
                    "    inv pos2: self.x > 0",
                    "end",
                    "class B",
                    "  attributes",
                    "    y : Integer",
                    "  constraints",
                    "    inv pos: self.y > 0",
                    "    inv pos2: self.y > 0",
                    "end", "");
            String soil = "!new A('a1')\n!a1.x := 5\n";
            Path mFile = tmp.resolve("collide.use");
            Path sFile = tmp.resolve("run.soil");
            Files.writeString(mFile, model);
            Files.writeString(sFile, soil);
            c.initializeWithRoot(tmp);
            String mUri = mFile.toUri().toString();
            String sUri = sFile.toUri().toString();
            open(c, mUri, "use", model);
            open(c, sUri, "soil", soil);
            save(c, sUri, soil);
            LiveStatus done = c.awaitTerminalStatus(sUri, 15_000);
            assertNotNull(done);
            assertEquals(LiveStatus.DONE, done.state());
            Thread.sleep(300);
            List<Diagnostic> diags = c.latestFor(mUri).getDiagnostics();
            int commentLine = 5;
            int aPosLine = 6;
            int aPos2Line = 7;
            int bPosLine = 13;
            int bPos2Line = 14;
            List<Diagnostic> live = diags.stream()
                    .filter(d -> LiveRunner.SOURCE.equals(d.getSource())).toList();
            assertTrue(live.stream().noneMatch(d -> d.getRange().getStart().getLine() == commentLine),
                    "comment line must never get a diagnostic: " + live);
            List<Diagnostic> onAPos = live.stream()
                    .filter(d -> d.getRange().getStart().getLine() == aPosLine).toList();
            List<Diagnostic> onAPos2 = live.stream()
                    .filter(d -> d.getRange().getStart().getLine() == aPos2Line).toList();
            List<Diagnostic> onBPos = live.stream()
                    .filter(d -> d.getRange().getStart().getLine() == bPosLine).toList();
            List<Diagnostic> onBPos2 = live.stream()
                    .filter(d -> d.getRange().getStart().getLine() == bPos2Line).toList();
            assertEquals(1, onAPos.size(), "one untagged hint on non-vacuous A::pos: " + onAPos);
            assertTrue(onAPos.get(0).getTags() == null || onAPos.get(0).getTags().isEmpty(),
                    "non-vacuous A::pos must NOT be tagged Unnecessary: " + onAPos);
            assertTrue(onAPos2.isEmpty(), "A::pos2 went undefined on !new, so no hint: " + onAPos2);
            assertEquals(1, onBPos.size(), "one vacuous hint on B::pos: " + onBPos);
            assertEquals(List.of(DiagnosticTag.Unnecessary), onBPos.get(0).getTags());
            assertEquals(1, onBPos2.size(), "A::pos2 failing must NOT suppress vacuous B::pos2: " + onBPos2);
            assertEquals(List.of(DiagnosticTag.Unnecessary), onBPos2.get(0).getTags());
        } finally {
            N4EnrichedTest.deleteTree(tmp);
        }
    }

    @Test
    void pullDiagnosticsBlocksSymlinkEscapesAndMarksNonUseFilesNotAnalysed() throws Exception {
        Path ws = Files.createTempDirectory("n4b-sym-ws");
        Path outside = Files.createTempDirectory("n4b-sym-out");
        try (LspTestClient c = new LspTestClient()) {
            Path secretUse = outside.resolve("secret.use");
            Path secretSoil = outside.resolve("secret.soil");
            Files.writeString(secretUse, "model Secret\nclass X\n  attributes\n    a : UnknownType\nend\n");
            Files.writeString(secretSoil, "-- use-model: secret.use\n!new X('x')\n");
            Path linkUse = Files.createSymbolicLink(ws.resolve("escape.use"), secretUse);
            Files.createSymbolicLink(ws.resolve("escape.soil"), secretSoil);
            Path notes = ws.resolve("notes.txt");
            Files.writeString(notes, "just plain text\n");
            c.initializeWithRoot(ws);

            List<Diagnostic> sym = pull(c, linkUse.toUri().toString());
            assertEquals(1, sym.size(), sym.toString());
            assertTrue(sym.get(0).getMessage().contains("outside the workspace"), sym.toString());

            List<Diagnostic> txt = pull(c, notes.toUri().toString());
            assertEquals(1, txt.size(), txt.toString());
            assertTrue(txt.get(0).getMessage().contains("not analysed"), txt.toString());

            WorkspaceDiagnosticReport w = c.server.getWorkspaceService()
                    .diagnostic(new WorkspaceDiagnosticParams(List.of())).get();
            assertTrue(w.getItems().isEmpty(),
                    "workspace pull must not follow symlinks outside root: " + w.getItems());
        } finally {
            N4EnrichedTest.deleteTree(ws);
            N4EnrichedTest.deleteTree(outside);
        }
    }
}
