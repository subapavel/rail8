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
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlConnection;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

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
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static dev.rail8.runtime.deploy.DeploymentStoreContract.AT;
import static dev.rail8.runtime.deploy.DeploymentStoreContract.BY;
import static dev.rail8.runtime.deploy.DeploymentStoreContract.C_1;
import static dev.rail8.runtime.deploy.DeploymentStoreContract.C_2;
import static dev.rail8.runtime.deploy.DeploymentStoreContract.SHA_1;
import static dev.rail8.runtime.deploy.DeploymentStoreContract.SHA_2;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The answer of a save and of a delete through the pool's lock, decided by where the write stood and never by the type of a
 * failure: once its {@code COMMIT} may have been sent, a lost reply, a FATAL reply, a {@code COMMIT} call that throws and the
 * bound passing are {@link DeploymentStore.RecordUnknown}, and each of the first three is seen to have landed whole. An ERROR reply
 * to the {@code COMMIT} of a class a commit is refused with is read by the write's token and its transaction's status: its token
 * in the pool's row is the written record; else aborted (its severity in English or in another language) is a known refusal;
 * anything else, committed without the token among it, is unknown. A failure before the
 * {@code COMMIT}, a bound that passes before it or before the record changes, and a bound that cannot be armed are known, and each
 * of those leaves the record, the generation and the audit as they were.
 *
 * <p>A relay in front of Postgres ({@link PgWire}) holds, cuts or replaces what the store's lock connection sends and receives,
 * so the server either never answers or answers something else. Each lock connection is also wrapped: its close can be held,
 * as a socket's close takes effect only later on its event loop, and its {@code COMMIT} calls and the answer of its audit row's
 * insert are seen. The store's read, on the pool, of a refused write's token and transaction status can be held, failed or
 * made to throw. The store's bound runs on a fake clock.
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
        SAVE("delete from retiring") {
            @Override
            Future<Long> on(DeploymentStore.PoolLock lock) {
                return lock.save(DeploymentStoreContract.record("shop", "2.0.0", C_2, SHA_2, AT), BY, new JsonObject().put("outcome", "deployed"));
            }

            @Override
            Future<Long> warm(DeploymentStore.PoolLock lock) {
                return lock.save(DeploymentStoreContract.record("shop", "1.0.0", C_1, SHA_1, AT), BY, new JsonObject().put("outcome", "deployed"));
            }

            @Override
            void assertLanded(DeploymentStore.Snapshot after) {
                assertEquals(List.of("shop 2.0.0"), after.records().stream().map(r -> r.name() + " " + r.version()).toList(), "shop's record is 2.0.0");
            }
        },
        DELETE("update deployment_connection_uses") {
            @Override
            Future<Long> on(DeploymentStore.PoolLock lock) {
                return lock.delete("shop", BY, new JsonObject().put("version", "1.0.0"));
            }

            @Override
            Future<Long> warm(DeploymentStore.PoolLock lock) {
                return lock.delete("ghost", BY, new JsonObject().put("version", "0.1.0"));
            }

            @Override
            void assertLanded(DeploymentStore.Snapshot after) {
                assertEquals(List.of(), after.records(), "shop's record is deleted");
            }
        };

        /** The start of the statement the write sends just before the one that changes the record. */
        final String beforeRecord;

        Write(String beforeRecord) {
            this.beforeRecord = beforeRecord;
        }

        abstract Future<Long> on(DeploymentStore.PoolLock lock);

        /** A write of the same kind on {@code lock} that changes nothing this case compares: the lock's statements are then cached. */
        abstract Future<Long> warm(DeploymentStore.PoolLock lock);

        /** Asserts {@code after} holds what this write writes, beside the generation and the audit row. */
        abstract void assertLanded(DeploymentStore.Snapshot after);

        /** Asserts the write landed whole: the generation one higher, its record, and its audit row after the ones before. */
        void assertLandedOn(Stored before, Stored after) {
            assertEquals(before.snapshot().generation() + 1, after.snapshot().generation(), "the generation moved once");
            assertLanded(after.snapshot());
            assertEquals(before.audit().size() + 1, after.audit().size(), "one audit row more: " + after.audit());
            assertEquals(before.audit(), after.audit().subList(0, before.audit().size()), "the audit rows before stay");
            assertTrue(after.audit().getLast().startsWith(this == SAVE ? "deploy repository/shop " : "undeploy package/shop "), after.audit().getLast());
        }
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
        /** Set: the next cancel of a task waits at this pause until it is released. */
        volatile Pause pauseNextCancel;
        final Timer timer = (delay, task) -> {
            if (refusing) throw new IllegalStateException("the timer refuses the registration (test)");
            Timer.Cancellable scheduled = fake.schedule(delay, task);
            return () -> {
                Pause pause = pauseNextCancel;
                if (pause != null) {
                    pauseNextCancel = null;
                    pause.hold();
                }
                return scheduled.cancel();
            };
        };
        final Watched watched = new Watched();
        /**
         * Set: the store's read, on the pool, of a refused write's token and transaction status is given to this as the call that
         * sends it, and answers what this returns.
         */
        volatile Function<Supplier<Future<RowSet<Row>>>, Future<RowSet<Row>>> statusRead;
        final PgDeploymentStore store;

        Case(PgWire wire) {
            PgConnectOptions through = options("127.0.0.1", wire.port()).addProperty("application_name", APP);
            store = new PgDeploymentStore(reading(), () -> PgConnection.connect(vertx, through).map(watched::wrap), null, timer, BOUND);
        }

        /** The pool, its read of a write's transaction status ({@code pg_xact_status}) handed to {@link #statusRead} when set. */
        private Pool reading() {
            return proxy(Pool.class, pool, (method, args) -> {
                Object query = invoke(method, pool, args);
                Function<Supplier<Future<RowSet<Row>>>, Future<RowSet<Row>>> read = statusRead;
                if (read == null || !method.getName().equals("preparedQuery") || !((String) args[0]).contains("pg_xact_status")) return query;
                return proxy(PreparedQuery.class, query, (m, a) -> m.getName().equals("execute") && a.length == 1
                        ? read.apply(() -> uncheckedInvoke(m, query, a))
                        : invoke(m, query, a));
            });
        }

        /** shop 1.0.0 saved, the lock freed. */
        void seed() {
            DeploymentStore.PoolLock lock = lock();
            Future<Long> saved = lock.save(DeploymentStoreContract.record("shop", "1.0.0", C_1, SHA_1, AT), BY, new JsonObject());
            waitUntil(saved::isComplete, "fixture: shop 1.0.0 is saved");
            assertTrue(saved.succeeded(), "fixture: shop 1.0.0 is saved: " + saved.cause());
            close(lock);
            watched.commits.set(0);   // the case counts its own COMMITs and audit answers, not the seed's
            watched.auditAnswered = new CountDownLatch(1);
            watched.closeRequested = false;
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
        volatile CountDownLatch auditAnswered = new CountDownLatch(1);
        /** Set once a close of a lock connection was asked for. */
        volatile boolean closeRequested;
        /** Set: a COMMIT call hands the COMMIT on, then throws it before it returns. */
        volatile Throwable throwAfterCommit;
        /** The lock connection wrapped last, unwrapped: a case sends its own statements on that session through it. */
        volatile PgConnection last;
        /** Set: the generation's raise answers this transaction id in place of its own. */
        volatile String xidInstead;
        /** Counts the raises whose transaction id was replaced by {@link #xidInstead}. */
        final AtomicInteger xidsReplaced = new AtomicInteger();

        private static Promise<Void> completed() {
            Promise<Void> p = Promise.promise();
            p.complete();
            return p;
        }

        void holdCloses() {
            closing = Promise.promise();
        }

        SqlConnection wrap(PgConnection real) {
            last = real;
            return proxy(SqlConnection.class, real, (method, args) -> switch (method.getName()) {
                case "close" -> {
                    closeRequested = true;
                    Promise<Void> gate = closing;
                    yield gate.future().compose(go -> real.close());
                }
                case "query" -> {
                    Object query = invoke(method, real, args);
                    if (!"COMMIT".equalsIgnoreCase((String) args[0])) yield query;
                    yield proxy(io.vertx.sqlclient.Query.class, query, (m, a) -> m.getName().equals("execute") ? committed(invoke(m, query, a)) : invoke(m, query, a));
                }
                case "preparedQuery" -> {
                    String sql = (String) args[0];
                    String xid = xidInstead;
                    if (xid != null && sql.startsWith("update deploy_pool") && sql.contains("pg_current_xact_id()::text")) {
                        xidsReplaced.incrementAndGet();
                        yield real.preparedQuery(sql.replace("pg_current_xact_id()::text", "'" + xid + "'::text"));
                    }
                    Object query = invoke(method, real, args);
                    if (!sql.startsWith("insert into audit")) yield query;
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

        /** {@code sent}, the answer of a COMMIT handed on: counted, and thrown past when {@link #throwAfterCommit} is set. */
        private Object committed(Object sent) throws Throwable {
            commits.incrementAndGet();
            Throwable thrown = throwAfterCommit;
            if (thrown != null) throw thrown;
            return sent;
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

    @SuppressWarnings("unchecked")
    private static Future<RowSet<Row>> uncheckedInvoke(Method method, Object target, Object[] args) {
        try {
            return (Future<RowSet<Row>>) invoke(method, target, args);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable e) {
            throw new IllegalStateException(e);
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

    /** The Execute of a statement whose SQL starts with {@code prefix}: one prepared before, whose Parse is not sent again. */
    private static Predicate<PgWire.Sent> executing(String prefix) {
        return s -> s.type() == 'E' && s.sql() != null && s.sql().startsWith(prefix);
    }

    // --- unknown: the COMMIT may have been sent

    /** The connection closes while the COMMIT is in flight; the server gets it after all, and the write lands. */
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
            write.assertLandedOn(before, now(c));   // calling its failure known would have been false
        }
    }

    /** The COMMIT is answered FATAL, as when the server ends the session; it committed meanwhile. */
    @ParameterizedTest
    @EnumSource(Write.class)
    void aFatalReplyToTheCommitIsUnknown(Write write) throws Exception {
        try (PgWire wire = new PgWire(pg.getHost(), pg.getMappedPort(5432))) {
            Case c = new Case(wire);
            c.seed();
            Stored before = now(c);
            DeploymentStore.PoolLock lock = c.lock();
            PgWire.FatalReply fatal = wire.fatalReplyTo(commit());
            Future<Long> writing = write.on(lock);
            fatal.awaitDone();

            assertUnknown(writing, "a FATAL reply to the COMMIT");
            PgException reply = assertInstanceOf(PgException.class, writing.cause().getCause(), "fixture: the cause is the reply");
            assertEquals("FATAL", reply.getSeverity(), "fixture: the reply is FATAL");
            c.close(lock);
            write.assertLandedOn(before, now(c));   // the relay handed the COMMIT on: it committed
        }
    }

    /** The call that sends the COMMIT hands it on and then throws before it returns: the server commits. */
    @ParameterizedTest
    @EnumSource(Write.class)
    void aCommitCallThatThrowsAfterHandingTheCommitOnIsUnknown(Write write) throws Exception {
        try (PgWire wire = new PgWire(pg.getHost(), pg.getMappedPort(5432))) {
            Case c = new Case(wire);
            c.seed();
            Stored before = now(c);
            DeploymentStore.PoolLock lock = c.lock();
            c.watched.throwAfterCommit = new IllegalStateException("the COMMIT call threw after it handed the COMMIT on (test)");

            assertUnknown(write.on(lock), "a COMMIT call that threw after the COMMIT went");
            c.close(lock);
            write.assertLandedOn(before, now(c));
        }
    }

    /** As above, with an {@link Error} thrown past the COMMIT that was handed on. */
    @ParameterizedTest
    @EnumSource(Write.class)
    void aCommitCallThatThrowsAnErrorAfterHandingTheCommitOnIsUnknown(Write write) throws Exception {
        try (PgWire wire = new PgWire(pg.getHost(), pg.getMappedPort(5432))) {
            Case c = new Case(wire);
            c.seed();
            Stored before = now(c);
            DeploymentStore.PoolLock lock = c.lock();
            c.watched.throwAfterCommit = new AssertionError("the COMMIT call threw an Error after it handed the COMMIT on (test)");

            assertUnknown(write.on(lock), "a COMMIT call that threw an Error after the COMMIT went");
            c.close(lock);
            write.assertLandedOn(before, now(c));
        }
    }

    /**
     * A second write on a lock while its first is in flight (the reply to its BEGIN held) fails at once and sends nothing; the
     * first lands whole, and the generation it answers is the one the pool holds.
     */
    @ParameterizedTest
    @EnumSource(Write.class)
    void aSecondWriteOnALockWhileTheFirstIsInFlightSendsNothing(Write write) throws Exception {
        try (PgWire wire = new PgWire(pg.getHost(), pg.getMappedPort(5432))) {
            Case c = new Case(wire);
            c.seed();
            Stored before = now(c);
            DeploymentStore.PoolLock lock = c.lock();
            PgWire.HeldReply begun = wire.holdReplyTo(PgWire.query("BEGIN"));
            Future<Long> first = write.on(lock);
            begun.awaitReached();
            Future<Long> second = (write == Write.SAVE ? Write.DELETE : Write.SAVE).on(lock);
            begun.release();

            waitUntil(() -> first.isComplete() && second.isComplete(), "both writes ended");
            assertTrue(second.failed(), "the second write fails");
            assertFalse(second.cause() instanceof DeploymentStore.RecordUnknown, "the second write is known to have written nothing: " + second.cause());
            assertTrue(first.succeeded(), "the first write lands: " + first.cause());
            c.close(lock);
            Stored after = now(c);
            write.assertLandedOn(before, after);
            assertEquals(after.snapshot().generation(), first.result(), "the generation the first write answers is the pool's");
        }
    }

    /**
     * A second write on a lock while the first has ended on the connection but not yet given its answer (paused as it cancels its
     * bound) fails at once and sends nothing: the wire carries one BEGIN; the first lands whole, and the generation it answers is
     * the one the pool holds.
     */
    @ParameterizedTest
    @EnumSource(Write.class)
    void aSecondWriteOnALockBeforeTheFirstHasAnsweredSendsNothing(Write write) throws Exception {
        try (PgWire wire = new PgWire(pg.getHost(), pg.getMappedPort(5432))) {
            Case c = new Case(wire);
            c.seed();
            Stored before = now(c);
            DeploymentStore.PoolLock lock = c.lock();
            Pause pause = new Pause();
            c.pauseNextCancel = pause;
            int mark = wire.mark();
            Future<Long> first = write.on(lock);
            pause.awaitReached();
            Future<Long> second;
            try {
                second = (write == Write.SAVE ? Write.DELETE : Write.SAVE).on(lock);
                assertTrue(second.failed(), "the second write fails at once, while the first has not answered");
            } finally {
                pause.release();
            }

            waitUntil(() -> first.isComplete() && second.isComplete(), "both writes ended");
            assertFalse(second.cause() instanceof DeploymentStore.RecordUnknown, "the second write is known to have written nothing: " + second.cause());
            assertTrue(first.succeeded(), "the first write lands: " + first.cause());
            c.close(lock);
            assertEquals(1, wire.since(mark).stream().filter(PgWire.query("BEGIN")).count(), "one BEGIN on the wire: the second write sent nothing");
            Stored after = now(c);
            write.assertLandedOn(before, after);
            assertEquals(after.snapshot().generation(), first.result(), "the generation the first write answers is the pool's");
        }
    }

    /**
     * A write called from the answer of the last write on the lock, as it is given, is admitted and starts from the generation
     * that answer published: both land, in order, and the generation is two higher.
     */
    @ParameterizedTest
    @EnumSource(Write.class)
    void aWriteCalledAsTheLastOneAnswersLandsOnItsGeneration(Write write) throws Exception {
        try (PgWire wire = new PgWire(pg.getHost(), pg.getMappedPort(5432))) {
            Case c = new Case(wire);
            c.seed();
            Stored before = now(c);
            DeploymentStore.PoolLock lock = c.lock();
            Write then = write == Write.SAVE ? Write.DELETE : Write.SAVE;
            Future<Long> first = write.on(lock);
            Future<Long> second = first.compose(answered -> then.on(lock));

            waitUntil(second::isComplete, "both writes ended");
            assertTrue(first.succeeded(), "the first write lands: " + first.cause());
            assertTrue(second.succeeded(), "the write called from the first one's answer lands: " + second.cause());
            c.close(lock);
            Stored after = now(c);
            assertEquals(before.snapshot().generation() + 2, after.snapshot().generation(), "the generation is two higher");
            assertEquals(after.snapshot().generation(), second.result(), "the generation the second write answers is the pool's");
            then.assertLanded(after.snapshot());
            assertEquals(before.audit().size() + 2, after.audit().size(), "one audit row for each write: " + after.audit());
        }
    }

    /**
     * The session's language changes while the lock is held, as a reload of {@code lc_messages} does, and the server then
     * refuses the COMMIT with an ERROR (a deferred trigger raises at the commit) whose severity reads {@code FEHLER} or
     * {@code ERREUR}: the refusal is known, and nothing was written.
     */
    @ParameterizedTest
    @MethodSource("writesAndLanguages")
    void anErrorReplyAfterTheSessionsLanguageChangedWhileTheLockIsHeldIsKnown(Write write, String language, String severity) throws Exception {
        pg.addLocale(language);
        try (PgWire wire = new PgWire(pg.getHost(), pg.getMappedPort(5432))) {
            Case c = new Case(wire);
            c.seed();
            Stored before = now(c);
            DeploymentStore.PoolLock lock = c.lock();
            c.watched.last.query("set lc_messages = '" + language + ".UTF-8'").execute().await();
            pool.query("create function refuse_at_commit() returns trigger language plpgsql as $$ begin raise exception 'commit refused by the test'; end $$")
                    .execute().await();
            try {
                pool.query("create constraint trigger refuse_at_commit after update on deploy_pool deferrable initially deferred "
                        + "for each row execute function refuse_at_commit()").execute().await();
                Future<Long> writing = write.on(lock);

                Throwable refused = assertKnown(writing, "an ERROR reply to the COMMIT in " + language);
                PgException reply = assertInstanceOf(PgException.class, refused, "the server's refusal");
                assertEquals(severity, reply.getSeverity(), "fixture: the session's language changed while the lock was held");
                assertEquals("P0001", reply.getSqlState(), "the SQLSTATE, which no language changes");
            } finally {
                pool.query("drop trigger if exists refuse_at_commit on deploy_pool").execute().await();
                pool.query("drop function if exists refuse_at_commit()").execute().await();
            }
            c.close(lock);
            assertEquals(before, now(c), "nothing written: the record, the generation and the audit as they were");
        }
    }

    static Stream<Arguments> writesAndLanguages() {
        return Stream.of(Write.values()).flatMap(w -> Stream.of(Arguments.of(w, "de_DE", "FEHLER"), Arguments.of(w, "fr_FR", "ERREUR")));
    }

    /** A point a thread waits at, until the test releases it. */
    private static final class Pause {
        private final CountDownLatch reached = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);

        void hold() {
            reached.countDown();
            try {
                if (!released.await(DEADLINE_SECONDS, TimeUnit.SECONDS)) throw new AssertionError("fixture: the pause was not released");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("fixture: interrupted at the pause", e);
            }
        }

        void awaitReached() throws InterruptedException {
            assertTrue(reached.await(DEADLINE_SECONDS, TimeUnit.SECONDS), "fixture: the pause was reached");
        }

        void release() {
            released.countDown();
        }
    }

    /**
     * The COMMIT is answered with an ERROR of a class a commit is refused with (40003) that never reached the server, whose
     * transaction stays open: its status is in progress, neither aborted nor committed, so the write is unknown. The server
     * rolls back once the lock's session ends.
     */
    @ParameterizedTest
    @EnumSource(Write.class)
    void anErrorReplyToACommitWhoseTransactionIsNeitherAbortedNorCommittedIsUnknown(Write write) throws Exception {
        try (PgWire wire = new PgWire(pg.getHost(), pg.getMappedPort(5432))) {
            Case c = new Case(wire);
            c.seed();
            Stored before = now(c);
            DeploymentStore.PoolLock lock = c.lock();
            PgWire.ErrorReply instead = wire.errorInsteadOf(commit(), "40003", "a COMMIT answered by the test, never sent on");
            Future<Long> writing = write.on(lock);
            instead.awaitDone();

            assertUnknown(writing, "an ERROR reply to a COMMIT whose transaction is still in progress");
            assertEquals("40003", assertInstanceOf(PgException.class, writing.cause().getCause(), "the cause is the reply").getSqlState());
            assertTrue(c.watched.closeRequested, "the lock is retired: its connection, which may still be in the transaction, closed");
            int mark = wire.mark();
            assertKnown(write.on(lock), "a write on the lock after it");
            assertFalse(wire.since(mark).stream().anyMatch(PgWire.query("BEGIN")), "the next write sent nothing: " + wire.since(mark));
            c.close(lock);
            assertEquals(before, now(c), "nothing written: the server rolled back once the session ended");
        }
    }

    /**
     * The server refuses the COMMIT (a deferred trigger raises at the commit) and rolls back, while the id of the write's
     * transaction reads committed, as when that id was given again, after a crash, to another transaction that committed. The
     * write is unknown, never the written record, and nothing was written.
     */
    @ParameterizedTest
    @EnumSource(Write.class)
    void aRefusedCommitWhoseTransactionIdReadsCommittedIsNeverTheWrittenRecord(Write write) throws Exception {
        try (PgWire wire = new PgWire(pg.getHost(), pg.getMappedPort(5432))) {
            Case c = new Case(wire);
            c.seed();
            Stored before = now(c);
            DeploymentStore.PoolLock lock = c.lock();
            String reused = pool.query("select pg_current_xact_id()::text").execute().await().iterator().next().getString(0);
            assertEquals("committed", pool.preparedQuery("select pg_xact_status($1::xid8)").execute(io.vertx.sqlclient.Tuple.of(reused)).await()
                    .iterator().next().getString(0), "fixture: the id reads committed");
            c.watched.xidInstead = reused;
            pool.query("create function refuse_at_commit() returns trigger language plpgsql as $$ begin raise exception 'commit refused by the test'; end $$")
                    .execute().await();
            try {
                pool.query("create constraint trigger refuse_at_commit after update on deploy_pool deferrable initially deferred "
                        + "for each row execute function refuse_at_commit()").execute().await();
                Future<Long> writing = write.on(lock);

                assertUnknown(writing, "a refused COMMIT whose transaction id reads committed");
                assertEquals(1, c.watched.xidsReplaced.get(), "fixture: the write's raise answered the committed id");
            } finally {
                pool.query("drop trigger if exists refuse_at_commit on deploy_pool").execute().await();
                pool.query("drop function if exists refuse_at_commit()").execute().await();
            }
            c.close(lock);
            assertEquals(before, now(c), "nothing written: the record, the generation and the audit as they were");
        }
    }

    /** The bound passes once the COMMIT was sent, before its reply. */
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

    // --- written: the COMMIT was answered with an error after it landed

    /**
     * The server commits and the COMMIT is answered with an ERROR of a class a commit is refused with (40003), as an error that
     * comes after the commit landed: the write's token is in the pool's row, so the write succeeds, answering the generation the
     * pool holds, and the next write on the lock starts from it.
     */
    @ParameterizedTest
    @EnumSource(Write.class)
    void anErrorReplyToACommitThatLandedIsTheWrittenRecord(Write write) throws Exception {
        try (PgWire wire = new PgWire(pg.getHost(), pg.getMappedPort(5432))) {
            Case c = new Case(wire);
            c.seed();
            Stored before = now(c);
            DeploymentStore.PoolLock lock = c.lock();
            PgWire.ErrorReply late = wire.errorReplyTo(commit(), "40003", "an error after the commit, by the test");
            Future<Long> writing = write.on(lock);
            late.awaitDone();

            waitUntil(writing::isComplete, "the write ended");
            assertTrue(writing.succeeded(), "the write landed and answers so: " + writing.cause());
            Stored landed = now(c);
            write.assertLandedOn(before, landed);
            assertEquals(landed.snapshot().generation(), writing.result(), "the generation the write answers is the pool's");
            Future<Long> next = write.warm(lock);
            waitUntil(next::isComplete, "the next write ended");
            assertTrue(next.succeeded(), "the next write on the lock starts from that generation: " + next.cause());
            assertEquals(landed.snapshot().generation() + 1, next.result(), "the next write raised it once more");
            c.close(lock);
        }
    }

    /**
     * The server commits and the COMMIT is answered with an ERROR of a refusing class; the bound passes while the store's read of
     * the write's token and status is held, and that read then answers "written". The bound answered first: the write is unknown,
     * the lock's connection is closed, the late answer changes nothing, and the next write on the lock fails at once, sending
     * nothing.
     */
    @ParameterizedTest
    @EnumSource(Write.class)
    void theBoundPassingWhileTheStatusIsReadIsUnknownAndRetiresTheLock(Write write) throws Exception {
        try (PgWire wire = new PgWire(pg.getHost(), pg.getMappedPort(5432))) {
            Case c = new Case(wire);
            c.seed();
            DeploymentStore.PoolLock lock = c.lock();
            Promise<Void> go = Promise.promise();
            CountDownLatch reached = new CountDownLatch(1);
            AtomicReference<Future<RowSet<Row>>> answered = new AtomicReference<>();
            c.statusRead = send -> {
                Future<RowSet<Row>> reply = send.get();
                answered.set(reply);
                reached.countDown();
                return go.future().compose(released -> reply);
            };
            PgWire.ErrorReply late = wire.errorReplyTo(commit(), "40003", "an error after the commit, by the test");
            Future<Long> writing = write.on(lock);
            late.awaitDone();
            assertTrue(reached.await(DEADLINE_SECONDS, TimeUnit.SECONDS), "fixture: the store reads the write's token and status");
            waitUntil(() -> answered.get().isComplete(), "fixture: the read has its reply, held from the store");
            assertEquals(Boolean.TRUE, answered.get().result().iterator().next().getBoolean(0), "fixture: the held reply reads written");
            assertEquals(1, c.fake.pending(), "the write's bound stays armed while the read is held");

            c.clock.advance(BOUND);
            assertUnknown(writing, "the bound passed while the status was read");
            assertTrue(c.watched.closeRequested, "the lock is retired: its connection closed");
            CountDownLatch handed = new CountDownLatch(1);
            go.future().onComplete(released -> handed.countDown());
            vertx.runOnContext(released -> go.complete());
            assertTrue(handed.await(DEADLINE_SECONDS, TimeUnit.SECONDS), "fixture: the reply reading written reached the store");
            int mark = wire.mark();
            assertKnown(write.on(lock), "a write on the lock after it");
            assertFalse(wire.since(mark).stream().anyMatch(PgWire.query("BEGIN")), "the next write sent nothing: " + wire.since(mark));
            c.close(lock);
        }
    }

    /** How the store's read of a refused write's token and status ends. */
    enum StatusRead {
        FAILS {
            @Override
            Future<RowSet<Row>> instead(Supplier<Future<RowSet<Row>>> send) {
                return Future.failedFuture(new IllegalStateException("the status read fails (test)"));
            }
        },
        THROWS {
            @Override
            Future<RowSet<Row>> instead(Supplier<Future<RowSet<Row>>> send) {
                throw new IllegalStateException("the call that sends the status read throws (test)");
            }
        };

        abstract Future<RowSet<Row>> instead(Supplier<Future<RowSet<Row>>> send);
    }

    static Stream<Arguments> statusReads() {
        return Stream.of(Write.values()).flatMap(w -> Stream.of(StatusRead.values()).map(r -> Arguments.of(w, r)));
    }

    /**
     * The server commits and the COMMIT is answered with an ERROR of a refusing class; the store's read of the write's token and
     * status fails, or the call that sends it throws. The write is unknown, its cause the COMMIT's reply, and the lock is retired:
     * its connection closed, the next write on it failing at once and sending nothing.
     */
    @ParameterizedTest
    @MethodSource("statusReads")
    void aStatusReadThatFailsOrThrowsIsUnknownAndRetiresTheLock(Write write, StatusRead read) throws Exception {
        try (PgWire wire = new PgWire(pg.getHost(), pg.getMappedPort(5432))) {
            Case c = new Case(wire);
            c.seed();
            DeploymentStore.PoolLock lock = c.lock();
            AtomicInteger reads = new AtomicInteger();
            c.statusRead = send -> {
                reads.incrementAndGet();
                return read.instead(send);
            };
            PgWire.ErrorReply late = wire.errorReplyTo(commit(), "40003", "an error after the commit, by the test");
            Future<Long> writing = write.on(lock);
            late.awaitDone();

            assertUnknown(writing, "the status read " + read);
            assertEquals(1, reads.get(), "fixture: the store read the write's token and status once");
            assertEquals("40003", assertInstanceOf(PgException.class, writing.cause().getCause(), "the cause is the COMMIT's reply").getSqlState());
            assertTrue(c.watched.closeRequested, "the lock is retired: its connection closed");
            int mark = wire.mark();
            assertKnown(write.on(lock), "a write on the lock after it");
            assertFalse(wire.since(mark).stream().anyMatch(PgWire.query("BEGIN")), "the next write sent nothing: " + wire.since(mark));
            c.close(lock);
        }
    }

    // --- known: the COMMIT was refused or never sent

    /** The server refuses the COMMIT with an ERROR (a deferred trigger raises at the commit) and rolls back. */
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

    /**
     * The server refuses the COMMIT with an ERROR, its severity field (S) in the session's language: {@code ERROR}, or
     * {@code FEHLER} as a German server sends every error. The refusal is known once its transaction's status, asked on the pool,
     * says aborted: a lock connection lost right after it (a statement that follows it is cut) changes nothing, and nothing was
     * written.
     */
    @ParameterizedTest
    @MethodSource("writesAndSpellings")
    void anErrorReplyInTheSessionsLanguageIsKnownEvenWhenTheConnectionIsLostAfterIt(Write write, String severity) throws Exception {
        try (PgWire wire = new PgWire(pg.getHost(), pg.getMappedPort(5432))) {
            Case c = new Case(wire);
            c.seed();
            Stored before = now(c);
            DeploymentStore.PoolLock lock = c.lock();
            pool.query("create function refuse_at_commit() returns trigger language plpgsql as $$ begin raise exception 'commit refused by the test'; end $$")
                    .execute().await();
            PgWire.Held after = wire.holdNextAfter(commit(), s -> true);   // whatever follows the refused COMMIT is cut
            try {
                pool.query("create constraint trigger refuse_at_commit after update on deploy_pool deferrable initially deferred "
                        + "for each row execute function refuse_at_commit()").execute().await();
                if (!severity.equals("ERROR")) wire.localizeErrorReplyTo(commit(), severity);
                Future<Long> writing = write.on(lock);
                waitUntil(() -> writing.isComplete() || after.isReached(), "the write ended, or sent something after the COMMIT");
                if (after.isReached()) after.cut();

                Throwable refused = assertKnown(writing, "an ERROR reply to the COMMIT, severity " + severity);
                assertEquals(severity, assertInstanceOf(PgException.class, refused, "the server's refusal").getSeverity(), "fixture: the severity as sent");
            } finally {
                after.releaseQuietly();
                pool.query("drop trigger if exists refuse_at_commit on deploy_pool").execute().await();
                pool.query("drop function if exists refuse_at_commit()").execute().await();
            }
            c.close(lock);
            assertEquals(before, now(c), "nothing written: the record, the generation and the audit as they were");
        }
    }

    static Stream<Arguments> writesAndSpellings() {
        return Stream.of(Write.values()).flatMap(w -> Stream.of(Arguments.of(w, "ERROR"), Arguments.of(w, "FEHLER")));
    }

    /**
     * Freeing the lock when its bound cannot be armed on the timer never throws: the lock's connection is closed at once, and
     * another session takes the lock.
     */
    @org.junit.jupiter.api.Test
    void freeingTheLockWhoseBoundCannotBeArmedClosesItsConnection() throws Exception {
        try (PgWire wire = new PgWire(pg.getHost(), pg.getMappedPort(5432))) {
            Case c = new Case(wire);
            c.seed();
            DeploymentStore.PoolLock lock = c.lock();
            c.refusing = true;
            Future<Void> closing;
            try {
                closing = lock.close();
            } finally {
                c.refusing = false;
            }
            assertTrue(c.watched.closeRequested, "the lock's connection was asked to close");
            waitUntil(closing::isComplete, "the close ended");
            waitUntil(() -> pool.query(SESSIONS).execute().await().iterator().next().getInteger(0) == 0, "the lock's session ended on the server");
            c.close(c.lock());   // another lock is taken: the first one is free
        }
    }

    /**
     * The bound passes while the reply to the statement before the record's change is on its way back, on a lock whose
     * statements are cached: the store closes the connection. The reply then reaches the store, which sends nothing more that
     * could land: the record, the generation and the audit stay as they were.
     */
    @ParameterizedTest
    @EnumSource(Write.class)
    void aBoundThatPassesBeforeTheRecordChangesLeavesItAsItWas(Write write) throws Exception {
        try (PgWire wire = new PgWire(pg.getHost(), pg.getMappedPort(5432))) {
            Case c = new Case(wire);
            c.seed();
            DeploymentStore.PoolLock lock = c.lock();
            Future<Long> warmed = write.warm(lock);
            waitUntil(warmed::isComplete, "fixture: the warm-up write ended");
            assertTrue(warmed.succeeded(), "fixture: the warm-up write succeeded: " + warmed.cause());
            Stored before = now(c);
            int mark = wire.mark();
            PgWire.HeldReply reply = wire.holdReplyTo(executing(write.beforeRecord));
            Future<Long> writing = write.on(lock);
            reply.awaitReached();
            waitUntil(() -> c.fake.pending() == 1, "fixture: the write's bound is armed");

            c.clock.advance(BOUND);
            assertKnown(writing, "the bound passed before the record changed");
            reply.release();   // the reply arrives after the bound: the store's next steps run now
            // the store's own close ends the connection: whatever it sends after the reply is sent before its Terminate
            waitUntil(() -> wire.since(mark).stream().anyMatch(s -> s.type() == 'X'), "the store's close of the connection reached the relay");
            c.close(lock);
            assertEquals(before, now(c), "nothing written: the record, the generation and the audit as they were");
        }
    }

    /** A statement before the COMMIT fails (the audit row is refused): the COMMIT is never sent. */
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
     * The bound passes while the last statement's success is on its way back: the statement ran, its reply is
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

            assertTrue(c.watched.closeRequested, "the bound asked for the close before the case's own teardown");
            assertEquals(0, c.watched.commits.get(), "the COMMIT is never sent once the bound passed");
            assertFalse(wire.since(mark).stream().anyMatch(commit()), "no COMMIT on the wire: " + wire.since(mark));
            c.close(lock);
            assertEquals(before, now(c), "nothing written: the record, the generation and the audit as they were");
        }
    }

    /**
     * The bound cannot be armed (the timer throws at the registration): nothing is sent and the write fails, known; it has
     * answered, so the next write on the lock, its bound armed, lands.
     */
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
            assertEquals(before, now(c), "nothing written: the record, the generation and the audit as they were");
            c.refusing = false;
            Future<Long> next = write.on(lock);
            waitUntil(next::isComplete, "the next write ended");
            assertTrue(next.succeeded(), "the next write on the lock lands: " + next.cause());
            c.close(lock);
            write.assertLandedOn(before, now(c));
        }
    }
}
