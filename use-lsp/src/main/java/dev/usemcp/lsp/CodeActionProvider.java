package dev.usemcp.lsp;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.eclipse.lsp4j.CodeAction;
import org.eclipse.lsp4j.CodeActionKind;
import org.eclipse.lsp4j.CreateFile;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.ResourceOperation;
import org.eclipse.lsp4j.TextDocumentEdit;
import org.eclipse.lsp4j.TextEdit;
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier;
import org.eclipse.lsp4j.WorkspaceEdit;
import org.eclipse.lsp4j.jsonrpc.messages.Either;

/**
 * Computes the single L4 code action, {@code Insert violating scenario for
 * invariant <name>}, for {@code .use} invariant lines (a {@code quickfix}) and
 * for {@code .soil} documents (a {@code source} action per not-yet-violated
 * invariant of the attached model). Pure logic: given the request, the snapshot
 * and the set of invariants a run has already violated, it returns the actions;
 * the document service owns threading and reads the live runner's record.
 *
 * <p>The action never tries to solve the invariant. Its edit appends (to a
 * {@code .soil}) or creates (a new {@code .soil} next to the model) a skeleton:
 * one {@code !new Class('x1')} for the invariant's context class, a comment with
 * the invariant text, and a trailing instruction comment. It is offered only
 * when the invariant's context class is known.
 */
final class CodeActionProvider {

    /** The one action title, parameterised by invariant name. */
    static String title(String invariant) {
        return "Insert violating scenario for invariant " + invariant;
    }

    private static final Pattern INV_LINE = Pattern.compile("\\binv\\s+(\\w+)");

    private CodeActionProvider() {
    }

    /**
     * Code actions for a {@code .use} document request. Offered when the request
     * range touches an {@code inv <name>} line whose context class is known in
     * the snapshot. The edit appends the skeleton to the end of <em>this</em>
     * {@code .use} file is wrong, so instead it creates a sibling
     * {@code .soil} via a {@link WorkspaceEdit} with a {@link CreateFile}.
     */
    static List<Either<org.eclipse.lsp4j.Command, CodeAction>> forModel(
            String modelUri, String text, Range requestRange, ModelSnapshot snapshot) {
        List<Either<org.eclipse.lsp4j.Command, CodeAction>> out = new ArrayList<>();
        if (snapshot == null || text == null || requestRange == null) {
            return out;
        }
        PositionMapper pm = new PositionMapper(text);
        int from = requestRange.getStart().getLine();
        int to = requestRange.getEnd().getLine();
        for (int ln = from; ln <= to; ln++) {
            String lineText = pm.lineText(ln);
            Matcher m = INV_LINE.matcher(lineText);
            if (!m.find()) {
                continue;
            }
            String invName = m.group(1);
            ModelSnapshot.Invariant inv = findInvariant(snapshot, invName);
            if (inv == null || inv.contextClass() == null
                    || !snapshot.hasClass(inv.contextClass())) {
                continue;
            }
            String newSoilUri = violationFileUri(modelUri, invName);
            String content = skeleton(inv, modelFileName(modelUri));
            CodeAction action = new CodeAction(title(invName));
            action.setKind(CodeActionKind.QuickFix);
            action.setEdit(createFileEdit(newSoilUri, content));
            out.add(Either.forRight(action));
        }
        return out;
    }

    /**
     * Code actions for a {@code .soil} document request: one {@code source}
     * action per invariant of the attached model that no run has violated yet,
     * each appending the skeleton to the end of the script.
     */
    static List<Either<org.eclipse.lsp4j.Command, CodeAction>> forScript(
            String soilUri, String scriptText, ModelSnapshot snapshot,
            Set<String> alreadyViolated) {
        List<Either<org.eclipse.lsp4j.Command, CodeAction>> out = new ArrayList<>();
        if (snapshot == null || scriptText == null) {
            return out;
        }
        Position end = endPosition(scriptText);
        for (ModelSnapshot.Invariant inv : snapshot.invariants()) {
            if (inv.contextClass() == null || !snapshot.hasClass(inv.contextClass())) {
                continue;
            }
            if (alreadyViolated != null && alreadyViolated.contains(inv.name())) {
                continue; // a run has already shown this one can be violated
            }
            String content = "\n" + skeleton(inv, null);
            CodeAction action = new CodeAction(title(inv.name()));
            action.setKind(CodeActionKind.Source);
            action.setEdit(appendEdit(soilUri, end, content));
            out.add(Either.forRight(action));
        }
        return out;
    }

