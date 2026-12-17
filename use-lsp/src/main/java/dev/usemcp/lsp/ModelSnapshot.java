package dev.usemcp.lsp;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.tzi.use.parser.use.USECompiler;
import org.tzi.use.uml.mm.MAssociation;
import org.tzi.use.uml.mm.MAssociationEnd;
import org.tzi.use.uml.mm.MAttribute;
import org.tzi.use.uml.mm.MClass;
import org.tzi.use.uml.mm.MClassInvariant;
import org.tzi.use.uml.mm.MModel;
import org.tzi.use.uml.mm.MOperation;
import org.tzi.use.uml.mm.ModelFactory;

/**
 * A read-only view of the <b>last good</b> compiled {@code .use} model, computed
 * from a document's text and kept across later edits that break compilation
 * (task L4). Completion and code actions key off this snapshot because no USE
 * parser recovers from a syntax error (there is no partial tree; see
 * {@code spike-lsp/FINDINGS.md} section 6), so the only reliable source of
 * class/attribute/operation/role/enum/state names is the most recent model that
 * compiled.
 *
 * <p>The class exposes two kinds of thing:
 * <ul>
 *   <li>a per-URI <b>cache</b> of the last good snapshot, updated by
 *       {@link #updateFromModelText(String, String)} whenever a {@code .use}
 *       document is analysed, and read by {@link #forModelUri(String)}; and</li>
 *   <li>a static {@link #compile(String)} that turns model text into a snapshot
 *       (returning {@code null} when it does not compile), used both by the
 *       cache and directly by the {@code .soil} path once it has resolved and
 *       read the attached model file.</li>
 * </ul>
 *
 * <p>No I/O happens here except the explicit, bounded read of an attached model
 * file in {@link #forSoil(String, String, List, int)}, which refuses paths
 * outside the workspace roots and files over {@code maxBytes}. Nothing is ever
 * executed.
 */
final class ModelSnapshot {

    /** A class and its completable members. */
    record ClassInfo(
            String name,
            List<Member> attributes,
            List<Member> operations,
            List<Member> roles) {
    }

    /** One completable member of a class (an attribute, operation or role). */
    record Member(String name, String detail, Kind kind) {
        enum Kind { ATTRIBUTE, OPERATION, ROLE }
    }

    /** An enumeration and its literals. */
    record EnumInfo(String name, List<String> literals) {
    }

    /** An invariant: its simple name, context class, and body text. */
    record Invariant(String name, String contextClass, String bodyText) {
    }

    private final String modelName;
    private final Map<String, ClassInfo> classes;
    private final List<EnumInfo> enums;
    private final List<Invariant> invariants;
    /** State names per class name (protocol state machines). */
    private final Map<String, List<String>> statesByClass;

    private ModelSnapshot(String modelName, Map<String, ClassInfo> classes,
            List<EnumInfo> enums, List<Invariant> invariants,
            Map<String, List<String>> statesByClass) {
        this.modelName = modelName;
        this.classes = classes;
        this.enums = enums;
        this.invariants = invariants;
        this.statesByClass = statesByClass;
    }

    String modelName() {
        return modelName;
    }

    /** All class names, in model order. */
    List<String> classNames() {
        return new ArrayList<>(classes.keySet());
    }

    /** The class info for a name, or {@code null} if unknown. */
    ClassInfo classInfo(String name) {
        return name == null ? null : classes.get(name);
    }

    boolean hasClass(String name) {
        return name != null && classes.containsKey(name);
    }

    List<EnumInfo> enums() {
        return enums;
    }

    /** All enumeration literals across every enumeration in the model. */
    List<String> allEnumLiterals() {
        List<String> out = new ArrayList<>();
        for (EnumInfo e : enums) {
            out.addAll(e.literals());
        }
        return out;
    }

    List<Invariant> invariants() {
        return invariants;
    }

    /** The state names of a class's protocol state machines (empty if none). */
    List<String> statesOf(String className) {
        List<String> s = statesByClass.get(className);
        return s == null ? List.of() : s;
    }

    // ---- per-URI last-good cache --------------------------------------------

    /**
     * A tiny holder for the per-URI last-good snapshot cache. One instance lives
     * in {@link UseTextDocumentService} and is shared by the completion and code
     * action providers.
     */
    static final class Cache {
        private final Map<String, ModelSnapshot> byUri =
                new java.util.concurrent.ConcurrentHashMap<>();

        /** Recompile {@code .use} text; keep the previous snapshot if it no longer compiles. */
        void updateFromModelText(String modelUri, String modelText) {
            ModelSnapshot s = compile(modelText);
            if (s != null) {
                byUri.put(modelUri, s);
            }
            // If it does not compile, keep the last good one (the whole point).
        }

