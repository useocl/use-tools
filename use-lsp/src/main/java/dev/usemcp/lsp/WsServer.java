package dev.usemcp.lsp;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * A minimal, dependency-free RFC&nbsp;6455 WebSocket server for the N5 observer
 * feed. It binds <b>loopback only</b> ({@code 127.0.0.1}), accepts text-frame
 * connections, performs the opening handshake, and hands each accepted
 * connection to a {@link WsConnection} running on its own daemon thread.
 *
 * <p>This is deliberately small: the observer feed sends short JSON text frames
 * and reads only the client's {@code snapshot} request and close/ping control
 * frames, so a full WebSocket library would be a heavier dependency than the
 * protocol surface we use. It implements exactly that surface (handshake, text
 * and close/ping/pong frames, client-to-server unmasking, a server-to-client
 * writer) and nothing more.
 *
 * <h2>Safety</h2>
 * <ul>
 *   <li><b>Loopback only.</b> The listening socket is bound to the loopback
 *       address; a connection whose remote address is not a loopback address is
 *       closed immediately (belt and braces, since the bind already refuses
 *       non-local peers).</li>
 *   <li><b>Read-only.</b> The server never acts on message <em>content</em> from
 *       a client other than the literal {@code snapshot} request string; it can
 *       change nothing in the model.</li>
 *   <li><b>Bounded.</b> A frame whose declared payload exceeds
 *       {@code maxMessageBytes} closes that connection without allocating the
 *       payload; a slow consumer is dropped by {@link WsConnection} rather than
 *       blocking the host.</li>
 * </ul>
 */
final class WsServer {

    /** Called with each newly handshaken connection (the hub registers it). */
    interface OnConnect {
        void connected(WsConnection conn);
    }

    /** Maximum concurrent connections (pending handshakes + active observers). */
    static final int MAX_CONNECTIONS = 32;

    private final int maxMessageBytes;
    private final OnConnect onConnect;
    private final Consumer<String> log;
    private final CopyOnWriteArrayList<WsConnection> connections = new CopyOnWriteArrayList<>();
    private final java.util.concurrent.atomic.AtomicInteger activeSockets =
            new java.util.concurrent.atomic.AtomicInteger(0);

    private volatile ServerSocket serverSocket;
    private volatile Thread acceptThread;
    private volatile boolean running;
    private volatile int boundPort = -1;

    WsServer(int maxMessageBytes, OnConnect onConnect, Consumer<String> log) {
        this.maxMessageBytes = maxMessageBytes;
        this.onConnect = onConnect;
        this.log = log == null ? m -> { } : log;
    }

    /**
     * Bind to {@code 127.0.0.1:port} (port 0 = ephemeral) and start accepting.
     * Returns the actually-bound port. Throws {@link IOException} if the bind
     * fails; the caller leaves the feed off in that case.
     */
    synchronized int start(int port) throws IOException {
        if (running) {
            return boundPort;
        }
        ServerSocket ss = new ServerSocket();
        ss.setReuseAddress(true);
        // Bind explicitly to IPv4 loopback 127.0.0.1 so address matches capabilities
        // and docs even if java.net.preferIPv6Addresses=true.
        ss.bind(new InetSocketAddress(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), port));
        this.serverSocket = ss;
        this.boundPort = ss.getLocalPort();
        this.running = true;
        this.acceptThread = new Thread(this::acceptLoop, "use-lsp-observer-accept");
        this.acceptThread.setDaemon(true);
        this.acceptThread.start();
        return boundPort;
    }

    int boundPort() {
        return boundPort;
    }

    boolean isRunning() {
        return running;
    }

    int connectionCount() {
        return connections.size();
    }

    private void acceptLoop() {
        while (running) {
            Socket socket;
            try {
                socket = serverSocket.accept();
            } catch (IOException e) {
                if (running) {
                    log.accept("observer accept failed: " + firstLine(e.getMessage()));
                }
                return;
            }
            handle(socket);
        }
    }

    private void handle(Socket socket) {
        // Belt and braces: refuse any non-loopback peer even though the bind
        // already prevents it.
        if (!socket.getInetAddress().isLoopbackAddress()) {
            closeQuietly(socket);
            log.accept("observer refused a non-loopback connection");
            return;
        }
        if (activeSockets.incrementAndGet() > MAX_CONNECTIONS) {
            activeSockets.decrementAndGet();
            closeQuietly(socket);
            log.accept("observer refused connection: max " + MAX_CONNECTIONS + " reached");
            return;
        }
        WsConnection conn = new WsConnection(socket, maxMessageBytes, c -> {
            connections.remove(c);
            activeSockets.decrementAndGet();
        }, log);
        // Queue greeting snapshot and register for broadcasts ONLY after handshake succeeds.
        conn.startHandshake(c -> {
            onConnect.connected(c);
            connections.add(c);
        });
    }

    /** Broadcast one already-serialised text message to every open connection. */
    void broadcast(String text) {
        for (WsConnection c : connections) {
            c.send(text);
        }
    }

    synchronized void stop() {
        running = false;
        boundPort = -1;
        ServerSocket ss = serverSocket;
        this.serverSocket = null;
        if (ss != null) {
            try {
                ss.close();
            } catch (IOException ignore) {
                // closing is best effort
            }
        }
        for (WsConnection c : connections) {
            c.close();
        }
        connections.clear();
        Thread t = acceptThread;
        if (t != null) {
            t.interrupt();
        }
    }

    private static void closeQuietly(Socket s) {
        try {
            s.close();
        } catch (IOException ignore) {
            // best effort
        }
    }

    static String firstLine(String s) {
        if (s == null) {
            return "";
        }
        int nl = s.indexOf('\n');
        return nl < 0 ? s : s.substring(0, nl);
    }
}
