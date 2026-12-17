package dev.usemcp.host;

import java.util.List;

/**
 * Records how invariant statuses changed as a side effect of executing one SOIL
 * statement. After each executed statement {@link UseHost#runSoil} re-evaluates
 * every class invariant, compares with the status held before the statement,
 * and produces one {@code StatementDelta} describing the invariants whose status
 * changed.
 *
 * <p>For large scripts (more than {@link ScriptBudget#PER_STATEMENT_DELTA_LIMIT}
 * statements) per-statement evaluation is too expensive, so invariants are
 * evaluated once after the last statement and a single delta is emitted with
 * {@code coalesced = true} and {@code covers} set to the number of statements it
 * summarises.
 *
 * @param statementIndex 1-based index of the statement within the run (the last
 *                       executed statement's index when {@code coalesced})
 * @param statement      the SOIL text of the statement (a marker when {@code coalesced})
 * @param changes        the invariants whose status changed (never {@code null})
 * @param coalesced      whether this delta summarises several statements at once
 * @param covers         number of statements this delta covers (1 unless {@code coalesced})
 */
public record StatementDelta(int statementIndex, String statement,
                             List<Change> changes, boolean coalesced, int covers) {

    public StatementDelta {
        changes = changes == null ? List.of() : List.copyOf(changes);
    }

    /** Convenience constructor for a non-coalesced, single-statement delta. */
    public StatementDelta(int statementIndex, String statement, List<Change> changes) {
        this(statementIndex, statement, changes, false, 1);
    }

    /**
     * A single invariant's status transition.
     *
     * @param invariant the invariant's qualified name
     * @param from      previous status ({@code satisfied|violated|undefined}), or {@code null} if newly seen
     * @param to        new status
     */
    public record Change(String invariant, String from, String to) {}
}
