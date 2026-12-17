package dev.usemcp.host;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * A tiny standalone smoke test proving the shaded jar runs USE in-process
 * without {@code use-gui.jar}. It loads the model given as the first argument,
 * runs {@code !new Item('a')}, and prints the {@link UseHost#check(boolean)}
 * result as JSON to {@code stdout}, then exits 0.
 *
 * <p>Usage: {@code java -cp use-mcp-java.jar dev.usemcp.host.HostSmoke <model.use>}
 *
 * <p>This is the only place in the host library that writes to {@code stdout};
 * it exists specifically for the acceptance command and is not used by the MCP
 * server. JSON is produced by a tiny self-contained writer so the smoke test
 * has no dependency beyond the host library and USE core.
 */
public final class HostSmoke {

    private HostSmoke() {
    }

    public static void main(String[] args) {
        if (args.length < 1) {
            System.err.println("usage: HostSmoke <model.use>");
            System.exit(2);
            return;
        }
        try (UseHost host = new UseHost()) {
            host.loadModel(Path.of(args[0]));
            host.runSoil("!new Item('a')", false);
            Map<String, Object> check = host.check(false);
            StringBuilder sb = new StringBuilder();
            writeJson(check, sb);
            System.out.println(sb);
        }
        System.exit(0);
    }

    // ---- minimal JSON writer --------------------------------------------------

    @SuppressWarnings("unchecked")
    private static void writeJson(Object value, StringBuilder sb) {
        if (value == null) {
            sb.append("null");
        } else if (value instanceof Map<?, ?> map) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : ((Map<String, Object>) map).entrySet()) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                writeString(String.valueOf(e.getKey()), sb);
                sb.append(':');
                writeJson(e.getValue(), sb);
            }
            sb.append('}');
        } else if (value instanceof List<?> list) {
            sb.append('[');
            boolean first = true;
            for (Object o : list) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                writeJson(o, sb);
            }
            sb.append(']');
        } else if (value instanceof Number || value instanceof Boolean) {
            sb.append(value);
        } else {
            writeString(String.valueOf(value), sb);
        }
    }

    private static void writeString(String s, StringBuilder sb) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }
}
