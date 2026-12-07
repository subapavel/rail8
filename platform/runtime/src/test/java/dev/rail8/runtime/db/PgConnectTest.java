package dev.rail8.runtime.db;

import dev.rail8.runtime.db.SilentServer.Peer;
import dev.rail8.testkit.FakeClock;
import dev.rail8.testkit.FakeTimer;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.pgclient.PgConnection;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.SqlConnection;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static dev.rail8.runtime.db.SilentServer.DEADLINE_SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A connection opened with {@link PgConnect} closes its socket when its attempt runs out of its bound on the node's timer, while
 * the server has accepted the connection and says nothing, and when it is closed. The bound is the node's own timer, so the test
 * drives the fake clock and waits for no real time; only the silence bound is the client's own socket timer, in real time.
 */
class PgConnectTest {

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
    void anAttemptThatTheServerNeverAnswersFailsAtTheBoundAndClosesItsSocket() throws Exception {
        FakeClock clock = FakeClock.at(Instant.parse("2030-01-01T00:00:00Z"));
        try (SilentServer server = SilentServer.start()) {
            Future<PgConnection> opening = PgConnect.open(vertx, server.options(), new FakeTimer(clock), BOUND);
            Peer socket = server.awaitConnection();
            clock.advance(BOUND.minusMillis(1));
            assertFalse(opening.isComplete(), "the attempt waits while the bound has not passed");

            clock.advance(Duration.ofMillis(1));
            Throwable failure = assertThrows(Exception.class, () -> opening.await(DEADLINE_SECONDS, TimeUnit.SECONDS));
            assertInstanceOf(TimeoutException.class, failure, "the attempt fails at the bound");
            assertTrue(socket.closedByClient(), "the socket of the abandoned attempt was closed");
        }
    }

    @Test
    void anAbandonedAttemptClosesItsPool() throws Exception {
        FakeClock clock = FakeClock.at(Instant.parse("2030-01-01T00:00:00Z"));
        try (SilentServer server = SilentServer.start()) {
            Pool pool = pool(server);
            Future<PgConnection> opening = PgConnect.open(pool, new FakeTimer(clock), BOUND);
            server.awaitConnection();
            clock.advance(BOUND);
            assertThrows(Exception.class, () -> opening.await(DEADLINE_SECONDS, TimeUnit.SECONDS));
            assertClosed(pool);
        }
    }

    @Test
    void anAttemptTheServerRefusesFails() throws Exception {
        FakeClock clock = FakeClock.at(Instant.parse("2030-01-01T00:00:00Z"));
        // A socket bound to the port and not listening keeps the port taken while the kernel refuses every connection to it. A
        // closed listener's port would be free, and a listener of another process could take it and accept the attempt.
        try (Socket taken = new Socket()) {
            taken.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            PgConnectOptions options = new PgConnectOptions()
                    .setHost(taken.getLocalAddress().getHostAddress())
                    .setPort(taken.getLocalPort())
                    .setDatabase("refused")
                    .setUser("refused")
                    .setPassword("refused");
            Future<PgConnection> opening = PgConnect.open(vertx, options, new FakeTimer(clock), BOUND);
            Throwable failure = assertThrows(Exception.class, () -> opening.await(DEADLINE_SECONDS, TimeUnit.SECONDS));
            assertFalse(failure instanceof TimeoutException, "the refusal is the failure, not the bound: " + failure);
        }
    }

    @Test
    void anOpenConnectionClosesItsSocketWhenItIsClosed() throws Exception {
        FakeClock clock = FakeClock.at(Instant.parse("2030-01-01T00:00:00Z"));
        try (SilentServer server = SilentServer.acceptingLogin()) {
            PgConnection connection = PgConnect.open(vertx, server.options(), new FakeTimer(clock), BOUND).await(DEADLINE_SECONDS, TimeUnit.SECONDS);
            Peer socket = server.awaitConnection();
            connection.close().await(DEADLINE_SECONDS, TimeUnit.SECONDS);
            assertTrue(socket.closedByClient(), "the socket was closed with the connection");
        }
    }

    /**
     * A connection whose server never ends the session: the client's close waits for the server to close the socket, so the close
     * fails at the bound of its attempt instead of waiting for ever, and says what did not end.
     */
    @Test
    void aCloseTheServerNeverEndsFailsAtTheBound() throws Exception {
        FakeClock clock = FakeClock.at(Instant.parse("2030-01-01T00:00:00Z"));
        try (SilentServer server = SilentServer.holdingSessions()) {
            PgConnection connection = PgConnect.open(vertx, server.options(), new FakeTimer(clock), BOUND).await(DEADLINE_SECONDS, TimeUnit.SECONDS);
            Peer socket = server.awaitConnection();
            Future<Void> closing = connection.close();
            assertTrue(socket.closedByClient(), "the client ended its side of the socket");
            clock.advance(BOUND.minusMillis(1));
            assertFalse(closing.isComplete(), "the close waits while the bound has not passed");

            clock.advance(Duration.ofMillis(1));
            assertTrue(closing.failed(), "the close fails at the bound");
            assertInstanceOf(TimeoutException.class, closing.cause(), "the close fails at the bound");
            assertEquals("closing the connection did not answer within PT10S", closing.cause().getMessage());
        }
    }

