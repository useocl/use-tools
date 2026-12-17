package dev.usemcp.lsp;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * One accepted observer connection: RFC&nbsp;6455 opening handshake, strict
 * frame reader, and a writer thread draining a bounded outbound queue so a slow
 * consumer is dropped rather than blocking the host.
 */
final class WsConnection {

    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final int OUTBOUND_CAPACITY = 256;
    private static final int HANDSHAKE_TIMEOUT_MS = 5_000;
    private static final int MAX_SNAPSHOT_PER_SEC = 10;
    private static final String POISON = new String("\u0000POISON\u0000");
    private static final String CLOSE_SLOW = new String("\u0000CLOSE_SLOW\u0000");

    private final Socket socket;
    private final int maxMessageBytes;
    private final Consumer<WsConnection> onClose;
    private final Consumer<String> log;

    private final BlockingQueue<String> outbound = new ArrayBlockingQueue<>(OUTBOUND_CAPACITY);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean slowDropped = new AtomicBoolean(false);

    private volatile OutputStream out;
    private volatile boolean writing;
    private volatile Runnable onSnapshotRequest = () -> { };

    private long snapWindowStartNanos;
    private int snapCountInWindow;

    WsConnection(Socket socket, int maxMessageBytes,
                 Consumer<WsConnection> onClose, Consumer<String> log) {
        this.socket = socket;
        this.maxMessageBytes = maxMessageBytes;
        this.onClose = onClose;
        this.log = log == null ? m -> { } : log;
    }

    void onSnapshotRequest(Runnable r) {
        this.onSnapshotRequest = r == null ? () -> { } : r;
    }

    /** Handshake, invoke {@code onReady} (greeting + registration), then start writer and reader. */
    void startHandshake(Consumer<WsConnection> onReady) {
        Thread t = new Thread(() -> {
            try {
                socket.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
                InputStream in = socket.getInputStream();
                this.out = socket.getOutputStream();
                if (!handshake(in, out)) {
                    return;
                }
                socket.setSoTimeout(0);
                onReady.accept(this);
                startWriter();
                readLoop(in);
            } catch (Throwable ignore) {
                // Any I/O, protocol, or unexpected error closes cleanly in finally.
            } finally {
                close();
            }
        }, "use-lsp-observer-conn");
        t.setDaemon(true);
        t.start();
    }

    // ---- handshake -----------------------------------------------------------

    private boolean handshake(InputStream in, OutputStream out) throws IOException {
        StringBuilder req = new StringBuilder();
        int prevPrev = -1;
        int prev = -1;
        int c;
        while ((c = in.read()) != -1) {
            req.append((char) c);
            if (prevPrev == '\r' && prev == '\n' && c == '\r') {
                if (in.read() != '\n') {
                    return false;
                }
                break;
            }
            prevPrev = prev;
            prev = c;
            if (req.length() > 8192) {
                return false;
            }
        }
        String raw = req.toString();
        int firstCrLf = raw.indexOf("\r\n");
        if (firstCrLf <= 0) {
            return false;
        }
        String requestLine = raw.substring(0, firstCrLf);
        if (!requestLine.startsWith("GET ") || !requestLine.endsWith(" HTTP/1.1")) {
            writeHttpError(out, "400 Bad Request");
            return false;
        }
        if (findHeader(raw, "origin") != null) {
            writeHttpError(out, "403 Forbidden");
            log.accept("observer refused a cross-origin handshake");
            return false;
        }
        String upgrade = findHeader(raw, "upgrade");
        String connection = findHeader(raw, "connection");
        String version = findHeader(raw, "sec-websocket-version");
        String key = findHeader(raw, "sec-websocket-key");
        if (key == null || key.isEmpty() || !"websocket".equalsIgnoreCase(upgrade)
                || connection == null || !hasHeaderToken(connection, "upgrade")
                || !"13".equals(version)) {
            writeHttpError(out, "400 Bad Request");
            return false;
        }
        String resp = "HTTP/1.1 101 Switching Protocols\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Accept: " + acceptFor(key) + "\r\n\r\n";
        out.write(resp.getBytes(StandardCharsets.US_ASCII));
        out.flush();
        return true;
    }

