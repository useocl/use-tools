# use-mcp-java host notes

## L0: multi-module split (use-host has no MCP/LSP dependency)

The reusable USE host (`package dev.usemcp.host`) moved from `java/` into its
own module `use-host` (via `git mv`, history kept), so both the MCP server
(`java/`) and the LSP server (`use-lsp/`) can embed it. The build is now a Maven
reactor with a parent/aggregator `pom.xml` at the repo root owning all shared
versions and the surefire `-Djava.awt.headless=true` argLine; child poms repeat
none of them. The server's shaded jar is unchanged: `java/target/use-mcp-java.jar`,
main class `dev.usemcp.Main`.

`use-host` deliberately pulls in **only USE core, its six libraries and JUnit
(test)** — no MCP, no LSP, no Jackson. Verified with
`mvn -q dependency:tree -pl use-host`:

```
dev.usemcp:use-host:jar:0.0.1-SNAPSHOT
+- org.tzi.use:use-core:jar:7.5.0:compile
+- com.google.guava:guava:jar:33.5.0-jre:compile
|  +- com.google.guava:failureaccess:jar:1.0.3:compile
|  +- com.google.guava:listenablefuture:jar:9999.0-empty-to-avoid-conflict-with-guava:compile
|  +- org.jspecify:jspecify:jar:1.0.0:compile
|  +- com.google.errorprone:error_prone_annotations:jar:2.41.0:compile
|  \- com.google.j2objc:j2objc-annotations:jar:3.1:compile
+- org.antlr:antlr-runtime:jar:3.5.3:compile
+- jline:jline:jar:2.14.6:compile
+- com.googlecode.combinatoricslib:combinatoricslib:jar:2.3:compile
+- com.ximpleware:vtd-xml:jar:2.13.4:compile
+- org.eclipse.jdt:org.eclipse.jdt.annotation:jar:2.2.600:compile
\- org.junit.jupiter:junit-jupiter:jar:5.10.2:test (+ its own test-scope transitive deps)
```

The only compile-scope roots are USE core and the six libraries USE core itself
declares; guava's extra entries above are guava's own transitive deps, not new
direct ones. `use-lsp` adds Eclipse LSP4J 0.24.0 (`org.eclipse.lsp4j` +
`org.eclipse.lsp4j.jsonrpc`) on top of `use-host`.

## J01b: pre-flight check, estimate and bounds for SOIL scripts

### The problem (inference, confirmed)
A 2 MB SOIL script once ran for 599 s. The inference in the task — that the
host evaluated *every* invariant after *every* statement, so cost grew with
`statements x invariants x objects` — is confirmed by measurement below. With a
growing object population the per-statement path is O(statements x objects) =
O(n^2); coalescing invariant evaluation to once at the end removes the inner
factor.

### Four layers now guarding `runSoil`
1. **Syntax pre-flight** (`validateSoil`): parse the whole script with
   `SoilCompiler.constructAST` (no model, no state, nothing executed); report
   `statements`, `loops`, `max_nesting`, structured `errors`, and an upper-bound
   `estimate.cost_units`.
2. **Budget** (`ScriptBudget`): `MAX_BYTES=262144`, `MAX_STATEMENTS=5000`,
   `MAX_NESTING=3`, `MAX_COST_UNITS=5_000_000`. A script over any limit, or with
   a syntax error, is refused **before any statement executes** (a `ValueError`
   `HostException` naming the limit, or `ok:false, statements_executed:0` plus
   the `errors` list for a syntax error). A failed script is never half-run.
3. **Deadline** (`setDeadline`, default 60 s): checked before each statement;
   on expiry — or on `Thread.interrupt()` — the run stops with `ok:false`,
   `error.type = "Timeout"`, `statements_executed N`, and **keeps the state the
   executed prefix produced** (the session stays usable; the prefix is visible
   in `get_state`).
4. **Coalesced invariants**: per-statement invariant evaluation (for
   `StatementDelta`s) happens only while a script has at most 200 statements.
   Above that, invariants are evaluated once after the last statement and a
   single delta is emitted with `coalesced = true` and `covers = N`.

### `cost_units`
`cost_units = statements x max(1, objects)^max(1, loopNesting)`, where `objects`
is the current population size at validation time. It is a deliberate **upper
bound**, not a prediction: later statements create objects that earlier ones do
not see, and the semantic step (`constructStatement`) cannot be done exactly in
advance. The `estimate.note` says so.

## Measured

Environment: `mvn -q test` on the J01b worktree (Linux, Java 21, headless),
`smoke.use` model (1 class, 1 invariant). Scripts create a **growing** object
population (`!new Item('i<k>')` x N), which is the shape that reproduces the
O(n^2) pathology. Times are a single warmed run per cell (JIT warmed with one
prior statement); they vary a little run to run but the ratio is stable.

| statements | per-statement eval | coalesced eval | speed-up |
|-----------:|-------------------:|---------------:|---------:|
| 200        | 46 ms              | 30 ms          | ~1.5x    |
| 1000       | 129 ms             | 25 ms          | ~5x      |
| 4000       | 467 ms             | 45 ms          | ~10x     |

Observations:
- The per-statement column grows super-linearly (≈ O(n^2)) because every
  statement re-evaluates the invariant over the whole, growing population; the
  coalesced column stays roughly flat because the invariant is evaluated once.
- At 4000 statements the coalesced path finishes in ~45 ms, far under the 20 s
  budget the acceptance test allows. The per-statement path at the same size is
  already ~10x slower on a trivial 1-invariant model; on the original 2 MB /
  many-invariant / large-population script this factor is what turned seconds
  into ~599 s.
- 200 is the per-statement/coalesced threshold
  (`ScriptBudget.PER_STATEMENT_DELTA_LIMIT`): at or below it callers still get a
  delta after every statement; above it they get one coalesced delta.

### Notes on the J01 amendments fixed alongside
- **Duplicate refusal**: USE invokes the registered `PPCHandler` for *every*
  operation call, pass or fail. The original handler unconditionally recorded a
  refusal and threw, so a *passing* `deposit(5)` after a failed `withdraw(100)`
  was reported as a second (empty-condition) refusal. Fixed by only
  recording/throwing when `getFailedPreConditions()` /
  `getFailedPostConditions()` is non-empty.
- **`violated` vs `undefined`**: after `!new Item('a')` (with `n` unset) USE's
  own verdict for `Item::nonNeg` is **violated** with offender `a`
  (undefined-for-an-instance is USE's `violated`); `undefined` is reserved for
  an invariant expression that is undefined as a whole. The delta/check test
  expectations were corrected to match USE.
