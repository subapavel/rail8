package dev.rail8.runtime.node;

import dev.rail8.runtime.db.SilentServer;
import dev.rail8.runtime.db.SilentServer.Peer;
import dev.rail8.testkit.FakeClock;
import dev.rail8.testkit.FakeTimer;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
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
 * A call on the membership whose connection is still in its handshake when the bound passes, because the server accepted the
 * connection and says nothing, fails with the bound's timeout and closes the socket of that attempt. The bound is the node's own
 * timer, so the test drives the fake clock and waits for no real time.
 */
class PgMembershipConnectSilenceTest {

    static final Duration LEASE = Duration.ofSeconds(30);
    static final Duration BOUND = LEASE.dividedBy(2);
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
    void aJoinWhoseConnectionNeverCompletesItsHandshakeFailsAtTheBoundAndClosesTheSocket() throws Exception {
        FakeClock clock = FakeClock.at(Instant.parse("2030-01-01T00:00:00Z"));
        try (SilentServer server = SilentServer.start()) {
            PgMembership membership = PgMembership.connecting(vertx, server.options(), null, new FakeTimer(clock), BOUND);
            Future<Long> join = membership.join("silent-1", LEASE);
            Peer socket = server.awaitConnection();
            clock.advance(BOUND.minusMillis(1));
            assertFalse(join.isComplete(), "the join waits while the bound has not passed");

            clock.advance(Duration.ofMillis(1));
            Throwable failure = assertThrows(Exception.class, () -> join.await(DEADLINE_SECONDS, TimeUnit.SECONDS));
            assertInstanceOf(TimeoutException.class, failure, "the join fails at the bound");
            assertTrue(socket.closedByClient(), "the socket of the abandoned attempt was closed");
            membership.close().await(DEADLINE_SECONDS, TimeUnit.SECONDS);
        }
    }

    @Test
    void theNextCallAfterAnAbandonedAttemptOpensAnotherConnection() throws Exception {
        FakeClock clock = FakeClock.at(Instant.parse("2030-01-01T00:00:00Z"));
        try (SilentServer server = SilentServer.start()) {
            PgMembership membership = PgMembership.connecting(vertx, server.options(), null, new FakeTimer(clock), BOUND);
            Future<Long> first = membership.join("silent-2", LEASE);
            server.awaitConnection();
            clock.advance(BOUND);
            assertThrows(Exception.class, () -> first.await(DEADLINE_SECONDS, TimeUnit.SECONDS));

            Future<Long> second = membership.join("silent-2", LEASE);
            Peer again = server.awaitConnection();
            assertFalse(second.isComplete(), "the next join is waiting on a connection of its own");
            clock.advance(BOUND);
            assertThrows(Exception.class, () -> second.await(DEADLINE_SECONDS, TimeUnit.SECONDS));
            assertTrue(again.closedByClient(), "the second attempt's socket was closed too");
            membership.close().await(DEADLINE_SECONDS, TimeUnit.SECONDS);
        }
    }
}
