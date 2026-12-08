package dev.rail8.runtime.feed;

import dev.rail8.core.audit.Actor;
import dev.rail8.runtime.db.Migrations;
import dev.rail8.testkit.FakeClock;
import dev.rail8.testkit.FakeTimer;
import dev.rail8.testkit.SharedPostgres;
import io.vertx.core.Vertx;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.core.net.NetClientOptions;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Transaction;
import io.vertx.sqlclient.Tuple;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The feed against a real Postgres with {@link FakeFeedTarget} as ClickHouse. The node's clock stands at 2001, far from the
 * database's: leases and the hold-back are judged by the database's clock, so a case that passes shows the node's clock plays no
 * part. Rounds are run on the test's thread, one at a time, except where a case starts the feed's own loops on the fake timer.
 */
class FeedContractIT {

    static final Duration BOUND = Duration.ofSeconds(60);
    static final FeedOptions OPTIONS = FeedOptions.DEFAULTS;
    static Vertx vertx;

    SharedPostgres pg;
    Pool db;
    FakeClock clock;
    FakeTimer timer;
    FakeFeedTarget target;
    final List<Pool> pools = new ArrayList<>();
    final List<Feed> started = new ArrayList<>();
    final List<SqlConnection> sessions = new ArrayList<>();

    @BeforeAll
    static void startVertx() {
        vertx = Vertx.vertx();
    }

    @AfterAll
    static void stopVertx() {
        vertx.close().await();
    }

