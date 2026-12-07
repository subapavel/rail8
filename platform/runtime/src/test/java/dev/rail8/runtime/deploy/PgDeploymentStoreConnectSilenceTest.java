package dev.rail8.runtime.deploy;

import dev.rail8.runtime.db.SilentServer;
import dev.rail8.runtime.db.SilentServer.Peer;
import dev.rail8.testkit.FakeClock;
import dev.rail8.testkit.FakeTimer;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.pgclient.PgBuilder;
import io.vertx.sqlclient.Pool;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static dev.rail8.runtime.db.SilentServer.DEADLINE_SECONDS;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The pool's lock whose connection is still in its handshake when the bound passes, because the server accepted the connection
 * and says nothing, fails with the bound's timeout and closes the socket of that attempt. The bound is the node's own timer, so
 * the test drives the fake clock and waits for no real time.
 */
class PgDeploymentStoreConnectSilenceTest {

    static final Duration BOUND = Duration.ofSeconds(10);
    static Vertx vertx;

    @BeforeAll
    static void start() {
        vertx = Vertx.vertx();
    }

    @AfterAll
    static void stop() throws InterruptedException {
        SilentServer.closeWithinDeadline(vertx);
    }

    @Test
    void aLockWhoseConnectionNeverCompletesItsHandshakeFailsAtTheBoundAndClosesTheSocket() throws Exception {
        FakeClock clock = FakeClock.at(Instant.parse("2030-01-01T00:00:00Z"));
        try (SilentServer server = SilentServer.start()) {
            Pool pool = PgBuilder.pool().connectingTo(server.options()).using(vertx).build();   // the store's reads: it connects on its first query
            PgDeploymentStore store = PgDeploymentStore.connecting(pool, vertx, server.options(), null, new FakeTimer(clock), BOUND);
            Future<Optional<DeploymentStore.PoolLock>> locking = store.lock();
            Peer socket = server.awaitConnection();
            clock.advance(BOUND.minusMillis(1));
            assertFalse(locking.isComplete(), "the lock waits while the bound has not passed");

            clock.advance(Duration.ofMillis(1));
            Throwable failure = assertThrows(Exception.class, () -> locking.await(DEADLINE_SECONDS, TimeUnit.SECONDS));
            assertInstanceOf(TimeoutException.class, failure, "the lock fails at the bound");
            assertTrue(socket.closedByClient(), "the socket of the abandoned attempt was closed");
            pool.close().await(DEADLINE_SECONDS, TimeUnit.SECONDS);
        }
    }
}
