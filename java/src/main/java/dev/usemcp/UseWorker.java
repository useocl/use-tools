package dev.usemcp;

import dev.usemcp.host.HostException;
import dev.usemcp.host.UseHost;

import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Runs every {@link UseHost} operation on a single dedicated thread, with a
 * per-call wall-clock timeout.
 *
 * <p>{@link UseHost} is not thread-safe: USE core holds mutable per-{@code
 * MSystem} state, so all access must be confined to one thread. MCP tool calls
 * may arrive on different Reactor threads, so each call is submitted to this
 * worker's single-thread executor and the caller blocks for the result.
 *
 * <p><strong>Timeout and discard.</strong> Each {@link #submit} caps its wait at
 * the configured timeout (default 120&nbsp;s; see {@code USE_MCP_TIMEOUT}).
 * Because the executor is single-threaded, a queued caller's {@code get} covers
 * both its queue wait and its execution, so no caller ever blocks for longer
 * than the timeout. When a call does not finish in time the worker:
 * <ol>
 *   <li>interrupts the worker thread (the host honours {@code Thread.interrupt}
 *       between SOIL statements);</li>
 *   <li>marks the current host as poisoned and shuts the executor down, so the
 *       possibly-stuck thread is abandoned rather than reused;</li>
 *   <li>throws {@link HostException} of type {@link HostException#TIMEOUT}.</li>
 * </ol>
 * The <em>next</em> {@link #submit} transparently builds a fresh host on a fresh
 * executor, so the server recovers without a restart. A timed-out run therefore
 * discards all state; the next {@code use_load_model} starts clean.
 */
public final class UseWorker implements AutoCloseable {

    private static final ThreadFactory THREAD_FACTORY = r -> {
        Thread t = new Thread(r, "use-host-worker");
        t.setDaemon(true);
        return t;
    };

    private final Supplier<UseHost> hostFactory;
    private final Duration timeout;

    // Mutable because a timeout discards the host+executor and the next call
    // rebuilds them. Guarded by the lock below (submit is the only caller).
    private UseHost host;
    private ExecutorService executor;
    private boolean poisoned;
    private final Object lock = new Object();

    public UseWorker() {
        this(UseHost::new, Duration.ofSeconds(120));
    }

    public UseWorker(UseHost host) {
        this(() -> host, Duration.ofSeconds(120));
    }

    public UseWorker(Supplier<UseHost> hostFactory, Duration timeout) {
        this.hostFactory = hostFactory;
        this.timeout = (timeout == null || timeout.isZero() || timeout.isNegative())
                ? Duration.ofSeconds(120) : timeout;
        rebuild();
    }

    /** The per-call timeout this worker enforces. */
    public Duration timeout() {
        return timeout;
    }

    /** (Re)create the host and its single-thread executor. Must hold {@link #lock}. */
    private void rebuild() {
        this.host = hostFactory.get();
        this.executor = Executors.newSingleThreadExecutor(THREAD_FACTORY);
        this.poisoned = false;
    }

    /**
     * Run {@code work} against the {@link UseHost} on the worker thread and
     * return its result. Blocks until the work completes or the per-call timeout
     * expires.
     *
     * @throws HostException if the host throws (rethrown verbatim), on timeout
     *                       (type {@code Timeout}), or wrapping any other failure
     *                       as {@code UseError}
     */
    public <T> T submit(Function<UseHost, T> work) {
        final ExecutorService ex;
        final UseHost h;
        synchronized (lock) {
            if (poisoned) {
                // A previous call timed out and poisoned the host: rebuild before
                // serving this one, so the session starts clean.
                rebuild();
            }
            ex = this.executor;
            h = this.host;
        }

        Future<T> future = ex.submit(() -> work.apply(h));
        try {
            return future.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException te) {
            // The call did not stop in time. Interrupt the worker thread, poison
            // this host so the next call rebuilds, and abandon the executor.
            future.cancel(true);
            synchronized (lock) {
                this.poisoned = true;
                ex.shutdownNow();
            }
            throw new HostException(HostException.TIMEOUT,
                    "operation exceeded the " + timeout.toSeconds()
                            + "s timeout; the session was discarded, load a model to continue");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new HostException(HostException.USE_ERROR,
                    "interrupted while awaiting host operation", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof HostException he) {
                throw he;
            }
            if (cause instanceof RuntimeException re) {
                throw new HostException(HostException.USE_ERROR,
                        re.getMessage() == null ? re.toString() : re.getMessage(), re);
            }
            throw new HostException(HostException.USE_ERROR,
                    cause == null ? "unknown host failure" : cause.toString(), cause);
        }
    }

    @Override
    public void close() {
        final ExecutorService ex;
        final UseHost h;
        synchronized (lock) {
            ex = this.executor;
            h = this.host;
        }
        try {
            if (!ex.isShutdown()) {
                ex.submit(h::close).get(5, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException e) {
            // best effort on shutdown
        } finally {
            ex.shutdownNow();
        }
    }
}