    private static void writeHttpError(OutputStream out, String status) {
        try {
            out.write(("HTTP/1.1 " + status + "\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            out.flush();
        } catch (IOException ignore) { }
    }

    private static boolean hasHeaderToken(String value, String token) {
        for (String part : value.split(",")) {
            if (part.trim().equalsIgnoreCase(token)) {
                return true;
            }
        }
        return false;
    }

    private static String findHeader(String headers, String name) {
        for (String line : headers.split("\r\n")) {
            int colon = line.indexOf(':');
            if (colon > 0 && line.substring(0, colon).trim().equalsIgnoreCase(name)) {
                return line.substring(colon + 1).trim();
            }
        }
        return null;
    }

    private static String acceptFor(String key) {
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            return Base64.getEncoder().encodeToString(
                    sha1.digest((key + WS_GUID).getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-1 unavailable", e);
        }
    }

    // ---- writer (bounded, slow-consumer drop) --------------------------------

    private void startWriter() {
        Thread t = new Thread(() -> {
            try {
                while (!closed.get()) {
                    String msg = outbound.take();
                    if (msg == POISON) {
                        return;
                    }
                    if (msg == CLOSE_SLOW) {
                        writeClose(1008, "slow consumer");
                        return;
                    }
                    writing = true;
                    try {
                        writeTextFrame(out, msg);
                    } finally {
                        writing = false;
                    }
                }
            } catch (Throwable ignore) {
                // I/O or interruption closes cleanly in finally.
            } finally {
                close();
            }
        }, "use-lsp-observer-writer");
        t.setDaemon(true);
        t.start();
    }

    /** Non-blocking outbound send; enforces {@code maxMessageBytes} and drops slow peers. */
    void send(String text) {
        if (closed.get() || slowDropped.get() || text == null) {
            return;
        }
        if (text.getBytes(StandardCharsets.UTF_8).length > maxMessageBytes) {
            log.accept("observer skipped outbound message > max " + maxMessageBytes);
            return;
        }
        if (!outbound.offer(text) && slowDropped.compareAndSet(false, true)) {
            log.accept("observer dropped a slow consumer (outbound queue full)");
            if (writing) {
                close();
            } else {
                outbound.clear();
                if (!outbound.offer(CLOSE_SLOW)) {
                    close();
                }
            }
        }
    }

    private void writeTextFrame(OutputStream out, String text) throws IOException {
        byte[] payload = text.getBytes(StandardCharsets.UTF_8);
        synchronized (this) {
            out.write(0x81);
            int len = payload.length;
            if (len < 126) {
                out.write(len);
            } else if (len < 65536) {
                out.write(126);
                out.write((len >>> 8) & 0xFF);
                out.write(len & 0xFF);
            } else {
                out.write(127);
                for (int i = 7; i >= 0; i--) {
                    out.write((int) ((((long) len) >>> (8 * i)) & 0xFF));
                }
            }
            out.write(payload);
            out.flush();
        }
    }

    private void writeClose(int code, String reason) {
        try {
            byte[] r = reason == null ? new byte[0] : reason.getBytes(StandardCharsets.UTF_8);
            int maxR = Math.min(r.length, 123);
            synchronized (this) {
                if (out == null) {
                    return;
                }
                out.write(0x88);
                out.write(2 + maxR);
                out.write((code >>> 8) & 0xFF);
                out.write(code & 0xFF);
                out.write(r, 0, maxR);
                out.flush();
            }
        } catch (IOException ignore) { }
    }

    // ---- reader (strict RFC 6455 validation) ---------------------------------

    private void readLoop(InputStream in) throws IOException {
        while (!closed.get()) {
            int b0 = in.read();
            if (b0 == -1) {
                break;
            }
            boolean fin = (b0 & 0x80) != 0;
            int opcode = b0 & 0x0F;
            if (!fin || (b0 & 0x70) != 0
                    || (opcode != 0x1 && opcode != 0x8 && opcode != 0x9 && opcode != 0xA)) {
                writeClose(1002, "unsupported frame");
                break;
            }
            int b1 = in.read();
            if (b1 == -1) {
                break;
            }
            if ((b1 & 0x80) == 0) {
                writeClose(1002, "client frames must be masked");
                break;
            }
            long len = b1 & 0x7F;
            if (len == 126) {
                len = (readByte(in) << 8) | readByte(in);
            } else if (len == 127) {
                len = 0;
                for (int i = 0; i < 8; i++) {
                    int b = readByte(in);
                    if (i == 0 && (b & 0x80) != 0) {
                        writeClose(1002, "invalid 64-bit length");
                        return;
                    }
                    len = (len << 8) | b;
                }
            }
            if (opcode >= 0x8 && len > 125) {
                writeClose(1002, "control frame too large");
                break;
            }
            if (len < 0 || len > maxMessageBytes) {
                log.accept("observer closed a connection: inbound frame "
                        + len + " > max " + maxMessageBytes);
                writeClose(1009, "message too big");
                break;
            }
            byte[] mask = new byte[4];
            for (int i = 0; i < 4; i++) {
                mask[i] = (byte) readByte(in);
            }
            byte[] payload = new byte[(int) len];
            int read = 0;
            while (read < payload.length) {
                int r = in.read(payload, read, payload.length - read);
                if (r == -1) {
                    return;
                }
                read += r;
            }
            for (int i = 0; i < payload.length; i++) {
                payload[i] ^= mask[i & 3];
            }
            if (opcode == 0x8) {
                writeClose(1000, "");
                break;
            } else if (opcode == 0x9) {
                writePong(payload);
            } else if (opcode == 0x1) {
                String text;
                try {
                    text = StandardCharsets.UTF_8.newDecoder()
                            .onMalformedInput(CodingErrorAction.REPORT)
                            .onUnmappableCharacter(CodingErrorAction.REPORT)
                            .decode(ByteBuffer.wrap(payload)).toString().trim();
                } catch (CharacterCodingException e) {
                    writeClose(1007, "invalid utf-8");
                    break;
                }
                if ("snapshot".equals(text) && allowSnapshotRequest()) {
                    try {
                        onSnapshotRequest.run();
                    } catch (RuntimeException ignore) { }
                }
            }
        }
    }

    private boolean allowSnapshotRequest() {
        long now = System.nanoTime();
        if (now - snapWindowStartNanos >= 1_000_000_000L) {
            snapWindowStartNanos = now;
            snapCountInWindow = 0;
        }
        return ++snapCountInWindow <= MAX_SNAPSHOT_PER_SEC;
    }

    private void writePong(byte[] payload) {
        try {
            synchronized (this) {
                out.write(0x8A);
                out.write(payload.length);
                out.write(payload);
                out.flush();
            }
        } catch (IOException e) {
            close();
        }
    }

    private static int readByte(InputStream in) throws IOException {
        int b = in.read();
        if (b == -1) {
            throw new IOException("unexpected end of stream");
        }
        return b & 0xFF;
    }

    boolean isClosed() {
        return closed.get();
    }

    void close() {
        if (closed.compareAndSet(false, true)) {
            outbound.clear();
            outbound.offer(POISON);
            try { socket.close(); } catch (IOException ignore) { }
            try { onClose.accept(this); } catch (RuntimeException ignore) { }
        }
    }
}
