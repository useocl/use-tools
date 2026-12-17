# use-lsp

A Language Server Protocol server for USE (`.use` models and `.soil` scenario
scripts), package `dev.usemcp.lsp`. It embeds the shared `use-host` library (the
same analysis and session core the MCP server uses) and Eclipse LSP4J, and speaks
LSP over stdio. Entry point: `dev.usemcp.lsp.Main` (shaded jar
`target/use-lsp.jar`).

Capabilities declared at `initialize`:

- full text sync (`textDocumentSync: Full`),
- pushed diagnostics (`textDocument/publishDiagnostics`),
- pull diagnostics (`textDocument/diagnostic`, `workspace/diagnostic`) (N4, below),
- code lenses (`textDocument/codeLens`),
- completion (`textDocument/completion`) with trigger characters `.`, `#`, `:`,
- code actions (`textDocument/codeAction`) of kinds `quickfix`, `source` and
  `refactor.rewrite` (N4 refactorings, below),
- document symbols / outline (`textDocument/documentSymbol`),
- go-to-definition (`textDocument/definition`),
- hover (`textDocument/hover`),
- type hierarchy and implementation (N1),
- references, document highlight, prepare-rename and rename (N2, below),
- workspace symbols (`workspace/symbol`) and call hierarchy (`textDocument/prepareCallHierarchy`,
  `callHierarchy/incomingCalls`, `callHierarchy/outgoingCalls`) (N3, below),
- the execute-command `use.runScript` (`workspace/executeCommand`).

Static diagnostics (syntax, budget, complexity lenses) are computed on open and
on debounced edits and never execute anything. Live invariant diagnostics (below)
run only on save and on command. Completion and code actions (below) never
execute a scenario either; a model refactoring compiles the edited model once
before it is offered.

## Completion and one code action (task L4)

Completion and code actions key off the **last good compiled model** — the most
recent `MModel` that compiled for a `.use` document, kept even after a later edit
breaks it. No USE parser recovers from a syntax error (there is no partial tree),
so there is no completion from partial text: with no snapshot yet the server
returns only keywords. A cursor inside a string literal or a `--` comment returns
nothing. Nothing is ever executed, the work runs on the analysis worker pool, is
cancellable, and a document over `analysis.maxDocumentBytes` returns nothing.

A `.soil` script uses the snapshot of the model it is **attached** to (the same
`-- use-model:` header / single-`.use`-in-directory rule as the live runner;
reading the model file is allowed only inside the workspace roots).

### `textDocument/completion`

Trigger characters `.`, `#`, `:`, and manual invocation. The server returns the
**full** set valid at the position (the client filters by the typed prefix);
items are ranked with `sortText` so a class's own members sort first.

In a `.soil` script:

- at the start of a statement after `!`: the statement forms (`new`, `insert`,
  `delete`, `create`, …) and the names of objects created by an earlier `!new` /
  `!create` in the same document;
- after `!new `: class names;
- after `obj.` (for an object known from an earlier `!new`): that class's
  attributes (as **Field** items, type in `detail`), operations (as **Method**
  items with a `name($1)` snippet) and association roles;
- after `#`: the enumeration literals of the model;
- after `!insert (`: object names;
- after `oclIsInState(`: the state names of the receiver object's class machines.

In a `.use` model:

- after `context `: class names;
- after `self.` inside an invariant/condition of a `context Class`: that class's
  attributes, operations and roles;
- after `: ` in an attribute or parameter declaration: types (`Integer`, `Real`,
  `Boolean`, `String`, class names and enumeration names);
- after `#`: enumeration literals;
- otherwise the declaration keywords (`class`, `enum`, `association`,
  `attributes`, `operations`, `constraints`, `context`, `inv`, `pre`, `post`,
  `statemachines`, `psm`, `states`, `transitions`, `end`, `begin`).

### `textDocument/codeAction`

One action, **`Insert violating scenario for invariant <name>`**, offered only
when the invariant's context class is known:

- on a `.use` invariant line (`inv <name>`) as a `quickfix`: its edit is a
  `WorkspaceEdit` that **creates** a sibling file `<model>-violate-<invariant>.soil`
  next to the model, with a `-- use-model: <model file>` header and a skeleton;