    // ---- skeleton ------------------------------------------------------------

    /**
     * The scenario skeleton for an invariant: an optional header comment (for a
     * freshly created file), a {@code !new Class('x1')}, a comment with the
     * invariant body, and the instruction comment.
     */
    static String skeleton(ModelSnapshot.Invariant inv, String modelFileName) {
        StringBuilder sb = new StringBuilder();
        if (modelFileName != null) {
            sb.append("-- use-model: ").append(modelFileName).append("\n");
        }
        sb.append("!new ").append(inv.contextClass()).append("('x1')\n");
        sb.append("-- invariant ").append(inv.name()).append(": ")
                .append(oneLine(inv.bodyText())).append("\n");
        sb.append("-- make this object violate the invariant, then save to run it\n");
        return sb.toString();
    }

    // ---- edits ---------------------------------------------------------------

    /** A {@link WorkspaceEdit} that appends {@code content} at {@code end} of {@code uri}. */
    private static WorkspaceEdit appendEdit(String uri, Position end, String content) {
        TextEdit edit = new TextEdit(new Range(end, end), content);
        VersionedTextDocumentIdentifier doc = new VersionedTextDocumentIdentifier(uri, null);
        TextDocumentEdit tde = new TextDocumentEdit(doc, List.of(edit));
        WorkspaceEdit we = new WorkspaceEdit();
        we.setDocumentChanges(List.of(Either.forLeft(tde)));
        return we;
    }

    /**
     * A {@link WorkspaceEdit} that creates {@code uri} and inserts {@code content}
     * at its start. The create comes first, then a text edit against the new,
     * empty (version null) document.
     */
    private static WorkspaceEdit createFileEdit(String uri, String content) {
        List<Either<TextDocumentEdit, ResourceOperation>> changes = new ArrayList<>();
        changes.add(Either.forRight(new CreateFile(uri)));
        TextEdit edit = new TextEdit(new Range(new Position(0, 0), new Position(0, 0)), content);
        VersionedTextDocumentIdentifier doc = new VersionedTextDocumentIdentifier(uri, null);
        changes.add(Either.forLeft(new TextDocumentEdit(doc, List.of(edit))));
        WorkspaceEdit we = new WorkspaceEdit();
        we.setDocumentChanges(changes);
        return we;
    }

    // ---- helpers -------------------------------------------------------------

    private static ModelSnapshot.Invariant findInvariant(ModelSnapshot snapshot, String name) {
        for (ModelSnapshot.Invariant inv : snapshot.invariants()) {
            if (inv.name().equals(name)) {
                return inv;
            }
        }
        return null;
    }

    /** {@code <model>-violate-<invariant>.soil} next to the model file. */
    static String violationFileUri(String modelUri, String invName) {
        int slash = modelUri.lastIndexOf('/');
        String dir = slash >= 0 ? modelUri.substring(0, slash + 1) : "";
        String file = slash >= 0 ? modelUri.substring(slash + 1) : modelUri;
        String stem = file.toLowerCase().endsWith(".use")
                ? file.substring(0, file.length() - 4) : file;
        return dir + stem + "-violate-" + invName + ".soil";
    }

    private static String modelFileName(String modelUri) {
        int slash = modelUri.lastIndexOf('/');
        return slash >= 0 ? modelUri.substring(slash + 1) : modelUri;
    }

    private static Position endPosition(String text) {
        PositionMapper pm = new PositionMapper(text);
        int last = pm.lineCount() - 1;
        return new Position(last, pm.lineLengthUtf16(last));
    }

    private static String oneLine(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("\r", " ").replace("\n", " ").strip();
    }
}
