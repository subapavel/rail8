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

    /** Waits until {@code call} ended, and checks that it failed with the bound's timeout, not that the wait for it ran out. */
    private static void failsAsATimeout(Future<?> call, String what) {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(DEADLINE_SECONDS);
        while (!call.isComplete()) {
            if (System.nanoTime() > end) throw new AssertionError("not within " + DEADLINE_SECONDS + " s: " + what);
            Thread.onSpinWait();
        }
        assertTrue(call.failed(), what);
        assertInstanceOf(TimeoutException.class, call.cause(), what);
        assertTrue(call.cause().getMessage().contains("did not answer within"), call.cause().getMessage());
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
                failsAsATimeout(renew, "the renew fails once the bound has passed, it does not wait for the server");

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
                PgWire.Held held = wire.holdNext(PgWire.statementStarting("insert into nodes"));
                Future<Long> join = membership.join("silent-2", LEASE);
                held.awaitReached();

                clock.advance(BOUND);
                failsAsATimeout(join, "the join fails at the bound: the node's start does not wait for the server");
                assertEquals(0, membership.epoch(), "the join never answered");
                held.releaseQuietly();
            } finally {
                membership.close().await(DEADLINE_SECONDS, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void aCallsBoundDropsTheConnectionItRanOnNotTheOneAfterIt() throws Exception {
        FakeClock clock = FakeClock.at(Instant.parse("2030-01-01T00:00:00Z"));
        try (PgWire wire = new PgWire(pg.getHost(), pg.getMappedPort(5432))) {
            PgMembership membership = PgMembership.connecting(vertx, through(wire), null, new FakeTimer(clock), BOUND);
            try {
                long epoch = membership.join("silent-3", LEASE).await(DEADLINE_SECONDS, TimeUnit.SECONDS);
                PgWire.Held first = wire.holdNext(PgWire.statementStarting("with me as (update nodes"));
                Future<Membership.Renewal> stuck = membership.renew("silent-3", epoch, LEASE);
                first.awaitReached();

                clock.advance(Duration.ofSeconds(5));
                membership.reconnect();   // as the node lease does: the stuck call's connection is dropped, the next call opens another
                PgWire.Held second = wire.holdNext(PgWire.statementStarting("with me as (update nodes"));
                Future<Membership.Renewal> next = membership.renew("silent-3", epoch, LEASE);
                second.awaitReached();

                clock.advance(BOUND.minusSeconds(5));   // the stuck call's bound passes; the next call's has 5 s to go
                failsAsATimeout(stuck, "the stuck call fails at its bound");
                assertFalse(next.isComplete(), "the next call is still waiting for its own bound");
                second.releaseQuietly();
                assertTrue(next.await(DEADLINE_SECONDS, TimeUnit.SECONDS).renewed(), "the stuck call's bound did not close the connection of the call after it");
                first.releaseQuietly();
            } finally {
                membership.close().await(DEADLINE_SECONDS, TimeUnit.SECONDS);
            }
        }
    }
}