- on a `.soil` document as a `source` action per invariant of the attached model
  that **no run has been seen to violate yet** this session: its edit **appends**
  the skeleton to the end of the script.

The skeleton is one `!new Class('x1')` for the invariant's context class, a
comment with the invariant text, and the line
`-- make this object violate the invariant, then save to run it`. It makes **no**
attempt to solve the invariant. Once a live run has shown an invariant can be
violated (the live runner records this per attached model and server session),
the `.soil` `source` action for that invariant is no longer offered (a passing
check with no violation is vacuous; a demonstrated violation needs no skeleton).

## Outline, definition and hover (task L2)

Outline, go-to-definition and hover are **static** (no session, nothing
executed), bounded the same way as diagnostics (worker pool, cancellable,
document-version aware, empty results over `analysis.maxDocumentBytes`). They are
built by driving USE's ANTLR `USEParser` directly, because `USECompiler` discards
the model AST and keeps only the metamodel (which has no line/column). A parse
failure falls back to the **last good** index for that document, so an outline
does not disappear mid-edit; the syntax error is reported by the diagnostics
layer, not here.

- **`textDocument/documentSymbol`** — for `.use`, a hierarchical tree: the model
  (`Module`) with enumerations (`Enum`, literals as `EnumMember`), classes
  (`Class`; attributes `Field`, operations `Method`, state machines `Namespace`
  with states as children, invariants `Property` named `inv <name>`) and
  associations (`Class`, ends as `Field`). A declaration's range is its whole
  span, its selection range the name token. For `.soil`, a flat list: one
  `Object` per created object (`!new Class('name')`) and one `Namespace` per
  `for`/`if`/`while` block.
- **`textDocument/definition`** — for `.use`, a type name jumps to its class or
  enumeration; an attribute or role name used in a constraint jumps to its
  declaration; an operation name jumps to the operation. For `.soil`, a variable
  or object name jumps to the `!new` that created it, and a class in `!new
  Class(...)` jumps into the attached model when a `.use` file in the workspace
  declares it. Anything unresolved returns an empty result, never an error.
- **`textDocument/hover`** — Markdown. For `.use`: an attribute shows
  `name : Type` with its class; an operation shows its signature and its pre-/
  postcondition counts; a class shows its attribute/operation/invariant counts
  and whether it has a state machine; an invariant shows its OCL text and the L1
  metrics line (`select 0 · collect 0 · forAll 1 · exists 1 · depth 2`); an enum
  literal shows `Enum::literal`. For `.soil`: an object name shows its class;
  a keyword shows nothing.

### Class hierarchy (task N1)

`ModelIndex` records each class's parents (`class Sub < A, B`, names with
positions) and whether it is `abstract`; `Hierarchy` derives direct parents,
direct subclasses, ancestors and inherited members from that, and resolves a
parent name only when exactly one class has it (an unknown parent is a USE
error, reported by the diagnostics layer, and is simply not an edge).

- **Outline**: a class symbol's `detail` is `abstract`, `extends A, B` or
  `abstract extends A, B`. Inherited members are not repeated under the subclass.
- **`textDocument/prepareTypeHierarchy`, `typeHierarchy/supertypes`,
  `typeHierarchy/subtypes`**: on a class name or on a parent name in
  `class Sub < Parent`; direct relatives only (the client closes the hull).
- **`textDocument/implementation`** on a class name: the declarations of its
  direct subclasses.
- **Hover** on a class: parents, subclasses, and the inherited attributes,
  operations and invariants with the class that defines each. Hover on
  `self.name` in a constraint resolves through the class and its ancestors.
- **Definition** on `self.x` in a constraint resolves `x` through the class and
  its ancestors (attribute, then role, then operation) to the superclass
  declaration; when that is not unique it falls back to the name-only lookup
  above. Only the name directly after `self.` is resolved (not `self.a.b`).

Positions follow the UTF-16 convention LSP uses. ANTLR reports columns in UTF-16
code units (its `ANTLRStringStream` counts `char`s), which is exactly what LSP
wants, so a model token's column maps straight through — a token after an astral
(surrogate-pair) character keeps the correct column (a dedicated mutation test
guards this).

