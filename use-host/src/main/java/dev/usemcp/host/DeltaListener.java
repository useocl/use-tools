package dev.usemcp.host;

/**
 * Receives a {@link StatementDelta} after each executed SOIL statement. J04
 * will implement this to push MCP notifications; the host tests use a small
 * recording listener.
 *
 * <p>Called on the same thread that drives {@link UseHost}; implementations
 * must not block.
 */
@FunctionalInterface
public interface DeltaListener {
    void onDelta(StatementDelta delta);
}
