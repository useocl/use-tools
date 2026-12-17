package dev.usemcp.lsp;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.antlr.runtime.ANTLRStringStream;
import org.antlr.runtime.Token;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.TextEdit;
import org.eclipse.lsp4j.WorkspaceEdit;
import org.tzi.use.parser.use.USELexer;

import dev.usemcp.lsp.Occurrences.Kind;
import dev.usemcp.lsp.Occurrences.Occ;
import dev.usemcp.lsp.Occurrences.Sym;

/**
 * Rename planning. Precision over recall: a rename is produced only when the
 * symbol has a declaration token, the model compiles, every identifier with the
 * old text anywhere in the model and its attached scripts is resolved (so none can
 * be a missed occurrence), the new name is a valid, unreserved, non-clashing USE
 * identifier, and the edited model still compiles. Anything else is a
 * {@link Refused} with a message the client can show.
 */
final class Rename {

    /** A refusal with a user-facing reason. */
    static final class Refused extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Refused(String message) {
            super(message);
        }
    }

    private static final Pattern IDENT = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    /** Words that lex as identifiers but are special in USE/OCL/SOIL or are built-in type names. */
    private static final Set<String> EXTRA_RESERVED = Set.of("self", "result", "derived",
            "Integer", "Real", "String", "Boolean", "UnlimitedNatural", "OclAny", "OclVoid",
            "OclType", "OclMessage", "Tuple", "Set", "Bag", "Sequence", "OrderedSet",
            "Collection", "oclIsKindOf", "oclIsTypeOf", "oclAsType", "oclIsUndefined",
            "oclIsNew", "oclIsInState", "allInstances", "new", "create", "insert", "into",
            "delete", "from", "destroy", "set", "openter", "opexit", "for", "in", "do", "if",
            "then", "else", "end", "while", "check", "between");

    private Rename() {
    }

    // ---- name validation ---------------------------------------------------------

    /** Why {@code name} cannot be used as a new name, or null when it can. */
    static String badName(String name) {
        if (name == null || !IDENT.matcher(name).matches()) {
            return "`" + name + "` is not a valid USE identifier";
        }
        if (EXTRA_RESERVED.contains(name) || !lexesAsIdentifier(name)) {
            return "`" + name + "` is a reserved word of USE/OCL";
        }
        return null;
    }

    private static boolean lexesAsIdentifier(String name) {
        try {
            USELexer lx = new USELexer(new ANTLRStringStream(name));
            Token t = lx.nextToken();
            Token end = lx.nextToken();
            return t.getType() == USELexer.IDENT && name.equals(t.getText())
                    && end.getType() == Token.EOF;
        } catch (RuntimeException e) {
            return false;
        }
    }

    // ---- can this symbol be renamed at all? ------------------------------------------

    /** Why the symbol cannot be renamed (whatever the new name), or null when it can. */
    static String blocker(RefsWorld w, Sym sym) {
        if (w.mdl == null) {
            return "the model does not parse";
        }
        if (sym.kind() == Kind.ASSOC) {
            return "renaming an association is not supported";
        }
        if (!w.model.decls().containsKey(sym)) {
            return "`" + sym.name() + "` has no declaration of its own to rename"
                    + " (an implicit role name or an ambiguous declaration)";
        }
        if (!w.compiles()) {
            return "the model does not compile, so a rename cannot be checked";
        }
        if (!w.unreadable.isEmpty()) {
            return "attached script " + w.unreadable.get(0) + " cannot be read";
        }
        List<String> uris = new ArrayList<>();
        uris.add(w.modelUri);
        uris.addAll(w.scripts.keySet());
        if (sym.kind() == Kind.CLASS) {
            String implicit = implicitRoleInUse(w, sym.name(), uris);
            if (implicit != null) {
                return "an association end of `" + sym.name() + "` has the implicit role name `"
                        + implicit + "`, which is used and would change with the class name;"
                        + " give the end an explicit role first";
            }
        }
        for (String uri : uris) {
            Occurrences occ = w.occFor(uri);
            for (Tok t : occ.unresolved()) {
                if (t.text().equals(sym.name())) {
                    return "cannot resolve `" + sym.name() + "` at " + uri + ":" + t.line() + ":"
                            + (t.col() + 1) + " to one declaration; a partial rename would be unsafe";
                }
            }
            for (Occ o : occ.of(sym)) {
                if (!o.tok().text().equals(sym.name())) {
                    return "occurrence at " + uri + ":" + o.tok().line() + " does not spell `"
                            + sym.name() + "`";
                }
            }
        }
        return null;
    }

    /** The implicit role name of an end of class {@code cls} that some document uses (resolved or not), or null. */
    private static String implicitRoleInUse(RefsWorld w, String cls, List<String> uris) {
        for (ModelIndex.Assoc a : w.ix.associations()) {
            for (ModelIndex.AssocEnd e : a.ends()) {
                if (e.roleName() == null && e.className().text().equals(cls)) {
                    Sym role = Mdl.roleSym(a, e);
                    for (String uri : uris) {
                        Occurrences occ = w.occFor(uri);
                        if (!occ.of(role).isEmpty()
                                || occ.unresolved().stream().anyMatch(t -> t.text().equals(role.name()))) {
                            return role.name();
                        }
                    }
                }
            }
        }
        return null;
    }

    // ---- clashes -------------------------------------------------------------------

    /** The existing name {@code newName} would collide with in the symbol's scope, or null. */
    static String clash(RefsWorld w, Sym sym, String newName) {
        Mdl m = w.mdl;
        ModelIndex ix = w.ix;
        switch (sym.kind()) {
            case CLASS, ENUM -> {
                for (ModelIndex.Cls c : ix.classes()) {
                    if (c.name().text().equals(newName)) {
                        return "a class named `" + newName + "` already exists";
                    }
                }
                for (ModelIndex.Enum e : ix.enums()) {
                    if (e.name().text().equals(newName)) {
                        return "an enum named `" + newName + "` already exists";
                    }
                }
                for (ModelIndex.Assoc a : ix.associations()) {
                    if (a.name().text().equals(newName)) {
                        return "an association named `" + newName + "` already exists";
                    }
                }
            }
            case LITERAL -> {
                if (!m.enumsWithLiteral(newName).isEmpty()) {
                    return "an enum literal named `" + newName + "` already exists";
                }
            }
            case ATTR, OP -> {
                ModelIndex.Cls c = m.cls(sym.owner());
                return c == null ? "the owning class is ambiguous" : familyClash(m, m.family(c), newName);
            }
            case ROLE -> {
                return roleClash(m, sym, newName);
            }
            case INV -> {
                ModelIndex.Cls c = m.cls(sym.owner());
                if (c == null) {
                    return "the owning class is ambiguous";
                }
                Set<ModelIndex.Cls> fam = m.family(c);
                for (ModelIndex.Constraint inv : ix.invariants()) {
                    if (inv.name() != null && inv.name().text().equals(newName)
                            && fam.contains(m.cls(inv.owner()))) {
                        return "an invariant named `" + newName + "` already exists in "
                                + inv.owner() + " or a related class";
                    }
                }
            }
            default -> { }
        }
        return null;
    }

    /** Capture hazards: the new name is a type name, or a local name that a bare use of the symbol would meet. */
    private static String capture(RefsWorld w, Sym sym, String newName) {
        if (sym.kind() != Kind.ATTR && sym.kind() != Kind.OP && sym.kind() != Kind.ROLE) {
            return null;
        }
        if (w.mdl.cls(newName) != null || w.mdl.enumNamed(newName) != null) {
            return "it is the name of a class or enum and would shadow it in constraints";
        }
        List<String> uris = new ArrayList<>();
        uris.add(w.modelUri);
        uris.addAll(w.scripts.keySet());
        for (String uri : uris) {
            Occurrences occ = w.occFor(uri);
            for (Occ o : occ.of(sym)) {
                if (occ.isBare(o.tok()) && occ.usedAsLocalOrBuiltin(newName)) {
                    return "`" + newName + "` is also used as a local variable or built-in name"
                            + " where `" + sym.name() + "` is used without `self.`";
                }
            }
        }
        return null;
    }

    private static String familyClash(Mdl m, Set<ModelIndex.Cls> fam, String newName) {
        for (ModelIndex.Cls k : fam) {
            if (m.member(k, newName) != null) {
                return "class " + k.name().text() + " already has an attribute, operation or role"
                        + " named `" + newName + "`";
            }
        }
        return null;
    }

    private static String roleClash(Mdl m, Sym sym, String newName) {
        for (ModelIndex.Assoc a : m.ix.associations()) {
            for (ModelIndex.AssocEnd e : a.ends()) {
                if (!Mdl.roleSym(a, e).equals(sym)) {
                    continue;
                }
                Set<ModelIndex.Cls> fam = new java.util.LinkedHashSet<>();
                for (ModelIndex.AssocEnd other : a.ends()) {
                    if (other != e) {
                        ModelIndex.Cls c = m.cls(other.className().text());
                        if (c == null) {
                            return "an end class is ambiguous";
                        }
                        fam.addAll(m.family(c));
                    }
                    if (other != e && Mdl.roleText(other).equals(newName)) {
                        return "the association " + a.name().text() + " already has an end `"
                                + newName + "`";
                    }
                }
                return familyClash(m, fam, newName);
            }
        }
        return null;
    }

    // ---- the plan ------------------------------------------------------------------

    /** The workspace edit renaming {@code sym}, or a {@link Refused}. */
    static WorkspaceEdit plan(RefsWorld w, Sym sym, String newName) {
        String why = blocker(w, sym);
        if (why != null) {
            throw new Refused(why);
        }
        why = badName(newName);
        if (why == null && newName.equals(sym.name())) {
            why = "the new name is the same as the old name";
        }
        if (why == null) {
            why = clash(w, sym, newName);
            why = why != null ? why : capture(w, sym, newName);
            why = why == null ? null : "`" + newName + "` would clash: " + why;
        }
        if (why != null) {
            throw new Refused(why);
        }
        Map<String, List<TextEdit>> changes = new LinkedHashMap<>();
        List<String> uris = new ArrayList<>();
        uris.add(w.modelUri);
        uris.addAll(w.scripts.keySet());
        for (String uri : uris) {
            List<TextEdit> edits = new ArrayList<>();
            java.util.Set<Tok> seen = new java.util.HashSet<>();
            for (Occ o : w.occFor(uri).of(sym)) {
                if (seen.add(o.tok())) {
                    edits.add(new TextEdit(new Range(new Position(o.tok().line() - 1, o.tok().col()),
                            new Position(o.tok().line() - 1, o.tok().endCol())), newName));
                }
            }
            if (!edits.isEmpty()) {
                changes.put(uri, edits);
            }
        }
        String edited = apply(w.modelText, changes.getOrDefault(w.modelUri, List.of()), sym.name());
        if (edited == null || !ModelIndex.of(edited, null).isGood()
                || ModelSnapshot.compile(edited) == null) {
            throw new Refused("the renamed model would not compile; refusing a rename that breaks it");
        }
        WorkspaceEdit we = new WorkspaceEdit();
        we.setChanges(changes);
        return we;
    }

    /** The text with the edits applied (each must replace exactly {@code old}), or null. */
    static String apply(String text, List<TextEdit> edits, String old) {
        String[] lines = text.split("\n", -1);
        List<TextEdit> sorted = new ArrayList<>(edits);
        sorted.sort((a, b) -> {
            int l = Integer.compare(b.getRange().getStart().getLine(), a.getRange().getStart().getLine());
            return l != 0 ? l : Integer.compare(b.getRange().getStart().getCharacter(),
                    a.getRange().getStart().getCharacter());
        });
        for (TextEdit e : sorted) {
            int ln = e.getRange().getStart().getLine();
            int s = e.getRange().getStart().getCharacter();
            int en = e.getRange().getEnd().getCharacter();
            if (ln >= lines.length || en > lines[ln].length() || !lines[ln].substring(s, en).equals(old)) {
                return null;
            }
            lines[ln] = lines[ln].substring(0, s) + e.getNewText() + lines[ln].substring(en);
        }
        return String.join("\n", lines);
    }
}