        /** The last good snapshot for a {@code .use} URI, or {@code null}. */
        ModelSnapshot forModelUri(String modelUri) {
            return modelUri == null ? null : byUri.get(modelUri);
        }

        void drop(String uri) {
            if (uri != null) {
                byUri.remove(uri);
            }
        }
    }

    /** First-line attachment header, same shape as the live runner's. */
    private static final Pattern MODEL_HEADER =
            Pattern.compile("^\\s*--\\s*use-model:\\s*(.+?)\\s*$");

    /**
     * Resolve, read and compile the model a {@code .soil} script is attached to,
     * and return its snapshot (or {@code null}). Attachment follows the L3 rule:
     * a first-line {@code -- use-model:} header resolved against the script's
     * directory, else the single {@code *.use} in that directory. The resolved
     * path must lie within {@code roots} (or, with no roots, within the script's
     * own directory), and the file must be at most {@code maxBytes} bytes.
     *
     * <p>The returned snapshot is always a fresh compile from disk; the
     * {@code .soil} path does not use the last-good cache (a {@code .soil}
     * document has no model text of its own to recompile).
     */
    static ModelSnapshot forSoil(String soilUri, String scriptText, List<Path> roots, long maxBytes) {
        Path model = resolveAttachedModel(soilUri, scriptText, roots);
        if (model == null) {
            return null;
        }
        try {
            if (Files.size(model) > maxBytes) {
                return null;
            }
            String text = new String(Files.readAllBytes(model), StandardCharsets.UTF_8);
            return compile(text);
        } catch (Exception e) {
            return null;
        }
    }

    /** The model file a script attaches to, within the roots, or {@code null}. */
    static Path resolveAttachedModel(String soilUri, String scriptText, List<Path> roots) {
        Path script = uriToPath(soilUri);
        if (script == null) {
            return null;
        }
        Path dir = script.getParent();
        if (dir == null) {
            return null;
        }
        Path candidate = null;
        String header = firstNonBlankLine(scriptText);
        if (header != null) {
            Matcher m = MODEL_HEADER.matcher(header);
            if (m.matches()) {
                candidate = dir.resolve(m.group(1)).normalize();
            }
        }
        if (candidate == null) {
            List<Path> uses = new ArrayList<>();
            try (var stream = Files.list(dir)) {
                stream.filter(p -> p.getFileName().toString().toLowerCase().endsWith(".use"))
                        .forEach(uses::add);
            } catch (Exception e) {
                return null;
            }
            if (uses.size() == 1) {
                candidate = uses.get(0).normalize();
            }
        }
        if (candidate == null || !withinRoots(candidate, dir, roots)) {
            return null;
        }
        return candidate;
    }

    private static boolean withinRoots(Path candidate, Path scriptDir, List<Path> roots) {
        Path c = candidate.toAbsolutePath().normalize();
        if (roots == null || roots.isEmpty()) {
            return c.startsWith(scriptDir.toAbsolutePath().normalize());
        }
        for (Path root : roots) {
            if (c.startsWith(root.toAbsolutePath().normalize())) {
                return true;
            }
        }
        return false;
    }

    // ---- compilation ---------------------------------------------------------

    /**
     * Compile model text into a snapshot, or {@code null} when it does not
     * compile. Uses the same in-memory {@link USECompiler} entry as
     * {@code ConstraintMetrics} and {@code UseHost.validateModel}; never executes
     * anything.
     */
    static ModelSnapshot compile(String modelText) {
        if (modelText == null) {
            return null;
        }
        StringWriter err = new StringWriter();
        MModel model;
        try {
            model = USECompiler.compileSpecification(
                    modelText, "<snapshot>", new PrintWriter(err), new ModelFactory());
        } catch (Exception e) {
            return null;
        }
        if (model == null) {
            return null;
        }
        return fromModel(model);
    }

