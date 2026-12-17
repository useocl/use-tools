/*
 * Re-USE language client for Eclipse.
 *
 * SPDX-License-Identifier: Apache-2.0
 */
package dev.usemcp.reuse.eclipse;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Resolves how to launch the USE language server ({@code re-use lsp}).
 *
 * <p>This class is pure: it has no Eclipse, OSGi or I/O dependencies, so it can
 * be unit-tested with a plain {@code java} {@code main} (see
 * {@code clients/eclipse/test/LauncherResolverTest.java}). The Eclipse
 * {@link ReUseStreamConnectionProvider} feeds it the setting value (from a
 * system property or the preference store), the arguments setting and the
 * process environment.
 *
 * <p>Resolution order for the command (the same rule every Re-USE client uses):
 * <ol>
 *   <li>the {@code re-use.server.command} setting, when it is a non-blank
 *       string;</li>
 *   <li>{@code $RE_USE_HOME/bin/re-use}, when {@code RE_USE_HOME} is set;</li>
 *   <li>the bare command {@code re-use} (found on the {@code PATH}).</li>
 * </ol>
 * An empty or blank setting counts as unset. The arguments come from
 * {@code re-use.server.args} (default {@code ["lsp"]}) and are passed through
 * unchanged. No path into a sibling checkout is ever produced.
 */
public final class LauncherResolver {

    /** The setting id for the launch command. */
    public static final String COMMAND_SETTING = "re-use.server.command";
    /** The setting id for the launch arguments. */
    public static final String ARGS_SETTING = "re-use.server.args";

    /** The resolved launcher command plus its arguments. */
    public static final class Resolved {
        private final String command;
        private final List<String> arguments;

        Resolved(String command, List<String> arguments) {
            this.command = command;
            this.arguments = Collections.unmodifiableList(new ArrayList<>(arguments));
        }

        /** The launcher command (an absolute path or a bare {@code re-use}). */
        public String command() {
            return command;
        }

        /** The launcher arguments, e.g. {@code [lsp]}. */
        public List<String> arguments() {
            return arguments;
        }

        /** The full command line: the command followed by its arguments. */
        public List<String> commandLine() {
            List<String> line = new ArrayList<>();
            line.add(command);
            line.addAll(arguments);
            return Collections.unmodifiableList(line);
        }
    }

    private LauncherResolver() {
    }

    /**
     * Resolve the launcher command and arguments.
     *
     * @param commandSetting the {@code re-use.server.command} value, or
     *        {@code null}; blank is treated as unset
     * @param argsSetting    the {@code re-use.server.args} value, or
     *        {@code null} to use the default {@code ["lsp"]}
     * @param reUseHome      the {@code RE_USE_HOME} environment value, or
     *        {@code null}; blank is treated as unset
     * @return the resolved command and arguments
     */
    public static Resolved resolve(String commandSetting, List<String> argsSetting, String reUseHome) {
        String command;
        if (isSet(commandSetting)) {
            command = commandSetting.trim();
        } else if (isSet(reUseHome)) {
            command = joinPath(reUseHome.trim(), "bin", "re-use");
        } else {
            command = "re-use";
        }

        List<String> args;
        if (argsSetting != null && !argsSetting.isEmpty()) {
            args = new ArrayList<>(argsSetting);
        } else {
            args = new ArrayList<>(Arrays.asList("lsp"));
        }

        return new Resolved(command, args);
    }

    /** A string is "set" only when it is non-null and not all whitespace. */
    private static boolean isSet(String value) {
        return value != null && !value.trim().isEmpty();
    }

    /**
     * Join path segments with {@code /}. The launcher path is only ever built
     * from {@code RE_USE_HOME} plus the fixed {@code bin/re-use}; it never
     * reaches into a sibling checkout and never contains a {@code ..} segment.
     */
    private static String joinPath(String... parts) {
        StringBuilder sb = new StringBuilder();
        for (String part : parts) {
            String p = part;
            if (sb.length() == 0) {
                // Keep a leading slash on the first (home) segment; trim a
                // trailing one so we do not produce a double separator.
                while (p.length() > 1 && p.endsWith("/")) {
                    p = p.substring(0, p.length() - 1);
                }
                sb.append(p);
            } else {
                while (p.startsWith("/")) {
                    p = p.substring(1);
                }
                while (p.endsWith("/")) {
                    p = p.substring(0, p.length() - 1);
                }
                if (sb.charAt(sb.length() - 1) != '/') {
                    sb.append('/');
                }
                sb.append(p);
            }
        }
        return sb.toString();
    }
}
