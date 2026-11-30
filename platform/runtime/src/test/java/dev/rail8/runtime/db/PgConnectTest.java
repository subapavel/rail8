package dev.rail8.runtime.db;

import dev.rail8.runtime.db.SilentServer.Peer;
import dev.rail8.testkit.FakeClock;
import dev.rail8.testkit.FakeTimer;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.pgclient.PgConnection;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static dev.rail8.runtime.db.SilentServer.DEADLINE_SECONDS;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A connection opened with {@link PgConnect} closes its socket when its attempt runs out of its bound on the node's timer, while
 * the server has accepted the connection and says nothing, and when it is closed. The bound is the node's own timer, so the test
 * drives the fake clock and waits for no real time.
 */
class PgConnectTest {

    static final Duration BOUND = Duration.ofSeconds(10);
    static Vertx vertx;

    @BeforeAll
    static void start() {
        vertx = Vertx.vertx();
    }

    @AfterAll
    static void stop() {
        vertx.close().await();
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
    void anAttemptTheServerRefusesFails() throws Exception {
        FakeClock clock = FakeClock.at(Instant.parse("2030-01-01T00:00:00Z"));
        SilentServer server = SilentServer.start();
        var options = server.options();
        server.close();
        Future<PgConnection> opening = PgConnect.open(vertx, options, new FakeTimer(clock), BOUND);
        Throwable failure = assertThrows(Exception.class, () -> opening.await(DEADLINE_SECONDS, TimeUnit.SECONDS));
        assertFalse(failure instanceof TimeoutException, "the refusal is the failure, not the bound: " + failure);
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
