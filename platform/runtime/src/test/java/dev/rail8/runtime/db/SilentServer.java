package dev.rail8.runtime.db;

import io.vertx.core.Vertx;
import io.vertx.pgclient.PgConnectOptions;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * A loopback TCP server that accepts a connection and says nothing, as a host that took the connection and then froze does; or,
 * with {@link #acceptingLogin()}, one that answers the startup message with an accepted login and then says nothing but to close
 * the socket when the client terminates its session, as Postgres does; or, with {@link #holdingSessions()}, one that answers the
 * login the same way and never ends a session. It drops what the client sends and tells whether the client closed its socket.
 */
public final class SilentServer implements AutoCloseable {

    /** How long a test waits for a connection or a close that must come. */
    public static final long DEADLINE_SECONDS = 20;

    private static final byte[] LOGIN_OK = loginOk();

    /** One connection the client made. */
    public static final class Peer {
        private final Socket socket;
        private final CompletableFuture<Void> closed = new CompletableFuture<>();

        private Peer(Socket socket) {
            this.socket = socket;
        }

        /** True once the client closed its socket; false when it was still open after the deadline. */
        public boolean closedByClient() throws Exception {
            try {
                closed.get(DEADLINE_SECONDS, TimeUnit.SECONDS);
                return true;
            } catch (TimeoutException open) {
                return false;
            }
        }

        /** True when the client has closed its socket by now. */
        public boolean isClosed() {
            return closed.isDone();
        }
    }

    private final ServerSocket server;
    private final boolean login;
    private final boolean endsSessions;
    private final BlockingQueue<Peer> accepted = new LinkedBlockingQueue<>();
    private final List<Socket> sockets = new CopyOnWriteArrayList<>();

    private SilentServer(boolean login, boolean endsSessions) throws IOException {
        this.login = login;
        this.endsSessions = endsSessions;
        this.server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread.ofVirtual().start(this::accept);
    }

    /** A server that never answers. */
    public static SilentServer start() throws IOException {
        return new SilentServer(false, false);
    }

    /** A server that answers the startup message with an accepted login and a ready-for-query, and nothing after. */
    public static SilentServer acceptingLogin() throws IOException {
        return new SilentServer(true, true);
    }

    /**
     * A server that accepts the login as {@link #acceptingLogin()} does and then never ends the session: a terminate leaves the
     * socket open, as a host that froze after the login does, until {@link #close()}.
     */
    public static SilentServer holdingSessions() throws IOException {
        return new SilentServer(true, false);
    }

    /**
     * Closes {@code vertx} and waits at most {@link #DEADLINE_SECONDS} for it, for a test class's teardown: a close that has not
     * ended by then fails with what it waited on, instead of holding the test run.
     */
    public static void closeWithinDeadline(Vertx vertx) throws InterruptedException {
        try {
            vertx.close().await(DEADLINE_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException open) {
            throw new AssertionError("Vert.x did not close within " + DEADLINE_SECONDS + " s: a client of it still waits on a socket to close", open);
        }
    }

    /** Options to connect to this server as a Postgres user would. */
    public PgConnectOptions options() {
        return new PgConnectOptions().setHost("127.0.0.1").setPort(server.getLocalPort()).setDatabase("silent").setUser("silent").setPassword("silent");
    }

    /** AuthenticationOk, the parameter the client insists on (UTF8) and ReadyForQuery. */
    private static byte[] loginOk() {
        byte[] parameter = "client_encoding\0UTF8\0".getBytes(StandardCharsets.US_ASCII);
        ByteBuffer out = ByteBuffer.allocate(9 + 5 + parameter.length + 6);
        out.put((byte) 'R').putInt(8).putInt(0);
        out.put((byte) 'S').putInt(4 + parameter.length).put(parameter);
        out.put((byte) 'Z').putInt(5).put((byte) 'I');
        return out.array();
    }

    private void accept() {
        try {
            while (!server.isClosed()) {
                Socket socket = server.accept();
                sockets.add(socket);
                Peer peer = new Peer(socket);
                Thread.ofVirtual().start(() -> serve(peer));
            }
        } catch (IOException closed) {
            // the server was closed
        }
    }

    /**
     * Hands the connection to {@link #awaitConnection()} once its first byte came, then reads what the client sends until it closes
     * its socket; in login mode answers the startup message and, when the server ends sessions, ends the session on a terminate.
     */
    private void serve(Peer peer) {
        boolean handed = false;
        try {
            InputStream raw = new BufferedInputStream(peer.socket.getInputStream());
            raw.mark(1);
            int first = raw.read();
            raw.reset();
            accepted.add(peer);
            handed = true;
            if (first == -1) {
                // the client closed its socket without a byte
            } else if (login) {
                DataInputStream in = new DataInputStream(raw);
                in.readNBytes(in.readInt() - 4);
                peer.socket.getOutputStream().write(LOGIN_OK);
                peer.socket.getOutputStream().flush();
                int type;
                while ((type = in.read()) != -1) {
                    int length = in.readInt();
                    in.readNBytes(length - 4);
                    if (type == 'X' && endsSessions) {
                        peer.socket.close();
                        break;
                    }
                }
            } else {
                while (raw.read() != -1) {
                    // drop what the client sent
                }
            }
        } catch (IOException reset) {
            // the client's side is gone
            if (!handed) accepted.add(peer);
        }
        peer.closed.complete(null);
    }

    /**
     * The next connection the client made, in the order they came, once the client sent its first byte on it. By then the client
     * has taken the connection as made, so closing the client from here on closes this connection as one of its own.
     */
    public Peer awaitConnection() throws InterruptedException {
        Peer peer = accepted.poll(DEADLINE_SECONDS, TimeUnit.SECONDS);
        if (peer == null) throw new AssertionError("no connection within " + DEADLINE_SECONDS + " s");
        return peer;
    }

    /** Closes every connection the client made, as a restarted server or a cut network does; the server goes on accepting. */
    public void dropClients() throws IOException {
        for (Socket socket : sockets) socket.close();
    }

    @Override public void close() throws IOException {
        server.close();
        dropClients();
    }
}
