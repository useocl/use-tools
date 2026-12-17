package dev.usemcp.host;

/**
 * An error raised by {@link UseHost}. The {@link #type} mirrors the error
 * taxonomy of the Python reference interface ({@code vendor/agent-interface}):
 * {@code ValueError} (bad request state, e.g. no model loaded),
 * {@code FileNotFoundError} (a model file does not exist), and {@code UseError}
 * (USE itself refused to compile or evaluate something).
 *
 * <p>The {@code type} is carried as a string rather than a subclass so that it
 * maps directly onto the JSON {@code error.type} field the MCP layer (J04) will
 * emit, matching the Python results verbatim.
 */
public final class HostException extends RuntimeException {

    /** Request is not valid in the current state (for example: no model loaded). */
    public static final String VALUE_ERROR = "ValueError";
    /** A referenced file does not exist. */
    public static final String FILE_NOT_FOUND = "FileNotFoundError";
    /** USE refused to compile or evaluate the input. */
    public static final String USE_ERROR = "UseError";
    /** A path argument was refused by {@code PathPolicy} (outside roots, bad suffix, ...). */
    public static final String PATH_REFUSED = "PathRefused";
    /** A call exceeded its per-call wall-clock timeout. */
    public static final String TIMEOUT = "Timeout";

    private final String type;

    public HostException(String type, String message) {
        super(message);
        this.type = type;
    }

    public HostException(String type, String message, Throwable cause) {
        super(message, cause);
        this.type = type;
    }

    /** The error category: {@code ValueError}, {@code FileNotFoundError} or {@code UseError}. */
    public String type() {
        return type;
    }

    @Override
    public String toString() {
        return "HostException[" + type + "]: " + getMessage();
    }
}
