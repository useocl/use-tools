package dev.usemcp.host;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.tzi.use.uml.mm.MClassInvariant;
import org.tzi.use.uml.mm.MClassifier;
import org.tzi.use.uml.mm.MModel;
import org.tzi.use.uml.ocl.expr.Evaluator;
import org.tzi.use.uml.ocl.expr.ExpForAll;
import org.tzi.use.uml.ocl.expr.ExpIf;
import org.tzi.use.uml.ocl.expr.ExpStdOp;
import org.tzi.use.uml.ocl.expr.Expression;
import org.tzi.use.uml.ocl.value.BooleanValue;
import org.tzi.use.uml.ocl.value.CollectionValue;
import org.tzi.use.uml.ocl.value.ObjectValue;
import org.tzi.use.uml.ocl.value.Value;
import org.tzi.use.uml.ocl.value.VarBindings;
import org.tzi.use.uml.sys.MObject;
import org.tzi.use.uml.sys.MSystemState;

/**
 * A cheap, state-based vacuity probe for class invariants (N4b), in the sense of
 * {@code skill/use-authoring/references/vacuity.md}: a rule that is true in the
 * current state only because there is nothing for it to constrain.
 *
 * <p>Each invariant is evaluated as USE evaluates it, once per instance of its
 * context class with the context variable bound, and is reported vacuous only
 * when one of these holds for <b>every</b> instance (and the invariant holds):
 * <ul>
 *   <li>its context class has no instance, so the implicit
 *       {@code allInstances()->forAll} ranges over an empty collection;</li>
 *   <li>its body is {@code coll->forAll(...)} and {@code coll} is empty;</li>
 *   <li>its body is {@code a implies b} and {@code a} is false;</li>
 *   <li>its body is {@code if g then e else true endif} and {@code g} is false.</li>
 * </ul>
 * Anything else (another shape, an existential or negated invariant, an
 * evaluation error, an undefined part) is <b>not</b> reported: the probe only
 * says "vacuous" when the state shows it, never "not shown to fail".
 */
final class Vacuity {

    private Vacuity() {
    }

    /** Qualified invariant name to the reason it is vacuous, for the vacuous ones only. */
    static Map<String, String> of(MModel model, MSystemState state) {
        Map<String, String> out = new LinkedHashMap<>();
        for (MClassInvariant inv : model.classInvariants()) {
            try {
                String reason = reason(inv, state);
                if (reason != null) {
                    out.put(inv.qualifiedName(), reason);
                }
            } catch (RuntimeException e) {
                // cannot be determined cheaply: report nothing for this invariant
            }
        }
        return out;
    }

    private static String reason(MClassInvariant inv, MSystemState state) {
        if (inv.isExistential() || inv.isNegated() || !holds(inv, state)) {
            return null;
        }
        MClassifier cls = inv.cls();
        List<MObject> instances = new ArrayList<>();
        for (MObject o : state.allObjects()) {
            if (o.cls().equals(cls) || o.cls().allParents().contains(cls)) {
                instances.add(o);
            }
        }
        if (instances.isEmpty()) {
            return "no " + cls.name() + " exists, so it ranges over an empty collection";
        }
        Expression body = inv.bodyExpression();
        String var = inv.hasVar() ? inv.var() : "self";
        if (body instanceof ExpForAll fa) {
            return all(instances, cls, var, fa.getRangeExpression(), state, Vacuity::isEmptyCollection)
                    ? "its forAll ranges over an empty collection for every " + cls.name() : null;
        }
        if (body instanceof ExpStdOp op && "implies".equals(op.opname()) && op.args().length == 2) {
            return all(instances, cls, var, op.args()[0], state, Vacuity::isFalse)
                    ? "the premise of its implies is false for every " + cls.name() : null;
        }
        if (body instanceof ExpIf ite && "true".equals(String.valueOf(ite.getElseExpression()).strip())) {
            return all(instances, cls, var, ite.getCondition(), state, Vacuity::isFalse)
                    ? "its if-guard is false for every " + cls.name() + " (else true)" : null;
        }
        return null;
    }

    private interface Test {
        boolean test(Value v);
    }

    private static boolean all(List<MObject> instances, MClassifier cls, String var, Expression part,
            MSystemState state, Test test) {
        for (MObject o : instances) {
            VarBindings vb = new VarBindings(state);
            vb.push(var, new ObjectValue(o.cls(), o));
            Value v = new Evaluator().eval(part, state, vb);
            if (v == null || v.isUndefined() || !test.test(v)) {
                return false;
            }
        }
        return true;
    }

    private static boolean holds(MClassInvariant inv, MSystemState state) {
        Value v = new Evaluator().eval(inv.expandedExpression(), state);
        return v instanceof BooleanValue bv && bv.isTrue();
    }

    private static boolean isEmptyCollection(Value v) {
        return v instanceof CollectionValue cv && cv.isEmpty();
    }

    private static boolean isFalse(Value v) {
        return v instanceof BooleanValue bv && !bv.isTrue();
    }
}
