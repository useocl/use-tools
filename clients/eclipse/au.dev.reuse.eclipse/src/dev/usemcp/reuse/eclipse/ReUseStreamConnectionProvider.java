/*
 * Re-USE language client for Eclipse.
 *
 * SPDX-License-Identifier: Apache-2.0
 */
package dev.usemcp.reuse.eclipse;

import java.util.ArrayList;
import java.util.List;

import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.IPath;
import org.eclipse.lsp4e.server.ProcessStreamConnectionProvider;
import org.eclipse.ui.preferences.ScopedPreferenceStore;
import org.eclipse.core.runtime.preferences.InstanceScope;

/**
 * Starts the USE language server ({@code re-use lsp}) for LSP4E.
 *
 * <p>The launch command is resolved by {@link LauncherResolver} from, in order:
 * the {@code re-use.server.command} setting (a system property, else a
 * {@link ScopedPreferenceStore} entry under this plug-in's node), then
 * {@code $RE_USE_HOME/bin/re-use}, then the bare {@code re-use} on the
 * {@code PATH}. The arguments come from {@code re-use.server.args} (default
 * {@code ["lsp"]}). No path into a sibling checkout is hard-coded.
 *
 * <p>A preference <em>page</em> is out of scope (see the README): the single
 * setting is written as a documented system property and read here as a plain
 * preference-store value; there is no UI to edit it.
 */
public class ReUseStreamConnectionProvider extends ProcessStreamConnectionProvider {

    /** The preference node for this plug-in. */
    public static final String PREFERENCE_NODE = "dev.usemcp.reuse.eclipse";

    public ReUseStreamConnectionProvider() {
        String commandSetting = readCommandSetting();
        List<String> argsSetting = readArgsSetting();
        String reUseHome = System.getenv("RE_USE_HOME");

        LauncherResolver.Resolved resolved =
                LauncherResolver.resolve(commandSetting, argsSetting, reUseHome);

        setCommands(resolved.commandLine());

        String root = workspaceRoot();
        if (root != null) {
            setWorkingDirectory(root);
        }
    }

    /**
     * The {@code re-use.server.command} setting: the system property wins, else
     * the preference store value. A blank value is treated as unset by
     * {@link LauncherResolver}.
     */
    private static String readCommandSetting() {
        String property = System.getProperty(LauncherResolver.COMMAND_SETTING);
        if (property != null && !property.trim().isEmpty()) {
            return property;
        }
        try {
            ScopedPreferenceStore store =
                    new ScopedPreferenceStore(InstanceScope.INSTANCE, PREFERENCE_NODE);
            return store.getString(LauncherResolver.COMMAND_SETTING);
        } catch (Exception e) {
            // No preference service available (e.g. outside a running
            // workbench): fall back to the other resolution rules.
            return null;
        }
    }

    /**
     * The {@code re-use.server.args} setting as a list, or {@code null} to use
     * the default. Only the system property is consulted; it is split on
     * whitespace. An empty value yields the default {@code ["lsp"]}.
     */
    private static List<String> readArgsSetting() {
        String property = System.getProperty(LauncherResolver.ARGS_SETTING);
        if (property == null || property.trim().isEmpty()) {
            return null;
        }
        List<String> args = new ArrayList<>();
        for (String part : property.trim().split("\\s+")) {
            if (!part.isEmpty()) {
                args.add(part);
            }
        }
        return args.isEmpty() ? null : args;
    }

    /** The workspace root path, when a workspace is available. */
    private static String workspaceRoot() {
        try {
            IPath location = ResourcesPlugin.getWorkspace().getRoot().getLocation();
            return location == null ? null : location.toOSString();
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    public String toString() {
        return "USE language server: " + super.toString();
    }
}
