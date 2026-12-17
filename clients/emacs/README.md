# USE client for Emacs (`re-use`)

A **thin** Emacs client: `re-use-mode.el` provides two major modes and registers
the USE language server (`re-use lsp`) with **both** eglot and lsp-mode. No
language logic lives here — diagnostics and code lenses come from the server.

## What it is

- `use-mode` — major mode for `.use` models (derived from `prog-mode`), with
  `--` line-comment syntax and font-lock for a few USE/OCL keywords.
- `soil-mode` — major mode for `.soil` scripts, with `--` comments and font-lock
  for SOIL keywords.
- `auto-mode-alist` maps `*.use` → `use-mode` and `*.soil` → `soil-mode`.
- **eglot**: an `eglot-server-programs` entry for `(use-mode soil-mode)` that
  launches the server.
- **lsp-mode**: an `lsp-register-client` client with the same command.

Both registrations are deferred with `with-eval-after-load`, so the file loads
cleanly even when neither eglot nor lsp-mode is installed.

## How it finds the server

`re-use-server-command` returns the launch command as a list, by default
`("re-use" "lsp")`. The program is:

1. `re-use-command`, if you customise it away from the default;
2. `$RE_USE_HOME/bin/re-use`, if `RE_USE_HOME` is set;
3. the bare `re-use` on the PATH.

Install a `re-use` distribution (see `scripts/make-dist.sh`) and put its `bin/`
on the PATH or set `RE_USE_HOME`. Workspace root markers: `.re-use` or `.git`.
A script's model is named by its `-- use-model:` header (see `docs/clients.md`).

## How to install

Put `re-use-mode.el` on your `load-path` and:

```elisp
(require 're-use-mode)
;; eglot:   M-x eglot in a .use/.soil buffer
;; lsp-mode: M-x lsp   in a .use/.soil buffer
```

## Server settings

The server reads its settings from the one schema it publishes
(`re-use lsp --print-settings-schema`); this client declares no copy. Configure
them through your LSP client's workspace configuration (the server reads the
`re-use` section of `workspace/didChangeConfiguration`). Defaults, kept in step
with the schema by `clients/check-settings-docs.js`:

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

## How to test

Emacs is installed (`/usr/bin/emacs`), so the parts that need no running server
are tested in batch:

```sh
# Minimal: the file loads without error.
emacs --batch -l clients/emacs/re-use-mode.el --eval "(princ \"loaded\")"

# Full batch checks: modes selected by extension, server command resolves to
# ("re-use" "lsp"), and (if eglot is present) the eglot entry resolves too.
emacs --batch -l clients/emacs/re-use-mode.el -l clients/emacs/test-re-use-mode.el
```

The second command prints `all-checks-ok` (and `eglot-resolves=("re-use" "lsp")`
when eglot is available) and exits 0; any failed check raises an error and a
non-zero exit.

There is also a **live** test, `test-live-eglot.el`, that drives a real
`re-use lsp` through eglot in batch. Build a distribution first
(`mvn -o -q package` then `bash scripts/make-dist.sh`) and run, from the
repository root, `RE_USE_HOME=dist/re-use-<version> emacs --batch -l
clients/emacs/re-use-mode.el -l clients/emacs/test-live-eglot.el` (when
`RE_USE_HOME` is unset it falls back to the newest `dist/re-use-*` it finds).
It creates a temporary workspace (a `.re-use` marker, a `bank.use` model with
one invariant, a `broken.soil` and a `live.soil`), connects eglot with an
explicit contact, and checks real answers: an error-level syntax diagnostic on
the right line of `broken.soil`; a `documentSymbol` outline with `Bank` and its
child `Account`; a `hover` showing `balance : Integer`; a live `violates`
diagnostic on the offending statement after saving `live.soil`; and a clean
`eglot-shutdown` leaving no `re-use`/`java` child behind. It prints `ok`/`FAIL`
per check, exits non-zero if any fails, skips with exit 0 when eglot is missing,
and a 90 s guard kills the child rather than hang.

Actually driving the server from Emacs needs a `re-use` distribution on the
PATH; CI with a server available should also run the shared conformance script
(`scripts/conformance/lsp_conformance.py --cmd "re-use lsp"`).
