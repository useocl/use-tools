package dev.usemcp.host;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.tzi.use.uml.mm.MAttribute;
import org.tzi.use.uml.mm.MClass;
import org.tzi.use.uml.mm.MOperation;

/**
 * The generalization keys {@link UseHost#describeModel} adds to each class entry:
 * {@code parents} (direct, names), {@code abstract}, {@code subclasses} (direct,
 * names), {@code inherited_attributes} and {@code inherited_operations}. The
 * existing keys of the entry are not touched (note that its {@code attributes} and
 * {@code operations} already include inherited members, as USE's
 * {@code allAttributes()} does; the inherited_* lists say which of them are and
 * where they are defined).
 *
 * <p>Order: parents and subclasses are sorted by name (USE keeps them in a set, so
 * the declaration order is not available from the compiled model); inherited
 * members keep USE's {@code allAttributes()}/{@code allOperations()} order.
 */
final class ClassHierarchyInfo {

    private ClassHierarchyInfo() {
    }

    /** Append the hierarchy keys for {@code c} to its describe entry {@code cm}. */
    static void addTo(Map<String, Object> cm, MClass c) {
        cm.put("parents", names(c.parents()));
        cm.put("abstract", c.isAbstract());
        cm.put("subclasses", names(c.children()));

        List<Map<String, Object>> attrs = new ArrayList<>();
        for (MAttribute a : c.allAttributes()) {
            if (a.owner() != null && a.owner() != c) {
                Map<String, Object> am = new LinkedHashMap<>();
                am.put("name", a.name());
                am.put("type", a.type().shortName());
                am.put("defined_in", a.owner().name());
                attrs.add(am);
            }
        }
        cm.put("inherited_attributes", attrs);

        List<Map<String, Object>> ops = new ArrayList<>();
        for (MOperation op : c.allOperations()) {
            if (op.cls() != null && op.cls() != c && !overridden(op, c)) {
                Map<String, Object> om = new LinkedHashMap<>();
                om.put("name", op.name());
                om.put("signature", op.signature());
                om.put("defined_in", op.cls().name());
                ops.add(om);
            }
        }
        cm.put("inherited_operations", ops);
    }

    /**
     * True when {@code c.allOperations()} also holds an operation with the same
     * signature declared in a subclass of {@code op}'s class (an override): USE's
     * list keeps both, but only the nearest one is in effect.
     */
    private static boolean overridden(MOperation op, MClass c) {
        for (MOperation o : c.allOperations()) {
            if (o != op && o.cls() != null && o.signature().equals(op.signature())
                    && o.cls().allParents().contains(op.cls())) {
                return true;
            }
        }
        return false;
    }

    private static List<String> names(Set<? extends MClass> classes) {
        List<String> out = new ArrayList<>();
        for (MClass k : classes) {
            out.add(k.name());
        }
        out.sort(null);
        return out;
    }
}
