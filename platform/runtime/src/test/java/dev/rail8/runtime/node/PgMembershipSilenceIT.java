package dev.rail8.runtime.node;

import dev.rail8.core.node.Membership;
import dev.rail8.runtime.db.Migrations;
import dev.rail8.runtime.journal.PgWire;
import dev.rail8.testkit.FakeClock;
import dev.rail8.testkit.FakeTimer;
import dev.rail8.testkit.SharedPostgres;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.pgclient.PgConnectOptions;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A call on the membership's connection whose server went silent after the statement was sent fails once the bound has passed on
 * the node's timer, and the next call runs on a connection opened again. A relay in front of Postgres holds the statement: the
 * server never receives it and never answers, as a cut network or a frozen host does. The bound is the node's own timer, so the
 * test drives the fake clock and waits for no real time.
 */
class PgMembershipSilenceIT {

    static final SharedPostgres pg = SharedPostgres.database();
    static final Duration LEASE = Duration.ofSeconds(30);
    static final Duration BOUND = LEASE.dividedBy(2);
    static final long DEADLINE_SECONDS = 20;
    static Vertx vertx;

    @BeforeAll
    static void start() {
        pg.start();
        vertx = Vertx.vertx();
        Migrations.migrate(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
    }

    @AfterAll
    static void stop() { vertx.close().await(); pg.stop(); }

    private static PgConnectOptions through(PgWire wire) {
        return new PgConnectOptions().setHost("127.0.0.1").setPort(wire.port()).setDatabase(pg.getDatabaseName())
                .setUser(pg.getUsername()).setPassword(pg.getPassword());
    }

    @Test
    void aRenewOnASilentConnectionFailsAtTheBoundAndTheNextCallOpensAnother() throws Exception {
        FakeClock clock = FakeClock.at(Instant.parse("2030-01-01T00:00:00Z"));
        try (PgWire wire = new PgWire(pg.getHost(), pg.getMappedPort(5432))) {
            PgMembership membership = PgMembership.connecting(vertx, through(wire), null, new FakeTimer(clock), BOUND);
            try {
                long epoch = membership.join("silent-1", LEASE).await(DEADLINE_SECONDS, TimeUnit.SECONDS);
                assertTrue(membership.renew("silent-1", epoch, LEASE).await(DEADLINE_SECONDS, TimeUnit.SECONDS).renewed(), "witness: it renews through the relay");

                PgWire.Held held = wire.holdNext(PgWire.statementStarting("with me as (update nodes"));
                Future<Membership.Renewal> renew = membership.renew("silent-1", epoch, LEASE);
                held.awaitReached();
                clock.advance(BOUND.minusMillis(1));
                assertFalse(renew.isComplete(), "the renew waits while the bound has not passed");

                clock.advance(Duration.ofMillis(1));
                Throwable failure = assertThrows(Exception.class, () -> renew.await(DEADLINE_SECONDS, TimeUnit.SECONDS),
                        "the renew fails once the bound has passed, it does not wait for the server");
                assertInstanceOf(TimeoutException.class, failure.getCause() == null ? failure : failure.getCause(), String.valueOf(failure));

                assertTrue(membership.renew("silent-1", epoch, LEASE).await(DEADLINE_SECONDS, TimeUnit.SECONDS).renewed(),
                        "the next call runs on a connection opened again");
                held.releaseQuietly();
            } finally {
                membership.close().await(DEADLINE_SECONDS, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void aJoinOnASilentConnectionFailsAtTheBound() throws Exception {
        FakeClock clock = FakeClock.at(Instant.parse("2030-01-01T00:00:00Z"));
        try (PgWire wire = new PgWire(pg.getHost(), pg.getMappedPort(5432))) {
            PgMembership membership = PgMembership.connecting(vertx, through(wire), null, new FakeTimer(clock), BOUND);
            try {
                PgWire.Held held = wire.holdNext(PgWire.statementStarting("with old as"));
                Future<Long> join = membership.join("silent-2", LEASE);
                held.awaitReached();

                clock.advance(BOUND);
                assertThrows(Exception.class, () -> join.await(DEADLINE_SECONDS, TimeUnit.SECONDS), "the join fails at the bound: the node's start does not wait for the server");
                assertEquals(0, membership.epoch(), "the join never answered");
                held.releaseQuietly();
            } finally {
                membership.close().await(DEADLINE_SECONDS, TimeUnit.SECONDS);
            }
        }
    }
}
