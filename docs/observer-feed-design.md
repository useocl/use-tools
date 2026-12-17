# Observer feed: a client-neutral display channel (design note, 2026-11-06)

## Why
Language servers talk to one client. A modeller may work in one IDE with a display plugin (class diagram, state view, invariant board) running in a different window or process, with no AI anywhere. The MCP live resources (`use://state`, `use://invariants`, `use://events`) already push changes to agents, but an MCP client is the wrong thing to require of a plain display plugin.

## Tiers
1. **Standard LSP only.** Everything an IDE needs (navigation, diagnostics, code actions, hints). No extensions. Works with or without an AI client (N1 to N4).
2. **Optional LSP extensions.** Custom requests/notifications named `use/...`, declared in the server capabilities (`experimental`); clients that do not know them ignore them. Candidates: `use/state` (objects and machine states), `use/diagram` (PlantUML text for classes or one machine), `use/runScenario`.
3. **Observer feed.** The host library publishes versioned events to any number of read-only observers: `modelLoaded`, `invariantStatus`, `objectState`, `transition`, `scriptRun`. Served on a loopback WebSocket, off by default, opt-in through the settings schema. Messages are JSON, each with `version`, a monotonically increasing `seq` and the model's content hash, so a display can detect gaps and ask for a snapshot (`snapshot` request on connect).

## Rules
- Read-only: observers cannot change the model or run anything.
- Loopback only; message size and rate limits; slow consumers are dropped with a notice, never block the host.
- Feed off: LSP and MCP results byte-identical to today.
- The agent path (MCP resources) and the observer feed read the same host events; one source, two faces.

## Open
Authentication for non-loopback use (not planned); whether the VS Code extension should host the feed instead of the server (probably no: server-side keeps all editors equal).
