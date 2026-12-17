# use-tools (`re-use`)

Headless Java tooling for [USE](https://github.com/useocl/use) (UML-based Specification Environment): a shared host library, a **Model Context Protocol (MCP)** server, a **Language Server Protocol (LSP)** server with an optional loopback **observer feed**, a unified CLI launcher (`re-use`), thin editor clients, and a protocol conformance suite.

## Components

| Module / Directory | What it provides |
| --- | --- |
| [`use-host/`](use-host/) | Headless Java 21 library embedding `use-core` 7.5.0: single-threaded session isolation, path confinement, SOIL script & loop budgets, snapshot/restore, protocol state-machine introspection, vacuity probing, and provenance logging. |
| [`java/`](java/README.md) | **MCP server** (`use-mcp-java.jar`) over stdio: 11 tools (`use_load_model`, `use_describe_model`, `use_run_soil`, `use_validate_soil`, `use_check`, `use_eval`, `use_get_state`, `use_snapshot`, `use_restore`, `use_render_view`, `use_close`), 3 live subscribable resources (`use://state`, `use://invariants`, `use://events`), and a `doctor` self-check. |
| [`use-lsp/`](use-lsp/README.md) | **LSP server** (`use-lsp.jar`) over stdio for `.use` and `.soil`: static & live-on-save diagnostics, pull diagnostics, outline, go-to-definition, hover, completion, type/call hierarchy, references, rename, workspace symbols, AST-span refactoring code actions, and an opt-in loopback WebSocket **observer feed** ([design](docs/observer-feed-design.md)). |
| [`bin/`](bin/) | Unified POSIX (`bin/re-use`) and Windows (`bin/re-use.cmd`) launcher (`re-use lsp`, `re-use mcp`, `re-use version`). |
| [`clients/`](docs/clients.md) | Thin editor clients for **VS Code**, **Neovim**, **Emacs**, and **Eclipse (LSP4E)**, plus settings-schema sync checks (`clients/check-settings-docs.js`). |
| [`scripts/conformance/`](scripts/conformance/README.md) | Dependency-free Python 3 LSP conformance script shared across clients. |
| [`tests/`](tests/) | Black-box MCP, LSP, observer-feed, and launcher protocol tests against the built jars. |

See also [useocl/use-authoring-skill](https://github.com/useocl/use-authoring-skill) for the companion Agent Skill covering USE/OCL/SOIL authoring workflows and gotchas.

## Prerequisites & Build

Requires **Java 21+** and **Maven 3.9+**.

`use-core` 7.5.0 is not yet published on Maven Central (tracked in [useocl/use#143](https://github.com/useocl/use/issues/143) / [#152](https://github.com/useocl/use/pull/152)). Install it once into your local Maven repository from a USE 7.5.0 installation (or build it from [useocl/use](https://github.com/useocl/use)):

```sh
mvn install:install-file \
  -Dfile=/path/to/use-7.5.0/lib/use-core-7.5.0.jar \
  -DgroupId=org.tzi.use \
  -DartifactId=use-core \
  -Dversion=7.5.0 \
  -Dpackaging=jar \
  -DgeneratePom=true
```

Then build and run all JUnit tests:

```sh
mvn -q package
```

To assemble a self-contained launcher distribution under `dist/re-use-<version>/`:

```sh
./scripts/make-dist.sh
```

## Running

* **LSP server:** `bin/re-use lsp` (or `java -Djava.awt.headless=true -jar use-lsp/target/use-lsp.jar`)
* **MCP server:** `bin/re-use mcp` (or `java -Djava.awt.headless=true -jar java/target/use-mcp-java.jar`; see [docs/registration-java.md](docs/registration-java.md) for Claude Code / Claude Desktop registration)
* **Protocol tests:** `pytest -q tests` (requires Python 3.10+ with `pytest`, `anyio`, and the `mcp` SDK)
* **LSP conformance check:** `python3 scripts/conformance/lsp_conformance.py --cmd "java -Djava.awt.headless=true -jar use-lsp/target/use-lsp.jar"`

## Licence

Licensed under the **GNU General Public License v3.0 or later** (`GPL-3.0-or-later`), matching [USE](https://github.com/useocl/use). See [LICENSE](LICENSE).
