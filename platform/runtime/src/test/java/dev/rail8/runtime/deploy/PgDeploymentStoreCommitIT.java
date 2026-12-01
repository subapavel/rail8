package dev.rail8.runtime.deploy;

import dev.rail8.api.Timer;
import dev.rail8.runtime.db.Migrations;
import dev.rail8.runtime.journal.PgWire;
import dev.rail8.testkit.FakeClock;
import dev.rail8.testkit.FakeTimer;
import dev.rail8.testkit.SharedPostgres;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.pgclient.PgConnection;
import io.vertx.pgclient.PgException;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.PreparedQuery;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Transaction;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

import static dev.rail8.runtime.deploy.DeploymentStoreContract.AT;
import static dev.rail8.runtime.deploy.DeploymentStoreContract.BY;
import static dev.rail8.runtime.deploy.DeploymentStoreContract.C_1;
import static dev.rail8.runtime.deploy.DeploymentStoreContract.C_2;
import static dev.rail8.runtime.deploy.DeploymentStoreContract.SHA_1;
import static dev.rail8.runtime.deploy.DeploymentStoreContract.SHA_2;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The answer of a save and of a delete through the pool's lock, decided by where the write stood and never by the type of a
 * failure: once its {@code COMMIT} may have been sent, a lost reply, a FATAL reply and the bound passing are
 * {@link DeploymentStore.RecordUnknown}; an ERROR reply to the {@code COMMIT}, a failure before it, a bound that passes before it
 * and a bound that cannot be armed are known, and each of those leaves the record, the generation and the audit as they were.
 *
 * <p>A relay in front of Postgres ({@link PgWire}) holds, cuts or replaces what the store's lock connection sends and receives,
 * so the server either never answers or answers something else. Each lock connection is also wrapped: its close can be held,
 * as a socket's close takes effect only later on its event loop, and its {@code COMMIT} calls and the answer of its audit row's
 * insert are seen. The store's bound runs on a fake clock.
 */
class PgDeploymentStoreCommitIT {

    static final SharedPostgres pg = SharedPostgres.database();
    static final Duration BOUND = Duration.ofSeconds(10);
    static final long DEADLINE_SECONDS = 20;
    static final String APP = "commit-deploy";
    static final String SESSIONS = "select count(*) from pg_stat_activity where application_name = '" + APP + "' and pid <> pg_backend_pid()";
    static Vertx vertx;
    static Pool pool;

    /** A save that replaces shop's record, or the delete of shop's record. */
    enum Write {
        SAVE {
            @Override
            Future<Long> on(DeploymentStore.PoolLock lock) {
                return lock.save(DeploymentStoreContract.record("shop", "2.0.0", C_2, SHA_2, AT), BY, new JsonObject().put("outcome", "deployed"));
            }
        },
        DELETE {
            @Override
            Future<Long> on(DeploymentStore.PoolLock lock) {
                return lock.delete("shop", BY, new JsonObject().put("version", "1.0.0"));
            }
        };

        abstract Future<Long> on(DeploymentStore.PoolLock lock);
    }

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

    @BeforeEach
    void empty() {
        pool.query("truncate deployments, retiring, node_packages, deployment_systems, deployment_connection_uses").execute().await();
        pool.query("delete from audit where action in ('deploy', 'undeploy')").execute().await();
    }

    private static PgConnectOptions options(String host, int port) {
        return new PgConnectOptions().setHost(host).setPort(port).setDatabase(pg.getDatabaseName()).setUser(pg.getUsername())
                .setPassword(pg.getPassword()).setCachePreparedStatements(true);
    }

    // --- fixture

    /** One case's store: through {@code wire}, on {@code timer}, each lock connection {@link Watched}. */
    private static final class Case {
        final FakeClock clock = FakeClock.at(Instant.parse("2030-01-01T00:00:00Z"));
        final FakeTimer fake = new FakeTimer(clock);
        /** Set: the timer throws at each registration. */
        volatile boolean refusing;
        final Timer timer = (delay, task) -> {
            if (refusing) throw new IllegalStateException("the timer refuses the registration (test)");
            return fake.schedule(delay, task);
        };
        final Watched watched = new Watched();
        final PgDeploymentStore store;

        Case(PgWire wire) {
            PgConnectOptions through = options("127.0.0.1", wire.port()).addProperty("application_name", APP);
            store = new PgDeploymentStore(pool, () -> PgConnection.connect(vertx, through).map(watched::wrap), null, timer, BOUND);
        }

