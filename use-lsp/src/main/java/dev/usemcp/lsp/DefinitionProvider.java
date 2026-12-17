package dev.usemcp.lsp;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;

/**
 * Builds {@code textDocument/definition} results from a {@link ModelIndex}
 * ({@code .use}) or {@link SoilIndex} ({@code .soil}). Anything that does not
 * resolve returns an empty list, never an error.
 *
 * <p><b>{@code .use}</b> jumps:
 * <ul>
 *   <li>on a <b>type name</b> (an attribute's type, an operation parameter or
 *       result, an association end's class, {@code context Class},
 *       {@code oclIsKindOf(Class)}) &mdash; to the class or enumeration
 *       declaration;</li>
 *   <li>on an <b>attribute or role name</b> used in a constraint (after
 *       {@code self.} or a bound variable of a known class type) &mdash; to the
 *       attribute or association-end declaration;</li>
 *   <li>on an <b>operation name</b> after {@code self.} &mdash; to the operation.
 *   </li>
 * </ul>
 *
 * <p><b>{@code .soil}</b>: a variable or object name used in a statement jumps to
 * the {@code new} that created it; a class name in {@code new Class(...)} jumps
 * into an attached model (a {@code .use} file in the workspace that declares the
 * class) when one is readable, else returns empty.
 */
final class DefinitionProvider {

    private DefinitionProvider() {
    }

    // ---- .use ----------------------------------------------------------------

    static List<Location> forModel(ModelIndex index, String uri, PositionMapper pm, Position pos) {
        List<Location> out = new ArrayList<>();
        if (index == null || !index.isGood()) {
            return out;
        }
        String word = WordAt.word(pm, pos);
        if (word == null || word.isEmpty()) {
            return out;
        }

        // 0) `self.name` in a constraint of a class: resolve through the class and
        //    its ancestors, so an inherited attribute, role or operation jumps to
        //    the declaration in the superclass. When that is not unique, fall
        //    through to the name-only lookup below.
        Location inherited = inheritedTarget(index, uri, pm, pos, word);
        if (inherited != null) {
            out.add(inherited);
            return out;
        }

        // 1) A type / classifier name -> its class or enum declaration.
        for (ModelIndex.Cls c : index.classes()) {
            if (c.name().text().equals(word)) {
                out.add(loc(uri, nameRange(c.name(), pm)));
                return out;
            }
        }
        for (ModelIndex.Enum en : index.enums()) {
            if (en.name().text().equals(word)) {
                out.add(loc(uri, nameRange(en.name(), pm)));
                return out;
            }
        }

        // 2) An attribute, role or operation name that is not reached through
        //    `self.` (a bound variable, a navigation chain): resolve it only when
        //    exactly one declaration in the model has that name; with several
        //    candidates the receiver's class is unknown here, so return nothing.
        Location only = uniqueMember(index, word, uri, pm);
        if (only != null) {
            out.add(only);
        }
        return out;
    }

    private static Location uniqueMember(ModelIndex index, String word, String uri, PositionMapper pm) {
        List<ModelIndex.Name> hits = new ArrayList<>();
        for (ModelIndex.Cls c : index.classes()) {
            for (ModelIndex.Attr a : c.attributes()) {
                if (a.name().text().equals(word)) {
                    hits.add(a.name());
                }
            }
            for (ModelIndex.Op op : c.operations()) {
                if (op.name().text().equals(word)) {
                    hits.add(op.name());
                }
            }
        }
        for (ModelIndex.Assoc a : index.associations()) {
            for (ModelIndex.AssocEnd e : a.ends()) {
                if (word.equals(e.role()) && e.roleName() != null) {
                    hits.add(e.roleName());
                }
            }
        }
        return hits.size() == 1 ? loc(uri, nameRange(hits.get(0), pm)) : null;
    }

