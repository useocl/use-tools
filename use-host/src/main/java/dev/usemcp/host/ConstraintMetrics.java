package dev.usemcp.host;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

import org.tzi.use.parser.use.USECompiler;
import org.tzi.use.uml.mm.MClass;
import org.tzi.use.uml.mm.MClassInvariant;
import org.tzi.use.uml.mm.MModel;
import org.tzi.use.uml.mm.MOperation;
import org.tzi.use.uml.mm.MPrePostCondition;
import org.tzi.use.uml.mm.ModelFactory;
import org.tzi.use.uml.ocl.expr.Expression;

/**
 * Structural complexity metrics for a compiled USE model, computed by walking
 * the compiled OCL {@link Expression} tree &mdash; <b>never</b> by regular
 * expressions on the source text (which cannot see true nesting and miscounts
 * matches inside string literals and comments; see {@code spike-lsp/FINDINGS.md}
 * section 5).
 *
 * <p>For each class invariant and each operation pre/postcondition this records
 * the number of {@code select}, {@code collect}, {@code forAll} and
 * {@code exists} collection operations and the maximum query nesting
 * ({@code maxNesting}): the deepest chain of those four operations nested inside
 * one another. A flat constraint with no collection operation has
 * {@code maxNesting = 0}; one {@code select} gives {@code 1}; a {@code forAll}
 * whose body contains an {@code exists} gives {@code 2}.
 *
 * <p>This class has no LSP dependency so both the MCP server and the LSP can
 * reuse it.
 */
public final class ConstraintMetrics {

    /** Metrics for a single named constraint (invariant or pre/postcondition). */
    public record Entry(
            String name,
            int select,
            int collect,
            int forAll,
            int exists,
            int maxNesting) {
    }

    /** File-level totals across every constraint in the model. */
    public record Totals(
            int select,
            int collect,
            int forAll,
            int exists,
            int maxNesting) {
    }

    private final List<Entry> entries;
    private final Totals totals;

    private ConstraintMetrics(List<Entry> entries, Totals totals) {
        this.entries = entries;
        this.totals = totals;
    }

    /** The per-constraint metrics, in model order (invariants then pre/post). */
    public List<Entry> entries() {
        return entries;
    }

    /** The file-level totals (per-kind sums; {@code maxNesting} is the maximum). */
    public Totals totals() {
        return totals;
    }

    /**
     * Compile {@code modelText} and compute metrics for every invariant and
     * pre/postcondition. Returns {@code null} when the model does not compile
     * (callers that need diagnostics should use
     * {@link UseHost#validateModel(String, String)}).
     *
     * @param modelText the model source
     * @return the metrics, or {@code null} if the model did not compile
     */
    public static ConstraintMetrics of(String modelText) {
        if (modelText == null) {
            throw new HostException(HostException.VALUE_ERROR, "model text is null");
        }
        StringWriter err = new StringWriter();
        MModel model;
        try {
            model = USECompiler.compileSpecification(
                    modelText, "<metrics>", new PrintWriter(err), new ModelFactory());
        } catch (Exception e) {
            return null;
        }
        if (model == null) {
            return null;
        }

        List<Entry> entries = new ArrayList<>();
        for (MClassInvariant inv : model.classInvariants()) {
            entries.add(measure(inv.qualifiedName(), inv.bodyExpression()));
        }
        for (MClass c : model.classes()) {
            for (MOperation op : c.operations()) {
                for (MPrePostCondition pre : op.preConditions()) {
                    entries.add(measure(qualify(c, op, "pre", pre), pre.expression()));
                }
                for (MPrePostCondition post : op.postConditions()) {
                    entries.add(measure(qualify(c, op, "post", post), post.expression()));
                }
            }
        }

        int tSel = 0;
        int tCol = 0;
        int tFor = 0;
        int tExi = 0;
        int tNest = 0;
        for (Entry e : entries) {
            tSel += e.select();
            tCol += e.collect();
            tFor += e.forAll();
            tExi += e.exists();
            tNest = Math.max(tNest, e.maxNesting());
        }
        return new ConstraintMetrics(entries,
                new Totals(tSel, tCol, tFor, tExi, tNest));
    }

    private static String qualify(MClass c, MOperation op, String kind, MPrePostCondition cond) {
        return c.name() + "::" + op.name() + " " + kind + " " + cond.name();
    }

    /** Walk one expression tree and tally the four collection ops + max nesting. */
    private static Entry measure(String name, Expression body) {
        int[] counts = new int[4]; // select, collect, forAll, exists
        int[] maxNest = {0};
        if (body != null) {
            countOps(body, 0, counts, maxNest);
        }
        return new Entry(name, counts[0], counts[1], counts[2], counts[3], maxNest[0]);
    }

    /**
     * Recursive tally. A node is a <em>query</em> node when its runtime class
     * simple-name is one of {@code ExpSelect}, {@code ExpCollect} /
     * {@code ExpCollectNested}, {@code ExpForAll} or {@code ExpExists}; each such
     * node increments its per-kind count and deepens the nesting by one for its
     * children. {@code maxNesting} is the greatest depth reached.
     */
    private static void countOps(Expression node, int nesting, int[] counts, int[] maxNest) {
        String simple = node.getClass().getSimpleName();
        boolean isQuery = false;
        switch (simple) {
            case "ExpSelect" -> { counts[0]++; isQuery = true; }
            case "ExpCollect", "ExpCollectNested" -> { counts[1]++; isQuery = true; }
            case "ExpForAll" -> { counts[2]++; isQuery = true; }
            case "ExpExists" -> { counts[3]++; isQuery = true; }
            default -> { }
        }
        int childNesting = isQuery ? nesting + 1 : nesting;
        if (isQuery) {
            maxNest[0] = Math.max(maxNest[0], childNesting);
        }
        for (Expression child : exprChildren(node)) {
            countOps(child, childNesting, counts, maxNest);
        }
    }

    /**
     * All {@link Expression} children of a node, discovered reflectively over
     * declared fields (single expressions, arrays and lists) across the class
     * hierarchy. The OCL metamodel offers no uniform child accessor, so this
     * mirrors the approach proven in the L-S1 spike.
     */
    private static List<Expression> exprChildren(Expression node) {
        List<Expression> out = new ArrayList<>();
        for (Class<?> k = node.getClass(); k != null && k != Object.class; k = k.getSuperclass()) {
            for (Field f : k.getDeclaredFields()) {
                Object v;
                try {
                    f.setAccessible(true);
                    v = f.get(node);
                } catch (RuntimeException | ReflectiveOperationException ignore) {
                    continue;
                }
                if (v instanceof Expression e) {
                    out.add(e);
                } else if (v instanceof Expression[] arr) {
                    for (Expression e : arr) {
                        if (e != null) {
                            out.add(e);
                        }
                    }
                } else if (v instanceof List<?> list) {
                    for (Object o : list) {
                        if (o instanceof Expression e) {
                            out.add(e);
                        }
                    }
                }
            }
        }
        return out;
    }
}
