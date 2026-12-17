# USE client for Eclipse (`re-use`, LSP4E)

An Eclipse plug-in skeleton that runs the USE language server (`re-use lsp`)
through [LSP4E](https://projects.eclipse.org/projects/technology.lsp4e) for the
`.use` and `.soil` content types. It is modelled on the FSH Eclipse plug-in but
uses Re-USE's own bundle and package names and does **not** hard-code a path to
a sibling checkout.

The bundle compiles and its descriptors are validated here (see **Checks**).
**It is not run inside Eclipse in this repository** — no Eclipse instance is
available — so the integration itself (opening a file, driving the server) is
left to be tried by a plug-in author; see **How to test by hand in Eclipse**.

## What is in the bundle

`au.dev.reuse.eclipse/` (bundle symbolic name `dev.usemcp.reuse.eclipse`):

- `META-INF/MANIFEST.MF` — `Bundle-SymbolicName dev.usemcp.reuse.eclipse`,
  `Bundle-Version 0.0.1.qualifier`, a `JavaSE-21` execution environment, and
  `Require-Bundle` for `org.eclipse.core.runtime`, `org.eclipse.lsp4e`,
  `org.eclipse.lsp4j`, `org.eclipse.ui.genericeditor`,
  `org.eclipse.core.contenttype`.
- `plugin.xml` —
  - two **content types**: `dev.usemcp.reuse.eclipse.use` (for `*.use`) and
    `dev.usemcp.reuse.eclipse.soil` (for `*.soil`), both with base type
    `org.eclipse.core.runtime.text`;
  - **editor bindings** of both content types to
    `org.eclipse.ui.genericeditor.GenericEditor`;
  - an `org.eclipse.lsp4e.languageServer` extension declaring the server
    (`id` `dev.usemcp.reuse.eclipse.languageServer`, label `USE language
    server`, class `ReUseStreamConnectionProvider`) with one
    `contentTypeMapping` per content type. (LSP4E's mapping element is called
    `contentTypeMapping`; it is the per-content-type language-server mapping.)
  - **TextMate grammar** registration for both content types via
    `org.eclipse.tm4e.registry.grammars`, reading `syntaxes/use.tmLanguage.json`
    and `syntaxes/soil.tmLanguage.json`.
- `build.properties`.
- `src/dev/usemcp/reuse/eclipse/`:
  - `LauncherResolver` — a pure helper (no Eclipse/OSGi/I-O) that resolves the
    launch command and arguments;
  - `ReUseStreamConnectionProvider` — an LSP4E
    `ProcessStreamConnectionProvider` subclass that feeds the resolver and
    starts the server.

### The grammars are reused, not copied by hand

The TextMate grammars belong to the VS Code client
(`../vscode/syntaxes/use.tmLanguage.json` and `soil.tmLanguage.json`). A PDE
`build.properties` cannot list resources that live outside the bundle root, so
they are **copied in by a script** rather than referenced across directories or
hand-duplicated. Run:

```sh
bash clients/eclipse/sync-syntaxes.sh
```

This writes `au.dev.reuse.eclipse/syntaxes/{use,soil}.tmLanguage.json`. That
directory is generated and git-ignored (`clients/eclipse/.gitignore`); run the
script before building or importing the plug-in.

## How the server command is resolved

`LauncherResolver` applies the same rule as every other Re-USE client:

1. the `re-use.server.command` setting, when it is a non-blank string;
2. `$RE_USE_HOME/bin/re-use`, when `RE_USE_HOME` is set;
3. the bare `re-use` on the `PATH`.

Arguments come from `re-use.server.args` (default `["lsp"]`) and are passed
through unchanged. An empty or blank setting counts as unset. The resolved
command never contains a `..` segment and never points into a sibling checkout.
The working directory is the workspace root when a workspace is available.

### The single setting (no preference page)

A preference **page** is out of scope. `ReUseStreamConnectionProvider` reads the
command setting from, in order, the `re-use.server.command` **system property**
(e.g. added to `eclipse.ini` as `-Dre-use.server.command=/path/to/re-use`) and
then a `ScopedPreferenceStore` value under the instance-scope node
`dev.usemcp.reuse.eclipse`. There is no UI to edit it; wiring a preference page
and a richer, validated settings schema is deferred (settings schema = task
L5b).

## Checks

`clients/eclipse/check.sh` is the only thing to run in this repository:

```sh
bash clients/eclipse/check.sh
bash clients/eclipse/check.sh --self-test
```

It needs Java 21 on the `PATH` and the Eclipse SDK jars. The SDK plug-ins
directory is taken from `ECLIPSE_PLUGINS` (default
`$ECLIPSE_HOME/plugins`); the script exits non-zero
with a message if that directory is missing. Each compile/test step is capped
at a 30-second timeout, and all compiled output and scratch go under the
git-ignored `.check-work/` and are removed on exit.

`check.sh` verifies:

1. the two Java classes compile with `javac --release 21` against the SDK jars
   (`org.eclipse.lsp4e`, `org.eclipse.lsp4j`, `org.eclipse.lsp4j.jsonrpc`,
   `org.eclipse.core.runtime`, `org.eclipse.osgi`, `org.eclipse.equinox.common`,
   `org.eclipse.core.contenttype`, `org.eclipse.jface.text`,
   `org.eclipse.ui.workbench`, plus `org.eclipse.core.resources`,
   `org.eclipse.core.jobs`, `org.eclipse.jface`, `org.eclipse.core.commands`,
   `org.eclipse.equinox.preferences` and `org.eclipse.equinox.registry` that the
   compile transitively needs);
2. `plugin.xml` is well-formed XML; every extension point id it uses is declared
   by an SDK bundle (the bundle's `plugin.xml` is unzipped and searched);
   `MANIFEST.MF` parses (every line ≤ 72 bytes or continued, required keys
   present); and the class named in `plugin.xml` is in the compiled output;
3. the JUnit-free `test/LauncherResolverTest.java` passes (setting wins;
   `RE_USE_HOME` fallback; `PATH` default; empty setting treated as unset;
   arguments preserved; no `..` in the resolved command);
4. with `--self-test`, two deliberate mutations are both reported — renaming the
   class in a copy of `plugin.xml` (the compiled-class check must fail) and a
   resolver copy that ignores the setting (the resolver test must fail).

**What is verified here:** compilation and the descriptor/resolver checks
above. **What is not verified here:** running inside Eclipse (opening a file,
TextMate highlighting, the server actually starting and returning diagnostics).

## How to test by hand in Eclipse

1. Run `bash clients/eclipse/sync-syntaxes.sh` to populate the `syntaxes/`
   directory.
2. Install a `re-use` distribution (`scripts/make-dist.sh`) and put its `bin/`
   on the `PATH`, or set `RE_USE_HOME`, or add
   `-Dre-use.server.command=/path/to/re-use` to `eclipse.ini`.
3. In an Eclipse with LSP4E, the Generic Editor and TM4E installed, import
   `au.dev.reuse.eclipse` as an **existing plug-in project**.
4. Launch a nested **Eclipse application** with a workspace that contains a
   `.use` (or `.soil`) file, open it with the Generic Editor, and confirm the
   server starts and diagnostics/code lenses appear. Diagnostics and lenses all
   come from the server; Eclipse contributes no language logic.

## Not done

- **Install from a local update site** is not provided; there is no feature or
  p2 repository, so you cannot install the plug-in into an Eclipse from here.
- **A preference page** and the full, validated settings schema (task L5b).
- **Running inside Eclipse** is not exercised in this repository (no Eclipse
  instance); only the compile and descriptor checks run here.

To verify the launch command itself independently of Eclipse, the shared
conformance script drives the same server every client uses:

```sh
python3 scripts/conformance/lsp_conformance.py --cmd "re-use lsp"
```