### References, highlight and rename (task N2)

Works on a `.use` model and on the `.soil` scripts attached to it (first-line
`-- use-model:` header, else the only `.use` in the script's directory; every
`.soil` under the workspace folder that attaches to the model is searched, open
documents win over disk). Symbols: class, enum, enum literal, attribute, role
name, operation, invariant name (an association name is found in `insert`/`delete`
but cannot be renamed). `ModelIndex` supplies the tokens (the only `.use` parse);
`ModelScan` walks them section by section, `OclScan` types the navigation chains
(`self`, bound and iterator variables, `Class.allInstances()`, attribute/role/
operation result types, `oclAsType`) and `SoilScan` does the same for scripts.
Member lookup goes through `Hierarchy`, so a name used on a subclass is an
occurrence of the superclass declaration and an attribute `name` of an unrelated
class is not an occurrence.

**Precision over recall.** A name is reported only when it resolves to exactly
one declaration. When the static type of a receiver cannot be determined (an
`if` result, `iterate`, an untyped variable, an object a script never created)
that occurrence is not reported. Skipped regions (`begin ... end` operation
bodies, state machines, `associationclass`, `dataType`) are not scanned.

- **`textDocument/references`** honours `includeDeclaration` (declarations are
  in the model only) and returns locations in the model and every attached script.
- **`textDocument/documentHighlight`**: occurrences in the current document;
  declaration `Text`, uses `Read`, an assignment target in a script (`!o.a := v`,
  `!set o.a := v`) `Write`.
- **`textDocument/prepareRename`** returns the symbol's range, or `null` when the
  position is not on a renamable symbol, the model does not compile, or some
  identifier with the same text could not be resolved.