    /**
     * A connection closed while its transaction is open and the server answers nothing: the client would send a ROLLBACK and wait
     * for it before closing, so the socket is closed at once instead — the server ends the transaction with the session.
     */
    @Test
    void aConnectionClosedInsideATransactionTheServerNeverAnswersClosesItsSocket() throws Exception {
        FakeClock clock = FakeClock.at(Instant.parse("2030-01-01T00:00:00Z"));
        try (SilentServer server = SilentServer.acceptingLogin()) {
            PgConnection connection = PgConnect.open(vertx, server.options(), new FakeTimer(clock), BOUND).await(DEADLINE_SECONDS, TimeUnit.SECONDS);
            Peer socket = server.awaitConnection();
            connection.begin();   // never answered: the transaction stays open
            connection.close();
            assertTrue(socket.closedByClient(), "the socket was closed without waiting for a ROLLBACK");
        }
    }

    /** A connection whose socket reads and writes no byte for its silence bound is closed by the client, a statement in flight failing. */
    @Test
    void aConnectionSilentForItsBoundIsClosed() throws Exception {
        FakeClock clock = FakeClock.at(Instant.parse("2030-01-01T00:00:00Z"));
        try (SilentServer server = SilentServer.acceptingLogin()) {
            PgConnection connection = PgConnect.open(vertx, server.options(), new FakeTimer(clock), BOUND, Duration.ofMillis(200))
                    .await(DEADLINE_SECONDS, TimeUnit.SECONDS);
            Peer socket = server.awaitConnection();
            Future<?> query = connection.query("select 1").execute();
            assertTrue(socket.closedByClient(), "closed after its silence");
            assertTrue(query.transform(done -> Future.succeededFuture(done.failed())).await(DEADLINE_SECONDS, TimeUnit.SECONDS), "the statement failed");
        }
    }

    @Test
    void aConnectionClosedByItsOwnerClosesItsPool() throws Exception {
        FakeClock clock = FakeClock.at(Instant.parse("2030-01-01T00:00:00Z"));
        try (SilentServer server = SilentServer.acceptingLogin()) {
            Pool pool = pool(server);
            PgConnect.open(pool, new FakeTimer(clock), BOUND).await(DEADLINE_SECONDS, TimeUnit.SECONDS).close().await(DEADLINE_SECONDS, TimeUnit.SECONDS);
            assertClosed(pool);
        }
    }

    @Test
    void aConnectionTheServerEndsClosesItsPool() throws Exception {
        FakeClock clock = FakeClock.at(Instant.parse("2030-01-01T00:00:00Z"));
        try (SilentServer server = SilentServer.acceptingLogin()) {
            Pool pool = pool(server);
            PgConnect.open(pool, new FakeTimer(clock), BOUND).await(DEADLINE_SECONDS, TimeUnit.SECONDS);
            server.awaitConnection();
            server.close();   // ends the session and refuses every connection after it
            assertClosed(pool);
        }
    }

    @Test
    void aConnectionTheServerEndsClosesItsPoolAndThenTellsItsOwner() throws Exception {
        FakeClock clock = FakeClock.at(Instant.parse("2030-01-01T00:00:00Z"));
        try (SilentServer server = SilentServer.acceptingLogin()) {
            Pool pool = pool(server);
            PgConnection connection = PgConnect.open(pool, new FakeTimer(clock), BOUND).await(DEADLINE_SECONDS, TimeUnit.SECONDS);
            CountDownLatch told = new CountDownLatch(1);
            connection.closeHandler(gone -> told.countDown());
            server.awaitConnection();
            server.close();   // ends the session and refuses every connection after it
            assertTrue(told.await(DEADLINE_SECONDS, TimeUnit.SECONDS), "the owner's close handler ran");
            assertClosed(pool);
        }
    }

    private static Pool pool(SilentServer server) {
        return PgBuilder.pool().connectingTo(server.options()).with(new PoolOptions().setMaxSize(1)).using(vertx).build();
    }

    /**
     * Waits until {@code pool} refuses a connection because it is closed. An open pool connects to the server, or keeps waiting
     * for it; a connection it gives meanwhile, because the close had not reached it yet, is closed and the pool asked again. A
     * refused connection is no sign of a closed pool, so the pool is asked again then too.
     */
    private static void assertClosed(Pool pool) {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(DEADLINE_SECONDS);
        while (true) {
            Future<SqlConnection> attempt = pool.getConnection();
            while (!attempt.isComplete()) {
                if (System.nanoTime() > end) throw new AssertionError("the pool was not closed within " + DEADLINE_SECONDS + " s");
                Thread.onSpinWait();
            }
            if (attempt.failed()) {
                if (attempt.cause() instanceof ConnectException) continue;
                return;
            }
            attempt.result().close();
        }
    }

    @Test
    void anOpenConnectionIsNotClosedByTheBoundOfItsAttempt() throws Exception {
        FakeClock clock = FakeClock.at(Instant.parse("2030-01-01T00:00:00Z"));
        try (SilentServer server = SilentServer.acceptingLogin()) {
            PgConnection connection = PgConnect.open(vertx, server.options(), new FakeTimer(clock), BOUND).await(DEADLINE_SECONDS, TimeUnit.SECONDS);
            Peer socket = server.awaitConnection();
            clock.advance(BOUND.multipliedBy(2));
            assertFalse(socket.isClosed(), "the socket is still open");
            connection.close().await(DEADLINE_SECONDS, TimeUnit.SECONDS);
        }
    }
}
