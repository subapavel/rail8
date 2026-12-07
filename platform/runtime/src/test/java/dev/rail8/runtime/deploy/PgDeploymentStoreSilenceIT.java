package dev.rail8.runtime.deploy;

import dev.rail8.runtime.db.Migrations;
import dev.rail8.runtime.journal.PgWire;
import dev.rail8.testkit.FakeClock;
import dev.rail8.testkit.FakeTimer;
import dev.rail8.testkit.SharedPostgres;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.pgclient.PgConnection;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.SqlConnection;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A step on the pool's lock connection whose server went silent after the statement was sent fails once the bound has passed on
 * the node's timer, and the connection is closed: the lock's holder never waits for the server, and a later step on that
 * connection fails at once. A relay in front of Postgres holds the statement, so the server never receives it and never answers,
 * as a cut network or a frozen host does. The bound is the node's own timer, so the test drives the fake clock.
 */
class PgDeploymentStoreSilenceIT {

    static final SharedPostgres pg = SharedPostgres.database();
    static final Duration BOUND = Duration.ofSeconds(10);
    static final long DEADLINE_SECONDS = 20;
    static final String SESSIONS = "select count(*) from pg_stat_activity where application_name = 'silence-deploy' and pid <> pg_backend_pid()";
    static Vertx vertx;
    static Pool pool;