- **`textDocument/rename`** returns a `WorkspaceEdit` (`changes`) over the model and
  all attached scripts, or fails the request (`RequestFailed`, with a message)
  when: the position is not on a symbol; the new name is not a valid identifier,
  is a USE/OCL/SOIL reserved word (taken from USE's own lexer plus a fixed list)
  or equals the old name; it would clash with a name in the same scope, including
  inherited names and names in subclasses; any identifier with the old text in the
  model or an attached script is unresolved (never a partial rename); an attached
  script cannot be read; or the edited model would not compile (the server
  recompiles it with USE before answering).

Limits: scripts outside the workspace folder or not attached by the rule above
are not touched; one-line blocks (`!for x in c do ... end`) are scanned, the
multi-line `!for`/`!if` form with `!` on every line is scanned the same way.

### Workspace symbols and call hierarchy (task N3)

Standard LSP only. Both reuse the N2 resolution (`ModelIndex` parse, `ModelScan`,
`SoilScan`, class- and inheritance-aware through `Hierarchy`); nothing is resolved by
name alone, and what cannot be resolved to one declaration is left out.

- **`workspace/symbol`** searches the outlines of every `.use` model and every attached
  `.soil` script under the workspace folders and of all open documents (open text wins
  over disk): classes, enums and literals, attributes, explicit role names (container is
  the association), operations, invariants (container is the class, also for the
  `context C inv` form), state machines (container the class) and their states
  (container the machine), and the objects a script creates (container the script
  file). Matching is case-insensitive: whole name, prefix, substring, or a camel-case
  abbreviation (`fD` finds `feedDog`, `mal` finds `max_age_limit`); results are ordered
  exact, prefix, substring, camel-case, then by name and place, and cut at 200 with a
  `window/logMessage` (type Log) line saying so. An empty query lists everything (up to
  the cap). A model with a syntax error has no outline and contributes nothing; a script
  counts only when it is attached to a model by the rule of L3.
- **Call hierarchy** works on operations. `prepareCallHierarchy` answers on an
  operation's declaration, on a call of it (in the model or a script) and on the name in
  `context C::op`; elsewhere, and on a call whose receiver cannot be typed, it answers
  nothing. `incomingCalls` lists the constructs that call the operation: operations
  (calls in their query body, `begin ... end` body, preconditions and postconditions,
  written in the class or in a `context C::op` block), invariants, attribute
  `derive`/`init` expressions, and, for scripts, the script file as one caller (kind
  File) with every call site as a `fromRange`. `outgoingCalls` of an operation,
  invariant or script lists what it calls, grouped by callee. Resolution is static: a
  call on a `Book` that inherits `total` from `Item` is a call of `Item::total`; a call
  on a `Book` that overrides `discount` is a call of `Book::discount` (not of
  `Item::discount`, and no dynamic dispatch is guessed); two unrelated classes with an
  operation of the same name never share callers. Not calls: the operation name in
  `context C::op(...)` and `openter obj op(...)`.
- `begin ... end` operation bodies are scanned for the call hierarchy only (statements
  such as `self.x := self.total()`); references and rename still treat a body as opaque,
  as N2 documents.

Limits: association classes are not in the index (so not workspace symbols); implicit
roles (an end without a role name) are not symbols; state-machine transitions and
triggers are not call sites; a call through an untyped script variable or an unknown
iterator element type is omitted.

## Settings (task L5b)

The server publishes **one** JSON Schema (2020-12) listing every setting it
reads: `use-lsp/src/main/resources/re-use-settings.schema.json`. Clients
generate their configuration from it instead of declaring their own copy (so
they cannot drift). Print it with:

```sh
re-use lsp --print-settings-schema   # prints the schema to stdout, exits 0
```

The settings, their defaults and bounds:

| Setting | Type | Default | Bounds |
| --- | --- | --- | --- |
| `live.onSave` | boolean | `true` | — |
| `live.deadlineMs` | integer | `5000` | 500–60000 |
| `analysis.debounceMs` | integer | `250` | 0–5000 |
| `analysis.maxDocumentBytes` | integer | `1048576` | 1024–16777216 |
| `analysis.timeoutMs` | integer | `2000` | 100–60000 |
| `observer.enabled` | boolean | `false` | — |
| `observer.port` | integer | `0` | 0–65535 |
| `observer.maxMessageBytes` | integer | `262144` | 1024–16777216 |

The server reads them from `initializationOptions` and from
`workspace/didChangeConfiguration` (section `re-use`). A value of the wrong type
or outside its bounds is replaced by the default and reported once as a
`window/logMessage` warning. Changes apply **without a restart**. With
`live.onSave=false`, saving no longer triggers a live run (the `use.runScript`
command still does).

## Live invariant diagnostics (task L3)

When a `.soil` scenario is **saved** (or the `use.runScript` command is invoked),
the server runs it once, against the model it is attached to, and publishes
diagnostics that show which statements broke which invariants — in the script and
in the model. The diagnostics use the source `use-live` (so a client can tell
them apart from the static `use-lsp` ones). **Nothing runs on edit.**

### Which model a script belongs to (first match wins)

1. A first-line comment `-- use-model: <relative path to a .use file>`, resolved
   against the script's directory.
2. Otherwise, the only `*.use` file in the same directory.
3. Otherwise none — no live diagnostics, silently.

The resolved model path must lie inside the workspace roots given at `initialize`
(`workspaceFolders`, or the legacy `rootUri`); with no roots it must lie inside
the script's own directory. A path outside is refused with a single Information
diagnostic on line 1 of the script: `use-model outside the workspace`.

### When it runs

- On `textDocument/didSave` of a `.soil` file.
- On `textDocument/didSave` of a `.use` file: every open `.soil` attached to it
  is re-run.
- On the `use.runScript` command (argument: the script URI).
- **Never** on `textDocument/didChange`.

### How it runs

A **fresh** `UseHost` per run (no state is shared between runs or documents):
`loadModel` of the attached model, then `runSoil` of the saved text, under the
existing `ScriptBudget` and the `live.deadlineMs` run deadline (default 5 s;
`LiveRunner.LIVE_DEADLINE` is the compile-time default). A
script that fails `validateSoil` or exceeds the budget is not run (the static
diagnostics already say why). A newer save of the same document supersedes an
in-progress run — only the newest run publishes.

### Diagnostics on the `.soil` file (source `use-live`)

- Each statement that makes an invariant `violated`: a **Warning** on that
  statement's first line, `violates <Class::inv> (offenders a, b (+n more))`
  (at most three offenders).
- Each statement that makes an invariant `undefined`: a **Hint**,
  `<Class::inv> undefined`.
- A refused statement (precondition, postcondition or protocol state machine
  refusal): an **Error** on its line with USE's refusal text.
- When the host coalesces deltas (large script), the Warning goes on the last
  statement and reads `after N statements`.
- When the run ends with every invariant satisfied: an **Information** on line 1,
  `live check: all N invariants satisfied after M statements`.
- A missing or non-compiling model: a single **Error** on line 1,
  `use-model: <the compiler message>`.
- The 5 s deadline: an **Information** on line 1,
  `stopped at the deadline after N statements`.

### Diagnostics on the `.use` file (source `use-live`)

After the run, each invariant violated in the **final** state is a **Warning** on
its `inv <name>` declaration line (a name found on several lines gets the Warning
on each; a name not found goes on line 1 naming the invariant),
`violated by a, b (+n more) after the last run of <script name>`; `undefined` is
a **Hint**. (State-machine state invariants are not shown; they are not USE's
`check`.)

### Staleness

A `didChange` of a `.soil` drops its live diagnostics (the positions have moved;
the static ones are recomputed as before). A `didChange` of a `.use` drops the
live diagnostics in it and in the scripts attached to it. A `didClose` drops them
too. Live diagnostics are always from the last saved text.

## Enriched diagnostics and refactorings (tasks N4, N4b)

Standard LSP only; useful to any editor, with or without an AI. The enrichments
ride on the existing live run. The model refactorings are `WorkspaceEdit`s; before
one is offered, the server compiles the edited model once with USE (nothing is
run).

### Vacuity tag

After a live run completes, an invariant that ended **satisfied** and was **never
seen violated or undefined by any statement of that run** gets a `Hint` on its
`inv <name>` line (source `use-live`). Only an invariant that a **probe of the
final state** (`UseHost.vacuousInvariants()`) showed to be **vacuous** in the sense
of `skill/use-authoring/references/vacuity.md` is also tagged
`DiagnosticTag.Unnecessary` (rendered faded), reading `<name> held vacuously in
this run of <script>: <reason>; add a probe that can violate it`. The probe
evaluates the invariant as USE does, once per instance of its class, and reports
vacuity only when one of these holds for every instance:

- the class has no instance (the implicit `forAll` ranges over an empty collection),
- the body is `coll->forAll(…)` and `coll` is empty,
- the body is `a implies b` and `a` is false,
- the body is `if g then … else true endif` and `g` is false.

An invariant that held over real objects is **not** vacuous: it gets no tag, only
the text `<name> held in this run of <script>; not shown to fail`. So does any
invariant whose shape the probe does not handle (it never guesses). An invariant
that failed at any point in the run, or one the run never reached, gets neither; a
coalesced run (very large script, no per-statement history) gets no hints at all.

### Related information on a violation

A violated invariant's model diagnostic carries one `relatedInformation` location
per offending object, each pointing at the `!new` that created the object in the
attached script. No `codeDescription` link is added: there is no stable public URL
for a USE invariant yet.

### Pull diagnostics and the save-versus-edit rule

`textDocument/diagnostic` returns a document's diagnostics on request, and
`workspace/diagnostic` returns one report per open document plus one per attached
script that is not open, so a client can re-check without waiting for the next
push. The `diagnosticProvider` capability declares `interFileDependencies` (a
script's live diagnostics depend on its attached model) and
`workspaceDiagnostics`, with the same `use-lsp` source id as the pushed stream so a
client can de-duplicate.

**Save-versus-edit rule.** A pull **re-computes the static diagnostics** (syntax,
budget, complexity) from the document's current text and merges them over the
**last live diagnostics** the server holds for that URI. Live (invariant)
diagnostics still refresh **only on save or the `use.runScript` command — never on
an edit**, exactly as the pushed stream does. So after an edit without a save, a
pull returns fresh static diagnostics but the same live layer the server last
published (which it drops on the next `didChange`, as always). The pull and push
views stay identical, and a pull never runs a scenario.

**Documents that are not open (N4b).**

- `textDocument/diagnostic` without `params.textDocument.uri` is answered with a
  `ResponseError`, code `-32602` (invalid params).
- A document that is not open is **analysed from disk** (static diagnostics only,
  no live layer) when it lies inside a workspace folder and within the analysis
  size limit. When it cannot be read (no such file, outside the folders, over the
  limit) the full report carries **one Information diagnostic** saying it was not
  analysed. An empty list therefore always means an analysis found nothing.
- `workspace/diagnostic` adds every `.soil` under the workspace folders that is not
  open but is attached to a model (header or only `.use` in its folder), read from
  disk under the live runner's limits: the script within the analysis size limit,
  the model inside the folders and at most 1 MB, the folder walk bounded as for
  `workspace/symbol` (depth 6, at most 500 files, no dot-directories). Its entry
  carries the script's static diagnostics. A `.soil` attached to no model is not
  reported.

### Code actions on a model

On a `.use` model, two `refactor.rewrite` actions and one `quickfix` that mirror
the authoring skill. Every extent they touch comes from USE's own grammar: the
model index re-runs the parser rule that produced a constraint, operation, state or
transition, starting at its first token, and takes the last token the rule consumes
as its end (`GrammarSpans`). No line or text heuristic decides where a construct
ends. An edit is offered **only when it is exact**: if an extent is unknown, the
edited model does not compile in USE 7.5.0, or the re-indexed result does not have
the intended shape, the action is **not offered**. Refactorings are computed only
from a fresh parse of the current text, so a document that does not parse gets
none. The L4 action (`Insert violating scenario`) is unaffected.

- **Move invariant `<name>` to a model-level context clause** (`refactor.rewrite`)
  — offered with the cursor anywhere in a class-embedded `inv` clause. The whole
  clause, from `inv` to the last token of its expression, is removed: whole lines
  when nothing else is on them, otherwise only the clause's characters, so a second
  constraint on the same line, or a comment after the clause, stays. A new
  `constraints` section with `context C inv name:` and the expression's source,
  copied verbatim (inner comments and line breaks included, the document's own
  line break), is appended at the end of the model. USE then checks the same
  invariant, with the same name and body, in the same context. The tests apply the
  edit and compare every invariant's verdict before and after in real USE 7.5.0;
  the order of invariants in USE's own output may change. An empty class
  `constraints` keyword may remain (USE 7.5.0 accepts it). Not offered for an
  annotated or `existential` clause.
- **Generate a probing scenario for the illegal calls of `<machine>`** (`quickfix`)
  — offered inside a `psm`, creates a sibling `<model>-probe-<machine>.soil` and
  changes no model text. For each state, in declaration order, that the machine
  can certainly drive an object into, the script creates a fresh object `p_<state>`,
  drives it there along the **shortest legal path** from the initial state
  (computed from the machine: the `create` transition, then one call per
  transition), calls one operation that has **no transition from that state**
  although it triggers one elsewhere, and queries `? p_<state>.oclIsInState(<state>)`.
  All calls are real; USE refuses the probe call with "No valid transition
  available in protocol state machine" and the query shows the object stayed. A
  state where every trigger has a transition gets a comment saying so and no
  probe. To keep every outcome certain, the model must compile, and only
  unambiguous transitions (unique per `(state, trigger)`) without guard,
  postcondition or arguments, into states without a state invariant, and
  operations with a `begin ... end` SOIL body and no parameters, preconditions
  or postconditions are used; the class must be concrete, without superclass and
  with one state machine. Otherwise, or when no state has an illegal call, the
  action is not offered.
- **Add a transition stub from state `<state>` (changes the machine: allows a new
  call)** (`refactor.rewrite`) — offered on an ordinary state, **never** on the
  `initial` state (USE allows it only one outgoing transition) or a `final` one.
  Inserts `<state> -> <target> { <op>() }` after the machine's last transition,
  with an operation without parameters that has no transition from that state yet
  and the first other ordinary state as target. This **changes the machine's
  behaviour** (the call becomes allowed); `check` evaluates class invariants only,
  so its verdicts do not change.

N4 also offered to turn an invariant into a pre/post pair on an operation and to
remove such a pair. Neither is behaviour-neutral (a precondition makes calls fail
that succeeded before; removing one does the reverse), so N4b no longer offers
them.

## The `use/liveStatus` notification

A custom server-to-client notification so a client can show a spinner and a
one-line summary of a live run. Method: `use/liveStatus`. Params:

```jsonc
{
  "uri":        "file:///.../scenario.soil", // the .soil document the run is for
  "state":      "running",                   // "running" | "done" | "cancelled" | "skipped"
  "statements": 5,                            // statements executed (0 until known)
  "violated":   1,                            // invariants violated in the final state
  "refused":    0,                            // refused/errored statements
  "millis":     42                            // wall-clock duration (0 for running/skipped)
}
```

Sequence for a normal save: one `running`, then one terminal
(`done` / `skipped`). `skipped` is sent when there is no attached model, the
model is outside the workspace, the script fails `validateSoil` or the budget, or
a size gate trips (model over 1 MB, or script over the document limit). A run that
is superseded by a newer save publishes nothing (the newer run's statuses are the
ones the client sees).

## The observer feed (task N5)

A read-only, versioned event feed so a **display plugin** (class diagram, state
view, invariant board) can watch the model without being an MCP client and
without any AI. It is **off by default** and opt-in through three settings:

| Setting | Default | Meaning |
| --- | --- | --- |
| `observer.enabled` | `false` | Serve the feed on a loopback WebSocket. |
| `observer.port` | `0` | TCP port on `127.0.0.1` (`0` = ephemeral). |
| `observer.maxMessageBytes` | `262144` | Largest frame sent or accepted. |

When `observer.enabled` is false the server opens no socket and sends nothing, so
LSP and MCP behaviour is byte-identical to a build without the feed.

### Discovery

When the feed is enabled, `initialize` advertises it under
`capabilities.experimental.observerFeed` so a client need not guess the port:

```jsonc
"experimental": {
  "useCustomNotifications": ["use/liveStatus", "use/observerEvent"],
  "observerFeed": {
    "enabled": true,
    "transport": "websocket",
    "address": "127.0.0.1",
    "port": 51234,          // the bound port (ephemeral when observer.port is 0)
    "protocolVersion": 1
  }
}
```

### Transport and safety

* **WebSocket, loopback only.** The server binds `127.0.0.1`; a non-loopback peer
  or a browser cross-origin handshake (`Origin` header) is refused. The feed is
  **read-only**: the only client message it acts on is the literal text
  `snapshot` (rate-limited per connection); nothing a client sends can change
  the model.
* **Bounded.** Inbound and outbound frames exceeding `observer.maxMessageBytes`
  are rejected (oversized or malformed inbound frames close that connection;
  oversized outbound frames are skipped with a log notice). Each connection has
  a bounded outbound queue; a **slow consumer** is dropped (with a
  `window/logMessage` notice) rather than blocking the host.

### Messages

Every message is a JSON text frame with a versioned envelope. `seq` increases
monotonically so a display can detect gaps; `hash` is the model's content hash so
a display can tell which model a message is about:

```jsonc
{
  "version":   1,
  "seq":       7,
  "hash":      "ab12…",          // model content hash, "empty" before a load
  "kind":      "invariantStatus", // see below
  "timestamp": 1730930000000,
  "payload":   { /* kind-specific */ }
}
```

`kind` is one of:

* `modelLoaded` — `{model, hash}`, sent once per distinct model hash;
* `transition` — one protocol state-machine transition `{machine, source, target[, object]}`;
* `objectState` — the `use://state` document (objects, links, hash);
* `invariantStatus` — the `use://invariants` document (name, status, offenders);
* `scriptRun` — `{uri, state, statements, violated, refused, millis}`;
* `snapshot` — the greeting on connect and the reply to a `snapshot` request:
  `{modelLoaded, objectState, invariantStatus, seq}` carrying the latest of each.

These are rendered from the same host documents as the MCP `use://state`,
`use://invariants` and `use://events` resources — one source, two faces.

### Snapshot on connect

A newly accepted connection receives a `snapshot` envelope immediately. A client
that joined late or detected a `seq` gap can send the literal text `snapshot` to
get a fresh one, without replaying history.

### Optional LSP mirror

When the feed is enabled, each envelope is also sent as the custom LSP
notification `use/observerEvent` (declared under `experimental` above), so a
client that prefers the LSP channel to a second socket can display the same
stream. A client that does not know the notification ignores it; it is never sent
with the feed off.
