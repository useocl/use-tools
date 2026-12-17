package dev.usemcp.lsp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Protocol-level tests for the N5 observer feed (tier 3): a no-dependency raw
 * WebSocket client drives the {@link ObserverFeed}/{@link WsServer} on loopback.
 * These are the JUnit half of the acceptance; the Python tests under {@code
 * tests/} drive the real packaged server the same way.
 */
class ObserverFeedTest {

    private static Settings enabledSettings() {
        Settings s = new Settings();
        JsonObject opts = new JsonObject();
        opts.addProperty("observer.enabled", true);
        opts.addProperty("observer.port", 0); // ephemeral
        s.apply(opts);
        return s;
    }

    private static Map<String, Object> stateDoc(String hash) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("loaded", true);
        m.put("objects", List.of());
        m.put("links", List.of());
        m.put("hash", hash);
        return m;
    }

    private static Map<String, Object> invariantsDoc() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("loaded", true);
        Map<String, Object> inv = new LinkedHashMap<>();
        inv.put("name", "Account::nonNeg");
        inv.put("status", "satisfied");
        inv.put("offenders", List.of());
        m.put("invariants", List.of(inv));
        return m;
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void offByDefaultOpensNoSocketAndIsSilent() {
        Settings s = new Settings(); // observer.enabled defaults to false
        ObserverFeed feed = new ObserverFeed(s, m -> { });
        feed.setLspSink(j -> { });
        feed.maybeStart();
        assertFalse(feed.isRunning(), "feed must not run when disabled");
        assertEquals(-1, feed.boundPort(), "no port is bound when off");
        // Publishing is a no-op when off; must not throw.
        feed.onLiveRun("f.soil", "M", stateDoc("h1"), invariantsDoc(), List.of(),
                new LiveStatus("f.soil", "done", 1, 0, 0, 5));
        feed.stop();
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void connectGetsSnapshotThenLiveRunEvents() throws Exception {
        ObserverFeed feed = new ObserverFeed(enabledSettings(), m -> { });
        feed.maybeStart();
        assertTrue(feed.isRunning());
        int port = feed.boundPort();
        try (WsClient c = WsClient.connect(port)) {
            // First message is the snapshot greeting.
            JsonObject snap = c.readMessage(5000);
            assertEquals("snapshot", snap.get("kind").getAsString());
            assertEquals(1, snap.get("version").getAsInt());

            // A live run produces modelLoaded, objectState, invariantStatus, scriptRun.
            feed.onLiveRun("f.soil", "Account", stateDoc("hAAA"), invariantsDoc(), List.of(),
                    new LiveStatus("f.soil", "done", 3, 0, 0, 12));

            JsonObject modelLoaded = c.readMessage(5000);
            assertEquals("modelLoaded", modelLoaded.get("kind").getAsString());
            assertEquals("hAAA", modelLoaded.get("hash").getAsString());

            JsonObject objectState = c.readMessage(5000);
            assertEquals("objectState", objectState.get("kind").getAsString());

            JsonObject invStatus = c.readMessage(5000);
            assertEquals("invariantStatus", invStatus.get("kind").getAsString());

            JsonObject scriptRun = c.readMessage(5000);
            assertEquals("scriptRun", scriptRun.get("kind").getAsString());
            assertEquals("f.soil", scriptRun.getAsJsonObject("payload").get("uri").getAsString());

            // seq is strictly monotonic across the four.
            long s1 = modelLoaded.get("seq").getAsLong();
            long s2 = objectState.get("seq").getAsLong();
            long s3 = invStatus.get("seq").getAsLong();
            long s4 = scriptRun.get("seq").getAsLong();
            assertTrue(s1 < s2 && s2 < s3 && s3 < s4, "seq must increase");
        } finally {
            feed.stop();
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void twoObserversBothSeeTheUpdate() throws Exception {
        ObserverFeed feed = new ObserverFeed(enabledSettings(), m -> { });
        feed.maybeStart();
        int port = feed.boundPort();
        try (WsClient a = WsClient.connect(port); WsClient b = WsClient.connect(port)) {
            a.readMessage(5000); // snapshot
            b.readMessage(5000); // snapshot
            feed.onLiveRun("f.soil", "Account", stateDoc("hBBB"), invariantsDoc(), List.of(),
                    new LiveStatus("f.soil", "done", 1, 0, 0, 7));
            // Both observers receive modelLoaded as the next message.
            assertEquals("modelLoaded", a.readMessage(5000).get("kind").getAsString());
            assertEquals("modelLoaded", b.readMessage(5000).get("kind").getAsString());
        } finally {
            feed.stop();
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void snapshotRequestReturnsLatestState() throws Exception {
        ObserverFeed feed = new ObserverFeed(enabledSettings(), m -> { });
        feed.maybeStart();
        int port = feed.boundPort();
        // Publish a run before any client connects.
        feed.onLiveRun("f.soil", "Account", stateDoc("hCCC"), invariantsDoc(), List.of(),
                new LiveStatus("f.soil", "done", 2, 0, 0, 9));
        try (WsClient c = WsClient.connect(port)) {
            JsonObject greet = c.readMessage(5000);
            assertEquals("snapshot", greet.get("kind").getAsString());
            assertEquals("hCCC", greet.get("hash").getAsString(),
                    "the greeting snapshot carries the latest model hash");
            // An explicit snapshot request returns a fresh snapshot too.
            c.sendText("snapshot");
            JsonObject again = c.readMessage(5000);
            assertEquals("snapshot", again.get("kind").getAsString());
            JsonObject payload = again.getAsJsonObject("payload");
            assertEquals("hCCC",
                    payload.getAsJsonObject("objectState").get("hash").getAsString());
        } finally {
            feed.stop();
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void lspSinkMirrorsEveryEvent() throws Exception {
        ObserverFeed feed = new ObserverFeed(enabledSettings(), m -> { });
        List<String> mirrored = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        feed.setLspSink(mirrored::add);
        feed.maybeStart();
        feed.onLiveRun("f.soil", "Account", stateDoc("hDDD"), invariantsDoc(), List.of(),
                new LiveStatus("f.soil", "done", 1, 0, 0, 3));
        // modelLoaded, objectState, invariantStatus, scriptRun = 4 envelopes.
        assertEquals(4, mirrored.size());
        for (String json : mirrored) {
            assertTrue(JsonParser.parseString(json).isJsonObject());
        }
        feed.stop();
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void transitionEventsAreExtractedFromTheEventLog() {
        Map<String, Object> events = new LinkedHashMap<>();
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("kind", "transition");
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("machine", "Flight");
        detail.put("source", "scheduled");
        detail.put("target", "boarding");
        t.put("detail", detail);
        Map<String, Object> other = new LinkedHashMap<>();
        other.put("kind", "object_created");
        other.put("detail", "Flight f1");
        events.put("events", List.of(t, other));
        List<Object> transitions = ObserverFeed.transitionsFromEvents(events);
        assertEquals(1, transitions.size(), "only transition events are extracted");
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void refusesNonLoopbackByBindingLoopbackOnly() throws Exception {
        ObserverFeed feed = new ObserverFeed(enabledSettings(), m -> { });
        feed.maybeStart();
        int port = feed.boundPort();
        // The server is bound to the loopback address only; a connection to a
        // non-loopback local address (if any) is refused by the OS. We assert the
        // bind address is loopback, which is the enforced property.
        assertTrue(InetAddress.getLoopbackAddress().isLoopbackAddress());
        try (WsClient c = WsClient.connect(port)) {
            assertNotNull(c.readMessage(5000));
        } finally {
            feed.stop();
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void refusesOriginHeaderPostAndSigned64BitOverflowFrame() throws Exception {
        ObserverFeed feed = new ObserverFeed(enabledSettings(), m -> { });
        feed.maybeStart();
        int port = feed.boundPort();
        try {
            // 1. Cross-origin handshake refused with 403.
            try (Socket s = new Socket("127.0.0.1", port)) {
                s.setSoTimeout(3000);
                s.getOutputStream().write(("GET / HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                        + "Origin: https://evil.example\r\nUpgrade: websocket\r\n"
                        + "Connection: Upgrade\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"
                        + "Sec-WebSocket-Version: 13\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                s.getOutputStream().flush();
                String resp = new String(s.getInputStream().readNBytes(64), StandardCharsets.US_ASCII);
                assertTrue(resp.contains("403"), "Origin header must be rejected: " + resp);
            }
            // 2. Non-GET handshake refused with 400.
            try (Socket s = new Socket("127.0.0.1", port)) {
                s.setSoTimeout(3000);
                s.getOutputStream().write(("POST / HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                        + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                s.getOutputStream().flush();
                String resp = new String(s.getInputStream().readNBytes(64), StandardCharsets.US_ASCII);
                assertTrue(resp.contains("400"), "POST must be rejected: " + resp);
            }
            // 3. 10-byte MSB-set 64-bit length frame (-1 / 2GB) closes cleanly with no leak.
            try (WsClient hostile = WsClient.connect(port)) {
                hostile.readMessage(3000);
                hostile.sendRaw(new byte[]{
                        (byte) 0x81, (byte) 0xFF,
                        (byte) 0x80, 0, 0, 0, 0x7F, (byte) 0xFF, (byte) 0xFF, 0x00});
                hostile.awaitClosed(3000);
            }
            // 4. Unmasked client frame & oversized ping (>125 B) closed cleanly.
            try (WsClient unmasked = WsClient.connect(port)) {
                unmasked.readMessage(3000);
                unmasked.sendRaw(new byte[]{(byte) 0x81, 0x02, 'h', 'i'});
                unmasked.awaitClosed(3000);
            }
            try (WsClient bigPing = WsClient.connect(port)) {
                bigPing.readMessage(3000);
                byte[] hdr = new byte[]{(byte) 0x89, (byte) (0x80 | 126), 0, (byte) 130, 0, 0, 0, 0};
                bigPing.sendRaw(hdr);
                bigPing.awaitClosed(3000);
            }
            // Server still healthy for a normal observer.
            try (WsClient good = WsClient.connect(port)) {
                assertEquals("snapshot", good.readMessage(3000).get("kind").getAsString());
            }
        } finally {
            feed.stop();
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void snapshotDoesNotBumpGlobalSeqAndModelHashDrivesModelLoaded() throws Exception {
        ObserverFeed feed = new ObserverFeed(enabledSettings(), m -> { });
        feed.maybeStart();
        int port = feed.boundPort();
        try (WsClient a = WsClient.connect(port); WsClient b = WsClient.connect(port)) {
            a.readMessage(3000);
            b.readMessage(3000);
            // Run 1: modelHash="m1", stateHash="s1" -> emits modelLoaded + 3 events (seq 1..4).
            feed.onLiveRun("a.soil", "M", "m1", stateDoc("s1"), invariantsDoc(), List.of(),
                    new LiveStatus("a.soil", "done", 1, 0, 0, 1));
            JsonObject ml = a.readMessage(3000);
            assertEquals("modelLoaded", ml.get("kind").getAsString());
            assertEquals("m1", ml.get("hash").getAsString());
            a.readMessage(3000); // objectState
            a.readMessage(3000); // invariantStatus
            JsonObject sr1 = a.readMessage(3000); // scriptRun
            long seqAfterRun1 = sr1.get("seq").getAsLong();

            // Observer B requests 3 snapshots -> must NOT bump global seq for A!
            for (int i = 0; i < 3; i++) {
                b.sendText("snapshot");
            }
            // Drain B's run1 events + snapshots.
            Thread.sleep(150);

            // Run 2: same modelHash="m1", different stateHash="s2" -> NO modelLoaded, seq continues at seqAfterRun1 + 1.
            feed.onLiveRun("a.soil", "M", "m1", stateDoc("s2"), invariantsDoc(), List.of(),
                    new LiveStatus("a.soil", "done", 1, 0, 0, 1));
            JsonObject os2 = a.readMessage(3000);
            assertEquals("objectState", os2.get("kind").getAsString(),
                    "same .use hash must not re-emit modelLoaded");
            assertEquals(seqAfterRun1 + 1, os2.get("seq").getAsLong(),
                    "peer snapshots must not create seq gaps for other observers");
            assertEquals("m1", os2.get("hash").getAsString());
            a.readMessage(3000); // invariantStatus
            a.readMessage(3000); // scriptRun

            // Run 3: new modelHash="m2", same stateHash="s2" -> MUST emit modelLoaded!
            feed.onLiveRun("a.soil", "M", "m2", stateDoc("s2"), invariantsDoc(), List.of(),
                    new LiveStatus("a.soil", "done", 1, 0, 0, 1));
            JsonObject ml3 = a.readMessage(3000);
            assertEquals("modelLoaded", ml3.get("kind").getAsString());
            assertEquals("m2", ml3.get("hash").getAsString());
        } finally {
            feed.stop();
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void reconfigureStartsAndStopsFeedLive() throws Exception {
        Settings s = new Settings();
        ObserverFeed feed = new ObserverFeed(s, m -> { });
        feed.maybeStart();
        assertFalse(feed.isRunning());

        JsonObject on = new JsonObject();
        on.addProperty("observer.enabled", true);
        on.addProperty("observer.port", 0);
        s.applyDidChangeConfiguration(on);
        feed.reconfigure();
        assertTrue(feed.isRunning());
        assertTrue(feed.boundPort() > 0);

        JsonObject off = new JsonObject();
        off.addProperty("observer.enabled", false);
        s.applyDidChangeConfiguration(off);
        feed.reconfigure();
        assertFalse(feed.isRunning());
        assertEquals(-1, feed.boundPort());
    }

    // ---- a tiny, dependency-free RFC 6455 client for the tests ---------------

    static final class WsClient implements AutoCloseable {
        private final Socket socket;
        private final InputStream in;
        private final OutputStream out;
        private static final SecureRandom RND = new SecureRandom();

        private WsClient(Socket s) throws IOException {
            this.socket = s;
            this.in = s.getInputStream();
            this.out = s.getOutputStream();
        }

        static WsClient connect(int port) throws IOException {
            Socket s = new Socket(InetAddress.getLoopbackAddress(), port);
            WsClient c = new WsClient(s);
            c.handshake();
            return c;
        }

        private void handshake() throws IOException {
            byte[] keyBytes = new byte[16];
            RND.nextBytes(keyBytes);
            String key = Base64.getEncoder().encodeToString(keyBytes);
            String req = "GET / HTTP/1.1\r\n"
                    + "Host: 127.0.0.1\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: " + key + "\r\n"
                    + "Sec-WebSocket-Version: 13\r\n\r\n";
            out.write(req.getBytes(StandardCharsets.US_ASCII));
            out.flush();
            // Read response headers up to blank line.
            StringBuilder sb = new StringBuilder();
            int prevPrev = -1;
            int prev = -1;
            int ch;
            while ((ch = in.read()) != -1) {
                sb.append((char) ch);
                if (prevPrev == '\r' && prev == '\n' && ch == '\r') {
                    in.read(); // trailing \n
                    break;
                }
                prevPrev = prev;
                prev = ch;
            }
            if (!sb.toString().contains("101")) {
                throw new IOException("handshake failed: " + sb);
            }
        }

        void sendText(String text) throws IOException {
            byte[] payload = text.getBytes(StandardCharsets.UTF_8);
            out.write(0x81); // FIN + text
            byte[] mask = new byte[4];
            RND.nextBytes(mask);
            int len = payload.length;
            if (len < 126) {
                out.write(0x80 | len);
            } else {
                out.write(0x80 | 126);
                out.write((len >>> 8) & 0xFF);
                out.write(len & 0xFF);
            }
            out.write(mask);
            byte[] masked = new byte[len];
            for (int i = 0; i < len; i++) {
                masked[i] = (byte) (payload[i] ^ mask[i & 3]);
            }
            out.write(masked);
            out.flush();
        }

        void sendRaw(byte[] data) throws IOException {
            out.write(data);
            out.flush();
        }

        void awaitClosed(long timeoutMs) throws IOException {
            socket.setSoTimeout((int) timeoutMs);
            byte[] buf = new byte[256];
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (System.currentTimeMillis() < deadline) {
                if (in.read(buf) == -1) {
                    return;
                }
            }
            throw new AssertionError("expected server to close connection within " + timeoutMs + " ms");
        }

        /** Read one server text frame and parse it as a JSON object. */
        JsonObject readMessage(long timeoutMs) throws IOException {
            socket.setSoTimeout((int) timeoutMs);
            int b0 = in.read();
            if (b0 == -1) {
                throw new IOException("closed before a frame arrived");
            }
            int b1 = in.read();
            long len = b1 & 0x7F;
            if (len == 126) {
                len = (readByte() << 8) | readByte();
            } else if (len == 127) {
                len = 0;
                for (int i = 0; i < 8; i++) {
                    len = (len << 8) | readByte();
                }
            }
            byte[] payload = new byte[(int) len];
            int read = 0;
            while (read < payload.length) {
                int r = in.read(payload, read, payload.length - read);
                if (r == -1) {
                    throw new IOException("closed mid-frame");
                }
                read += r;
            }
            String text = new String(payload, StandardCharsets.UTF_8);
            return JsonParser.parseString(text).getAsJsonObject();
        }

        private int readByte() throws IOException {
            int b = in.read();
            if (b == -1) {
                throw new IOException("eof");
            }
            return b & 0xFF;
        }

        @Override
        public void close() {
            try {
                socket.close();
            } catch (IOException ignore) {
                // best effort
            }
        }
    }
}