        /** shop 1.0.0 saved, the lock freed. */
        void seed() {
            DeploymentStore.PoolLock lock = lock();
            Future<Long> saved = lock.save(DeploymentStoreContract.record("shop", "1.0.0", C_1, SHA_1, AT), BY, new JsonObject());
            waitUntil(saved::isComplete, "fixture: shop 1.0.0 is saved");
            assertTrue(saved.succeeded(), "fixture: shop 1.0.0 is saved: " + saved.cause());
            close(lock);
            watched.commits.set(0);   // the case counts its own COMMITs, not the seed's
        }

        DeploymentStore.PoolLock lock() {
            try {
                return store.lock().await(DEADLINE_SECONDS, TimeUnit.SECONDS).orElseThrow();
            } catch (java.util.concurrent.TimeoutException e) {
                throw new AssertionError("fixture: the lock was not taken within " + DEADLINE_SECONDS + " s", e);
            }
        }

        /** Frees {@code lock}; a connection a bound closed may never answer a second close, so the clock moves until it ends. */
        void close(DeploymentStore.PoolLock lock) {
            refusing = false;
            watched.closing.tryComplete();
            Future<Void> closing = lock.close();
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(DEADLINE_SECONDS);
            while (!closing.isComplete()) {
                if (System.nanoTime() > end) throw new AssertionError("the lock's close did not end within " + DEADLINE_SECONDS + " s");
                clock.advance(BOUND);
                Thread.onSpinWait();
            }
            waitUntil(() -> pool.query(SESSIONS).execute().await().iterator().next().getInteger(0) == 0,
                    "the lock's session ended on the server: whatever it did is settled");
        }
    }

    /**
     * Each lock connection wrapped: {@link #closing}, once held, holds its close until completed; each {@code COMMIT} called is
     * counted; the answer of its audit row's insert reaches the store through {@link #auditAnswered}, counted down once the store
     * has acted on it.
     */
    private static final class Watched {
        /** Completed: a close goes through. A case that holds closes replaces it with a pending one. */
        volatile Promise<Void> closing = completed();
        final AtomicInteger commits = new AtomicInteger();
        final CountDownLatch auditAnswered = new CountDownLatch(1);

        private static Promise<Void> completed() {
            Promise<Void> p = Promise.promise();
            p.complete();
            return p;
        }

        void holdCloses() {
            closing = Promise.promise();
        }

        SqlConnection wrap(PgConnection real) {
            return proxy(SqlConnection.class, real, (method, args) -> switch (method.getName()) {
                case "close" -> {
                    Promise<Void> gate = closing;
                    yield gate.future().compose(go -> real.close());
                }
                case "begin" -> real.begin().map(tx -> proxy(Transaction.class, tx, (m, a) -> {
                    if (m.getName().equals("commit")) commits.incrementAndGet();
                    return invoke(m, tx, a);
                }));
                case "preparedQuery" -> {
                    Object query = invoke(method, real, args);
                    if (!((String) args[0]).startsWith("insert into audit")) yield query;
                    yield proxy(PreparedQuery.class, query, (m, a) -> {
                        Object answer = invoke(m, query, a);
                        if (!m.getName().equals("execute")) return answer;
                        Promise<Object> relayed = Promise.promise();
                        ((Future<?>) answer).onComplete(done -> {
                            if (done.succeeded()) relayed.complete(done.result());
                            else relayed.fail(done.cause());
                            auditAnswered.countDown();   // the store's continuation ran inside the completion above
                        });
                        return relayed.future();
                    });
                }
                default -> invoke(method, real, args);
            });
        }
    }

    private interface Call {
        Object call(Method method, Object[] args) throws Throwable;
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, Object real, Call call) {
        return (T) Proxy.newProxyInstance(PgDeploymentStoreCommitIT.class.getClassLoader(), new Class<?>[]{type}, (self, method, args) -> call.call(method, args));
    }

