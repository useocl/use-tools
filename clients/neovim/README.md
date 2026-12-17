# USE client for Neovim (`re-use`)

A **thin** Neovim client: it starts `re-use lsp` over stdio and attaches it to
the `use` and `soil` filetypes. No language logic lives here — diagnostics and
code lenses come from the server.

## What it is

- `re-use.lua` — registers the server. Two forms:
  - `require("re-use").setup()` — Neovim **0.11+** native
    (`vim.lsp.config` / `vim.lsp.enable`).
  - `require("re-use").setup_lspconfig()` — the **nvim-lspconfig** form.
- `ftdetect/use.lua` — maps `*.use` → `use` and `*.soil` → `soil`.
- Workspace root markers: `.re-use` or `.git`.

## How it finds the server

By default the launcher is `re-use` on the PATH; if `$RE_USE_HOME` is set it
uses `$RE_USE_HOME/bin/re-use`. Override with `opts.cmd`:

```lua
require("re-use").setup({ cmd = { "/opt/re-use/bin/re-use", "lsp" } })
```

Install a `re-use` distribution (see `scripts/make-dist.sh`) and put its `bin/`
on the PATH or set `RE_USE_HOME`. A script's model is named by its
`-- use-model:` header (see `docs/clients.md`).

## How to install

Put this directory on your Neovim `runtimepath` (for example as a local plugin,
or via your plugin manager pointing at `clients/neovim`), then in your config:

```lua
-- Neovim 0.11+
require("re-use").setup()

-- or, with nvim-lspconfig
require("re-use").setup_lspconfig()
```

The `ftdetect/use.lua` file is loaded automatically when the directory is on the
runtimepath.

## Server settings

The server reads its settings from the one schema it publishes
(`re-use lsp --print-settings-schema`); this client declares no copy. Pass them
as `settings` in `setup()` (the server reads the `re-use` section of
`workspace/didChangeConfiguration`). Defaults, kept in step with the schema by
`clients/check-settings-docs.js`:

| Setting | Default |
| --- | --- |
| `live.onSave` | `true` |
| `live.deadlineMs` | `5000` |
| `analysis.debounceMs` | `250` |
| `analysis.maxDocumentBytes` | `1048576` |
| `analysis.timeoutMs` | `2000` |
| `observer.enabled` | `false` |
| `observer.port` | `0` |
| `observer.maxMessageBytes` | `262144` |

```lua
require("re-use").setup({
  settings = { ["re-use"] = { ["live.onSave"] = false } },
})
```

## How to test

**Neovim is not installed in this environment, so this client cannot be
exercised here.** To verify it yourself: open a `.use` or `.soil` file in
Neovim with a `re-use` distribution on the PATH; `:LspInfo` should show the
`re-use` client attached. CI with a server available should run the shared
conformance script:

```sh
python3 scripts/conformance/lsp_conformance.py --cmd "re-use lsp"
```

## Headless test

`clients/neovim/test/headless_test.lua` starts a real `re-use lsp` from a built distribution and checks, in
headless Neovim, that filetypes are detected, the client attaches, syntax-error diagnostics arrive, and
outline, hover, completion and live (on save) diagnostics work:

```
RE_USE_HOME=dist/re-use-<version> nvim --headless -u NONE -l clients/neovim/test/headless_test.lua
```

Exit code 0 only when every check passed (Neovim 0.11 or later).
