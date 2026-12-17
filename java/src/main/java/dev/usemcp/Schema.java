package dev.usemcp;

import io.modelcontextprotocol.spec.McpSchema;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Small fluent builder for a tool's {@link McpSchema.Tool}: builds a JSON-schema
 * object with {@code type:"object"}, ordered {@code properties}, optional
 * {@code required}, and {@code additionalProperties:false}. Property order is the
 * declaration order (user-visible in {@code tools/list}).
 */
final class Schema {

    private final String name;
    private final String description;
    private final Map<String, Object> properties = new LinkedHashMap<>();
    private List<String> required;

    private Schema(String name, String description) {
        this.name = name;
        this.description = description;
    }

    static Schema named(String name, String description) {
        return new Schema(name, description);
    }

    Schema string(String n, String d) {
        return put(n, typed("string", d));
    }

    Schema bool(String n, String d) {
        return put(n, typed("boolean", d));
    }

    Schema enumString(String n, String d, String... values) {
        Map<String, Object> p = typed("string", d);
        p.put("enum", List.of(values));
        return put(n, p);
    }

    Schema array(String n, String d, String itemType) {
        Map<String, Object> p = typed("array", d);
        p.put("items", typed(itemType, null));
        return put(n, p);
    }

    Schema required(String... names) {
        this.required = new ArrayList<>(List.of(names));
        return this;
    }

    McpSchema.Tool build() {
        if (required != null) {
            for (String r : required) {
                if (!properties.containsKey(r)) {
                    throw new IllegalStateException(name + ": required argument '" + r + "' is not declared");
                }
            }
        }
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        if (required != null) {
            schema.put("required", required);
        }
        schema.put("additionalProperties", false);
        return McpSchema.Tool.builder(name, schema).description(description).build();
    }

    private Schema put(String n, Map<String, Object> schema) {
        if (properties.putIfAbsent(n, schema) != null) {
            throw new IllegalStateException("duplicate property: " + n);
        }
        return this;
    }

    private static Map<String, Object> typed(String type, String description) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("type", type);
        if (description != null) {
            p.put("description", description);
        }
        return p;
    }
}
