package dev.rail8.runtime.store;

import dev.rail8.core.record.Page;
import dev.rail8.runtime.db.Migrations;
import dev.rail8.runtime.pg.PoolRefusedException;
import dev.rail8.runtime.store.PgMessageList.Counts;
import dev.rail8.runtime.store.PgMessageList.CountEnded;
import dev.rail8.runtime.store.PgMessageList.Key;
import dev.rail8.runtime.store.PgMessageList.Query;
import dev.rail8.runtime.store.PgMessageList.Status;
import dev.rail8.testkit.SharedPostgres;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.pgclient.PgConnection;
import io.vertx.pgclient.PgException;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The counts by status of the list of recent messages over Postgres ({@link PgMessageList#counts(Query)}): for random histories
 * and queries they equal a tally of every page of the list filtered to each status; past the limit they count the list's newest
 * rows and say since when; a {@code TRUNCATE} is seen whole or not at all; Postgres's statement timeout and a cancel end a count
 * with {@link CountEnded}, its settings ending with its transaction; each count's plan is made for its values; and a count
 * waits for the counts' pool as for any pool. Every case runs on a database of its own; the counts' sessions name themselves
 * {@value #COUNTS} and use the node's client as the node does: statements cached prepared, {@code statement_timeout=0}.
 */
@Timeout(120)
class PgMessageCountsIT {

    static final SharedPostgres pg = SharedPostgres.database();
    static final AtomicInteger cases = new AtomicInteger();
    static final String COUNTS = "test-counts";
    static final Instant T0 = Instant.parse("2026-11-30T10:00:00Z");
    static final Duration HOUR = Duration.ofHours(1);
    static final Duration BOUND = Duration.ofSeconds(30);
    static final List<String> FLOWS = List.of("p/a", "p/b", "p/c");
    static final List<String> STEPS = List.of("", "k3f9x2", "m8q1ab");
    static Vertx vertx;

    String database;
    Pool pool;   // the writes and the list
    final List<Pool> pools = new CopyOnWriteArrayList<>();
    final List<PgConnection> lockers = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void start() {
        pg.start();
        vertx = Vertx.vertx();
    }

    @AfterAll
    static void stop() {
        vertx.close().await();
        pg.stop();
    }

    @BeforeEach
    void createTheCaseDatabase() throws Exception {
        database = "counts_" + cases.incrementAndGet();
        sql("CREATE DATABASE \"" + database + "\"");
        Migrations.migrate(url(), pg.getUsername(), pg.getPassword());
        pool = pool("test-writer", new PoolOptions().setMaxSize(4));
    }

    @AfterEach
    void closeEverything() throws Exception {
        for (PgConnection locker : lockers) locker.close().await();
        for (Pool p : pools) p.close().await();
    }

    // --- the oracle

    @Test
    void forRandomHistoriesAndQueriesEachCountIsTheListFilteredToItsStatusOverAllItsPages() throws Exception {
        Random random = new Random(529);
        history(random, 400);
        PgMessageList list = new PgMessageList(pool, countsPool(2));
        for (int q = 0; q < 60; q++) {
            Instant from = T0.minus(Duration.ofMinutes(10)).plusSeconds(random.nextInt(4 * 3600));
            Instant to = from.plusSeconds(1 + random.nextInt(4 * 3600));
            Optional<String> flow = random.nextInt(3) == 0 ? Optional.of(random.nextInt(5) == 0 ? "p/none" : FLOWS.get(random.nextInt(FLOWS.size()))) : Optional.empty();
            Optional<Key> key = random.nextInt(3) == 0 ? Optional.of(new Key("k", String.valueOf(1 + random.nextInt(6)))) : Optional.empty();
            Optional<String> step = random.nextInt(4) == 0 ? Optional.of(random.nextInt(5) == 0 ? "none" : STEPS.get(random.nextInt(STEPS.size()))) : Optional.empty();
            Query query = new Query(from, to, flow, Optional.empty(), key, step);
            assertCountsAreTheList(list, query);
            assertCountsAreTheList(list, new Query(from, to, flow, Optional.of(Status.values()[random.nextInt(4)]), key, step));   // the status is not applied
        }
    }

    @Test
    void theCountsAnswerAsTheListDoesForARefusedRangeAKeyWithASecondColonAndATextWithANul() throws Exception {
        insertArrival("m1", "p/a", T0.plusSeconds(1));
        key("m1", "order", "7:2");
        PgMessageList list = new PgMessageList(pool, countsPool(1));
        assertThrows(IllegalArgumentException.class, () -> new Query(T0, T0, Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()),
                "the list's refusal of a range: the query the count takes is the list's");
        Query secondColon = new Query(T0, T0.plus(HOUR), Optional.empty(), Optional.empty(), Optional.of(new Key("order", "7:2")), Optional.empty());
        assertCountsAreTheList(list, secondColon);
        assertEquals(1L, list.counts(secondColon).await().byStatus().get(Status.COMPLETED), "the value is everything after the first colon");
        for (Query nul : List.of(new Query(T0, T0.plus(HOUR), Optional.of("p/\0a"), Optional.empty(), Optional.empty(), Optional.empty()),
                new Query(T0, T0.plus(HOUR), Optional.empty(), Optional.empty(), Optional.of(new Key("order\0", "7")), Optional.empty()),
                new Query(T0, T0.plus(HOUR), Optional.empty(), Optional.empty(), Optional.empty(), Optional.of("in\0gress")))) {
            assertEquals(new Counts(zeros(), Optional.empty()), list.counts(nul).await(), "a text with a NUL: all zeros, as the list's empty page");
        }
    }

    /** The constructions of the reviews: a park before its arrival, a writer's open transaction, a new flow under a step search. */
    @Test
    void aParkThatCommitsBeforeItsArrivalAnOpenWritersTransactionAndANewFlowUnderAStepSearchAreCountedAsTheListShowsThem() throws Exception {
        PgMessageList list = new PgMessageList(pool, countsPool(1));
        Query hour = new Query(T0, T0.plus(HOUR), Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty());
        pool.query("insert into dlq(id, flow, stage, step, error) values ('early', 'p/a', 'send', 1, 'down')").execute().await();
        assertEquals(new Counts(zeros(), Optional.empty()), list.counts(hour).await(), "a park without its arrival is not in the list");
        insertArrival("early", "p/a", T0.plusSeconds(5));
        assertEquals(new Counts(tally(0, 1, 0, 0), Optional.empty()), list.counts(hour).await(), "the arrival committed: listed failed");

        PgConnection writer = locker();
        writer.query("begin").execute().await();
        writer.query("insert into messages(id, step, attempt, flow, step_path, outcome, started_at, body_hash) values ('open', 0, 1, 'p/b', '', 'ok', '"
                + T0.plusSeconds(6) + "', '\\x00')").execute().await();
        writer.query("insert into work(id, flow, step) values ('open', 'p/b', 0)").execute().await();
        assertEquals(new Counts(tally(0, 1, 0, 0), Optional.empty()), list.counts(hour).await(), "an open writer's rows are not in the snapshot");
        writer.query("commit").execute().await();
        assertEquals(new Counts(tally(0, 1, 1, 0), Optional.empty()), list.counts(hour).await(), "committed: its arrival and its work row together");

        insertArrival("new", "p/brand-new", T0.plusSeconds(7));
        insertRow("new", 1, 1, "p/brand-new", "a-step-no-flow-had", "ok", T0.plusSeconds(8));
        Query step = new Query(T0, T0.plus(HOUR), Optional.empty(), Optional.empty(), Optional.empty(), Optional.of("a-step-no-flow-had"));
        assertEquals(new Counts(tally(1, 0, 0, 0), Optional.empty()), list.counts(step).await(), "the first message of a new flow under a step search");
        assertCountsAreTheList(list, step);
    }

    // --- the limit

    @Test
    void pastTheLimitTheCountsAreOfTheListsNewestLimitPlusOneRowsAndSaySince() throws Exception {
        Instant same = T0.plusSeconds(30).plusNanos(123_000);
        for (String id : List.of("a", "b", "c", "d", "e")) insertArrival(id, "p/a", same);
        pool.query("insert into dlq(id, flow, stage, step, error) values ('a', 'p/a', 'send', 1, 'down')").execute().await();
        PgMessageList list = new PgMessageList(pool, countsPool(1), 3, Duration.ofSeconds(5));
        Query hour = new Query(T0, T0.plus(HOUR), Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty());

        Counts counts = list.counts(hour).await();

        assertEquals(new Counts(tally(4, 0, 0, 0), Optional.of(same)), counts,
                "the newest four of five that arrived in one microsecond, by id: the parked lowest id is not among them, so Failed is at least 0");
        insertArrival("z", "p/a", T0.plusSeconds(10));
        Query three = new Query(T0, T0.plusSeconds(20), Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty());
        assertEquals(new Counts(tally(1, 0, 0, 0), Optional.empty()), list.counts(three).await(), "within the limit: exact, no since");
    }

    // --- TRUNCATE

    @Test
    void aTruncateHeldOpenAcrossACountIsSeenWholeOrNotAtAll() throws Exception {
        for (int i = 0; i < 5; i++) insertArrival("m" + i, "p/a", T0.plusSeconds(i));
        PgMessageList list = new PgMessageList(pool, countsPool(1), PgMessageList.COUNT_LIMIT, Duration.ofSeconds(5));
        Query hour = new Query(T0, T0.plus(HOUR), Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty());

        PgConnection truncating = locker();
        truncating.query("begin").execute().await();
        truncating.query("truncate messages").execute().await();
        Future<Counts> waits = list.counts(hour);
        until(() -> countsWaitingOnALock() == 1, "the count waits for the truncate's lock");
        truncating.query("rollback").execute().await();
        assertEquals(new Counts(tally(5, 0, 0, 0), Optional.empty()), waits.await(BOUND.toMillis(), TimeUnit.MILLISECONDS), "rolled back: every row");

        truncating.query("begin").execute().await();
        truncating.query("truncate messages").execute().await();
        Throwable ended = failure(list.counts(hour));
        assertInstanceOf(CountEnded.class, ended, "held past the timeout: no numbers");
        assertEquals(Duration.ofSeconds(5), ((CountEnded) ended).timeout());

        waits = list.counts(hour);
        until(() -> countsWaitingOnALock() == 1, "the count waits for the truncate's lock");
        truncating.query("commit").execute().await();
        assertEquals(new Counts(zeros(), Optional.empty()), waits.await(BOUND.toMillis(), TimeUnit.MILLISECONDS), "committed: none");
    }

    @Test
    void onADatabaseWhoseDefaultIsRepeatableReadACountAnswersTheRowsATruncateAndInsertCommittedWhileItWaited() throws Exception {
        for (int i = 0; i < 3; i++) insertArrival("old" + i, "p/a", T0.plusSeconds(i));
        sql("ALTER DATABASE \"" + database + "\" SET default_transaction_isolation = 'repeatable read'");
        PgMessageList list = new PgMessageList(pool, countsPool(1));
        Query hour = new Query(T0, T0.plus(HOUR), Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty());
        PgConnection writer = locker();
        writer.query("begin").execute().await();
        writer.query("truncate messages").execute().await();
        for (int i = 0; i < 5; i++) {
            writer.query("insert into messages(id, step, attempt, flow, step_path, outcome, started_at, body_hash) values ('new" + i + "', 0, 1, 'p/a', '', 'ok', '"
                    + T0.plusSeconds(10 + i) + "', '\\x00')").execute().await();
        }

        Future<Counts> waits = list.counts(hour);
        until(() -> countsWaitingOnALock() == 1, "the count waits for the truncate's lock");
        writer.query("commit").execute().await();

        assertEquals(new Counts(tally(5, 0, 0, 0), Optional.empty()), waits.await(BOUND.toMillis(), TimeUnit.MILLISECONDS),
                "the count's own READ COMMITTED reads the rows committed before its snapshot");
    }

    // --- the timeout and its settings

    @Test
    void theStatementTimeoutAndACancelEndACountInItsPreparationAndInItsRunAndTheConnectionKeepsItsOwnSettings() throws Exception {
        Pool counts = countsPool(1);
        PgMessageList list = new PgMessageList(pool, counts, PgMessageList.COUNT_LIMIT, Duration.ofSeconds(1));
        insertArrival("m1", "p/a", T0.plusSeconds(1));
        Query hour = new Query(T0, T0.plus(HOUR), Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty());
        int pid = backend(counts);
        PgConnection locker = locker();

        locker.query("begin").execute().await();
        locker.query("lock table messages in access exclusive mode").execute().await();
        assertInstanceOf(CountEnded.class, failure(list.counts(hour)), "not prepared yet: ended in its preparation");
        assertSessionAsItWas(counts, pid, 0);
        locker.query("rollback").execute().await();
        assertEquals(new Counts(tally(1, 0, 0, 0), Optional.empty()), list.counts(hour).await(), "the next count answers");
        assertSessionAsItWas(counts, pid, 1);

        locker.query("begin").execute().await();
        locker.query("lock table messages in access exclusive mode").execute().await();
        assertInstanceOf(CountEnded.class, failure(list.counts(hour)), "prepared: ended in its run");
        assertSessionAsItWas(counts, pid, 1);
        locker.query("rollback").execute().await();
        assertEquals(new Counts(tally(1, 0, 0, 0), Optional.empty()), list.counts(hour).await(), "the next count answers");

        PgMessageList patient = new PgMessageList(pool, counts, PgMessageList.COUNT_LIMIT, Duration.ofSeconds(60));
        locker.query("begin").execute().await();
        locker.query("lock table messages in access exclusive mode").execute().await();
        Future<Counts> waits = patient.counts(hour);
        until(() -> countsWaitingOnALock() == 1, "the count waits for the lock");
        assertTrue(pool.query("select bool_and(pg_cancel_backend(pid)) from pg_stat_activity where application_name = '" + COUNTS + "' and wait_event_type = 'Lock'")
                .execute().await().iterator().next().getBoolean(0), "another session cancels it");
        Throwable cancelled = failure(waits);
        assertInstanceOf(CountEnded.class, cancelled, "a cancel from another session: ended");
        assertEquals(Duration.ofSeconds(60), ((CountEnded) cancelled).timeout());
        assertSessionAsItWas(counts, pid, 1);
        locker.query("rollback").execute().await();
        assertEquals(new Counts(tally(1, 0, 0, 0), Optional.empty()), list.counts(hour).await(), "the next count answers");
    }

    @Test
    void underADatabaseLockTimeoutShorterThanTheCountsACountBehindALockFailsAsAnyFailureAndIsNotEnded() throws Exception {
        sql("ALTER DATABASE \"" + database + "\" SET lock_timeout = '200ms'");
        PgMessageList list = new PgMessageList(pool, countsPool(1));
        Query hour = new Query(T0, T0.plus(HOUR), Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty());
        PgConnection locker = locker();
        locker.query("begin").execute().await();
        locker.query("lock table messages in access exclusive mode").execute().await();

        Throwable failed = failure(list.counts(hour));

        assertFalse(failed instanceof CountEnded, "a limit the count does not set: " + failed);
        assertEquals("55P03", assertInstanceOf(PgException.class, failed).getSqlState(), "lock_timeout's own code");
    }

    @Test
    void eachCountsPlanIsMadeForItsValuesWhateverTheDatabasesDefaultAndTheSessionKeepsThatDefault() throws Exception {
        sql("ALTER DATABASE \"" + database + "\" SET plan_cache_mode = 'force_generic_plan'");
        Pool counts = countsPool(1);
        PgMessageList list = new PgMessageList(pool, counts);
        insertArrival("m1", "p/a", T0.plusSeconds(1));
        int pid = backend(counts);
        Query hour = new Query(T0, T0.plus(HOUR), Optional.of("p/a"), Optional.empty(), Optional.empty(), Optional.empty());

        for (int run = 0; run < 7; run++) assertEquals(1L, list.counts(hour).await().byStatus().get(Status.COMPLETED));

        Row plans = counts.query("select count(*), sum(generic_plans), sum(custom_plans), bool_and(parameter_types <> '{}') from pg_prepared_statements "
                + "where statement like 'with a as%'").execute().await().iterator().next();
        assertEquals(List.of(1L, 0L, 7L, true), List.of(plans.getLong(0), plans.getLong(1), plans.getLong(2), plans.getBoolean(3)),
                "one named statement with parameters, as the client caches it: seven custom plans, no generic one");
        Row session = counts.query("select pg_backend_pid(), current_setting('plan_cache_mode')").execute().await().iterator().next();
        assertEquals(List.of(pid, "force_generic_plan"), List.of(session.getInteger(0), session.getString(1)), "the same backend, back at the database's default");
    }

    // --- the pool

    @Test
    void aCountWaitsForTheCountsPoolAsForAnyPoolAndIsRefusedByItsTimerItsQueueItsCloseAndAConnectionThatCannotOpen() throws Exception {
        insertArrival("m1", "p/a", T0.plusSeconds(1));
        Query hour = new Query(T0, T0.plus(HOUR), Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty());
        PoolOptions bounded = new PoolOptions().setMaxSize(2).setConnectionTimeout(2_000).setConnectionTimeoutUnit(TimeUnit.MILLISECONDS).setMaxWaitQueueSize(1);
        Pool counts = pool(COUNTS, bounded);
        PgMessageList list = new PgMessageList(pool, counts);
        PgConnection locker = locker();
        locker.query("begin").execute().await();
        locker.query("lock table messages in access exclusive mode").execute().await();

        Future<Counts> first = list.counts(hour);
        Future<Counts> second = list.counts(hour);
        until(() -> countsWaitingOnALock() == 2, "two counts hold both connections behind the lock");
        Future<Counts> third = list.counts(hour);
        locker.query("rollback").execute().await();
        for (Future<Counts> count : List.of(first, second, third)) {
            assertEquals(new Counts(tally(1, 0, 0, 0), Optional.empty()), count.await(BOUND.toMillis(), TimeUnit.MILLISECONDS), "each gets its numbers");
        }

        locker.query("begin").execute().await();
        locker.query("lock table messages in access exclusive mode").execute().await();
        first = list.counts(hour);
        second = list.counts(hour);
        until(() -> countsWaitingOnALock() == 2, "two counts hold both connections behind the lock");
        Future<Counts> waiting = list.counts(hour);
        assertInstanceOf(PoolRefusedException.class, failure(list.counts(hour)), "the queue of one is full");
        assertInstanceOf(PoolRefusedException.class, failure(waiting), "the pool's timer fired");
        locker.query("rollback").execute().await();
        first.await(BOUND.toMillis(), TimeUnit.MILLISECONDS);
        second.await(BOUND.toMillis(), TimeUnit.MILLISECONDS);

        counts.close().await();
        assertInstanceOf(PoolRefusedException.class, failure(list.counts(hour)), "the pool is closed");

        Pool nowhere = PgBuilder.pool().connectingTo(options(COUNTS).setPort(1)).with(new PoolOptions().setMaxSize(1)).using(vertx).build();
        pools.add(nowhere);
        assertInstanceOf(PoolRefusedException.class, failure(new PgMessageList(pool, nowhere).counts(hour)), "no connection can be opened");
    }

    // --- helpers

    /** {@code query}'s counts equal the list filtered to each status, tallied over all its pages. */
    private void assertCountsAreTheList(PgMessageList list, Query query) {
        Map<Status, Long> listed = new EnumMap<>(Status.class);
        for (Status status : Status.values()) {
            Query filtered = new Query(query.from(), query.to(), query.flow(), Optional.of(status), query.key(), query.step());
            long n = 0;
            Optional<String> after = Optional.empty();
            do {
                Page<PgMessageList.Listed> page = list.list(filtered, after, Page.MAX_LIMIT).await();
                n += page.items().size();
                after = page.next();
            } while (after.isPresent());
            listed.put(status, n);
        }
        assertEquals(new Counts(listed, Optional.empty()), list.counts(query).await(), "the counts of " + query);
    }

    /**
     * {@code messages} random messages over the two hours from {@link #T0}, with every shape the status rules read: no arrival or a
     * step 0 under the name a row written before the paths holds, one to three attempts of one to three steps, failed steps (two in one attempt too), a park, a work
     * row of its flow or of another (two too), one or two cancels, keys; and cancels whose subject is no message.
     */
    private void history(Random random, int messages) {
        List<Tuple> rows = new ArrayList<>();
        List<Tuple> keys = new ArrayList<>();
        StringBuilder other = new StringBuilder();
        for (int i = 0; i < messages; i++) {
            String id = "m" + i;
            String flow = FLOWS.get(random.nextInt(FLOWS.size()));
            Instant arrived = T0.plusSeconds(random.nextInt(7200)).truncatedTo(ChronoUnit.SECONDS).plusNanos(random.nextInt(3) * 1000L);
            int attempts = 1 + (random.nextInt(4) == 0 ? 1 + random.nextInt(2) : 0);
            boolean arrival = random.nextInt(12) != 0;
            for (int attempt = 1; attempt <= attempts; attempt++) {
                int steps = 1 + random.nextInt(3);
                boolean fails = random.nextInt(3) == 0;
                for (int step = 0; step < steps; step++) {
                    if (step == 0 && attempt == 1 && !arrival) continue;
                    String name = step == 0 && random.nextInt(15) == 0 ? "ingress" : STEPS.get(step);
                    boolean failed = fails && (step == steps - 1 || random.nextInt(4) == 0);
                    rows.add(Tuple.of(id, step, attempt, flow, name, failed ? "failed" : "ok", arrived.plusSeconds(attempt * 60L + step).atOffset(ZoneOffset.UTC)));
                }
            }
            if (random.nextInt(10) == 0) other.append("insert into dlq(id, flow, stage, step, error) values ('").append(id).append("', '").append(flow).append("', 's', 1, 'x');");
            int work = random.nextInt(20);
            if (work < 2) other.append("insert into work(id, flow, step) values ('").append(id).append("', '").append(flow).append("', 0);");
            if (work == 2) other.append("insert into work(id, flow, step) values ('").append(id).append("', 'p/other', 0);");
            if (work == 3) other.append("insert into work(id, flow, step) values ('").append(id).append("', '").append(flow).append("', 0), ('").append(id).append("', '").append(flow).append("', 1);");
            int cancels = random.nextInt(12) == 0 ? 1 + random.nextInt(2) : 0;
            for (int c = 0; c < cancels; c++) other.append("insert into audit(at, actor, action, subject, detail) values (now(), 'ops', 'message.cancel', 'message/").append(id).append("', '{}');");
            if (random.nextInt(2) == 0) keys.add(Tuple.of("k", String.valueOf(1 + random.nextInt(5)), id));
        }
        other.append("insert into audit(at, actor, action, subject, detail) values (now(), 'ops', 'message.cancel', 'deployment/m1', '{}'), (now(), 'ops', 'message.retry', 'message/m2', '{}');");
        pool.preparedQuery("insert into messages(id, step, attempt, flow, step_path, outcome, started_at, body_hash) values ($1, $2, $3, $4, $5, $6, $7, '\\x00')")
                .executeBatch(rows).await();
        pool.preparedQuery("insert into message_keys(name, value, message_id, step) values ($1, $2, $3, 0)").executeBatch(keys).await();
        pool.query(other.toString()).execute().await();
    }

    private void insertArrival(String id, String flow, Instant at) {
        insertRow(id, 0, 1, flow, "", "ok", at);
    }

    private void insertRow(String id, int step, int attempt, String flow, String name, String outcome, Instant at) {
        pool.preparedQuery("insert into messages(id, step, attempt, flow, step_path, outcome, started_at, body_hash) values ($1, $2, $3, $4, $5, $6, $7, '\\x00')")
                .execute(Tuple.of(id, step, attempt, flow, name, outcome, at.atOffset(ZoneOffset.UTC))).await();
    }

    private void key(String id, String name, String value) {
        pool.preparedQuery("insert into message_keys(name, value, message_id, step) values ($1, $2, $3, 0)").execute(Tuple.of(name, value, id)).await();
    }

    static Map<Status, Long> tally(long completed, long failed, long running, long cancelled) {
        return Map.of(Status.COMPLETED, completed, Status.FAILED, failed, Status.RUNNING, running, Status.CANCELLED, cancelled);
    }

    static Map<Status, Long> zeros() {
        return tally(0, 0, 0, 0);
    }

    /** The one connection of {@code counts}: its backend's pid, read by a simple query, which prepares nothing. */
    private static int backend(Pool counts) {
        return counts.query("select pg_backend_pid()").execute().await().iterator().next().getInteger(0);
    }

    /**
     * The one connection of {@code counts} is still backend {@code pid}, with the session's own statement timeout and plan mode,
     * and holds {@code prepared} prepared counts.
     */
    private static void assertSessionAsItWas(Pool counts, int pid, long prepared) {
        Row r = counts.query("select pg_backend_pid(), current_setting('statement_timeout'), current_setting('plan_cache_mode'), "
                + "(select count(*) from pg_prepared_statements where statement like 'with a as%')").execute().await().iterator().next();
        assertEquals(List.of(pid, "0", "auto", prepared), List.of(r.getInteger(0), r.getString(1), r.getString(2), r.getLong(3)),
                "the same backend, its session's own settings, and the counts it prepared");
    }

    private long countsWaitingOnALock() {
        return pool.preparedQuery("select count(*) from pg_stat_activity where datname = $1 and application_name = $2 and wait_event_type = 'Lock'")
                .execute(Tuple.of(database, COUNTS)).await().iterator().next().getLong(0);
    }

    /** The failure {@code future} ends with, within {@link #BOUND}. */
    private static Throwable failure(Future<?> future) {
        try {
            future.await(BOUND.toMillis(), TimeUnit.MILLISECONDS);
        } catch (Throwable failed) {
            return failed;
        }
        return fail("succeeded: " + future.result());
    }

    /** The node's client options for the case database: statements cached prepared, {@code jit} off, no statement timeout. */
    private PgConnectOptions options(String applicationName) {
        return new PgConnectOptions().setHost(pg.getHost()).setPort(pg.getMappedPort(5432)).setDatabase(database).setUser(pg.getUsername())
                .setPassword(pg.getPassword()).setCachePreparedStatements(true).setPreparedStatementCacheSqlLimit(8192)
                .addProperty("jit", "off").addProperty("statement_timeout", "0").addProperty("application_name", applicationName);
    }

    private Pool pool(String applicationName, PoolOptions bounds) {
        Pool p = PgBuilder.pool().connectingTo(options(applicationName)).with(bounds).using(vertx).build();
        pools.add(p);
        return p;
    }

    private Pool countsPool(int size) {
        return pool(COUNTS, new PoolOptions().setMaxSize(size));
    }

    private PgConnection locker() {
        PgConnection c = PgConnection.connect(vertx, options("test-locker")).await();
        lockers.add(c);
        return c;
    }

    private String url() {
        String base = pg.getJdbcUrl();
        int query = base.indexOf('?');
        String path = query < 0 ? base : base.substring(0, query);
        return path.substring(0, path.lastIndexOf('/') + 1) + database + (query < 0 ? "" : base.substring(query));
    }

    private static void sql(String statement) throws SQLException {
        try (Connection admin = DriverManager.getConnection(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword()); Statement s = admin.createStatement()) {
            s.execute(statement);
        }
    }

    /** Spins (yielding, never sleeping) until {@code condition} holds; fails after {@link #BOUND} naming what never happened. */
    private static void until(BooleanSupplier condition, String what) {
        long deadline = System.nanoTime() + BOUND.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) fail("not within " + BOUND + ": " + what);
            Thread.onSpinWait();
            Thread.yield();
        }
    }
}