    private static Location inheritedTarget(ModelIndex index, String uri, PositionMapper pm,
                                            Position pos, String word) {
        if (!Hierarchy.afterSelf(pm, pos)) {
            return null;
        }
        Hierarchy hier = new Hierarchy(index);
        ModelIndex.Cls scope = hier.scopeAt(pos.getLine() + 1);
        if (scope == null) {
            return null;
        }
        ModelIndex.Attr a = hier.attribute(scope, word);
        if (a != null) {
            return loc(uri, nameRange(a.name(), pm));
        }
        ModelIndex.AssocEnd e = hier.role(scope, word);
        if (e != null) {
            return loc(uri, nameRange(e.roleName(), pm));
        }
        ModelIndex.Op op = hier.operation(scope, word);
        return op == null ? null : loc(uri, nameRange(op.name(), pm));
    }

    // ---- .soil ---------------------------------------------------------------

    static List<Location> forScript(SoilIndex index, String uri, PositionMapper pm,
                                     Position pos, List<Path> workspaceRoots) {
        List<Location> out = new ArrayList<>();
        if (index == null) {
            return out;
        }
        String word = WordAt.word(pm, pos);
        if (word == null || word.isEmpty()) {
            return out;
        }

        // A variable or object name -> the statement that created it.
        SoilIndex.Obj obj = index.creationOf(word);
        if (obj != null) {
            // Do not resolve a name to the very creation line the cursor is on
            // when the cursor is on the class token; handled below. For a use
            // elsewhere, jump to the creating line.
            Range r = pm.tokenRange(obj.line(), obj.col(), Math.max(1, obj.nameLen()));
            out.add(loc(uri, r));
            return out;
        }

        // A class name in `new Class(...)` -> the model that declares it.
        Location modelLoc = findClassInModels(word, workspaceRoots);
        if (modelLoc != null) {
            out.add(modelLoc);
        }
        return out;
    }

    /**
     * Find a {@code .use} file under the workspace roots whose model declares a
     * class named {@code className}, and return the location of that class's name
     * token. Returns null when nothing readable matches.
     */
    private static Location findClassInModels(String className, List<Path> roots) {
        if (roots == null || roots.isEmpty()) {
            return null;
        }
        for (Path root : roots) {
            if (root == null || !Files.isDirectory(root)) {
                continue;
            }
            try (Stream<Path> walk = Files.walk(root, 6)) {
                List<Path> useFiles = walk
                        .filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().endsWith(".use"))
                        .limit(500)
                        .toList();
                for (Path p : useFiles) {
                    Location l = classLocationIn(p, className);
                    if (l != null) {
                        return l;
                    }
                }
            } catch (Exception e) {
                // unreadable root: skip
            }
        }
        return null;
    }

    private static Location classLocationIn(Path useFile, String className) {
        try {
            String text = Files.readString(useFile);
            ModelIndex idx = ModelIndex.of(text, null);
            if (!idx.isGood()) {
                return null;
            }
            for (ModelIndex.Cls c : idx.classes()) {
                if (c.name().text().equals(className)) {
                    PositionMapper pm = new PositionMapper(text);
                    return loc(useFile.toUri().toString(), nameRange(c.name(), pm));
                }
            }
            for (ModelIndex.Enum en : idx.enums()) {
                if (en.name().text().equals(className)) {
                    PositionMapper pm = new PositionMapper(text);
                    return loc(useFile.toUri().toString(), nameRange(en.name(), pm));
                }
            }
        } catch (Exception e) {
            // unreadable / unparseable: skip
        }
        return null;
    }

    // ---- helpers -------------------------------------------------------------

    private static Location loc(String uri, Range range) {
        Location l = new Location();
        l.setUri(uri);
        l.setRange(range);
        return l;
    }

    private static Range nameRange(ModelIndex.Name n, PositionMapper pm) {
        Position start = new Position(n.line() - 1, n.col());
        Position end = new Position(n.line() - 1, n.endCol());
        return new Range(start, end);
    }
}
