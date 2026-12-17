# use-mcp-java

An MCP server that embeds [USE](https://github.com/useocl/use) (UML-based
Specification Environment) in-process and speaks the Model Context Protocol over stdio.
It exposes eleven tools (load a model, run SOIL, check invariants, evaluate OCL, read
state, snapshot/restore, and more) and three live resources, so any MCP client can drive
a single USE session. Every tool call is logged to a per-run provenance directory.

## Build

USE core is not yet on Maven Central (tracked upstream:
https://github.com/useocl/use/issues/143). Install it once into your local Maven
repository from a USE 7.5.0 installation — the jar is never committed:

    mvn install:install-file -Dfile=/path/to/use-7.5.0/lib/use-core-7.5.0.jar \
      -DgroupId=org.tzi.use -DartifactId=use-core -Dversion=7.5.0 \
      -Dpackaging=jar -DgeneratePom=true

Then build the shaded jar from the repository root:

    mvn -q package

This produces `java/target/use-mcp-java.jar`. Requires Java 21 and Maven 3.9.

## Run

The server speaks MCP (JSON-RPC 2.0) on stdin/stdout; nothing but protocol frames reaches
stdout, and all diagnostics go to stderr. An MCP client launches it as:

    java -jar java/target/use-mcp-java.jar

Two non-server subcommands are available:

    java -jar java/target/use-mcp-java.jar --version   # print name and version, exit
    java -jar java/target/use-mcp-java.jar doctor       # environment self-check, exit

`doctor` checks that the JVM is Java 21 or newer, that USE core is on the classpath, that
the run directory is writable, and that every configured root exists. It prints one
`ok`/`FAIL` line per check, exits 1 if any check fails, and never starts the server or
touches the network.

For registering the server with Claude Code or Claude Desktop, see
[registration-java.md](../docs/registration-java.md).

## Tools

| Tool | What it does |
|---|---|
| `use_load_model` | Start (or restart) the single USE session on a `.use` model. |
| `use_describe_model` | Classes, attributes, operations with pre/postconditions, associations, invariants, and per class its protocol state machines (states with type and state-invariant text, transitions with trigger, guard and postcondition). Per class also `parents`, `abstract`, `subclasses`, `inherited_attributes` and `inherited_operations` (each entry with `defined_in`; an overridden operation is listed once, from the nearest class); `attributes` and `operations` still list inherited members too. |
| `use_run_soil` | Execute SOIL statements one by one. Refused calls are reported as structured refusals; the session stays usable. Read-only USE-shell lines (`?expr`, `:expr`, `check [-d -v -a]`) are evaluated in place (`evaluate_queries`, default true) and returned under `queries`; the rest (`c`, `exit`/`quit`, `help`, `info`) are skipped and listed under `ignored_shell_lines`. Set `evaluate_queries` false to skip `?`/`:`/`check` too. |
| `use_validate_soil` | Syntax-check a SOIL script and estimate its cost without executing anything; it never evaluates (USE-shell `?`/`:`/`check` and `c`/`exit`/`help`/`info` lines are skipped and listed under `ignored_shell_lines`). Use it before `use_run_soil`. |
| `use_check` | Check all invariants and multiplicities now. Always reports a `state_invariants` section (use-tools' own, since USE's `check` ignores protocol state invariants); the optional `include_state_invariants` argument (default false) additionally counts any violated/undefined state invariant as a failure and sets `ok` to false. |
| `use_eval` | Evaluate an OCL query on the current state (read-only). |
| `use_get_state` | Objects (with attribute values) and links of the current state. |
| `use_snapshot` | Save the current state under a name. |
| `use_restore` | Return the session to a snapshot (reset + reload). |
| `use_render_view` | Derive a PlantUML view from real USE state/events. **Not yet implemented in the Java server** (returns a `NotImplemented` error). |
| `use_close` | End the USE process. |

## Resources and subscriptions

Three live resources are served, all `application/json`. Before a model is loaded each is
a clear empty document (not an error), so a subscriber may read at any time.

| URI | Content |
|---|---|
| `use://state` | Objects (with attribute values and, per object, the current `states` of its protocol state machines), links and a hash of the current state. |
| `use://invariants` | Per invariant: name, status (`satisfied \| violated \| undefined`) and offenders, plus a `state_invariants` list (use-tools' own evaluation of each object's current-state invariant). |
| `use://events` | The last 200 recorded USE events (object/attribute/link/operation/statement and protocol-state-machine `transition`). |

The server declares resource subscription support. After a tool call that changes state,
it re-renders all three documents and fires `notifications/resources/updated` **only** for
a resource whose JSON actually changed, and only to clients subscribed to it. Several
changes to one resource within a single call (for example a multi-statement
`use_run_soil`) are **coalesced to a single notification** carrying the latest state.

Subscribing to a URI the server does not serve is accepted by the SDK, but a later read of
that unknown URI returns an error.

## Settings

Configuration is read from the environment at start-up (see `Config`):

| Variable | Meaning | Default |
|---|---|---|
| `USE_MCP_ROOTS` | Colon-separated directories the server may read from and write to (path confinement). | the working directory |
| `USE_MCP_RUN_DIR` | Directory for the run's provenance, views and snapshots. | `runs/<UTC timestamp>/` under the working directory |
| `USE_MCP_TIMEOUT` | Per-call USE evaluation timeout, in seconds. | 120 |

## Safety notes

- **Path confinement.** File arguments (`use_load_model` path, `use_run_soil`
  file/`base_dir`) are confined to the configured roots (`USE_MCP_ROOTS`, default: the
  working directory). A path that escapes the roots is refused.
- **Script budget.** A SOIL script is refused *before any statement executes* if it
  exceeds 256 KB (262144 bytes) or 5000 statements, or if it fails to parse. A failed
  script is never half-run. At run time one `use_run_soil` call may perform at most
  5,000,000 variable assignments (`ScriptBudget.MAX_LOOP_ASSIGNMENTS`, counted inside
  loops); beyond that the run stops with error type `BudgetExceeded`, ok false, the
  executed prefix kept. The run deadline is also checked inside a single-line `!while`
  (error type `Timeout`).
- **Timeout.** A USE evaluation that exceeds `USE_MCP_TIMEOUT` is stopped and the call
  returns a `Timeout` error. **A timed-out evaluation cannot be interrupted:** USE has no
  safe cancellation point, so the session that was running is discarded and the worker
  thread stays busy until that evaluation ends on its own. The server rebuilds a fresh
  host for the next call.
- **Single session, single thread.** All USE access is confined to one worker thread, so
  there is exactly one session and no concurrent mutation.
- **Provenance.** Every tool call (name, pruned arguments, ok flag, elapsed time) and the
  USE event log are written to the run directory.

## Status & Licence

Licensed under **GPL-3.0-or-later** (see [../LICENSE](../LICENSE)), matching
[USE](https://github.com/useocl/use).

## Verified and not verified

Verified by hand against real USE 7.5.0:

- The eleven tools load, describe, run SOIL, validate SOIL, check, eval, read state,
  snapshot/restore and close against the `smoke.use` and `shop.use` fixtures.
- The three live resources render and, with subscriptions, deliver
  `resources/updated` notifications only for resources whose JSON changed; multiple
  changes within one call coalesce to a single notification.
- Path confinement refuses paths outside the roots; a SOIL script over the 256 KB / 5000
  statement budget, or with a syntax error, is refused before any statement runs.
- A timed-out evaluation returns a `Timeout` error and cannot be interrupted (the session
  is discarded; the thread stays busy until the evaluation ends).
- Subscribing to an unknown URI is accepted but reading it errors.
- `doctor` reports each check and exits non-zero on failure.
- Protocol state machines: `use_describe_model` reports each class's machines (states
  typed `initial`/`final`/`normal` with their state-invariant text, and transitions with
  trigger, guard and postcondition); `use_get_state` and `use://state` report each
  object's current state per machine; a legal operation sequence advances the state and
  the event log gains a `transition` event (machine, source, target) between the
  operation's `operation_entered` and `operation_exited`; an illegal call is refused, the
  states are unchanged and no `transition` event is recorded; a transition into a state
  whose invariant is false is refused ("Target state invariant result: false"); and
  `use_check` reports `state_invariants` (with `include_state_invariants` folding
  violated/undefined ones into `failures`/`failed`/`ok`), with the live `use://invariants`
  resource notifying a subscriber when a state invariant changes status. Fixtures:
  `flight-psm.use`, `dispenser-psm.use`, `stateinv-psm.use`.

Not verified / known gaps:

- Only simple protocol state machines are tested (one machine per class, one initial
  pseudostate, final states, simple states with optional invariants). **Composite states,
  regions, history/choice/fork pseudostates and several machines per class are not
  tested.** Behavioural (`sm`) state machines do not exist in USE 7.5.0 (rejected at
  parse).

- `use_render_view` is **not yet implemented** (returns `NotImplemented`).
- No automated test exercises an actual client reconnect or a crash mid-run; shutdown is
  only the normal stdin-EOF path.
- Behaviour has not been checked against USE versions other than 7.5.0.
- No performance testing beyond the SOIL budget measurements in `NOTES.md`.
- The server has not been run on Windows or macOS; only Linux with Java 21.
