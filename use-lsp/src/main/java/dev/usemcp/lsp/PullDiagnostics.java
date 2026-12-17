package dev.usemcp.lsp;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.DocumentDiagnosticParams;
import org.eclipse.lsp4j.DocumentDiagnosticReport;
import org.eclipse.lsp4j.RelatedFullDocumentDiagnosticReport;
import org.eclipse.lsp4j.WorkspaceDiagnosticReport;
import org.eclipse.lsp4j.WorkspaceDocumentDiagnosticReport;
import org.eclipse.lsp4j.WorkspaceFullDocumentDiagnosticReport;
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException;
import org.eclipse.lsp4j.jsonrpc.messages.ResponseError;
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode;

/**
 * Pull diagnostics (N4 §3, completed in N4b): {@code textDocument/diagnostic}
 * and {@code workspace/diagnostic}.
 *
 * <p><b>Save-versus-edit rule.</b> A pull re-computes the <b>static</b>
 * diagnostics (syntax, budget, complexity) from the current text and merges them
 * over the last <b>live</b> (invariant) diagnostics the server holds for the URI.
 * Live diagnostics still refresh only on save or {@code use.runScript}, never on
 * a pull, so pull and push views agree and a pull never runs a scenario.
 *
 * <p><b>Documents that are not open (N4b).</b>
 * <ul>
 *   <li>{@code textDocument/diagnostic} without a {@code textDocument} uri is
 *       answered with a {@code ResponseError} {@code -32602} (invalid params).</li>
 *   <li>For a document that is not open, it is analysed <b>from disk</b>: static
 *       diagnostics only, when the file lies inside a workspace folder and is
 *       within the analysis size limit. When it cannot be read (no such file,
 *       outside the folders, over the limit) the full report carries one
 *       Information diagnostic saying it was <b>not analysed</b>, so an empty
 *       list never stands for "clean" without an analysis behind it.</li>
 *   <li>{@code workspace/diagnostic} reports every open document and, in
 *       addition, every {@code .soil} script under the workspace folders that is
 *       not open but is attached to a model ({@link ScriptAttachment}), read from
 *       disk under the live runner's limits: the script within the analysis size
 *       limit, the model within the folders and at most
 *       {@link LiveRunner#MAX_MODEL_BYTES} bytes, the folder walk bounded as for
 *       {@code workspace/symbol} ({@link RefsWorld#files}). Their entries carry
 *       the static diagnostics; a script that is not open has no live layer.</li>
 * </ul>
 */
final class PullDiagnostics {

    /** What the pull needs from the document service. */
    interface Source {
        /** URI to current text of every open document. */
        Map<String, String> openTexts();

        /** The live (invariant) diagnostics held for a URI, or null. */
        List<Diagnostic> live(String uri);

        /** Record freshly computed static diagnostics for an open document. */
        void storeStatic(String uri, List<Diagnostic> diags);

        List<Path> roots();

        long maxBytes();
    }

    private final Source src;

    PullDiagnostics(Source src) {
        this.src = src;
    }

    /** {@code textDocument/diagnostic}; throws a -32602 {@link ResponseErrorException} without a uri. */
    DocumentDiagnosticReport document(DocumentDiagnosticParams params) {
        String uri = params == null || params.getTextDocument() == null
                ? null : params.getTextDocument().getUri();
        if (uri == null || uri.isBlank()) {
            throw new ResponseErrorException(new ResponseError(ResponseErrorCode.InvalidParams,
                    "textDocument/diagnostic needs params.textDocument.uri", null));
        }
        String open = src.openTexts().get(uri);
        if (open != null) {
            return documentReport(fresh(uri, open), src.live(uri));
        }
        return documentReport(fromDisk(uri), List.of());
    }

    /** {@code workspace/diagnostic}: open documents, then unopened attached scripts. */
    WorkspaceDiagnosticReport workspace() {
        List<WorkspaceDocumentDiagnosticReport> items = new ArrayList<>();
        Set<Path> openPaths = new java.util.HashSet<>();
        for (Map.Entry<String, String> e : src.openTexts().entrySet()) {
            items.add(workspaceEntry(e.getKey(), fresh(e.getKey(), e.getValue()), src.live(e.getKey())));
            Path p = RefsWorld.pathOf(e.getKey());
            if (p != null) {
                openPaths.add(p);
            }
        }
        Set<Path> scripts = new TreeSet<>();
        for (Path root : src.roots()) {
            List<Path> found = new ArrayList<>();
            RefsWorld.files(root, ".soil", found);
            for (Path p : found) {
                scripts.add(p.toAbsolutePath().normalize());
            }
        }
        for (Path p : scripts) {
            String text = openPaths.contains(p) ? null : read(p);
            String uri = p.toUri().toString();
            if (text != null && attachedWithinLimits(uri, text)) {
                items.add(workspaceEntry(uri, Analyzer.analyze(Analyzer.Kind.SCRIPT, text).diagnostics(),
                        List.of()));
            }
        }
        return new WorkspaceDiagnosticReport(items);
    }

