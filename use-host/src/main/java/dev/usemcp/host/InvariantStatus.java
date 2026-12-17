package dev.usemcp.host;

import java.util.List;

/**
 * The evaluated status of a single class invariant at a point in time.
 *
 * <p>{@code status} is one of {@link #SATISFIED}, {@link #VIOLATED} or
 * {@link #UNDEFINED}. An invariant whose body evaluates to {@code false} is
 * {@code violated}; one whose body evaluates to {@code null}/undefined (for
 * example because an attribute it reads has not been set) is {@code undefined}.
 * For the purposes of {@link UseHost#check(boolean)}, {@code undefined} counts
 * as a violation.
 *
 * <p>{@code offenders} lists the names of the instances that violate the
 * invariant (empty when satisfied, or when the invariant is undefined and USE
 * cannot attribute it to specific instances).
 *
 * @param name      the invariant's qualified name, e.g. {@code Account::nonNegativeBalance}
 * @param status    one of {@code satisfied}, {@code violated}, {@code undefined}
 * @param offenders names of violating instances (never {@code null})
 */
public record InvariantStatus(String name, String status, List<String> offenders) {

    public static final String SATISFIED = "satisfied";
    public static final String VIOLATED = "violated";
    public static final String UNDEFINED = "undefined";

    public InvariantStatus {
        offenders = offenders == null ? List.of() : List.copyOf(offenders);
    }

    /** True when this status counts as a failure in a check (violated or undefined). */
    public boolean isFailure() {
        return VIOLATED.equals(status) || UNDEFINED.equals(status);
    }
}