    /** Build a snapshot from a compiled {@link MModel}. */
    private static ModelSnapshot fromModel(MModel model) {
        Map<String, ClassInfo> classes = new LinkedHashMap<>();

        // Index navigable ends per class first (role name + target class).
        Map<String, List<Member>> rolesByClass = new LinkedHashMap<>();
        for (MAssociation a : model.associations()) {
            List<MAssociationEnd> ends = new ArrayList<>(a.associationEnds());
            for (MAssociationEnd src : ends) {
                for (MAssociationEnd tgt : ends) {
                    if (tgt == src) {
                        continue;
                    }
                    String role = tgt.nameAsRolename();
                    String targetClass = tgt.cls().name();
                    rolesByClass.computeIfAbsent(src.cls().name(), k -> new ArrayList<>())
                            .add(new Member(role, targetClass, Member.Kind.ROLE));
                }
            }
        }

        for (MClass c : model.classes()) {
            List<Member> attrs = new ArrayList<>();
            for (MAttribute a : c.allAttributes()) {
                attrs.add(new Member(a.name(), typeName(a.type()), Member.Kind.ATTRIBUTE));
            }
            List<Member> ops = new ArrayList<>();
            for (MOperation op : c.allOperations()) {
                ops.add(new Member(op.name(), op.signature(), Member.Kind.OPERATION));
            }
            List<Member> roles = rolesByClass.getOrDefault(c.name(), List.of());
            classes.put(c.name(), new ClassInfo(c.name(), attrs, ops, roles));
        }

        List<EnumInfo> enums = enumsOf(model);

        List<Invariant> invariants = new ArrayList<>();
        for (MClassInvariant inv : model.classInvariants()) {
            String ctx = inv.cls() == null ? null : inv.cls().name();
            invariants.add(new Invariant(
                    simpleName(inv.qualifiedName()), ctx, String.valueOf(inv.bodyExpression())));
        }

        Map<String, List<String>> statesByClass = new LinkedHashMap<>();
        for (MClass c : model.classes()) {
            List<String> states = statesOf(c);
            if (!states.isEmpty()) {
                statesByClass.put(c.name(), states);
            }
        }

        return new ModelSnapshot(model.name(), classes, enums, invariants, statesByClass);
    }

    /**
     * Enumerations of a model, resolved reflectively because the accessor name
     * differs across USE releases ({@code enumTypes}/{@code getEnumType} etc.);
     * mirrors the release-tolerant reflection the host uses for state machines.
     * Each {@code EnumType} exposes its name and literal names.
     */
    @SuppressWarnings("unchecked")
    private static List<EnumInfo> enumsOf(MModel model) {
        List<EnumInfo> out = new ArrayList<>();
        Collection<?> types = invokeCollection(model, "enumTypes");
        if (types == null) {
            return out;
        }
        for (Object t : types) {
            String name = reflectString(t, "name");
            if (name == null) {
                continue;
            }
            List<String> literals = new ArrayList<>();
            Collection<?> lits = invokeCollection(t, "literals", "getLiterals");
            if (lits != null) {
                for (Object l : lits) {
                    literals.add(String.valueOf(l));
                }
            }
            out.add(new EnumInfo(name, literals));
        }
        return out;
    }

    /** Protocol state-machine state names of a class (release-tolerant, like the host). */
    @SuppressWarnings("unchecked")
    private static List<String> statesOf(MClass c) {
        List<String> out = new ArrayList<>();
        Collection<?> machines = null;
        for (String m : new String[]{"getStateMachines",
                "getAllOwnedProtocolStateMachines", "getOwnedProtocolStateMachines"}) {
            machines = invokeCollection(c, m);
            if (machines != null && !machines.isEmpty()) {
                break;
            }
        }
        if (machines == null) {
            return out;
        }
        for (Object sm : machines) {
            Object region = reflectInvoke(sm, "getDefaultRegion");
            if (region == null) {
                continue;
            }
            Collection<?> verts = invokeCollection(region, "getSubvertices");
            if (verts == null) {
                continue;
            }
            for (Object v : verts) {
                String n = reflectString(v, "name");
                if (n != null && !n.isBlank()) {
                    out.add(n);
                }
            }
        }
        return out;
    }

    // ---- reflection helpers --------------------------------------------------

    private static Collection<?> invokeCollection(Object target, String... methods) {
        for (String m : methods) {
            Object r = reflectInvoke(target, m);
            if (r instanceof Collection<?> col) {
                return col;
            }
        }
        return null;
    }

    private static Object reflectInvoke(Object target, String method) {
        if (target == null) {
            return null;
        }
        try {
            var mth = target.getClass().getMethod(method);
            mth.setAccessible(true);
            return mth.invoke(target);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    private static String reflectString(Object target, String method) {
        Object r = reflectInvoke(target, method);
        return r == null ? null : String.valueOf(r);
    }

    // ---- small helpers -------------------------------------------------------

    private static String typeName(Object type) {
        if (type == null) {
            return "";
        }
        // Prefer the short name USE uses in describeModel; fall back to toString.
        Object r = reflectInvoke(type, "shortName");
        return r != null ? String.valueOf(r) : String.valueOf(type);
    }

    private static String simpleName(String qualified) {
        if (qualified == null) {
            return "";
        }
        int colon = qualified.lastIndexOf("::");
        return colon >= 0 ? qualified.substring(colon + 2) : qualified;
    }

    private static String firstNonBlankLine(String text) {
        if (text == null) {
            return null;
        }
        for (String l : text.split("\r\n|\r|\n", -1)) {
            if (!l.isBlank()) {
                return l;
            }
        }
        return null;
    }

    private static Path uriToPath(String uri) {
        try {
            if (uri == null) {
                return null;
            }
            if (uri.startsWith("file:")) {
                return Paths.get(java.net.URI.create(uri));
            }
            return Paths.get(uri);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
