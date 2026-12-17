# LSP conformance checker

`lsp_conformance.py` proves that a given launch command speaks the USE language
server protocol correctly. It is the **single shared test** every client
repository runs in CI with its own launch command, instead of each client
re-implementing its own smoke test (one of the things the FSH language server's
client repositories got wrong).

Python 3 standard library only; no `pip install`, no LSP client library. The
frames are written and read by hand (`Content-Length: N\r\n\r\n<json>`), so the
script also doubles as a check that the server writes nothing but protocol
frames to stdout.

## What it checks

Over one fixed session on the command's stdio:

1. `initialize` returns server capabilities including `textDocumentSync`.
2. `didOpen` of a `.soil` document (language id `soil`) with a syntax error
   produces `publishDiagnostics` with at least one Error on the expected line
   (timeout 10 s).
3. `didOpen` of a `.use` document (language id `use`) with a syntax error
   produces `publishDiagnostics` with at least one Error on the expected line
   (timeout 10 s).
4. `textDocument/codeLens` on a valid `.use` document returns at least one lens.
5. `shutdown` then `exit`, and the process terminates within 5 s.

It prints one `ok`/`FAIL` line per check and exits:

| exit | meaning |
|------|---------|
| 0 | all checks passed |
| 1 | at least one check failed |
| 2 | the launch command could not be started |

It never reads a file outside `--root` (it sends inline document text; the
server computes diagnostics from that text, not from disk), and it never leaves
a child process behind — the child is killed on any timeout or error, and a
60 s hard wall-clock guard terminates a hung run.

## Usage

```sh
python3 lsp_conformance.py --cmd "<launch command>" [--root DIR]
```

`--cmd` is shlex-split; a glob in the program path is expanded (so
`dist/re-use-*/bin/re-use lsp` works). `--root` defaults to the current
directory and becomes the session's `rootUri`.

Against a freshly built distribution:

```sh
mvn -o -q package
bash scripts/make-dist.sh
python3 scripts/conformance/lsp_conformance.py --cmd "dist/re-use-*/bin/re-use lsp"
```

## How each client repository runs it in CI

Each client starts the *same* server a different way; the conformance script is
the same. Point `--cmd` at however that client launches the server.

- **VS Code** (`clients/vscode`): the extension resolves the server command via
  `resolveServerCommand` (setting → `RE_USE_HOME/bin/re-use` → `re-use`). CI runs
  the checker against the resolved command, e.g. with the distribution on PATH:

  ```sh
  re-use --version && \
  python3 scripts/conformance/lsp_conformance.py --cmd "re-use lsp"
  ```

- **Neovim** (`clients/neovim`): the Lua config launches `{ "re-use", "lsp" }`.
  CI runs the checker against that exact command:

  ```sh
  python3 scripts/conformance/lsp_conformance.py --cmd "re-use lsp"
  ```

- **Emacs** (`clients/emacs`): `eglot-server-programs` resolves to
  `("re-use" "lsp")`; CI uses the same command string.

- **Eclipse** (`clients/eclipse`): LSP4E is configured to run `re-use lsp` for
  the `*.use` and `*.soil` content types; CI uses the same command.

In every case the command may instead point at a built distribution
(`dist/re-use-*/bin/re-use lsp`) or a raw jar
(`java -jar use-lsp/target/use-lsp.jar`) — the checker only cares that the
command speaks the protocol on stdio.
