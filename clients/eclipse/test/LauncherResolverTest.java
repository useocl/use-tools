/*
 * JUnit-free test for LauncherResolver.
 *
 * Compiled and run with plain `java` (no test framework): a `main` that
 * asserts each rule and exits non-zero on the first failure. See
 * clients/eclipse/check.sh.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

import java.util.Arrays;
import java.util.List;

import dev.usemcp.reuse.eclipse.LauncherResolver;

public class LauncherResolverTest {

    private static int failures = 0;

    public static void main(String[] args) {
        // 1. An explicit setting wins over everything else.
        LauncherResolver.Resolved r = LauncherResolver.resolve(
                "/opt/re-use/bin/re-use", null, "/home/user/reuse");
        check("setting wins", "/opt/re-use/bin/re-use", r.command());
        check("setting: default args", Arrays.asList("lsp"), r.arguments());

        // 2. No setting, but RE_USE_HOME is set: use $RE_USE_HOME/bin/re-use.
        r = LauncherResolver.resolve(null, null, "/home/user/reuse");
        check("RE_USE_HOME fallback", "/home/user/reuse/bin/re-use", r.command());

        // A trailing slash on RE_USE_HOME must not double the separator.
        r = LauncherResolver.resolve(null, null, "/home/user/reuse/");
        check("RE_USE_HOME trailing slash", "/home/user/reuse/bin/re-use", r.command());

        // 3. Neither setting nor RE_USE_HOME: the bare command on the PATH.
        r = LauncherResolver.resolve(null, null, null);
        check("PATH default command", "re-use", r.command());

        // 4. An empty or blank setting is treated as unset.
        r = LauncherResolver.resolve("", null, "/home/user/reuse");
        check("empty setting is unset", "/home/user/reuse/bin/re-use", r.command());
        r = LauncherResolver.resolve("   ", null, null);
        check("blank setting is unset", "re-use", r.command());
        // A blank RE_USE_HOME is also unset.
        r = LauncherResolver.resolve(null, null, "   ");
        check("blank RE_USE_HOME is unset", "re-use", r.command());

        // 5. Arguments are preserved unchanged, and the default is ["lsp"].
        r = LauncherResolver.resolve(null, Arrays.asList("lsp", "--verbose"), null);
        check("arguments preserved", Arrays.asList("lsp", "--verbose"), r.arguments());
        r = LauncherResolver.resolve(null, Arrays.asList(), null);
        check("empty args -> default", Arrays.asList("lsp"), r.arguments());
        r = LauncherResolver.resolve(null, null, null);
        check("null args -> default", Arrays.asList("lsp"), r.arguments());

        // commandLine() is command + arguments.
        r = LauncherResolver.resolve("re-use", Arrays.asList("lsp"), null);
        check("commandLine", Arrays.asList("re-use", "lsp"), r.commandLine());

        // 6. No path into a sibling directory: the resolved command never
        //    contains a ".." segment, for any of the resolution paths.
        for (String[] inputs : new String[][] {
                {"/opt/re-use/bin/re-use", "/home/user/reuse"},
                {null, "/home/user/reuse"},
                {null, null},
                {"", "/home/user/reuse"},
        }) {
            LauncherResolver.Resolved rr =
                    LauncherResolver.resolve(inputs[0], null, inputs[1]);
            for (String part : rr.commandLine()) {
                if (part.contains("..")) {
                    fail("no ../ in resolved command", "no \"..\"", part);
                }
            }
        }
        say("no ../ in resolved command: PASS");

        if (failures > 0) {
            System.err.println(failures + " assertion(s) failed");
            System.exit(1);
        }
        System.out.println("LauncherResolverTest: all assertions passed");
    }

    private static void check(String name, String expected, String actual) {
        if (!expected.equals(actual)) {
            fail(name, expected, actual);
        } else {
            say(name + ": PASS");
        }
    }

    private static void check(String name, List<String> expected, List<String> actual) {
        if (!expected.equals(actual)) {
            fail(name, String.valueOf(expected), String.valueOf(actual));
        } else {
            say(name + ": PASS");
        }
    }

    private static void fail(String name, String expected, String actual) {
        failures++;
        System.err.println("FAIL " + name + ": expected [" + expected
                + "] but was [" + actual + "]");
    }

    private static void say(String message) {
        System.out.println(message);
    }
}
