package dev.usemcp.lsp;

/**
 * Payload of the {@code use/liveStatus} notification (task L3). A client can use
 * it to show a spinner and a one-line summary of a live run.
 *
 * @param uri        the {@code .soil} document the run is for
 * @param state      one of {@code running}, {@code done}, {@code cancelled},
 *                   {@code skipped}
 * @param statements number of statements executed (0 until known)
 * @param violated   number of invariants violated in the final state
 * @param refused    number of refused/errored statements
 * @param millis     wall-clock duration of the run in milliseconds (0 for
 *                   {@code running}/{@code skipped})
 */
public record LiveStatus(String uri, String state, int statements,
                         int violated, int refused, long millis) {

    /** The four legal states, as constants to avoid typos. */
    public static final String RUNNING = "running";
    public static final String DONE = "done";
    public static final String CANCELLED = "cancelled";
    public static final String SKIPPED = "skipped";
}