    private static Object invoke(Method method, Object target, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    private static void waitUntil(BooleanSupplier condition, String what) {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(DEADLINE_SECONDS);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > end) throw new AssertionError("not within " + DEADLINE_SECONDS + " s: " + what);
            Thread.onSpinWait();
        }
    }

    private static void assertUnknown(Future<Long> write, String what) {
        waitUntil(write::isComplete, what + ": the write ended");
        assertTrue(write.failed(), what + ": the write fails");
        assertInstanceOf(DeploymentStore.RecordUnknown.class, write.cause(), what + ": " + write.cause());
    }

    private static Throwable assertKnown(Future<Long> write, String what) {
        waitUntil(write::isComplete, what + ": the write ended");
        assertTrue(write.failed(), what + ": the write fails");
        assertFalse(write.cause() instanceof DeploymentStore.RecordUnknown, what + ": a known failure, not " + write.cause());
        return write.cause();
    }

    /** The pool's generation, records and marks, and the deploy audit rows, as the server holds them now. */
    private record Stored(DeploymentStore.Snapshot snapshot, List<String> audit) { }

    private static Stored now(Case c) {
        List<String> audit = new ArrayList<>();
        pool.query("select action || ' ' || subject || ' ' || detail::text from audit where action in ('deploy', 'undeploy') order by id").execute().await()
                .forEach(r -> audit.add(r.getString(0)));
        return new Stored(c.store.read().await(), audit);
    }

    private static Predicate<PgWire.Sent> commit() {
        return PgWire.query("COMMIT");
    }

    // --- unknown: the COMMIT may have been sent

    /** [r1.4, r2.6, r2.7] The connection closes while the COMMIT is in flight; the server gets it after all, and the write lands. */
    @ParameterizedTest
    @EnumSource(Write.class)
    void aConnectionClosedWhileTheCommitIsInFlightIsUnknown(Write write) throws Exception {
        try (PgWire wire = new PgWire(pg.getHost(), pg.getMappedPort(5432))) {
            Case c = new Case(wire);
            c.seed();
            Stored before = now(c);
            DeploymentStore.PoolLock lock = c.lock();
            PgWire.Held held = wire.holdNext(commit());
            Future<Long> writing = write.on(lock);
            held.awaitReached();

            held.cut();   // the client's side closes: the COMMIT was sent, its reply never comes
            assertUnknown(writing, "a reply lost with the connection");
            held.commitAfterCut();   // the server receives the COMMIT now
            c.close(lock);
            assertNotEquals(before, now(c), "the write landed: calling its failure known would have been false");
        }
    }

    /** [r1.4, r2.6, r2.7] The COMMIT is answered FATAL, as when the server ends the session; it committed meanwhile. */
    @ParameterizedTest
    @EnumSource(Write.class)
    void aFatalReplyToTheCommitIsUnknown(Write write) throws Exception {
        try (PgWire wire = new PgWire(pg.getHost(), pg.getMappedPort(5432))) {
            Case c = new Case(wire);
            c.seed();
            DeploymentStore.PoolLock lock = c.lock();
            PgWire.FatalReply fatal = wire.fatalReplyTo(commit());
            Future<Long> writing = write.on(lock);
            fatal.awaitDone();

            assertUnknown(writing, "a FATAL reply to the COMMIT");
            PgException reply = assertInstanceOf(PgException.class, writing.cause().getCause(), "fixture: the cause is the reply");
            assertEquals("FATAL", reply.getSeverity(), "fixture: the reply is FATAL");
            c.close(lock);
        }
    }

    /** [r1.4, r2.6, r2.7] The bound passes once the COMMIT was sent, before its reply. */
    @ParameterizedTest
    @EnumSource(Write.class)
    void theBoundPassingAfterTheCommitWasSentIsUnknown(Write write) throws Exception {
        try (PgWire wire = new PgWire(pg.getHost(), pg.getMappedPort(5432))) {
            Case c = new Case(wire);
            c.seed();
            DeploymentStore.PoolLock lock = c.lock();
            PgWire.Held held = wire.holdNext(commit());
            Future<Long> writing = write.on(lock);
            held.awaitReached();
            waitUntil(() -> c.fake.pending() == 1, "fixture: the write's bound is armed");

            c.clock.advance(BOUND);
            assertUnknown(writing, "the bound passed after the COMMIT was sent");
            held.releaseQuietly();
            c.close(lock);
        }
    }

    // --- known: the COMMIT was refused or never sent

    /** [r1.4, r2.6, r2.7] The server refuses the COMMIT with an ERROR (a deferred trigger raises at the commit) and rolls back. */
    @ParameterizedTest
    @EnumSource(Write.class)
    void anErrorReplyToTheCommitIsKnownAndWritesNothing(Write write) throws Exception {
        try (PgWire wire = new PgWire(pg.getHost(), pg.getMappedPort(5432))) {
            Case c = new Case(wire);
            c.seed();
            Stored before = now(c);
            DeploymentStore.PoolLock lock = c.lock();
            pool.query("create function refuse_at_commit() returns trigger language plpgsql as $$ begin raise exception 'commit refused by the test'; end $$")
                    .execute().await();
            try {
                pool.query("create constraint trigger refuse_at_commit after update on deploy_pool deferrable initially deferred "
                        + "for each row execute function refuse_at_commit()").execute().await();
                Future<Long> writing = write.on(lock);

                Throwable refused = assertKnown(writing, "an ERROR reply to the COMMIT");
                assertEquals("ERROR", assertInstanceOf(PgException.class, refused, "the server's refusal").getSeverity());
                assertEquals(1, c.watched.commits.get(), "fixture: the refusal is the COMMIT's reply");
            } finally {
                pool.query("drop trigger if exists refuse_at_commit on deploy_pool").execute().await();
                pool.query("drop function if exists refuse_at_commit()").execute().await();
            }
            c.close(lock);
            assertEquals(before, now(c), "nothing written: the record, the generation and the audit as they were");
        }
    }

    /** [r1.4, r2.6, r2.7] A statement before the COMMIT fails (the audit row is refused): the COMMIT is never sent. */
    @ParameterizedTest
    @EnumSource(Write.class)
    void aFailureOnAnEarlierStatementIsKnownAndWritesNothing(Write write) throws Exception {
        try (PgWire wire = new PgWire(pg.getHost(), pg.getMappedPort(5432))) {
            Case c = new Case(wire);
            c.seed();
            Stored before = now(c);
            DeploymentStore.PoolLock lock = c.lock();
            int mark = wire.mark();
            pool.query("alter table audit add constraint no_deploy_rows check (action not in ('deploy', 'undeploy')) not valid").execute().await();
            try {
                assertKnown(write.on(lock), "a failed statement before the COMMIT");
            } finally {
                pool.query("alter table audit drop constraint no_deploy_rows").execute().await();
            }
            assertFalse(wire.since(mark).stream().anyMatch(commit()), "no COMMIT was sent: " + wire.since(mark));
            c.close(lock);
            assertEquals(before, now(c), "nothing written: the record, the generation and the audit as they were");
        }
    }

    /**
     * [r1.4, r2.6, r2.7] The bound passes while the last statement's success is on its way back: the statement ran, its reply is
     * held, and the bound closes the connection, which takes effect only later. The success then reaches the store, which never
     * sends the COMMIT: the server rolls back once the session ends.
     */
    @ParameterizedTest
    @EnumSource(Write.class)
    void aBoundThatPassesBeforeTheCommitIsKnownAndTheCommitIsNeverSent(Write write) throws Exception {
        try (PgWire wire = new PgWire(pg.getHost(), pg.getMappedPort(5432))) {
            Case c = new Case(wire);
            c.seed();
            Stored before = now(c);
            DeploymentStore.PoolLock lock = c.lock();
            c.watched.holdCloses();
            PgWire.HeldReply reply = wire.holdReplyTo(s -> s.type() == 'E' && s.sql() != null && s.sql().startsWith("insert into audit"));
            int mark = wire.mark();
            Future<Long> writing = write.on(lock);
            reply.awaitReached();
            waitUntil(() -> c.fake.pending() == 1, "fixture: the write's bound is armed");

            c.clock.advance(BOUND);
            assertKnown(writing, "the bound passed before the COMMIT");
            reply.release();   // the last statement's success arrives after the bound
            if (!c.watched.auditAnswered.await(DEADLINE_SECONDS, TimeUnit.SECONDS)) throw new AssertionError("fixture: the audit row's answer never reached the store");

            assertEquals(0, c.watched.commits.get(), "the COMMIT is never sent once the bound passed");
            assertFalse(wire.since(mark).stream().anyMatch(commit()), "no COMMIT on the wire: " + wire.since(mark));
            c.close(lock);
            assertEquals(before, now(c), "nothing written: the record, the generation and the audit as they were");
        }
    }

    /** [r2.7] The bound cannot be armed (the timer throws at the registration): nothing is sent and the write fails, known. */
    @ParameterizedTest
    @EnumSource(Write.class)
    void aTimerWhoseRegistrationThrowsSendsNothingAndIsKnown(Write write) throws Exception {
        try (PgWire wire = new PgWire(pg.getHost(), pg.getMappedPort(5432))) {
            Case c = new Case(wire);
            c.seed();
            Stored before = now(c);
            DeploymentStore.PoolLock lock = c.lock();
            int mark = wire.mark();
            c.refusing = true;

            assertKnown(write.on(lock), "a bound that cannot be armed");
            assertEquals(List.of(), wire.since(mark), "nothing was sent on the lock's connection");
            c.close(lock);
            assertEquals(before, now(c), "nothing written: the record, the generation and the audit as they were");
        }
    }
}
