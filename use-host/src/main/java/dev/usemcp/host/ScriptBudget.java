package dev.usemcp.host;

/**
 * Hard limits for SOIL scripts, kept in one place so the pre-flight check
 * ({@link UseHost#validateSoil(String)}) and the bounded executor
 * ({@link UseHost#runSoil(String, boolean)}) agree on exactly the same numbers.
 *
 * <p>A script that exceeds any of these limits, or that fails to parse, is
 * refused <b>before any statement executes</b>: a large or complex script must
 * never be half-run. See J01b for the rationale (a 2&nbsp;MB script once ran for
 * 599&nbsp;s because the host evaluated every invariant after every statement).
 *
 * <ul>
 *   <li>{@link #MAX_BYTES} caps the raw script size (UTF-8 bytes).</li>
 *   <li>{@link #MAX_STATEMENTS} caps the number of AST statement nodes.</li>
 *   <li>{@link #MAX_NESTING} caps the deepest nesting of loop/conditional nodes.</li>
 *   <li>{@link #MAX_COST_UNITS} caps the upper-bound cost heuristic
 *       {@code statements x max(1, objects)^max(1, loopNesting)}.</li>
 *   <li>{@link #MAX_LOOP_ASSIGNMENTS} caps the variable assignments one
 *       {@code runSoil} call may perform (counted at run time inside loops; J10).</li>
 * </ul>
 *
 * <p>This class is intentionally tiny and dependency-free so the J01b mutation
 * self-check can copy it into a temporary source tree with one constant changed,
 * compile it, and prove the budget test fails against the altered copy.
 */
public final class ScriptBudget {

    /** Maximum raw script size in UTF-8 bytes (256 KiB). */
    public static final int MAX_BYTES = 262144;

    /** Maximum number of AST statement nodes. */
    public static final int MAX_STATEMENTS = 5000;

    /** Maximum nesting depth of loop/conditional nodes. */
    public static final int MAX_NESTING = 3;

    /** Maximum value of the cost heuristic (upper bound, not a prediction). */
    public static final long MAX_COST_UNITS = 5_000_000L;

    /**
     * Maximum variable assignments per {@code runSoil} call (J10). A single-line
     * {@code !while} is one statement, so the statement count and the between-statement
     * deadline cannot bound it; the run-time guard counts assignments and ends the run
     * with a {@code BudgetExceeded} error (executed prefix kept) when this is exceeded.
     */
    public static final long MAX_LOOP_ASSIGNMENTS = 5_000_000L;

    /**
     * Threshold above which per-statement invariant evaluation is replaced by a
     * single coalesced evaluation after the last statement. At or below this
     * count every statement gets its own {@link StatementDelta}.
     */
    public static final int PER_STATEMENT_DELTA_LIMIT = 200;

    private ScriptBudget() {
    }
}
