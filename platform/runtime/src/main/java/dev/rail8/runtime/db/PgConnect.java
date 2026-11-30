package dev.rail8.runtime.db;

import dev.rail8.api.Timer;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.pgclient.PgConnection;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.Objects;

/**
 * A connection to Postgres of its own, whose attempt to open is bound on the node's injected {@link Timer}. The client has no
 * handle to close the socket of an attempt that is still in its handshake, so the connection is opened through a pool of one that
 * only this connection uses: closing that pool closes the socket, whatever the server did or did not answer.
 *
 * @since 0.1
 */
public final class PgConnect {

    private PgConnect() {
    }

    /**
     * A connection to {@code options}, or a {@link java.util.concurrent.TimeoutException} when it is not open {@code bound} after
     * this call, or the connect's own failure. A failed or abandoned attempt has closed its socket. Closing the connection closes
     * its socket too.
     *
     * @param vertx the node's Vert.x
     * @param options the server, the credentials and the session's pins
     * @param timer the node's timer
     * @param bound the longest the attempt waits
     * @return the open connection
     */
    public static Future<PgConnection> open(Vertx vertx, PgConnectOptions options, Timer timer, Duration bound) {
        Objects.requireNonNull(vertx, "vertx");
        Objects.requireNonNull(options, "options");
        Pool pool = PgBuilder.pool().connectingTo(options).with(new PoolOptions().setMaxSize(1)).using(vertx).build();
        Future<PgConnection> opened = pool.getConnection().map(conn -> closingItsPool(pool, PgConnection.cast(conn)));
        return Deadlines.within(timer, bound, opened, "opening the connection", () -> { }).onFailure(failed -> pool.close());
    }

    /** {@code conn}, a connection of {@code pool}, whose close closes {@code pool} as well; every other call is {@code conn}'s. */
    private static PgConnection closingItsPool(Pool pool, PgConnection conn) {
        return (PgConnection) Proxy.newProxyInstance(PgConnection.class.getClassLoader(), new Class<?>[] {PgConnection.class}, (proxy, method, args) -> {
            try {
                if (method.getName().equals("close") && method.getParameterCount() == 0) return conn.close().eventually(() -> pool.close());
                return method.invoke(conn, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        });
    }
}
