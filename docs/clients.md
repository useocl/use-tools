# Editor and tool clients

One server, one launcher, thin clients. This page is the overview; each client
has its own README under `clients/`.

## The shape

There is **one** server artifact per protocol and **one** launcher in front of
them. Clients do nothing but start the launcher and register the file types.

```
          editor / MCP host
                 │
                 ▼
          bin/re-use  <subcommand>      (the one launcher)
          ├─ re-use lsp  → use-lsp.jar       (LSP over stdio)
          └─ re-use mcp  → use-mcp-java.jar  (MCP over stdio)
```

This is modelled on the FSH language server and its client repositories, and
fixes three things they got wrong:

- **a hard-coded server path in one client** — here no client hard-codes a path
  to a sibling directory; every client resolves the command (see below);
- **settings declared separately in each client** — the resolution rule is the
  same everywhere (setting → `RE_USE_HOME` → PATH), and the shared launcher
  owns the Java and jar logic;
- **no shared test** — one conformance script
  (`scripts/conformance/lsp_conformance.py`) is the check every client runs in
  CI with its own launch command.

The launcher subcommands: `re-use lsp` (language server; `--stdio` is accepted
and ignored), `re-use mcp` (MCP server), `re-use version`, `re-use help`. For
`lsp` and `mcp` nothing but protocol frames reaches stdout; everything else goes
to stderr. An unknown subcommand prints help to stderr and exits 2.

## How each client finds the server

Every client resolves the launch command the same way:

