package dev.rail8.runtime.journal;

import dev.rail8.core.flow.Workers;
import dev.rail8.runtime.queue.PgWorkSignals;
import dev.rail8.testkit.FakeClock;
import dev.rail8.testkit.FakeTimer;
import dev.rail8.testkit.SharedPostgres;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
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
 * A try of the work events' listening connection whose server went silent after the {@code LISTEN} was sent is given up once the
 * attempt bound has passed on the node's timer: {@link PgWorkSignals#start()} fails, and a reconnect arms the next try, which
 * listens. A relay in front of Postgres holds the {@code LISTEN}, so the server never receives it, as a cut network or a frozen
 * host does. The bound is the node's own timer, so the test drives the fake clock and waits for no real time.
 */
class PgWorkSignalsSilenceIT {

    static final SharedPostgres pg = SharedPostgres.database();
    static final Duration BOUND = Duration.ofSeconds(60);
    static final long DEADLINE_SECONDS = 20;
    static final String LISTENING = "select count(*) from pg_stat_activity where datname = current_database() and query ilike 'listen%'"
            + " and application_name = 'silence-listen' and pid <> pg_backend_pid()";
    static Vertx vertx;
    static Pool pool;

    @BeforeAll
    static void start() {
        pg.start();
        vertx = Vertx.vertx();
        pool = PgBuilder.pool().connectingTo(options(pg.getHost(), pg.getMappedPort(5432))).with(new PoolOptions().setMaxSize(2)).using(vertx).build();
    }

    @AfterAll
    static void stop() {
        pool.close().await();
        vertx.close().await();
        pg.stop();
    }

    private static PgConnectOptions options(String host, int port) {
        return new PgConnectOptions().setHost(host).setPort(port).setDatabase(pg.getDatabaseName()).setUser(pg.getUsername())
                .setPassword(pg.getPassword()).addProperty("application_name", "silence-listen");
    }

    private static int sessions() {
        return pool.query("select count(*) from pg_stat_activity where application_name = 'silence-listen' and pid <> pg_backend_pid()").execute().await()
                .iterator().next().getInteger(0);
    }

    private static int listening() {
        return pool.query(LISTENING).execute().await().iterator().next().getInteger(0);
    }

    @Test
    void aStartWhoseListenIsNeverAnsweredFailsAtTheBound() throws Exception {
        FakeClock clock = FakeClock.at(Instant.parse("2030-01-01T00:00:00Z"));
        try (PgWire wire = new PgWire(pg.getHost(), pg.getMappedPort(5432))) {
            PgWorkSignals signals = new PgWorkSignals(vertx, options("127.0.0.1", wire.port()), pool, "n-silent", new Workers(), new FakeTimer(clock),
                    Future::succeededFuture, Future::succeededFuture, BOUND);
            PgWire.Held held = wire.holdNext(PgWire.query(PgWorkSignals.LISTEN));
            Future<Void> started = signals.start();
            held.awaitReached();
            clock.advance(BOUND.minusMillis(1));
            assertFalse(started.isComplete(), "the start waits while the bound has not passed");

            clock.advance(Duration.ofMillis(1));
            PgWorkSignalsIT.until(started::isComplete, () -> "the start ends once the bound has passed, it does not wait for the server");
            assertTrue(started.failed(), "the start fails");
            assertInstanceOf(TimeoutException.class, started.cause(), "with the bound's timeout, not the wait's");
            assertTrue(started.cause().getMessage().contains("did not answer within"), started.cause().getMessage());
            held.releaseQuietly();
            signals.close().await(DEADLINE_SECONDS, TimeUnit.SECONDS);
        }
    }

    @Test
    void aReconnectWhoseListenIsNeverAnsweredIsGivenUpAndTheNextTryListens() throws Exception {
        FakeClock clock = FakeClock.at(Instant.parse("2030-01-01T00:00:00Z"));
        FakeTimer timer = new FakeTimer(clock);
        try (PgWire wire = new PgWire(pg.getHost(), pg.getMappedPort(5432))) {
            PgWorkSignals signals = new PgWorkSignals(vertx, options("127.0.0.1", wire.port()), pool, "n-silent", new Workers(), timer,
                    Future::succeededFuture, Future::succeededFuture, BOUND);
            try {
                signals.start().await(DEADLINE_SECONDS, TimeUnit.SECONDS);
                PgWorkSignalsIT.until(() -> listening() == 1, () -> "witness: the node listens through the relay");

                PgWire.Held held = wire.holdNext(PgWire.query(PgWorkSignals.LISTEN));
                pool.query("select pg_terminate_backend(pid) from pg_stat_activity where application_name = 'silence-listen' and pid <> pg_backend_pid()")
                        .execute().await(DEADLINE_SECONDS, TimeUnit.SECONDS);
                PgWorkSignalsIT.until(() -> timer.pending() == 1, () -> "the lost connection armed its reconnect");
                clock.advance(timer.nextDelay());   // the first reconnect: its LISTEN is held
                held.awaitReached();
                clock.advance(BOUND);   // the try is given up; its connection's close waits, bound, while the relay holds its session
                PgWorkSignalsIT.until(() -> timer.pending() == 2, () -> "the given-up try armed the next reconnect and its connection's close bound");
                assertEquals(Duration.ofMillis(200), timer.nextDelay(), "the next reconnect comes first, at the doubled backoff");
                clock.advance(timer.nextDelay());   // its LISTEN is not held
                PgWorkSignalsIT.until(() -> listening() == 1, () -> "the next try listens");
                held.releaseQuietly();   // the given-up try's LISTEN reaches the server now: a connection the client closed ends its session
                PgWorkSignalsIT.until(() -> sessions() == 1, () -> "the given-up try's connection was closed: only the listening session is left");
                PgWorkSignalsIT.until(() -> timer.pending() == 0, () -> "the given-up try's close ended with its session and took its bound back");
            } finally {
                signals.close().await(DEADLINE_SECONDS, TimeUnit.SECONDS);
            }
        }
    }

}
