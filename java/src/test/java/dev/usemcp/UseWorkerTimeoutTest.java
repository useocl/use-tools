package dev.usemcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static java.util.concurrent.TimeUnit.SECONDS;

import dev.usemcp.host.HostException;
import dev.usemcp.host.UseHost;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * J03 worker-timeout tests. A call that will not stop within the per-call
 * timeout returns {@code Timeout}, the stuck host is discarded, and the very
 * next call is served by a fresh host.
 */
@Timeout(value = 30, unit = SECONDS)
class UseWorkerTimeoutTest {

    @Test
    void runawayCallTimesOutAndNextCallWorks() {
        AtomicInteger built = new AtomicInteger(0);
        UseWorker worker = new UseWorker(() -> {
            built.incrementAndGet();
            return new UseHost();
        }, Duration.ofSeconds(2));
        try {
            long t0 = System.nanoTime();
            HostException ex = assertThrows(HostException.class, () ->
                    worker.submit(host -> {
                        // A busy loop that honours interruption, standing in for a
                        // statement loop that runs past the timeout.
                        while (!Thread.currentThread().isInterrupted()) {
                            // spin; also sleep briefly so the JVM can deliver the interrupt
                            try {
                                Thread.sleep(5);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                        }
                        return "done";
                    }));
            long ms = (System.nanoTime() - t0) / 1_000_000;
            assertEquals(HostException.TIMEOUT, ex.type(), ex.getMessage());
            assertTrue(ms >= 1800, "should have waited ~2 s, was " + ms + " ms");
            assertTrue(ms < 6000, "timeout must not overrun badly, was " + ms + " ms");
            assertEquals(1, built.get(), "only the first host built so far");

            // The next call is served by a freshly rebuilt host.
            String r = worker.submit(host -> "ok");
            assertEquals("ok", r);
            assertEquals(2, built.get(), "a second host was rebuilt after the timeout");
        } finally {
            worker.close();
        }
    }

    @Test
    void queuedCallerWaitsAtMostTheTimeout() throws Exception {
        UseWorker worker = new UseWorker(UseHost::new, Duration.ofSeconds(2));
        try {
            // Occupy the single worker thread with a runaway call on another thread.
            Thread hog = new Thread(() -> {
                try {
                    worker.submit(host -> {
                        while (!Thread.currentThread().isInterrupted()) {
                            try {
                                Thread.sleep(5);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                        }
                        return null;
                    });
                } catch (HostException ignore) {
                    // expected Timeout
                }
            }, "hog");
            hog.start();
            // Give the hog a moment to occupy the worker.
            Thread.sleep(200);

            long t0 = System.nanoTime();
            HostException ex = assertThrows(HostException.class, () -> worker.submit(host -> "ok"));
            long ms = (System.nanoTime() - t0) / 1_000_000;
            // The queued caller's own get() times out within the timeout window.
            assertEquals(HostException.TIMEOUT, ex.type());
            assertTrue(ms <= 4000, "a queued caller must wait at most ~timeout, was " + ms + " ms");
            hog.join(5000);
        } finally {
            worker.close();
        }
    }
}