1. an explicit **setting** (e.g. VS Code's `re-use.server.command`, Emacs's
   `re-use-command`, Neovim's `opts.cmd`), if set;
2. **`$RE_USE_HOME/bin/re-use`**, if `RE_USE_HOME` is set;
3. the bare **`re-use`** on the PATH.

The arguments default to `["lsp"]`. Install a distribution built by
`scripts/make-dist.sh` and either put its `bin/` on the PATH or set
`RE_USE_HOME`.

| Client | Where the rule lives |
|--------|----------------------|
| VS Code | `clients/vscode/serverCommand.js` (`resolveServerCommand`), unit-tested with `node --test` |
| Neovim | `clients/neovim/re-use.lua` (`default_cmd` / `opts.cmd`) |
| Emacs | `clients/emacs/re-use-mode.el` (`re-use-server-command`) |
| Eclipse | `clients/eclipse/au.dev.reuse.eclipse` (`LauncherResolver` / `ReUseStreamConnectionProvider`), with a JUnit-free resolver test |

## What each client gets

Every client that speaks LSP to `re-use lsp` receives, with no extra
configuration:

- **diagnostics** for `.use` and `.soil` (syntax, budget, complexity lenses;
  task L1) and live invariant diagnostics on save (task L3);
- **outline** (`textDocument/documentSymbol`): a hierarchical symbol tree for
  `.use` (model → enums/classes/associations, with attributes, operations, state
  machines and invariants) and a flat list for `.soil` (created objects and
  `for`/`if`/`while` blocks). Editors render this as the breadcrumb/outline view
  and the symbol search (task L2);
- **go-to-definition** (`textDocument/definition`): jump from a type, role,
  attribute or operation name to its declaration in a `.use` model, and from a
  `.soil` object/variable to its `!new` (or from a class in `!new` into the
  attached model) (task L2);
- **hover** (`textDocument/hover`): Markdown describing the attribute, operation,
  class, invariant (with its OCL and the complexity-metrics line) or enum literal
  under the cursor, and an object's class in a `.soil` script (task L2).

These are static and need no session, so they work the moment a file is opened.

## Root marker and the model header

- **Workspace root marker:** a client treats a directory containing `.re-use`
  (or, failing that, `.git`) as the workspace root, and passes it to the server
  as `rootUri` on `initialize`.
- **Model header:** a `.soil` script names the model it runs against with a
  header comment:

  ```
  -- use-model: path/to/model.use
  ```

  This lets a script be associated with its model without a separate project
  file. (Consuming the header is server-side behaviour; clients only need to
  preserve the comment.)

## Completion and code actions

The language server declares a `completionProvider` (trigger characters `.`,
`#`, `:`) and a `codeActionProvider` (kinds `quickfix`, `source` and
`refactor.rewrite`) at `initialize`; clients need no configuration for them.
Completion is computed from the last model that compiled and returns the full set
for a position (the client filters by the typed prefix). The L4 code action,
`Insert violating scenario for invariant <name>`, either creates a sibling
`<model>-violate-<invariant>.soil` (from a `.use` `inv` line) or appends a
skeleton to a `.soil`. The N4 `refactor.rewrite` actions (move a class-embedded
invariant to a model-level context clause; add a transition stub for an ordinary
state, whose title says it changes the machine) and the N4 `quickfix` (generate a
probing scenario whose real calls drive an object into each state and try a call
the state does not allow) return a `WorkspaceEdit`. A model edit is offered only
when the edited model compiles in USE 7.5.0 and has the intended shape; the tests
apply each edit and compare every invariant's verdict before and after in real
USE. A client applies it (a `CreateFile` plus a text edit, or plain text edits)
like any other. N4b dropped the invariant-to-pre/post-pair actions because they
change behaviour. See `use-lsp/README.md` for the full behaviour.

## Pull diagnostics (tasks N4, N4b)

The server declares a `diagnosticProvider` (with `interFileDependencies` and
`workspaceDiagnostics`), so a client can **pull** diagnostics with
`textDocument/diagnostic` for one document and `workspace/diagnostic` for every
open one plus every attached script that is not open (read from disk under the
live runner's limits), instead of relying only on the pushed `publishDiagnostics`
stream. A pull re-computes the static diagnostics from the current text and merges
them over the last live (invariant) diagnostics the server holds; live diagnostics
still refresh only on save or `use.runScript`, never on an edit (the
save-versus-edit rule in `use-lsp/README.md`). A document that is not open is
analysed from disk; if it cannot be read the report carries one Information
diagnostic saying it was not analysed, never an empty "clean" list. A request
without `textDocument` gets error `-32602`. The source id is `use-lsp`, matching
the pushed stream, so a client that uses both can de-duplicate.

**Claude Code and pull diagnostics (untested).** Whether Claude Code (or its LSP
bridge) reports diagnostics after an edit that never sends `didSave` was **not
verified**: a live Claude Code session was not available in this environment.
Expected behaviour from the protocol: if the client uses pull diagnostics it will
see fresh **static** diagnostics after an edit (a pull re-checks them), but the
**live** invariant layer will not change until a save or an explicit
`use.runScript`, because the server never runs a scenario off an edit or a pull.
A client that wants live results after an edit without saving must send
`use.runScript` (or save). This finding needs a real Claude Code session to
confirm and should be re-checked when one is available.

## Java requirement

The servers need **Java 21 or later**. The launcher finds `java` from
`RE_USE_JAVA`, then `JAVA_HOME/bin/java`, then `java` on the PATH; it checks the
major version and, if it is missing or below 21, prints one line to stderr
(`re-use: Java 21 or later is required (found 17 at /path)`) and exits 3. It
always runs the JVM headless (`-Djava.awt.headless=true`).

## The conformance script

`scripts/conformance/lsp_conformance.py --cmd "<launch command>"` runs one fixed
LSP session (initialize → didOpen a bad `.soil` and a bad `.use` → check
diagnostics → codeLens on a valid `.use` → shutdown/exit) and prints `ok`/`FAIL`
per check. It is Python-3-stdlib-only, never reads outside `--root`, and never
leaves a child process behind. Every client points it at its own launch command
in CI. See `scripts/conformance/README.md`.

## What is not done here

- **Settings schema (L5b).** The full, validated settings schema for the clients
  is a later task; this task ships the minimal settings each client needs to
  launch the server.
- **Eclipse plugin.** A compiled, validated LSP4E plug-in skeleton ships under
  `clients/eclipse/au.dev.reuse.eclipse` (bundle `dev.usemcp.reuse.eclipse`): it
  contributes `.use`/`.soil` content types, Generic Editor bindings, TextMate
  grammars reused from the VS Code client, and an
  `org.eclipse.lsp4e.languageServer` extension whose
  `ReUseStreamConnectionProvider` starts `re-use lsp` via the shared
  `LauncherResolver` rule. `clients/eclipse/check.sh` compiles the two classes
  against the Eclipse SDK jars and validates the descriptors and the resolver;
  it is not installed from an update site and is not run inside Eclipse here
  (see `clients/eclipse/README.md`).
- **Marketplace publishing.** Nothing is published (no VS Code Marketplace, no
  Eclipse update site, no MELPA). The VS Code extension and the other clients
  are skeletons to be built and tried by their authors.
- **Running the editors here.** The pure, server-independent parts are tested
  in this environment: the VS Code command resolver (`node --test`), the Emacs
  mode (`emacs --batch`), and the Eclipse plug-in's compile and descriptor
  checks plus its `LauncherResolver` test (`clients/eclipse/check.sh`). In
  addition, with a built distribution, Emacs has a **live** test that drives a
  real `re-use lsp` through eglot in batch —
  `RE_USE_HOME=dist/re-use-<version> emacs --batch -l clients/emacs/re-use-mode.el
  -l clients/emacs/test-live-eglot.el` — which asserts real diagnostics (a
  syntax error on `broken.soil`, a live `violates` invariant diagnostic on the
  offending line after saving `live.soil`), the `documentSymbol` outline
  (`Bank` → `Account`) and `hover` (`balance : Integer`), and a clean
  `eglot-shutdown` with no leftover child, skipping with exit 0 when eglot is
  absent and killing the child under a 90 s guard rather than hanging. Driving
  an actual editor against the server is otherwise left to the client authors;
  CI with a server runs the conformance script.
