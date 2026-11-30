package dev.rail8.runtime.deploy;

import dev.rail8.testkit.FakeClock;
import dev.rail8.testkit.FakeTimer;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.Query;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A step on the lock's connection that fails with an answer of the server (not with the bound) is followed by the close of that
 * connection, which does not wait without a limit for a connection that never answers its close: the step ends with its own
 * failure once the bound has passed on the node's timer. A stand-in connection fails its statements at once and never answers its
 * close. The test drives the fake clock and waits for no real time.
 */
class PgDeploymentStoreCloseBoundTest {

    static final Duration BOUND = Duration.ofSeconds(10);
    static final long DEADLINE_SECONDS = 20;

    /** A connection whose statements fail with {@code refused} at once and whose close is never answered. */
    private static SqlConnection refusing(IllegalStateException refused, int[] closes) {
        Query<?> statement = (Query<?>) Proxy.newProxyInstance(Query.class.getClassLoader(), new Class<?>[] {Query.class}, (proxy, method, args) -> {
            if (method.getName().equals("execute")) return Future.failedFuture(refused);
            throw new UnsupportedOperationException(method.toString());
        });
        return (SqlConnection) Proxy.newProxyInstance(SqlConnection.class.getClassLoader(), new Class<?>[] {SqlConnection.class}, (proxy, method, args) -> {
            if (method.getName().equals("query")) return statement;
            if (method.getName().equals("close")) {
                closes[0]++;
                return Promise.promise().future();
            }
            throw new UnsupportedOperationException(method.toString());
        });
    }

    @Test
    void theCloseAfterAFailureOfTheServerEndsAtTheBoundAndTheStepKeepsItsFailure() throws Exception {
        FakeClock clock = FakeClock.at(Instant.parse("2030-01-01T00:00:00Z"));
        Vertx vertx = Vertx.vertx();
        Pool pool = PgBuilder.pool().connectingTo(new PgConnectOptions()).with(new PoolOptions().setMaxSize(1)).using(vertx).build();   // never queried
        try {
            IllegalStateException refused = new IllegalStateException("the server refused the statement");
            int[] closes = new int[1];
            PgDeploymentStore store = new PgDeploymentStore(pool, () -> Future.succeededFuture(refusing(refused, closes)), null, new FakeTimer(clock), BOUND);
            Future<Optional<DeploymentStore.PoolLock>> locking = store.lock();
            assertEquals(1, closes[0], "the failed step closes its connection");
            clock.advance(BOUND.minusMillis(1));
            assertFalse(locking.isComplete(), "the step waits for the close while the bound has not passed");

            clock.advance(Duration.ofMillis(1));
            Throwable failure = assertThrows(Exception.class, () -> locking.await(DEADLINE_SECONDS, TimeUnit.SECONDS));
            assertInstanceOf(IllegalStateException.class, failure);
            assertTrue(failure == refused || failure.getCause() == refused, "the step fails with the server's answer, not with the close: " + failure);
        } finally {
            pool.close().await(DEADLINE_SECONDS, TimeUnit.SECONDS);
            vertx.close().await(DEADLINE_SECONDS, TimeUnit.SECONDS);
        }
    }
}
