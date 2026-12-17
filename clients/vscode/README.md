# USE client for VS Code (`re-use`)

A **thin** VS Code extension: it only launches the USE language server
(`re-use lsp`) over stdio and registers the `.use` and `.soil` file types. It
contains no language logic — diagnostics and code lenses come from the server.

## What it is

- Activates on `onLanguage:use` and `onLanguage:soil`.
- Contributes two languages (`use` → `.use`, `soil` → `.soil`) with a minimal
  TextMate grammar (keywords and comments) in `syntaxes/`.
- Starts the server with `vscode-languageclient/node` over stdio.
- Settings:
  - `re-use.server.command` (default `re-use`) — the launcher command.
  - `re-use.server.args` (default `["lsp"]`) — arguments to the launcher.
  - `re-use.trace.server` — LSP trace level (`off` / `messages` / `verbose`).

## How it finds the server

`serverCommand.js` exports a pure function `resolveServerCommand(config, env)`
that picks the command in this order:

1. the `re-use.server.command` setting, if a non-empty string;
2. `$RE_USE_HOME/bin/re-use`, if `RE_USE_HOME` is set;
3. the bare command `re-use` (found on the PATH).

There is **no hard-coded path to a sibling directory** (a mistake we are
deliberately not repeating). Install a `re-use` distribution (see
`scripts/make-dist.sh`) and either put its `bin/` on the PATH or set
`RE_USE_HOME`.

The workspace root marker is `.re-use` or `.git`; VS Code's workspace detection
provides the `rootUri`. A script's model is named by its `-- use-model:` header
(documented in `docs/clients.md`).

## How to install

This skeleton is not packaged or published here. To try it in VS Code:

```sh
cd clients/vscode
npm install          # fetches vscode-languageclient (needs network; not available in CI here)
# then press F5 in VS Code with this folder open to launch an Extension Host,
# or `vsce package` to build a .vsix.
```

## How to test

The pure server-command resolution is unit-tested with Node's built-in test
runner — **no network and no `npm install` required**:

```sh
cd clients/vscode
node --test
```

The extension itself (`extension.js`) requires the `vscode` and
`vscode-languageclient` modules, which only exist inside a running VS Code
Extension Host. It **cannot be run in this environment**; launching and
exercising it is left for the author to try in VS Code. CI that does have a
server available should run the shared conformance script
(`scripts/conformance/lsp_conformance.py --cmd "re-use lsp"`), which is the same
check every client uses.

## Headless end-to-end test

`npm run test:e2e` (or `bash e2e/run.sh [dist-dir]`) runs `e2e/suite/index.js` inside a real VS Code extension
host under a virtual display (`xvfb-run`), against a real `re-use lsp` from a built distribution (`npm install`
once in this directory for `vscode-languageclient`). It checks language registration, syntax-error
diagnostics, outline, hover, completion and live diagnostics on save; about 20 seconds, no network. Exit code 0
only when every check passed. The pure launch logic is still covered by `npm test` (`node --test`).