    @BeforeAll
    static void start() {
        pg.start();
        vertx = Vertx.vertx();
        pool = PgBuilder.pool().connectingTo(options(pg.getHost(), pg.getMappedPort(5432))).with(new PoolOptions().setMaxSize(2)).using(vertx).build();
        Migrations.migrate(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
    }

    @AfterAll
    static void stop() {
        pool.close().await();
        vertx.close().await();
        pg.stop();
    }

    private static PgConnectOptions options(String host, int port) {
        return new PgConnectOptions().setHost(host).setPort(port).setDatabase(pg.getDatabaseName()).setUser(pg.getUsername())
                .setPassword(pg.getPassword()).setCachePreparedStatements(true);
    }

    private static PgDeploymentStore storeThrough(PgWire wire, FakeTimer timer) {
        PgConnectOptions through = options("127.0.0.1", wire.port()).addProperty("application_name", "silence-deploy");
        return new PgDeploymentStore(pool, () -> PgConnection.connect(vertx, through).map(c -> (SqlConnection) c), null, timer, BOUND);
    }

    /** Waits until {@code step} ended, and checks that it failed with the bound's timeout, not that the wait for it ran out. */
    private static void failsAsATimeout(Future<?> step, String what) {
        waitUntil(step::isComplete, what + ": it did not end");
        assertTrue(step.failed(), what);
        assertInstanceOf(TimeoutException.class, step.cause(), what);
        assertTrue(step.cause().getMessage().contains("did not answer within"), step.cause().getMessage());
    }

    private static void waitUntil(java.util.function.BooleanSupplier condition, String what) {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(DEADLINE_SECONDS);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > end) throw new AssertionError("not within " + DEADLINE_SECONDS + " s: " + what);
            Thread.onSpinWait();
        }
    }

    @Test
    void aLockWhoseTryIsNeverAnsweredFailsAtTheBound() throws Exception {
        FakeClock clock = FakeClock.at(Instant.parse("2030-01-01T00:00:00Z"));
        try (PgWire wire = new PgWire(pg.getHost(), pg.getMappedPort(5432))) {
            FakeTimer timer = new FakeTimer(clock);
            PgDeploymentStore store = storeThrough(wire, timer);
            PgWire.Held held = wire.holdNext(PgWire.statementStarting("select pg_try_advisory_lock"));
            Future<Optional<DeploymentStore.PoolLock>> locking = store.lock();
            held.awaitReached();
            // the try is sent on the connection's event loop, which arms its bound right after: the relay may hold it first
            waitUntil(() -> timer.pending() == 1, "the lock's bound is armed");
            clock.advance(BOUND.minusMillis(1));
            assertFalse(locking.isComplete(), "the lock waits while the bound has not passed");

            clock.advance(Duration.ofMillis(1));
            failsAsATimeout(locking, "the lock fails once the bound has passed, it does not wait for the server");
            held.releaseQuietly();
        }
    }

    @Test
    void aReadOnTheLocksConnectionThatIsNeverAnsweredFailsAtTheBoundAndClosesTheConnection() throws Exception {
        FakeClock clock = FakeClock.at(Instant.parse("2030-01-01T00:00:00Z"));
        try (PgWire wire = new PgWire(pg.getHost(), pg.getMappedPort(5432))) {
            PgDeploymentStore store = storeThrough(wire, new FakeTimer(clock));
            DeploymentStore.PoolLock lock = store.lock().await(DEADLINE_SECONDS, TimeUnit.SECONDS).orElseThrow();
            PgWire.Held held = wire.holdNext(PgWire.statementStarting("select deployment, flow, step, connection"));
            Future<?> read = lock.connectionUses();
            held.awaitReached();

            clock.advance(BOUND);
            failsAsATimeout(read, "the read fails at the bound");
            Future<?> next = lock.connectionUses();
            assertTrue(next.isComplete(), "the connection was closed: the next step on it ends at once, it does not wait");
            assertTrue(next.failed(), "the next step on the closed connection fails");
            held.releaseQuietly();
            lock.close().await(DEADLINE_SECONDS, TimeUnit.SECONDS);
        }
    }

    @Test
    void aWriteOnTheLocksConnectionThatIsNeverAnsweredFailsAtTheBound() throws Exception {
        FakeClock clock = FakeClock.at(Instant.parse("2030-01-01T00:00:00Z"));
        try (PgWire wire = new PgWire(pg.getHost(), pg.getMappedPort(5432))) {
            PgDeploymentStore store = storeThrough(wire, new FakeTimer(clock));
            DeploymentStore.PoolLock lock = store.lock().await(DEADLINE_SECONDS, TimeUnit.SECONDS).orElseThrow();
            PgWire.Held held = wire.holdNext(PgWire.statementStarting("update deploy_pool"));
            Future<Long> write = lock.delete("shop", TestActors.named("test"), new JsonObject());
            held.awaitReached();

            clock.advance(BOUND);
            failsAsATimeout(write, "the write fails at the bound");
            Future<Void> closing = lock.close();   // the connection is closed and may never answer a second close: this does not wait for one
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(DEADLINE_SECONDS);
            while (!closing.isComplete()) {
                if (System.nanoTime() > end) throw new AssertionError("the lock's close did not end within " + DEADLINE_SECONDS + " s");
                clock.advance(BOUND);
                Thread.onSpinWait();
            }
            held.releaseQuietly();
        }
    }

    @Test
    void anUnlockThatIsNeverAnsweredEndsAtTheBound() throws Exception {
        FakeClock clock = FakeClock.at(Instant.parse("2030-01-01T00:00:00Z"));
        try (PgWire wire = new PgWire(pg.getHost(), pg.getMappedPort(5432))) {
            PgDeploymentStore store = storeThrough(wire, new FakeTimer(clock));
            DeploymentStore.PoolLock lock = store.lock().await(DEADLINE_SECONDS, TimeUnit.SECONDS).orElseThrow();
            PgWire.Held held = wire.holdNext(PgWire.statementStarting("select pg_advisory_unlock"));
            Future<Void> closing = lock.close();
            held.awaitReached();
            assertFalse(closing.isComplete(), "the close waits for the unlock");

            clock.advance(BOUND);
            closing.await(DEADLINE_SECONDS, TimeUnit.SECONDS);
            held.releaseQuietly();   // the unlock reaches the server now: a connection the client closed ends its session
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(DEADLINE_SECONDS);
            while (pool.query(SESSIONS).execute().await().iterator().next().getInteger(0) != 0) {
                if (System.nanoTime() > end) throw new AssertionError("the lock's connection was not closed within " + DEADLINE_SECONDS + " s of the close");
                Thread.onSpinWait();
            }
        }
    }
}