    /** Fresh static diagnostics of an open document (the oversize line when over the limit). */
    private List<Diagnostic> fresh(String uri, String text) {
        if (utf8Len(text) > src.maxBytes()) {
            return List.of(oversizeInfo(text, src.maxBytes()));
        }
        List<Diagnostic> d = Analyzer.analyze(Analyzer.kindForUri(uri), text).diagnostics();
        src.storeStatic(uri, List.copyOf(d));
        return d;
    }

    /** Static diagnostics of an unopened document read from disk, or the "not analysed" line. */
    private List<Diagnostic> fromDisk(String uri) {
        Path p = RefsWorld.pathOf(uri);
        String why;
        if (p == null) {
            why = "not a file URI";
        } else if (!inRoots(p)) {
            why = "outside the workspace folders";
        } else if (!Files.isRegularFile(p)) {
            why = "no such file";
        } else if (Analyzer.kindForUri(uri) == Analyzer.Kind.OTHER) {
            why = "not a .use or .soil document";
        } else {
            String text = read(p);
            if (text != null) {
                return Analyzer.analyze(Analyzer.kindForUri(uri), text).diagnostics();
            }
            why = "unreadable or over the " + src.maxBytes() + "-byte analysis limit";
        }
        return List.of(info("", "not open in the editor and not analysed from disk: " + why));
    }

    /** The live runner's limits: an OK attachment to a model inside the folders, at most 1 MB. */
    private boolean attachedWithinLimits(String uri, String text) {
        ScriptAttachment att = ScriptAttachment.resolve(uri, text, src.roots());
        try {
            return att.state == ScriptAttachment.State.OK && Files.isRegularFile(att.modelPath)
                    && Files.size(att.modelPath) <= LiveRunner.MAX_MODEL_BYTES;
        } catch (java.io.IOException e) {
            return false;
        }
    }

    private boolean inRoots(Path p) {
        return ScriptAttachment.isWithinRealRoots(p, src.roots());
    }

    private String read(Path p) {
        try {
            return Files.size(p) > src.maxBytes() ? null
                    : new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    // ---- report shapes -------------------------------------------------------

    /** The Information line for a document over the analysis size limit (also used by the push path). */
    static Diagnostic oversizeInfo(String text, long maxBytes) {
        return info(text, "document is " + utf8Len(text) + " bytes, over the "
                + maxBytes + "-byte analysis limit; not analysed");
    }

    private static Diagnostic info(String text, String message) {
        Diagnostic d = new Diagnostic(new PositionMapper(text).fullLine(0), message);
        d.setSeverity(DiagnosticSeverity.Information);
        d.setSource("use-lsp");
        return d;
    }

    /** A full {@code textDocument/diagnostic} report: static then live diagnostics. */
    static DocumentDiagnosticReport documentReport(List<Diagnostic> staticDiags, List<Diagnostic> liveDiags) {
        return new DocumentDiagnosticReport(new RelatedFullDocumentDiagnosticReport(merge(staticDiags, liveDiags)));
    }

    /** One document's entry in a {@code workspace/diagnostic} report. */
    static WorkspaceDocumentDiagnosticReport workspaceEntry(String uri,
            List<Diagnostic> staticDiags, List<Diagnostic> liveDiags) {
        return new WorkspaceDocumentDiagnosticReport(
                new WorkspaceFullDocumentDiagnosticReport(merge(staticDiags, liveDiags), uri, null));
    }

    /** The union of static and live diagnostics, live after static (never null). */
    static List<Diagnostic> merge(List<Diagnostic> staticDiags, List<Diagnostic> liveDiags) {
        List<Diagnostic> merged = new ArrayList<>();
        if (staticDiags != null) {
            merged.addAll(staticDiags);
        }
        if (liveDiags != null) {
            merged.addAll(liveDiags);
        }
        return merged;
    }

    private static int utf8Len(String s) {
        return s == null ? 0 : s.getBytes(StandardCharsets.UTF_8).length;
    }
}
