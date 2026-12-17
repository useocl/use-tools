package dev.usemcp.lsp;

import static dev.usemcp.lsp.N3Support.SHOP;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.eclipse.lsp4j.MessageParams;
import org.eclipse.lsp4j.SymbolInformation;
import org.eclipse.lsp4j.SymbolKind;
import org.eclipse.lsp4j.services.LanguageClient;
import org.junit.jupiter.api.Test;

/**
 * {@code workspace/symbol} (task N3) on {@code n3/shop}. Line numbers are 0-based, as
 * in {@link N3CallsTest}'s table; {@code Kind name@container file:line:col}.
 */
class N3SymbolsTest {

    private static List<SymbolInformation> search(String q, Path root, Map<String, String> open) {
        return WorkspaceSymbols.search(q, List.of(root), open, 1 << 20, null);
    }

    private static List<String> show(List<SymbolInformation> syms) {
        List<String> out = new ArrayList<>();
        for (SymbolInformation s : syms) {
            out.add(s.getKind() + " " + s.getName() + "@" + s.getContainerName() + " "
                    + N3Support.at(s.getLocation().getUri(), s.getLocation().getRange()));
        }
        return out;
    }

    @Test
    void sameNamedOperationsOfTwoClassesWithTheirOwners() {
        assertEquals(List.of(
                "Method total@Item shop.use:9:2",
                "Method total@Order shop.use:29:2"),
                show(search("total", SHOP, Map.of())), "exact matches first; the owner class is the container");
    }

    @Test
    void ranksExactPrefixSubstringAndFindsEverySymbolKind() {
        assertEquals("Class Item@null shop.use:4:6", show(search("item", SHOP, Map.of())).get(0),
                "the class named exactly Item is first");
        List<String> s = show(search("s", SHOP, Map.of()));
        assertTrue(s.contains("Property positive@Item shop.use:40:17"), s.toString());
        assertTrue(s.contains("Field isbn@Book shop.use:16:2"), s.toString());
        assertTrue(s.contains("EnumMember closed@Status shop.use:2:20"), s.toString());
        assertTrue(s.contains("Enum Status@null shop.use:2:5"), s.toString());
        assertEquals(List.of("Field amount@Order shop.use:26:2"),
                show(search("amount", SHOP, Map.of())), "an attribute");
        assertEquals(List.of("Object b1@a.soil a.soil:1:0"), show(search("b1", SHOP, Map.of())),
                "a script object, container is the script");
    }

    @Test
    void statesRolesAndStateMachines() throws Exception {
        Path dir = Files.createTempDirectory("n3-sm");
        Files.writeString(dir.resolve("sm.use"), String.join("\n",
                "model Sm", "class T", "attributes", "  x : Integer", "operations", "  set5()", "  begin",
                "    self.x := 5;", "  end", "statemachines", "  psm Proto", "    states", "      begin0 : initial",
                "      zero [x = 0]", "    transitions", "      begin0 -> zero { create }", "  end", "end",
                "class U", "end", "association TU between", "  T[1] role owner", "  U[*] role items", "end", ""));
        assertEquals(List.of("EnumMember zero@Proto sm.use:13:6"), show(search("zero", dir, Map.of())));
        assertEquals(List.of("Namespace Proto@T sm.use:10:6"), show(search("proto", dir, Map.of())));
        assertEquals(List.of("Field items@TU sm.use:22:12"), show(search("items", dir, Map.of())));
        assertEquals(List.of("Class U@null sm.use:18:6"), show(search("u", dir, Map.of())).subList(0, 1),
                "the class first; the association's end U is not a second symbol");
        assertEquals(1, show(search("u", dir, Map.of())).stream().filter(x -> x.contains(" U@")).count());
        assertEquals(List.of("Method set5@T sm.use:5:2"), show(search("set5", dir, Map.of())));
    }

    @Test
    void prefixBeforeSubstringAndCamelCase() {
        assertEquals(0, WorkspaceSymbols.rank("feed", "FEED"));
        assertEquals(1, WorkspaceSymbols.rank("feedDog", "fee"));
        assertEquals(2, WorkspaceSymbols.rank("feedDog", "dog"));
        assertEquals(3, WorkspaceSymbols.rank("feedDog", "fD"));
        assertEquals(3, WorkspaceSymbols.rank("max_age_limit", "mal"));
        assertEquals(-1, WorkspaceSymbols.rank("feedDog", "xyz"));
        assertEquals(-1, WorkspaceSymbols.rank("feedDog", "Df"), "words are matched in order");
        List<String> r = show(search("tl", SHOP, Map.of()));
        assertEquals(List.of(), r.stream().filter(x -> x.contains("Order::")).toList());
    }

    @Test
    void openDocumentsWinOverDisk() throws Exception {
        Path model = SHOP.resolve("shop.use");
        String edited = Files.readString(model).replace("label()", "tagline()");
        Map<String, String> open = Map.of(N2Support.uri(model), edited);
        assertEquals(List.of("Method tagline@Item shop.use:11:2"), show(search("tagline", SHOP, open)));
        assertEquals(List.of(), show(search("label", SHOP, open)), "the old text is not on disk's side any more");
    }

    @Test
    void brokenModelAndUnattachedScriptContributeNothing() throws Exception {
        Path dir = Files.createTempDirectory("n3-sym");
        Files.writeString(dir.resolve("bad.use"), "model Bad\nclass Oops\nattributes\n  x : \nend\n");
        Files.writeString(dir.resolve("loose.soil"), "-- use-model: missing.use\n!new Oops('o')\n");
        assertEquals(List.of(), show(search("oops", dir, Map.of())));
        assertEquals(List.of(), show(search("", Files.createTempDirectory("n3-empty"), Map.of())));
        assertEquals(List.of(), show(WorkspaceSymbols.search("x", List.of(dir.resolve("missing")), Map.of(),
                1 << 20, null)), "a missing root");
    }

    @Test
    void resultsAreCappedAtTwoHundredAndTheCutIsLogged() throws Exception {
        Path dir = Files.createTempDirectory("n3-cap");
        StringBuilder sb = new StringBuilder("model Big\n");
        for (int i = 0; i < 260; i++) {
            sb.append("class C").append(i).append("\nattributes\n  a : Integer\nend\n");
        }
        Files.writeString(dir.resolve("big.use"), sb.toString());
        List<String> logs = new ArrayList<>();
        LanguageClient client = new org.eclipse.lsp4j.services.LanguageClient() {
            @Override
            public void telemetryEvent(Object o) {
            }

            @Override
            public void publishDiagnostics(org.eclipse.lsp4j.PublishDiagnosticsParams p) {
            }

            @Override
            public void showMessage(MessageParams p) {
            }

            @Override
            public java.util.concurrent.CompletableFuture<org.eclipse.lsp4j.MessageActionItem> showMessageRequest(
                    org.eclipse.lsp4j.ShowMessageRequestParams p) {
                return null;
            }

            @Override
            public void logMessage(MessageParams p) {
                logs.add(p.getMessage());
            }
        };
        List<SymbolInformation> got = WorkspaceSymbols.search("C", List.of(dir), Map.of(), 1 << 20, client);
        assertEquals(200, got.size());
        assertEquals(1, logs.size());
        assertTrue(logs.get(0).contains("truncated to 200"), logs.get(0));
        assertEquals(SymbolKind.Class, got.get(0).getKind());
    }
}
