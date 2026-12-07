package dev.rail8.runtime.db;

import dev.rail8.api.Timer;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.net.NetClientOptions;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.pgclient.PgConnection;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/**
 * A connection to Postgres of its own, whose attempt to open is bound on the node's injected {@link Timer}. The client has no
 * handle to close the socket of an attempt that is still in its handshake, so the connection is opened through a pool of one that
 * only this connection uses: closing that pool closes the socket, whatever the server did or did not answer. Closing the connection
 * closes that pool at once, so a transaction still open on it — whose ROLLBACK the client would otherwise send and wait for first —
 * holds up nothing: the server ends it with the session. The client's close ends only once the server has closed its side of the
 * socket, so the close is bound on the same timer as the attempt: a server that never closes its side fails the close at that
 * bound, and the socket stays open until the server or the process ends it.
 *
 * @since 0.1
 */
public final class PgConnect {

    private PgConnect() {
    }

    /**
     * A connection to {@code options}, or a {@link java.util.concurrent.TimeoutException} when it is not open {@code bound} after
     * this call, or the connect's own failure. A failed or abandoned attempt has closed its socket. Closing the connection closes
     * its socket too; that close fails with a {@link java.util.concurrent.TimeoutException} when the server has not closed its side
     * {@code bound} after it.
     *
     * @param vertx the node's Vert.x
     * @param options the server, the credentials and the session's pins
     * @param timer the node's timer
     * @param bound the longest the attempt waits
     * @return the open connection
     */
    public static Future<PgConnection> open(Vertx vertx, PgConnectOptions options, Timer timer, Duration bound) {
        return open(vertx, options, timer, bound, null);
    }

    /**
     * As {@link #open(Vertx, PgConnectOptions, Timer, Duration)}, the connection closed by the client once its socket reads and
     * writes no byte for {@code silence} (in whole milliseconds; null: never): a statement in flight on it fails.
     *
     * @param vertx the node's Vert.x
     * @param options the server, the credentials and the session's pins
     * @param timer the node's timer
     * @param bound the longest the attempt waits
     * @param silence the longest the open connection's socket goes without a byte, or null
     * @return the open connection
     */
    public static Future<PgConnection> open(Vertx vertx, PgConnectOptions options, Timer timer, Duration bound, Duration silence) {
        Objects.requireNonNull(vertx, "vertx");
        Objects.requireNonNull(options, "options");
        var builder = PgBuilder.pool().connectingTo(options).with(new PoolOptions().setMaxSize(1));
        if (silence != null) {
            builder = builder.with(new NetClientOptions().setIdleTimeout(Math.toIntExact(silence.toMillis())).setIdleTimeoutUnit(TimeUnit.MILLISECONDS));
        }
        return open(builder.using(vertx).build(), timer, bound);
    }

    /** As {@link #open(Vertx, PgConnectOptions, Timer, Duration)} on {@code pool}, which this connection alone uses and closes. */
    static Future<PgConnection> open(Pool pool, Timer timer, Duration bound) {
        Future<PgConnection> opened = pool.getConnection().map(conn -> closingItsPool(pool, PgConnection.cast(conn), timer, bound));
        return Deadlines.within(timer, bound, opened, "opening the connection", () -> { }).onFailure(failed -> pool.close());
    }

    /**
     * {@code conn}, a connection of {@code pool}, whose pool is closed when it closes, by itself or by the server; its own close
     * waits at most {@code bound} on {@code timer} for the pool's; every other call is {@code conn}'s, and the close handler a caller
     * sets runs after the pool is closed.
     */
    private static PgConnection closingItsPool(Pool pool, PgConnection conn, Timer timer, Duration bound) {
        conn.closeHandler(gone -> pool.close());
        return (PgConnection) Proxy.newProxyInstance(PgConnection.class.getClassLoader(), new Class<?>[] {PgConnection.class}, (proxy, method, args) -> {
            try {
                if (method.getName().equals("close") && method.getParameterCount() == 0) {   // the socket at once: no wait for a ROLLBACK
                    conn.close();
                    return Deadlines.within(timer, bound, pool.close(), "closing the connection", () -> { });
                }
                if (method.getName().equals("closeHandler") && method.getParameterCount() == 1) {
                    @SuppressWarnings("unchecked") Handler<Void> handler = (Handler<Void>) args[0];
                    conn.closeHandler(gone -> {
                        pool.close();
                        if (handler != null) handler.handle(gone);
                    });
                    return proxy;
                }
                return method.invoke(conn, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        });
    }
}
