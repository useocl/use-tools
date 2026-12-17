package dev.usemcp.host;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

/**
 * Task N1: the generalization keys of {@link UseHost#describeModel}. Fixtures are
 * the LSP module's {@code n1/} models, loaded by real USE.
 */
class UseHostHierarchyTest {

    private static final Path HIERARCHY =
            Path.of("..", "use-lsp", "src", "test", "resources", "n1", "hierarchy.use");
    private static final Path DIAMOND =
            Path.of("..", "use-lsp", "src", "test", "resources", "n1", "diamond.use");
    private static final Path SHOP = Path.of("..", "tests", "fixtures", "shop.use");
    private static final Path SMOKE = Path.of("..", "tests", "fixtures", "smoke.use");

    /**
     * {@code describeModel(null).get("classes")}.toString() of the build before N1
     * (the jar of the previous commit run against these two fixtures); the old keys
     * must stay identical, in order, character for character.
     */
    private static final String SHOP_BEFORE_N1 = "{Account={attributes=[{name=balance, type=Integer}, "
            + "{name=owner, type=String}], operations=[{name=deposit, signature=deposit(amount : Integer), "
            + "preconditions=[{name=positiveAmount, expr=(amount > 0)}], postconditions=[{name=balanceIncreased, "
            + "expr=(self.balance = (self.balance@pre + amount))}]}, {name=withdraw, "
            + "signature=withdraw(amount : Integer), preconditions=[{name=positiveAmount, expr=(amount > 0)}, "
            + "{name=sufficientFunds, expr=(amount <= self.balance)}], postconditions=[{name=balanceReduced, "
            + "expr=(self.balance = (self.balance@pre - amount))}]}], statemachines=[]}, "
            + "Order={attributes=[{name=total, type=Integer}], operations=[], statemachines=[]}}";
    private static final String SMOKE_BEFORE_N1 =
            "{Item={attributes=[{name=n, type=Integer}], operations=[], statemachines=[]}}";

    private static final Set<String> NEW_KEYS = Set.of("parents", "abstract", "subclasses",
            "inherited_attributes", "inherited_operations");

    @SuppressWarnings("unchecked")
    private static Map<String, Object> classes(Path model) {
        UseHost host = new UseHost();
        host.loadModel(model);
        return (Map<String, Object>) host.describeModel(null).get("classes");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cls(Map<String, Object> classes, String name) {
        return (Map<String, Object>) classes.get(name);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list(Map<String, Object> cls, String key) {
        return (List<Map<String, Object>>) cls.get(key);
    }

    private static String oldKeysOnly(Map<String, Object> classes) {
        Map<String, Object> copy = new java.util.LinkedHashMap<>();
        for (var e : classes.entrySet()) {
            Map<String, Object> cm = new java.util.LinkedHashMap<>(cls(classes, e.getKey()));
            cm.keySet().removeAll(NEW_KEYS);
            copy.put(e.getKey(), cm);
        }
        return copy.toString();
    }

    @Test
    void oldKeysAreByteIdenticalForModelsWithoutInheritance() {
        Map<String, Object> shop = classes(SHOP);
        assertEquals(SHOP_BEFORE_N1, oldKeysOnly(shop));
        assertEquals(SMOKE_BEFORE_N1, oldKeysOnly(classes(SMOKE)));
        // the new keys are present and say "no inheritance"
        for (Object c : shop.values()) {
            @SuppressWarnings("unchecked")
            Map<String, Object> cm = (Map<String, Object>) c;
            assertEquals(List.of(), cm.get("parents"));
            assertEquals(List.of(), cm.get("subclasses"));
            assertEquals(false, cm.get("abstract"));
            assertEquals(List.of(), cm.get("inherited_attributes"));
            assertEquals(List.of(), cm.get("inherited_operations"));
        }
        // new keys come after the old ones, so the old prefix keeps its order
        assertEquals(List.of("attributes", "operations", "statemachines", "parents", "abstract",
                "subclasses", "inherited_attributes", "inherited_operations"),
                List.copyOf(cls(shop, "Account").keySet()));
    }

    @Test
    void hierarchyModelReportsParentsAbstractSubclassesAndInheritedMembers() {
        // Expected, written from the fixture before running:
        //   Animal: abstract, no parents, subclasses Bird, Mammal (sorted), nothing inherited
        //   Mammal < Animal: inherits name and describe() from Animal
        //   Dog < Mammal: inherits legs (Mammal), name (Animal), describe() (Animal)
        Map<String, Object> cs = classes(HIERARCHY);
        Map<String, Object> animal = cls(cs, "Animal");
        assertEquals(true, animal.get("abstract"));
        assertEquals(List.of(), animal.get("parents"));
        assertEquals(List.of("Bird", "Mammal"), animal.get("subclasses"));
        assertEquals(List.of(), animal.get("inherited_attributes"));

        Map<String, Object> mammal = cls(cs, "Mammal");
        assertEquals(false, mammal.get("abstract"));
        assertEquals(List.of("Animal"), mammal.get("parents"));
        assertEquals(List.of("Cat", "Dog"), mammal.get("subclasses"));

        Map<String, Object> dog = cls(cs, "Dog");
        assertEquals(List.of("Mammal"), dog.get("parents"));
        assertEquals(List.of(), dog.get("subclasses"));
        Map<String, String> attrs = new java.util.TreeMap<>();
        for (Map<String, Object> a : list(dog, "inherited_attributes")) {
            attrs.put((String) a.get("name"), a.get("type") + "@" + a.get("defined_in"));
        }
        assertEquals(Map.of("legs", "Integer@Mammal", "name", "String@Animal"), attrs);
        List<Map<String, Object>> ops = list(dog, "inherited_operations");
        assertEquals(1, ops.size());
        assertEquals("describe", ops.get(0).get("name"));
        assertEquals("describe() : String", ops.get(0).get("signature"));
        assertEquals("Animal", ops.get(0).get("defined_in"));
        // own members are not inherited; the old 'attributes' key still lists all of them
        assertFalse(attrs.containsKey("tricks"));
        assertTrue(list(dog, "attributes").stream().anyMatch(a -> a.get("name").equals("tricks")));
        assertTrue(list(dog, "attributes").stream().anyMatch(a -> a.get("name").equals("name")));
    }

    @Test
    void diamondHasTwoParentsAndTheBaseAttributeOnce() {
        Map<String, Object> cs = classes(DIAMOND);
        Map<String, Object> bottom = cls(cs, "Bottom");
        assertEquals(List.of("Left", "Right"), bottom.get("parents"));
        assertEquals(List.of("Left", "Right"), cls(cs, "Base").get("subclasses"));
        Map<String, String> where = new java.util.TreeMap<>();
        for (Map<String, Object> a : list(bottom, "inherited_attributes")) {
            assertEquals(null, where.put((String) a.get("name"), (String) a.get("defined_in")),
                    "listed once: " + a);
        }
        assertEquals(Map.of("id", "Base", "l", "Left", "r", "Right"), where);
        assertEquals("Base", list(bottom, "inherited_operations").get(0).get("defined_in"));
    }

    @Test
    void classFilterStillRestrictsAndKeepsNewKeys() {
        UseHost host = new UseHost();
        host.loadModel(HIERARCHY);
        @SuppressWarnings("unchecked")
        Map<String, Object> cs = (Map<String, Object>) host.describeModel(List.of("Dog")).get("classes");
        assertEquals(Set.of("Dog"), cs.keySet());
        assertEquals(List.of("Mammal"), cls(cs, "Dog").get("parents"));
    }
}
