package dev.usemcp.lsp;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Function;

import org.eclipse.lsp4j.CallHierarchyIncomingCall;
import org.eclipse.lsp4j.CallHierarchyItem;
import org.eclipse.lsp4j.CallHierarchyOutgoingCall;
import org.eclipse.lsp4j.Range;

/** Shared helpers of the N3 (workspace symbols, call hierarchy) JUnit tests. */
final class N3Support {

    static final Path SHOP = Path.of("src", "test", "resources", "n3", "shop").toAbsolutePath().normalize();

    private N3Support() {
    }

    static RefsWorld shop() throws Exception {
        return N2Support.world(SHOP, "shop.use");
    }

    static RefsWorld shop(Function<ModelIndex, Mdl> factory) throws Exception {
        return N2Support.world(SHOP, "shop.use", factory);
    }

    static String file(String uri) {
        return uri.substring(uri.lastIndexOf('/') + 1);
    }

    static String at(String uri, Range r) {
        return file(uri) + ":" + r.getStart().getLine() + ":" + r.getStart().getCharacter();
    }

    /** The item under the cursor of the document {@code doc} (0-based line and column), or null. */
    static CallHierarchyItem prepare(RefsWorld w, String doc, int line, int col) {
        List<CallHierarchyItem> items = CallsProvider.prepare(w, N2Support.uri(SHOP.resolve(doc)),
                N2Support.at(line, col));
        return items.isEmpty() ? null : items.get(0);
    }

    /** {@code caller [file:line:col ...]} per incoming call, sorted. */
    static List<String> incoming(RefsWorld w, CallHierarchyItem target) {
        List<String> out = new ArrayList<>();
        for (CallHierarchyIncomingCall c : CallsProvider.incoming(w, target)) {
            List<String> at = new ArrayList<>();
            for (Range r : c.getFromRanges()) {
                at.add(at(c.getFrom().getUri(), r));
            }
            Collections.sort(at);
            out.add(label(c.getFrom()) + " " + at);
        }
        Collections.sort(out);
        return out;
    }

    /** {@code callee [file:line:col ...]} per outgoing call, sorted; ranges are in the source item's document. */
    static List<String> outgoing(RefsWorld w, CallHierarchyItem source) {
        List<String> out = new ArrayList<>();
        for (CallHierarchyOutgoingCall c : CallsProvider.outgoing(w, source)) {
            List<String> at = new ArrayList<>();
            for (Range r : c.getFromRanges()) {
                at.add(at(source.getUri(), r));
            }
            Collections.sort(at);
            out.add(label(c.getTo()) + " " + at);
        }
        Collections.sort(out);
        return out;
    }

    /** {@code Class::op} for an operation item, {@code name (owner)} for an invariant, the name for a file. */
    private static String label(CallHierarchyItem i) {
        String d = i.getDetail();
        if (d != null && d.contains("::")) {
            return d.substring(0, d.indexOf('('));
        }
        return i.getName() + ("script".equals(d) || d == null ? "" : " (" + d + ")");
    }
}