    @BeforeEach
    void createTheCaseDatabase() {
        pg = SharedPostgres.database();
        pg.start();
        Migrations.migrate(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
        db = pool(4);
        clock = FakeClock.at(Instant.parse("2001-01-01T00:00:00Z"));
        timer = new FakeTimer(clock);
        target = new FakeFeedTarget();
    }

    @AfterEach
    void closeEverything() throws Exception {
        target.releaseHung(false);
        for (Feed f : started) f.stop().await(BOUND.toSeconds(), TimeUnit.SECONDS);
        for (SqlConnection s : sessions) s.close().await();
        for (Pool p : pools) p.close().await();
        pg.stop();
    }

    Pool pool(int size) {
        return pool(size, Duration.ZERO);
    }

    /** A pool of {@code size} connections; one that stays silent for {@code idle} is closed, none when it is zero. */
    Pool pool(int size, Duration idle) {
        Pool p = PgBuilder.pool().connectingTo(new PgConnectOptions().setHost(pg.getHost()).setPort(pg.getMappedPort(5432))
                .setDatabase(pg.getDatabaseName()).setUser(pg.getUsername()).setPassword(pg.getPassword()))
                .with(new PoolOptions().setMaxSize(size))
                .with(new NetClientOptions().setIdleTimeout(Math.toIntExact(idle.toMillis())).setIdleTimeoutUnit(TimeUnit.MILLISECONDS))
                .using(vertx).build();
        pools.add(p);
        return p;
    }

    Feed feed(String node, FeedStream stream, FeedOptions options) {
        return new Feed(pool(3), pool(1), target, clock, timer, node, List.of(stream), options);
    }

    Feed feed() {
        return feed("node-a", Feed.HISTORY, OPTIONS);
    }

    static FeedStream history(int batchRows) {
        FeedStream h = Feed.HISTORY;
        return new FeedStream(h.name(), h.table(), h.json(), h.key(), h.holdBack(), h.target(), h.undo(), h.renumber(), batchRows);
    }

    /** Runs rounds until one finds nothing more to ship; fails when that takes more than 1 000. */
    static void drain(Feed feed) {
        drain(feed, "history");
    }

    static void drain(Feed feed, String stream) {
        for (int i = 0; i < 1000; i++) {
            Feed.Outcome o = feed.round(stream);
            if (o != Feed.Outcome.FULL) {
                assertEquals(Feed.Outcome.IDLE, o, "a drained round ends IDLE");
                return;
            }
        }
        fail("the feed did not drain in 1 000 rounds");
    }

    /** One message: its arrival row and one step row, in one statement. */
    static void message(SqlClient c, String id) {
        c.preparedQuery("insert into messages (id, step, attempt, flow, body_hash, keys) values"
                + " ($1, 0, 1, 'f', '\\x00'::bytea, '{\"k\":\"v\"}'), ($1, 1, 1, 'f', '\\x00'::bytea, '{}')").execute(Tuple.of(id)).await();
    }

    SqlConnection session() {
        SqlConnection s = db.getConnection().await();
        sessions.add(s);
        return s;
    }

    /** An open transaction that holds its snapshot, as a concurrent index build waits for, until the test commits it. */
    Transaction snapshotHeld() {
        SqlConnection c = session();
        Transaction open = c.begin().await();
        c.query("set transaction isolation level repeatable read").execute().await();
        c.query("select 1").execute().await();
        return open;
    }

    Row stream() {
        return db.query("select * from feed_streams where stream = 'history'").execute().await().iterator().next();
    }

    long one(String sql) {
        return db.query(sql).execute().await().iterator().next().getLong(0);
    }

    List<String> shippedRows() {
        return target.rows("message_rows").stream().map(r -> r.getString("id") + "/" + r.getInteger("step") + "/" + r.getInteger("attempt")).toList();
    }

    static final Actor OPS = new Actor("ops", OptionalLong.of(7), "token", Optional.of("tok-1"), "203.0.113.9");

    long txOf(String id) {
        return one("select max(tx) from messages where id = '" + id + "'");
    }

    /** This database's origin with another timeline: as if the feed's row was written before a promotion. */
    String otherTimeline() {
        return db.query("select (select system_identifier from pg_control_system())::text || '/00000009'").execute().await().iterator().next().getString(0);
    }

    /** As if the lease, the insert's time-out and more had passed since the history changed. */
    void passTheWait() {
        db.query("update feed_streams set undo_at = undo_at - interval '1 day' where undo_at is not null").execute().await();
    }

    /** As if the holder's lease ran out: the next round takes it anew. */
    void loseTheLease() {
        db.query("update feed_streams set lease_until = now() - interval '1 second'").execute().await();
    }

    /** Where each row of messages lies, by its key: a rewritten row moves. */
    List<String> places() {
        return db.query("select id || '/' || step || '@' || ctid::text from messages order by id, step").execute().await().stream().map(r -> r.getString(0)).toList();
    }

    /** The last audit row: its actor, action, subject and call. */
    List<String> audit() {
        Row a = db.query("select actor, action, subject, detail->>'call' as call, detail->>'stream' as stream, user_id, via, credential, detail->>'remote' as remote"
                + " from audit order by id desc limit 1").execute().await().iterator().next();
        assertEquals(List.of("history", 7L, "token", "tok-1", "203.0.113.9"),
                List.of(a.getString("stream"), a.getLong("user_id"), a.getString("via"), a.getString("credential"), a.getString("remote")));
        return List.of(a.getString("actor"), a.getString("action"), a.getString("subject"), a.getString("call"));
    }

    static void until(BooleanSupplier condition, String what) {
        long deadline = System.nanoTime() + BOUND.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) fail("not within " + BOUND + ": " + what);
            Thread.onSpinWait();
            Thread.yield();
        }
    }

    // --- the cases

    @Test
    void everyRowShipsOnceInTheOrderOfItsTransaction() {
        for (int i = 1; i <= 5; i++) message(db, "m" + i);
        Feed feed = feed();
        drain(feed);
        List<JsonObject> rows = target.rows("message_rows");
        assertEquals(List.of("m1/0/1", "m1/1/1", "m2/0/1", "m2/1/1", "m3/0/1", "m3/1/1", "m4/0/1", "m4/1/1", "m5/0/1", "m5/1/1"), shippedRows());
        for (int i = 1; i < rows.size(); i++) {
            assertTrue(rows.get(i - 1).getLong("tx") <= rows.get(i).getLong("tx"), "rows arrive in tx order");
        }
        assertEquals(one("select max(tx) from messages"), stream().getLong("shipped"));
        assertNull(stream().getLong("pending"));
        assertEquals(1, target.inserts().size(), "five small transactions are one batch");
        drain(feed);
        assertEquals(1, target.inserts().size(), "nothing new: nothing is sent");
    }

    @Test
    void aRowCarriesItsColumnsAndItsMessagesArrival() {
        db.query("insert into messages (id, step, attempt, flow, step_path, outcome, error, started_at, wall_ns, cpu_ns, headers, props, keys,"
                + " body_hash, hash_algorithm, body_key, body_size, versions, log) values"
                + " ('m1', 0, 1, 'orders', '', 'ok', null, '2026-03-04T05:06:07.123456Z', 10, null, '{\"h\":\"1\"}', '{}', '{\"order\":\"4711\"}',"
                + "  '\\xabcd'::bytea, 'sha256-64', null, 12, '{}', null),"
                + " ('m1', 1, 1, 'orders', 'k3f9x2', 'failed', 'boom', '2026-03-04T05:06:08Z', 20, 5, '{}', '{}', '{}',"
                + "  '\\x01'::bytea, 'sha256-64', 'k1', 34, '{\"m\":1}', '[\"line\"]')").execute().await();
        drain(feed());
        JsonObject step = target.rows("message_rows").get(1);
        assertEquals("2026-03-04 05:06:07.123456", step.getString("arrived_at"), "a later row carries its message's arrival");
        assertEquals("2026-03-04 05:06:08.000000", step.getString("started_at"));
        assertEquals("k3f9x2", step.getString("step_path"));
        assertEquals("failed", step.getString("outcome"));
        assertEquals("boom", step.getString("error"));
        assertEquals(5, step.getLong("cpu_ns"));
        assertEquals("01", step.getString("body_hash"));
        assertEquals("k1", step.getString("body_key"));
        assertEquals("[\"line\"]", step.getString("log"));
        JsonObject arrival = target.rows("message_rows").get(0);
        assertEquals(new JsonObject().put("order", "4711"), arrival.getJsonObject("keys"));
        assertEquals("", arrival.getString("error"));
        assertEquals("", arrival.getString("log"));
        assertEquals(0, arrival.getLong("cpu_ns"));
    }

    @Test
    void aTransactionIsNeverSplit() {
        SqlConnection c = session();
        Transaction big = c.begin().await();
        for (int i = 1; i <= 4; i++) message(c, "big" + i);
        big.commit().await();
        message(db, "next");
        Feed feed = feed("node-a", history(3), OPTIONS);
        assertEquals(Feed.Outcome.FULL, feed.round("history"));
        FakeFeedTarget.Insert first = target.inserts().getFirst();
        assertEquals(8, first.lines().size(), "the whole transaction, though the batch is three rows");
        assertEquals(1, first.lines().stream().map(l -> new JsonObject(l).getLong("tx")).distinct().count());
        drain(feed);
        assertEquals(10, shippedRows().size());
    }

    @Test
    void aTransactionThatCommitsAfterALaterOneShips() {
        Feed feed = feed();
        drain(feed);                               // the index is built first: its concurrent build waits for open transactions
        SqlConnection a = session();
        Transaction open = a.begin().await();
        message(a, "early");                       // the lower transaction id, not committed yet
        message(db, "late");                       // a higher one, committed
        drain(feed);
        assertEquals(List.of(), shippedRows(), "nothing at or above the open transaction ships");
        open.commit().await();
        drain(feed);
        assertEquals(Set.of("early/0/1", "early/1/1", "late/0/1", "late/1/1"), new HashSet<>(shippedRows()));
        assertEquals(4, shippedRows().size());
    }

    @Test
    void aCrashAfterTheInsertSendsTheSameRangeUnderTheSameToken() {
        message(db, "m1");
        Feed feed = feed();
        target.mode(FakeFeedTarget.Mode.FAIL_AFTER_APPLIED);
        assertEquals(Feed.Outcome.FAILED, feed.round("history"));
        assertNotNull(stream().getLong("pending"), "the range stays planned");
        assertEquals(0, stream().getLong("shipped"));
        assertNotNull(stream().getString("error"));
        target.mode(FakeFeedTarget.Mode.OK);
        message(db, "m2");                         // committed after the plan: not part of the range sent again
        assertEquals(Feed.Outcome.IDLE, feed.round("history"));
        List<FakeFeedTarget.Insert> inserts = target.inserts();
        assertEquals(inserts.get(0).token(), inserts.get(1).token());
        assertEquals(inserts.get(0).lines(), inserts.get(1).lines());
        assertFalse(inserts.get(1).stored(), "the target drops the repeated token");
        assertNull(stream().getString("error"));
        drain(feed);
        assertEquals(List.of("m1/0/1", "m1/1/1", "m2/0/1", "m2/1/1"), shippedRows());
    }

    @Test
    void twoFeedsOnOneStreamLoseNothingAndShipEachRowOnce() throws Exception {
        FeedOptions instant = new FeedOptions(OPTIONS.interval(), Duration.ofMillis(1), OPTIONS.timeout(), OPTIONS.lagWarn(), OPTIONS.gapMax(),
                OPTIONS.catchUp(), OPTIONS.historyMaxAge());
        Feed a = feed("node-a", Feed.HISTORY, instant);
        Feed b = feed("node-b", Feed.HISTORY, instant);
        message(db, "m1");
        target.mode(FakeFeedTarget.Mode.HANG);
        CompletableFuture<Feed.Outcome> stalled = CompletableFuture.supplyAsync(() -> a.round("history"), r -> Thread.ofVirtual().start(r));
        until(() -> target.hanging() == 1, "node a's insert is in flight");
        target.mode(FakeFeedTarget.Mode.OK);
        until(() -> b.round("history") == Feed.Outcome.IDLE && stream().getLong("pending") == null, "node b takes the stream over");
        target.releaseHung(true);                  // node a's insert lands late
        assertEquals(Feed.Outcome.LOST, stalled.get(BOUND.toSeconds(), TimeUnit.SECONDS), "node a's confirm updates no row");
        assertEquals(target.inserts().get(0).token(), target.inserts().get(1).token(), "both sent the same range under the same token");
        for (int i = 2; i <= 20; i++) {
            message(db, "m" + i);
            (i % 3 == 0 ? a : b).round("history");
        }
        drain(a);
        drain(b);
        assertEquals(40, shippedRows().size());
        assertEquals(40, new HashSet<>(shippedRows()).size(), "each row once");
    }

    @Test
    void aTargetThatRefusesOrHangsLeavesShippedWhereItIsAndBacksOff() {
        message(db, "m1");
        Feed feed = feed();
        started.add(feed);
        target.mode(FakeFeedTarget.Mode.REFUSE);
        feed.start();                              // the renewal of the leases is one timer task
        until(() -> target.inserts().size() == 1 && timer.pending() == 2, "the first insert failed and the loop waits");
        assertEquals(Duration.ofSeconds(1), timer.nextDelay(), "the first back-off");
        clock.advance(Duration.ofSeconds(1));
        until(() -> target.inserts().size() == 2 && timer.pending() == 2, "the second insert failed and the loop waits");
        assertEquals(Duration.ofSeconds(2), timer.nextDelay(), "the back-off doubles");
        assertEquals(0, stream().getLong("shipped"));
        assertEquals(target.inserts().get(0).token(), target.inserts().get(1).token(), "the same range again, nothing skipped");
        target.mode(FakeFeedTarget.Mode.HANG);
        clock.advance(Duration.ofSeconds(2));
        until(() -> target.hanging() == 1 && timer.pending() == 1, "the third insert hangs: only the renewal waits on the timer");
        assertEquals(0, stream().getLong("shipped"));
        target.mode(FakeFeedTarget.Mode.OK);
        target.releaseHung(false);                 // the insert's time-out, at 3 s
        until(() -> timer.pending() == 2, "the loop backs off again");
        clock.advance(Duration.ofSeconds(3));      // the renewal's turn; the back-off of 4 s runs on
        assertEquals(3, target.inserts().size());
        assertEquals(0, stream().getLong("shipped"));
        clock.advance(Duration.ofSeconds(1));
        until(() -> stream().getLong("shipped") > 0, "the rows ship once the target answers");
        assertEquals(List.of("m1/0/1", "m1/1/1"), shippedRows());
    }

    /**
     * A target that fails before the first insert, its schema not read, reads DOWN with its failure and backs off; once it
     * answers, the rows ship and the failure is cleared.
     */
    @Test
    void aFailureBeforeTheFirstInsertIsRecordedAndBacksOff() {
        message(db, "m1");
        Feed feed = feed();
        started.add(feed);
        target.schemaDown(true);
        feed.start();
        until(() -> timer.pending() == 2 && stream().getString("error") != null, "the round failed, its failure recorded, and the loop waits");
        assertEquals(Duration.ofSeconds(1), timer.nextDelay(), "the first back-off");
        FeedStatus down = feed.status().await().get(0);
        assertEquals(FeedStatus.State.DOWN, down.state(), down.toString());
        assertTrue(down.error().contains("connection refused"), down.toString());
        assertEquals(List.of(), target.inserts(), "nothing was sent");
        target.schemaDown(false);
        clock.advance(Duration.ofSeconds(1));
        until(() -> stream().getLong("shipped") > 0, "the rows ship once the target answers");
        assertEquals(List.of("m1/0/1", "m1/1/1"), shippedRows());
        FeedStatus ok = feed.status().await().get(0);
        assertEquals(FeedStatus.State.OK, ok.state(), ok.toString());
        assertEquals(null, ok.error(), ok.toString());
    }

    /**
     * While a stream is behind, each full round is followed by a pause as long as its batch takes at the catch-up rate, less the
     * time the round took; the round that finds the stream drained waits the interval.
     */
    @Test
    void aStreamThatIsBehindShipsAtItsCatchUpRate() {
        for (String id : List.of("m1", "m2", "m3", "m4")) message(db, id);   // four transactions of two rows
        FeedOptions slow = new FeedOptions(OPTIONS.interval(), OPTIONS.lease(), OPTIONS.timeout(), OPTIONS.lagWarn(), OPTIONS.gapMax(), 4, OPTIONS.historyMaxAge());
        Feed feed = feed("node-a", history(2), slow);
        started.add(feed);
        target.mode(FakeFeedTarget.Mode.HANG);
        feed.start();
        until(() -> target.hanging() == 1, "the first batch is in flight");
        clock.advance(Duration.ofMillis(200));     // the round takes 200 ms
        target.mode(FakeFeedTarget.Mode.OK);
        target.releaseHung(true);
        until(() -> stream().getLong("shipped") > 0 && timer.pending() == 2, "batch 1 went and the loop pauses");
        assertEquals(Duration.ofMillis(300), timer.nextDelay(), "two rows at four a second, less the 200 ms the round took");
        clock.advance(Duration.ofMillis(300));
        for (int sent = 2; sent <= 4; sent++) {
            int n = sent;
            until(() -> target.inserts().size() == n && timer.pending() == 2, "batch " + n + " went and the loop pauses");
            assertEquals(Duration.ofMillis(500), timer.nextDelay(), "two rows at four a second");
            clock.advance(Duration.ofMillis(500));
        }
        until(() -> stream().getLong("shipped") > 0 && timer.pending() == 2 && timer.nextDelay().equals(OPTIONS.interval()),
                "the drained stream waits the interval");
        assertEquals(4, target.inserts().size());
        assertEquals(List.of("m1/0/1", "m1/1/1", "m2/0/1", "m2/1/1", "m3/0/1", "m3/1/1", "m4/0/1", "m4/1/1"), shippedRows());
    }

    @Test
    void theBackfillShipsTheRowsWithoutTxOnceWhileNewRowsShipByTheCursor() {
        db.query("insert into messages (id, step, attempt, flow, body_hash, tx) values"
                + " ('old1', 0, 1, 'f', '\\x00'::bytea, null), ('old1', 1, 1, 'f', '\\x00'::bytea, null),"
                + " ('old2', 0, 1, 'f', '\\x00'::bytea, null), ('old3', 0, 1, 'f', '\\x00'::bytea, null)").execute().await();
        message(db, "new1");
        Feed feed = feed("node-a", history(2), OPTIONS);
        assertEquals(Feed.Outcome.FULL, feed.round("history"));
        assertFalse(stream().getBoolean("backfill_done"));
        message(db, "new2");
        drain(feed);
        assertTrue(stream().getBoolean("backfill_done"));
        assertEquals(Set.of("old1/0/1", "old1/1/1", "old2/0/1", "old3/0/1", "new1/0/1", "new1/1/1", "new2/0/1", "new2/1/1"), new HashSet<>(shippedRows()));
        assertEquals(8, shippedRows().size(), "each row once");
        assertTrue(target.inserts().stream().anyMatch(i -> i.token().contains(":b:")), "the backfill's batches carry tokens of their own");
        assertEquals(0, target.rows("message_rows").stream().filter(r -> r.getString("id").startsWith("old")).mapToLong(r -> r.getLong("tx")).sum());
    }

    @Test
    void aRowWithoutItsArrivalWaitsForItAndAnOldOneShipsAsAnOrphan() {
        db.query("insert into messages (id, step, attempt, flow, body_hash) values ('m1', 1, 1, 'f', '\\x00'::bytea)").execute().await();
        Feed feed = feed();
        drain(feed);
        assertEquals(List.of(), shippedRows(), "the step row waits for its arrival row");
        db.query("insert into messages (id, step, attempt, flow, body_hash, started_at) values"
                + " ('m1', 0, 1, 'f', '\\x00'::bytea, '2020-01-01T00:00:00Z')").execute().await();
        drain(feed);
        assertEquals(List.of("m1/1/1", "m1/0/1"), shippedRows());
        assertEquals("2020-01-01 00:00:00.000000", target.rows("message_rows").getFirst().getString("arrived_at"));
        assertEquals(0, stream().getLong("orphans"));

        db.query("insert into messages (id, step, attempt, flow, body_hash, started_at, created_at) values"
                + " ('lost', 1, 1, 'f', '\\x00'::bytea, '2021-02-03T04:05:06Z', now() - interval '61 seconds')").execute().await();
        drain(feed);
        JsonObject orphan = target.rows("message_rows").getLast();
        assertEquals("lost", orphan.getString("id"));
        assertEquals("2021-02-03 04:05:06.000000", orphan.getString("arrived_at"), "an orphan ships under its own start");
        assertEquals(1, stream().getLong("orphans"));
    }

    @Test
    void anOpenTransactionHoldsTheFeedAndTheStatusNamesItsSession() {
        Feed feed = feed();
        drain(feed);                               // the index is built first: its concurrent build waits for open transactions
        SqlConnection a = session();
        Transaction open = a.begin().await();
        a.query("select pg_current_xact_id()").execute().await();
        int pid = a.query("select pg_backend_pid()").execute().await().iterator().next().getInteger(0);
        db.query("insert into messages (id, step, attempt, flow, body_hash, created_at) values"
                + " ('m1', 0, 1, 'f', '\\x00'::bytea, now() - interval '2 minutes')").execute().await();
        drain(feed);
        assertEquals(List.of(), shippedRows());
        FeedStatus behind = feed.status().await().getFirst();
        assertEquals(FeedStatus.State.BEHIND, behind.state());
        assertEquals(Long.valueOf(pid), behind.blockedByPid());
        assertEquals(1, behind.waiting());
        assertTrue(behind.lag().compareTo(Duration.ofMinutes(1)) > 0, "lag " + behind.lag());
        open.commit().await();
        drain(feed);
        assertEquals(List.of("m1/0/1"), shippedRows());
        FeedStatus ok = feed.status().await().getFirst();
        assertEquals(FeedStatus.State.OK, ok.state());
        assertEquals(0, ok.waiting());
        assertEquals("node-a", ok.holder());
        assertNotNull(ok.shippedAt());
    }

    @Test
    void theLeaseIsTakenByTheDatabasesClockAndStopGivesItBack() throws Exception {
        message(db, "m1");
        Feed a = feed("node-a", Feed.HISTORY, OPTIONS);
        Feed b = feed("node-b", Feed.HISTORY, OPTIONS);
        assertEquals(Feed.Outcome.IDLE, a.round("history"));
        clock.advance(Duration.ofDays(365));       // the node's clock plays no part
        message(db, "m2");
        assertEquals(Feed.Outcome.LOST, b.round("history"), "node a holds the stream");
        a.stop().await(BOUND.toSeconds(), TimeUnit.SECONDS);
        assertNull(stream().getString("holder"));
        assertEquals(Feed.Outcome.IDLE, b.round("history"));
        assertEquals("node-b", stream().getString("holder"));
        assertEquals(List.of("m1/0/1", "m1/1/1", "m2/0/1", "m2/1/1"), shippedRows());
    }

    /**
     * A changed timeline (a promoted standby, a restore to a point in time) starts the stream again: RECOVERING with a new epoch
     * and nothing sent while the wait runs; after it the undo removes from ClickHouse every row above {@code shipped}, and the
     * rows Postgres holds above it ship again under tokens of the new history.
     */
    @Test
    void aChangedTimelineRunsTheUndoDrawsANewEpochAndShipsAgain() {
        message(db, "m1");
        Feed feed = feed();
        drain(feed);
        long kept = stream().getLong("shipped");
        message(db, "lost");
        drain(feed);
        List<String> before = target.inserts().stream().map(FakeFeedTarget.Insert::token).toList();
        // the standby never saw "lost": its feed_streams says shipped up to m1, under the timeline it then wrote
        db.query("delete from messages where id = 'lost'").execute().await();
        db.preparedQuery("update feed_streams set shipped = $1, origin = $2").execute(Tuple.of(kept, otherTimeline())).await();
        String epoch = stream().getString("epoch");

        assertEquals(Feed.Outcome.IDLE, feed.round("history"));
        FeedStatus recovering = feed.status().await().getFirst();
        assertEquals(FeedStatus.State.RECOVERING, recovering.state(), recovering.toString());
        assertTrue(recovering.error().contains("history changed"), recovering.error());
        assertNotEquals(epoch, stream().getString("epoch"), "a new epoch");
        assertFalse(feed.gap("history").await().usable(), "readers do not use the gap while it recovers");
        message(db, "m2");
        assertEquals(Feed.Outcome.IDLE, feed.round("history"), "the wait is not over");
        assertEquals(before.size(), target.inserts().size(), "nothing is sent during the wait");
        assertEquals(List.of(), target.mutations());

        passTheWait();
        assertEquals(Feed.Outcome.FULL, feed.round("history"), "the undo, and the rows above shipped wait to ship again");
        assertEquals(List.of("alter table message_rows delete where tx > " + kept), target.mutations(),
                "the rows above shipped are removed; the fake fills no view, so only message_rows held any");
        assertNull(stream().getValue("undo_at"));
        assertNull(stream().getString("error"));
        drain(feed);
        assertEquals(List.of("m1/0/1", "m1/1/1", "m2/0/1", "m2/1/1"), shippedRows());
        String now = stream().getString("epoch");
        assertTrue(target.inserts().getLast().token().contains(":" + now + ":"), "the new history's token carries its epoch");
        assertFalse(before.contains(target.inserts().getLast().token()), "no token of the earlier history");
        assertEquals(FeedStatus.State.OK, feed.status().await().getFirst().state());
    }

    /** A send that left before the history changed and lands during the wait is removed by the undo, and its rows ship again. */
    @Test
    void aSendBegunBeforeAChangeLandsInsideTheWaitAndIsRemovedByTheUndo() throws Exception {
        Feed feed = feed();
        drain(feed);                               // the indexes and the schema
        message(db, "m1");
        target.mode(FakeFeedTarget.Mode.HANG);
        CompletableFuture<Feed.Outcome> first = new CompletableFuture<>();
        Thread.ofVirtual().start(() -> first.complete(feed.round("history")));
        until(() -> target.hanging() == 1, "the send passed its checks and hangs");
        db.preparedQuery("update feed_streams set origin = $1").execute(Tuple.of(otherTimeline())).await();
        target.mode(FakeFeedTarget.Mode.OK);
        assertEquals(Feed.Outcome.IDLE, feed.round("history"), "the change is seen: the wait starts");
        assertEquals(Feed.Outcome.IDLE, feed.round("history"), "the wait holds");
        assertEquals(0, target.mutations().size(), "no undo before the wait has passed");
        target.releaseHung(true);                  // the earlier send lands now
        assertEquals(Feed.Outcome.LOST, first.get(BOUND.toSeconds(), TimeUnit.SECONDS), "its confirm finds the plan gone");
        assertEquals(List.of("m1/0/1", "m1/1/1"), shippedRows());
        assertEquals(0, stream().getLong("shipped"));
        passTheWait();
        drain(feed);
        assertEquals(List.of("m1/0/1", "m1/1/1"), shippedRows(), "removed by the undo, then shipped once again");
        assertEquals(1, target.mutations().size());
    }

    /** A move that keeps the counter (another system identifier, its horizon above {@code shipped}) recovers with no operator. */
    @Test
    void aMoveThatKeepsTheCounterNeedsNoOperator() {
        message(db, "m1");
        Feed feed = feed();
        drain(feed);
        db.query("update feed_streams set origin = '1/00000001', shipped = 1").execute().await();
        assertEquals(Feed.Outcome.IDLE, feed.round("history"));
        assertEquals(FeedStatus.State.RECOVERING, feed.status().await().getFirst().state());
        passTheWait();
        drain(feed);
        assertEquals(List.of("m1/0/1", "m1/1/1"), shippedRows(), "the rows above 1 were removed and shipped again");
        assertEquals(FeedStatus.State.OK, feed.status().await().getFirst().state());
    }

    /**
     * A restore into a new cluster whose counter is behind {@code shipped} stops the stream RENUMBERED, the gap not usable, until
     * {@code renumber}: ClickHouse's rows keep showing with {@code tx} 0, no row of {@code messages} is rewritten, and every row
     * ships once more by the backfill while new rows ship by the cursor.
     */
    @Test
    void aRestoreIntoANewClusterIsRenumberedAndRenumberRewritesNoRow() {
        message(db, "m1");
        message(db, "m2");
        Feed feed = feed();
        drain(feed);
        List<String> places = places();
        db.query("update feed_streams set origin = '1/00000001', shipped = 4611686018427387904").execute().await();
        assertEquals(Feed.Outcome.FAILED, feed.round("history"));
        FeedStatus renumbered = feed.status().await().getFirst();
        assertEquals(FeedStatus.State.RENUMBERED, renumbered.state());
        assertTrue(renumbered.error().contains("POST /admin/feed/history/renumber"), renumbered.error());
        assertFalse(feed.gap("history").await().usable());
        assertThrows(IllegalStateException.class, () -> feed.rebuild("history", OPS).await(), "a rebuild is not the way out");

        feed.renumber("history", OPS).await();
        assertEquals(places, places(), "no row moved: none was rewritten");
        assertEquals(0, one("select count(*) from messages where tx is not null"));
        assertEquals(List.of(0L, 0L, 0L, 0L), target.rows("message_rows").stream().map(r -> r.getLong("tx")).toList(), "still below shipped");
        assertEquals(List.of("alter table message_rows update tx = 0 where tx > 0"), target.mutations());
        Row after = stream();
        assertEquals(0, after.getLong("shipped"));
        assertFalse(after.getBoolean("backfill_done"));
        assertEquals(List.of("ops", "feed.repair", "feed/history", "renumber"), audit());
        assertThrows(IllegalStateException.class, () -> feed.renumber("history", OPS).await(), "renumbered once");

        message(db, "m3");
        drain(feed);
        assertEquals(1, one("select count(*) from pg_index i join pg_class c on c.oid = i.indexrelid where c.relname = 'messages_tx' and i.indisvalid"));
        assertEquals(Set.of("m1/0/1", "m1/1/1", "m2/0/1", "m2/1/1", "m3/0/1", "m3/1/1"), new HashSet<>(shippedRows()));
        assertEquals(10, shippedRows().size(), "m1 and m2 once more beside their copies, m3 once");
        assertTrue(feed.gap("history").await().usable());
    }

    /**
     * A restore that keeps the origin is seen by ClickHouse's largest {@code tx} once the lease is newly taken: above what was
     * shipped, the stream recovers and the undo removes the rows Postgres no longer holds. While the lease is kept nothing is asked.
     */
    @Test
    void aRestoreThatKeepsTheOriginIsSeenWhenTheLeaseIsNewlyTaken() {
        message(db, "m1");
        Feed feed = feed();
        drain(feed);
        long kept = stream().getLong("shipped");
        message(db, "lost");
        drain(feed);
        db.query("delete from messages where id = 'lost'").execute().await();
        db.preparedQuery("update feed_streams set shipped = $1").execute(Tuple.of(kept)).await();
        assertEquals(Feed.Outcome.IDLE, feed.round("history"));
        assertNull(stream().getValue("undo_at"), "the lease was kept: ClickHouse is not asked again");

        loseTheLease();
        assertEquals(Feed.Outcome.IDLE, feed.round("history"));
        FeedStatus recovering = feed.status().await().getFirst();
        assertEquals(FeedStatus.State.RECOVERING, recovering.state());
        assertTrue(recovering.error().contains("ClickHouse holds transaction"), recovering.error());
        passTheWait();
        drain(feed);
        assertEquals(List.of("m1/0/1", "m1/1/1"), shippedRows());
    }

    /**
     * A rebuild ships every row again; ClickHouse keeps holding the rows shipped before, so the check of its largest {@code tx} on
     * a newly taken lease must not take them for a restore: every row stays, and {@code rebuilt} returns to 0 once shipped passes it.
     */
    @Test
    void aRebuildShipsEverythingAgainAndANewlyTakenLeaseKeepsEveryRow() {
        message(db, "m1");
        message(db, "m2");
        Feed feed = feed("node-a", history(2), OPTIONS);
        drain(feed);
        long end = stream().getLong("shipped");
        feed.rebuild("history", OPS).await();
        assertEquals(List.of(0L, end), List.of(stream().getLong("shipped"), stream().getLong("rebuilt")));
        assertEquals(List.of("ops", "feed.repair", "feed/history", "rebuild"), audit());
        loseTheLease();
        assertEquals(Feed.Outcome.FULL, feed.round("history"), "m1 ships again");
        assertNull(stream().getValue("undo_at"), "not taken for a restore");
        assertEquals(end, stream().getLong("rebuilt"), "shipped has not passed it yet");
        drain(feed);
        assertEquals(List.of(), target.mutations(), "no row was removed");
        assertEquals(8, shippedRows().size(), "every row twice");
        assertEquals(List.of(end, 0L), List.of(stream().getLong("shipped"), stream().getLong("rebuilt")), "back to 0 once shipped passed it");
    }

    /**
     * A restore to a point during a rebuild's catch-up, when ClickHouse already holds a transaction above both {@code shipped} and
     * {@code rebuilt} of that point, still starts the undo; the undo removes only the rows above {@code rebuilt}, so a row that had
     * shipped before the rebuild stays in ClickHouse though Postgres no longer holds it, and {@code rebuilt} stays.
     */
    @Test
    void aRestoreDuringARebuildsCatchUpStillTriggersTheUndo() {
        for (String id : List.of("m1", "m2", "m3", "gone")) message(db, id);
        Feed feed = feed("node-a", history(2), OPTIONS);
        drain(feed);
        db.query("delete from messages where id = 'gone'").execute().await();   // as retention does, after it shipped
        feed.rebuild("history", OPS).await();
        assertEquals(Feed.Outcome.FULL, feed.round("history"));
        Row point = stream();                      // the point the database is restored to
        assertTrue(point.getLong("shipped") < txOf("m3") && point.getLong("rebuilt") >= txOf("m3"), "inside the catch-up");
        drain(feed);
        message(db, "lost");
        drain(feed);
        db.query("delete from messages where id = 'lost'").execute().await();
        db.preparedQuery("update feed_streams set shipped = $1, rebuilt = $2, epoch = $3, backfill_done = $4")
                .execute(Tuple.of(point.getLong("shipped"), point.getLong("rebuilt"), point.getString("epoch"), point.getBoolean("backfill_done"))).await();
        loseTheLease();
        assertEquals(Feed.Outcome.IDLE, feed.round("history"));
        FeedStatus recovering = feed.status().await().getFirst();
        assertEquals(FeedStatus.State.RECOVERING, recovering.state());
        assertTrue(recovering.error().contains("the rows above " + point.getLong("rebuilt") + " are removed"), recovering.error());
        assertEquals(point.getLong("rebuilt"), stream().getLong("rebuilt"), "what had shipped before the rebuild is kept");
        passTheWait();
        drain(feed);
        assertFalse(shippedRows().stream().anyMatch(r -> r.startsWith("lost/")), "the lost transaction's rows are gone");
        assertEquals(Set.of("m1/0/1", "m1/1/1", "m2/0/1", "m2/1/1", "m3/0/1", "m3/1/1", "gone/0/1", "gone/1/1"), new HashSet<>(shippedRows()),
                "the rows Postgres no longer holds stay");
        message(db, "next");
        drain(feed);
        assertEquals(0, stream().getLong("rebuilt"), "back to 0 once shipped passed it");
    }

    /**
     * Rows ClickHouse refuses halve the planned range down to the one transaction, whose id and row {@code error} names; the stream
     * stands there, sending only that transaction, until {@code skip} moves past it and counts its rows in {@code dropped}.
     */
    @Test
    void refusedRowsHalveTheRangeDownToOneTransactionAndSkipMovesPastIt() {
        for (String id : List.of("m1", "m2", "m3", "m4")) message(db, id);
        long bad = txOf("m3");
        target.refuse(row -> row.getString("id").equals("m3"));
        Feed feed = feed();
        Feed.Outcome o = null;
        for (int i = 0; i < 10 && o != Feed.Outcome.FAILED; i++) o = feed.round("history");
        assertEquals(Feed.Outcome.FAILED, o);
        assertEquals(List.of("m1/0/1", "m1/1/1", "m2/0/1", "m2/1/1"), shippedRows(), "the half before it went");
        Row at = stream();
        assertEquals(bad, at.getLong("pending"));
        assertTrue(at.getString("error").startsWith("ClickHouse refuses transaction " + bad + " (row {\"id\" : \"m3\", \"step\" : 0, \"attempt\" : 1}): "),
                at.getString("error"));
        assertEquals(FeedStatus.State.DOWN, feed.status().await().getFirst().state());
        assertEquals(Feed.Outcome.FAILED, feed.round("history"), "it stands there");
        assertFalse(shippedRows().stream().anyMatch(r -> r.startsWith("m4/")), "m4 waits behind it");
        long before = at.getLong("shipped");
        db.preparedQuery("update feed_streams set shipped = $1").execute(Tuple.of(txOf("m1"))).await();
        assertThrows(IllegalStateException.class, () -> feed.skip("history", OPS).await(), "the plan holds more than the refused transaction");
        assertEquals(0, one("select count(*) from audit where action = 'feed.repair'"));
        db.preparedQuery("update feed_streams set shipped = $1").execute(Tuple.of(before)).await();

        feed.skip("history", OPS).await();
        assertEquals(List.of(bad, 2L), List.of(stream().getLong("shipped"), stream().getLong("dropped")));
        assertEquals(List.of("ops", "feed.repair", "feed/history", "skip"), audit());
        assertEquals(2, one("select (detail->>'rows')::bigint from audit where action = 'feed.repair'"));
        drain(feed);
        assertEquals(List.of("m1/0/1", "m1/1/1", "m2/0/1", "m2/1/1", "m4/0/1", "m4/1/1"), shippedRows());
        assertThrows(IllegalStateException.class, () -> feed.skip("history", OPS).await(), "nothing stands refused");
    }

    /** A row of the backfill ClickHouse refuses is found by halving, named, and skipped alone. */
    @Test
    void aRefusedRowOfTheBackfillIsSkippedAlone() {
        db.query("insert into messages (id, step, attempt, flow, body_hash, tx) values ('o1', 0, 1, 'f', '\\x00'::bytea, null),"
                + " ('o2', 0, 1, 'f', '\\x00'::bytea, null), ('o3', 0, 1, 'f', '\\x00'::bytea, null)").execute().await();
        target.refuse(row -> row.getString("id").equals("o2"));
        Feed feed = feed();
        Feed.Outcome o = null;
        for (int i = 0; i < 10 && o != Feed.Outcome.FAILED; i++) o = feed.round("history");
        assertEquals(Feed.Outcome.FAILED, o);
        assertTrue(stream().getString("error").startsWith("ClickHouse refuses the backfill's row {\"id\" : \"o2\""), stream().getString("error"));
        feed.skip("history", OPS).await();
        drain(feed);
        assertEquals(List.of("o1/0/1", "o3/0/1"), shippedRows());
        assertEquals(1, stream().getLong("dropped"));
        assertTrue(stream().getBoolean("backfill_done"));
    }

    /** A wrong password and a missing table are ClickHouse's failures, not a refusal of the rows: retried as they are, never halved. */
    @Test
    void aWrongPasswordAndAMissingTableAreRetriedNeverHalved() {
        Feed feed = feed();
        drain(feed);
        message(db, "m1");
        message(db, "m2");
        target.mode(FakeFeedTarget.Mode.WRONG_PASSWORD);
        assertEquals(Feed.Outcome.FAILED, feed.round("history"));
        assertEquals(Feed.Outcome.FAILED, feed.round("history"));
        assertEquals(txOf("m2"), stream().getLong("pending"), "the range stands whole");
        assertTrue(stream().getString("error").contains("516"), stream().getString("error"));
        target.mode(FakeFeedTarget.Mode.OK);

        FeedStream h = Feed.HISTORY;
        Feed missing = new Feed(pool(3), pool(1), target, clock, timer, "node-a",
                List.of(new FeedStream(h.name(), h.table(), h.json(), h.key(), h.holdBack(), "no_such_table", h.undo(), h.renumber(), h.batchRows())), OPTIONS);
        assertEquals(Feed.Outcome.FAILED, missing.round("history"));
        assertEquals(Feed.Outcome.FAILED, missing.round("history"));
        assertEquals(txOf("m2"), stream().getLong("pending"), "the range stands whole");
        assertTrue(stream().getString("error").contains("code 60"), stream().getString("error"));
        drain(feed);
        assertEquals(List.of("m1/0/1", "m1/1/1", "m2/0/1", "m2/1/1"), shippedRows());
    }

    /**
     * One transaction above the batch's bytes goes alone in several bodies, each read anew and named by its first and last row;
     * {@code shipped} moves only after the last. A failure in the middle sends the same bodies again, which ClickHouse stores once.
     */
    @Test
    void aTransactionAboveTheBatchsBytesGoesInSeveralBodies() {
        StringBuilder values = new StringBuilder();
        for (int i = 1; i <= 10; i++) values.append(i == 1 ? "" : ", ").append("('big").append(i).append("', 0, 1, 'f', '\\x00'::bytea)");
        db.query("insert into messages (id, step, attempt, flow, body_hash) values " + values).execute().await();
        message(db, "after");
        Feed feed = new Feed(pool(3), pool(1), target, clock, timer, "node-a", List.of(Feed.HISTORY), OPTIONS, 2_000);
        drain(feed);                               // the indexes and the schema; and every row, once
        List<FakeFeedTarget.Insert> big = target.inserts().stream().filter(i -> i.lines().getFirst().contains("\"big")).toList();
        assertTrue(big.size() >= 3, "several bodies: " + big.size());
        assertEquals(big.size(), big.stream().map(FakeFeedTarget.Insert::token).distinct().count(), "each body a token of its own");
        String range = big.getFirst().token().substring(0, big.getFirst().token().length() - 66);
        assertTrue(big.stream().allMatch(i -> i.token().startsWith(range) && i.token().matches(".*:[0-9a-f]{32}:[0-9a-f]{32}")), big.toString());
        assertEquals(12, shippedRows().size());
        assertEquals(12, new HashSet<>(shippedRows()).size(), "each row once");
        assertEquals(txOf("after"), stream().getLong("shipped"));

        // again, with the send failing after the second body landed
        target = new FakeFeedTarget();
        Feed again = new Feed(pool(3), pool(1), target, clock, timer, "node-b", List.of(Feed.HISTORY), OPTIONS, 2_000);
        db.query("delete from feed_streams").execute().await();
        target.mode(FakeFeedTarget.Mode.OK);
        int[] sent = {0};
        target.after(insert -> {
            if (++sent[0] == 2) target.mode(FakeFeedTarget.Mode.FAIL_AFTER_APPLIED);
        });
        Feed.Outcome o;
        do o = again.round("history"); while (o == Feed.Outcome.FULL);
        assertEquals(Feed.Outcome.FAILED, o);
        assertEquals(0, stream().getLong("shipped"), "not moved before the last body");
        target.mode(FakeFeedTarget.Mode.OK);
        target.after(insert -> { });
        drain(again);
        assertEquals(12, shippedRows().size(), "the bodies sent again were stored once");
        assertEquals(txOf("after"), stream().getLong("shipped"));
    }

    /**
     * Every body of a send renews the lease and reads the stream again first: once another node holds the lease, the origin has
     * changed or the stream has a new epoch, no further body of the round leaves and the round is lost.
     */
    @Test
    void noBodyLeavesWithoutTheLeaseTheOriginAndTheRoundsEpoch() {
        Map<String, String> changes = new LinkedHashMap<>();
        changes.put("another node holds the lease", "update feed_streams set holder = 'node-x', lease_until = now() + interval '1 hour'");
        changes.put("the origin changed", "update feed_streams set origin = '" + otherTimeline() + "'");
        changes.put("a new epoch", "update feed_streams set epoch = 'another'");
        for (Map.Entry<String, String> change : changes.entrySet()) {
            db.query("delete from feed_streams").execute().await();
            db.query("delete from messages").execute().await();
            target = new FakeFeedTarget();
            Feed feed = new Feed(pool(3), pool(1), target, clock, timer, "node-a", List.of(Feed.HISTORY), OPTIONS, 2_000);
            drain(feed);                           // the indexes and the schema
            StringBuilder values = new StringBuilder();
            for (int i = 1; i <= 10; i++) values.append(i == 1 ? "" : ", ").append("('big").append(i).append("', 0, 1, 'f', '\\x00'::bytea)");
            db.query("insert into messages (id, step, attempt, flow, body_hash) values " + values).execute().await();
            target.after(insert -> {
                if (target.inserts().size() == 1) db.query(change.getValue()).execute().await();
            });
            assertEquals(Feed.Outcome.LOST, feed.round("history"), change.getKey());
            assertEquals(1, target.inserts().size(), change.getKey() + ": no body after the change");
            assertEquals(0, stream().getLong("shipped"), change.getKey());
        }
    }

    /**
     * The undo sends its statements one at a time, each under a lease just renewed: a node that lost the lease while one ran sends
     * no further one, since the node that took the stream may have finished the undo and shipped again.
     */
    @Test
    void anUndoStopsBetweenItsStatementsOnceTheLeaseIsLost() {
        message(db, "m1");
        Feed feed = feed();
        drain(feed);
        db.preparedQuery("update feed_streams set origin = $1").execute(Tuple.of(otherTimeline())).await();
        assertEquals(Feed.Outcome.IDLE, feed.round("history"));
        passTheWait();
        target.afterApplied(statement -> {
            if (statement.contains(" delete where tx > ")) {
                db.query("update feed_streams set holder = 'node-x', lease_until = now() + interval '1 hour'").execute().await();
            }
        });
        assertEquals(Feed.Outcome.LOST, feed.round("history"));
        assertEquals(1, target.applied().stream().filter(st -> st.contains(" delete where tx > ")).count(), "one statement, then no more");
        assertEquals(FeedStatus.State.RECOVERING, feed.status().await().getFirst().state(), "the undo is the new holder's to finish");
    }

    /**
     * What a reader is told of the gap: usable only once the backfill is done, while at most GAP_MAX rows wait, with its index
     * valid, and not while the stream recovers or is renumbered; {@code since} is when the oldest waiting row was written.
     */
    @Test
    void theGapIsUsableOnlyWhenARowsReaderCanTrustIt() {
        FeedOptions small = new FeedOptions(OPTIONS.interval(), OPTIONS.lease(), OPTIONS.timeout(), OPTIONS.lagWarn(), 3, OPTIONS.catchUp(), OPTIONS.historyMaxAge());
        db.query("insert into messages (id, step, attempt, flow, body_hash, tx) values ('old', 0, 1, 'f', '\\x00'::bytea, null)").execute().await();
        Feed feed = feed("node-a", Feed.HISTORY, small);
        assertThrows(NoSuchElementException.class, () -> feed.gap("nothing"));
        assertFalse(feed.gap("history").await().usable(), "not started");
        drain(feed);
        Gap drained = feed.gap("history").await();
        assertEquals(List.of(true, 0L, stream().getLong("shipped")), List.of(drained.usable(), drained.waiting(), drained.shipped()), drained.toString());
        assertNull(drained.since());

        db.query("update feed_streams set backfill_done = false").execute().await();
        assertFalse(feed.gap("history").await().usable(), "the backfill is not done");
        db.query("update feed_streams set backfill_done = true").execute().await();

        message(db, "m1");
        Gap two = feed.gap("history").await();
        assertEquals(List.of(true, 2L), List.of(two.usable(), two.waiting()), two.toString());
        assertEquals(one("select (extract(epoch from min(created_at)) * 1000000)::bigint from messages where id = 'm1'"),
                two.since().getEpochSecond() * 1_000_000 + two.since().getNano() / 1_000, "since: the oldest waiting row's write");
        message(db, "m2");
        Gap many = feed.gap("history").await();
        assertEquals(List.of(false, 4L), List.of(many.usable(), many.waiting()), "above GAP_MAX, counted up to one more: " + many);

        drain(feed);
        assertTrue(feed.gap("history").await().usable());
        db.query("drop index messages_tx").execute().await();
        assertFalse(feed.gap("history").await().usable(), "without its index");
        drain(feed);
        assertTrue(feed.gap("history").await().usable());
        db.preparedQuery("update feed_streams set origin = $1").execute(Tuple.of(otherTimeline())).await();
        Gap recovering = feed.gap("history").await();
        assertEquals(List.of(false, FeedStatus.State.RECOVERING), List.of(recovering.usable(), recovering.state()));
    }

    /**
     * The gap's promise under random interleavings of writers' commits, rounds that may fail after ClickHouse took the rows, and a
     * reader: the rows Postgres holds above {@code shipped} and the rows ClickHouse holds at or below it are exactly the committed
     * rows, each once.
     */
    @Test
    void theGapHoldsUnderRandomInterleavings() {
        for (long seed = 1; seed <= 4; seed++) {
            Random random = new Random(seed);
            db.query("truncate messages").execute().await();
            db.query("delete from feed_streams").execute().await();
            target = new FakeFeedTarget();
            Feed feed = feed("node-" + seed, history(5), OPTIONS);
            Pool writers = pool(3);
            List<SqlConnection> openConnections = new ArrayList<>();
            List<Transaction> open = new ArrayList<>();
            List<List<String>> openIds = new ArrayList<>();
            Set<String> committed = new HashSet<>();
            int n = 0;
            for (int step = 0; step < 120; step++) {
                int what = random.nextInt(10);
                if (what < 3 && open.size() < 3) {
                    SqlConnection c = writers.getConnection().await();
                    openConnections.add(c);
                    open.add(c.begin().await());
                    String id = "s" + seed + "-" + ++n;
                    message(c, id);
                    openIds.add(List.of(id + "/0/1", id + "/1/1"));
                } else if (what < 5 && !open.isEmpty()) {
                    int i = random.nextInt(open.size());
                    open.remove(i).commit().await();
                    openConnections.remove(i).close().await();
                    committed.addAll(openIds.remove(i));
                } else if (what < 6) {
                    String id = "s" + seed + "-" + ++n;
                    message(db, id);
                    committed.addAll(List.of(id + "/0/1", id + "/1/1"));
                } else if (what < 9) {
                    target.mode(random.nextInt(5) == 0 ? FakeFeedTarget.Mode.FAIL_AFTER_APPLIED : FakeFeedTarget.Mode.OK);
                    feed.round("history");
                } else {
                    long shipped = feed.gap("history").await().shipped();
                    List<String> postgres = db.preparedQuery("select id || '/' || step || '/' || attempt from messages where tx > $1")
                            .execute(Tuple.of(shipped)).await().stream().map(r -> r.getString(0)).toList();
                    List<String> clickhouse = target.rows("message_rows").stream().filter(r -> r.getLong("tx") <= shipped)
                            .map(r -> r.getString("id") + "/" + r.getInteger("step") + "/" + r.getInteger("attempt")).toList();
                    List<String> both = new ArrayList<>(postgres);
                    both.addAll(clickhouse);
                    assertEquals(committed, new HashSet<>(both), "seed " + seed + " step " + step);
                    assertEquals(committed.size(), both.size(), "each once: seed " + seed + " step " + step);
                }
            }
            for (Transaction t : open) t.commit().await();
            for (SqlConnection c : openConnections) c.close().await();
            target.mode(FakeFeedTarget.Mode.OK);
        }
    }

    @Test
    void theHolderBuildsTheIndexAndRebuildsAnInvalidOne() {
        message(db, "m1");
        message(db, "m2");
        db.query("insert into messages (id, step, attempt, flow, body_hash) values ('m3', 0, 1, 'f', '\\x00'::bytea)").execute().await();
        try {
            db.query("create unique index concurrently messages_tx on messages (flow)").execute().await();
            fail("a unique index over duplicates fails");
        } catch (RuntimeException leftInvalid) {
            assertEquals(1, one("select count(*) from pg_index i join pg_class c on c.oid = i.indexrelid where c.relname = 'messages_tx' and not i.indisvalid"));
        }
        drain(feed());
        assertEquals("CREATE INDEX messages_tx ON public.messages USING btree (tx) WHERE (tx IS NOT NULL)",
                db.query("select indexdef from pg_indexes where indexname = 'messages_tx'").execute().await().iterator().next().getString(0));
        assertEquals(1, one("select count(*) from pg_index i join pg_class c on c.oid = i.indexrelid where c.relname = 'messages_tx' and i.indisvalid"));
        assertEquals("CREATE INDEX messages_untxed ON public.messages USING btree (id, step, attempt) WHERE (tx IS NULL)",
                db.query("select indexdef from pg_indexes where indexname = 'messages_untxed'").execute().await().iterator().next().getString(0),
                "the backfill's walk over the rows without tx has its own index");
        assertEquals(1, one("select count(*) from pg_index i join pg_class c on c.oid = i.indexrelid where c.relname = 'messages_untxed' and i.indisvalid"));
        assertEquals(5, shippedRows().size());
    }

    /**
     * A concurrent build waits for every open transaction and says nothing meanwhile: it runs on the feed's build pool, which no
     * idle timeout closes, so a wait longer than the feed pool's idle timeout ends in a valid index and the rows ship.
     */
    @Test
    void anIndexBuildOutlastsTheFeedPoolsIdleTimeout() {
        message(db, "m1");
        Transaction open = snapshotHeld();
        Feed feed = new Feed(pool(3, Duration.ofSeconds(1)), pool(1), target, clock, timer, "node-a", List.of(Feed.HISTORY), OPTIONS);
        started.add(feed);
        feed.start();
        until(() -> one("select count(*) from pg_stat_activity where query like 'create index concurrently messages_tx %'"
                + " and now() - query_start > interval '3 seconds'") == 1, "the build has waited three times the feed pool's idle timeout");
        open.commit().await();
        until(() -> stream().getLong("shipped") > 0, "the rows ship once the build ends");
        assertEquals(List.of("m1/0/1", "m1/1/1"), shippedRows());
        assertNull(stream().getString("error"), "no round failed");
    }

    /** An index another session is building is left to it: the round ships nothing until it is valid, and drops nothing. */
    @Test
    void anIndexAnotherSessionBuildsIsLeftToIt() {
        message(db, "m1");
        Transaction open = snapshotHeld();
        Future<RowSet<Row>> other = session().query("create index concurrently messages_tx on messages (tx) where tx is not null").execute();
        String building = "select count(*) from pg_stat_progress_create_index p join pg_class c on c.oid = p.index_relid where c.relname = 'messages_tx'";
        until(() -> one(building) == 1, "the other session's build is under way");
        Feed feed = feed();
        AtomicReference<Feed.Outcome> outcome = new AtomicReference<>();
        Thread.ofVirtual().start(() -> outcome.set(feed.round("history")));
        until(() -> outcome.get() != null, "the round returns while the other build waits");
        assertEquals(Feed.Outcome.IDLE, outcome.get());
        assertEquals(List.of(), shippedRows());
        assertEquals(1, one(building), "the other build goes on");
        open.commit().await();
        other.await();
        drain(feed);
        assertEquals(List.of("m1/0/1", "m1/1/1"), shippedRows());
    }

    /** The indexes are built before ClickHouse is asked anything: with ClickHouse down, the round fails with both valid. */
    @Test
    void theIndexesAreBuiltWhileClickHouseIsDown() {
        message(db, "m1");
        target.schemaDown(true);
        Feed feed = feed();
        assertThrows(RuntimeException.class, () -> feed.round("history"));
        assertEquals(2, one("select count(*) from pg_index i join pg_class c on c.oid = i.indexrelid"
                + " where c.relname in ('messages_tx', 'messages_untxed') and i.indisvalid"));
    }

    /** Until the index on tx is valid, the status reads nothing of the messages: none waiting and no lag, not a scan of them all. */
    @Test
    void theStatusReadsNoMessagesWithoutTheIndex() {
        Feed feed = feed();
        drain(feed);
        db.query("drop index messages_tx").execute().await();
        db.query("insert into messages (id, step, attempt, flow, body_hash, created_at) values"
                + " ('m1', 0, 1, 'f', '\\x00'::bytea, now() - interval '2 minutes')").execute().await();
        FeedStatus s = feed.status().await().getFirst();
        assertEquals(0, s.waiting(), s.toString());
        assertEquals(Duration.ZERO, s.lag(), s.toString());
        assertEquals(FeedStatus.State.OK, s.state(), s.toString());
    }

    @Test
    void theSchemaIsAppliedOnceAndRecorded() throws Exception {
        message(db, "m1");
        Feed a = feed();
        drain(a);
        a.stop().await(BOUND.toSeconds(), TimeUnit.SECONDS);
        List<String> applied = target.applied();
        assertTrue(applied.stream().anyMatch(s -> s.startsWith("create table if not exists message_rows")), applied.toString());
        assertTrue(applied.stream().anyMatch(s -> s.startsWith("create materialized view if not exists message_attempts_mv")), applied.toString());
        assertTrue(applied.stream().anyMatch(s -> s.startsWith("alter table message_rows rename column if exists step_name to step_path")), applied.toString());
        assertEquals("insert into schema_version values (2, now())", applied.get(applied.size() - Feed.AGED.size() - 1));
        assertEquals(Feed.ttl(OPTIONS.historyMaxAge()), applied.subList(applied.size() - Feed.AGED.size(), applied.size()),
                "then the history's age, on every table");
        drain(feed("node-b", Feed.HISTORY, OPTIONS));
        List<String> again = new ArrayList<>(applied);
        again.addAll(Feed.ttl(OPTIONS.historyMaxAge()));
        assertEquals(again, target.applied(), "a second node finds the version recorded and sets the age again");
    }
}
