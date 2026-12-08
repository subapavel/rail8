package dev.rail8.runtime.store;

import dev.rail8.testkit.FakeClock;
import dev.rail8.testkit.FakeTimer;
import dev.rail8.testkit.PostgresImage;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.pgclient.PgConnection;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.Transaction;
import io.vertx.sqlclient.Tuple;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * P2-07 (D-088, F-20): the retention job against a real Postgres. A run fixes its cutoff — the injected clock minus the max age
 * — and deletes, in keyset batches of one transaction each that first try the advisory lock: whole messages whose every row is
 * older than the cutoff and that no work row (held or not) and no DLQ row names, with their key rows; then bodies older than
 * the cutoff that no messages row, work row or DLQ {@code body_key} names. DLQ rows never age out. Every case runs on a database of its own; the fake clock stands 400
 * days ahead of real time, so a cutoff taken from the server's {@code now()} would keep every row a case calls old, and every
 * {@code created_at} is seeded explicitly. The rows a case expects are the rows it seeded minus the ones it names as gone.
 *
 * <p>Shapes these cases read: {@code Run.outcome()} by its name (DONE, SKIPPED, FAILED); {@code Run.messages/keys/bodies}
 * count deleted rows of their tables, {@code bodyBytes} the deleted bodies' bytes, {@code kept} the messages rows
 * older than the cutoff a run kept, {@code batches} every batch (transaction) of the run, the last, short one of each phase
 * included; {@code Totals} sums the runs' counts and counts the runs ({@code runs}) and the skipped and failed ones.
 */
class RetentionIT {

    static final PostgreSQLContainer pg = new PostgreSQLContainer(PostgresImage.name());
    static final AtomicInteger cases = new AtomicInteger();
    static final Duration MAX_AGE = Duration.ofDays(7);
    static final Duration INTERVAL = Duration.ofHours(1);
    static final Duration BOUND = Duration.ofSeconds(20);
    static final Duration DAY = Duration.ofDays(1);
    static final Duration MICRO = Duration.ofNanos(1000);
    /** The body hash every seeded messages row carries (V11 dropped payloads and the foreign key to it: no row to seed, P2-07c). */
    static final Buffer HASH = Buffer.buffer(new byte[8]);
    static Vertx vertx;
    static Pool observer;   // on the container's own database: never a session of the case database

    String database;
    Pool pool;   // the retention job's
    Pool db;     // the fixture's: seeds and reads
    FakeClock clock;
    FakeTimer timer;
    Instant cutoff;   // the clock at the case's start minus MAX_AGE
    final List<String> seeded = new ArrayList<>();
    final List<Retention> jobs = new ArrayList<>();
    final List<Pool> pools = new ArrayList<>();
    final List<PgConnection> sessions = new ArrayList<>();
    final Logs logs = new Logs();

    @BeforeAll
    static void start() {
        pg.start();
        vertx = Vertx.vertx();
        observer = PgBuilder.pool().connectingTo(options(pg.getDatabaseName())).with(new PoolOptions().setMaxSize(2)).using(vertx).build();
    }

    @AfterAll
    static void stop() {
        observer.close().await();
        vertx.close().await();
        pg.stop();
    }

    static PgConnectOptions options(String database) {
        return new PgConnectOptions().setHost(pg.getHost()).setPort(pg.getMappedPort(5432)).setDatabase(database)
                .setUser(pg.getUsername()).setPassword(pg.getPassword());
    }

    @BeforeEach
    void createTheCaseDatabase() {
        database = PgIntakeIT.caseDatabase(pg, "retention_" + cases.incrementAndGet());
        pool = newPool();
        db = newPool();
        // ahead of real time, on a whole second: the cutoff, and a microsecond either side of it, are exact timestamptz values
        clock = FakeClock.at(Instant.now().plus(Duration.ofDays(400)).truncatedTo(ChronoUnit.SECONDS));
        timer = new FakeTimer(clock);
        cutoff = clock.instant().minus(MAX_AGE);
        logs.attach();
    }

    @AfterEach
    void closeEverything() throws Exception {
        List<Throwable> failures = new ArrayList<>();
        for (PgConnection s : sessions) attempt(failures, () -> s.close().await(BOUND.toSeconds(), TimeUnit.SECONDS));   // a held lock goes with its session
        for (Retention r : jobs) attempt(failures, () -> r.close().await(BOUND.toSeconds(), TimeUnit.SECONDS));
        for (Pool p : pools) attempt(failures, () -> p.close().await(BOUND.toSeconds(), TimeUnit.SECONDS));
        logs.detach();
        if (!failures.isEmpty()) {
            Exception e = new Exception("closing the case failed: " + failures);
            failures.forEach(e::addSuppressed);
            throw e;
        }
    }

    interface Step {
        void run() throws Exception;
    }

    static void attempt(List<Throwable> failures, Step step) {
        try {
            step.run();
        } catch (Throwable t) {
            failures.add(t);
        }
    }

    Pool newPool() {
        Pool p = PgIntakeIT.pool(vertx, pg, database, 4);
        pools.add(p);
        return p;
    }

    /** A retention job over the case's pool, clock and timer: max age P7D, interval PT1H, {@code batch} rows per batch. */
    Retention job(int batch) {
        return job(pool, batch);
    }

    Retention job(Pool on, int batch) {
        Retention r = new Retention(on, clock, timer, new Retention.Config(MAX_AGE, INTERVAL, batch));
        jobs.add(r);
        return r;
    }

    /** One run of {@code r}, awaited at most {@link #BOUND}: a run that does not end fails the case. */
    static Retention.Run run(Retention r) {
        return await(r.runOnce(), "the run");
    }

    static <T> T await(Future<T> f, String what) {
        try {
            return f.await(BOUND.toSeconds(), TimeUnit.SECONDS);
        } catch (TimeoutException stillRunning) {
            return fail(what + " did not end within " + BOUND);
        }
    }

    /**
     * {@code r.start()} on a virtual thread of its own, bounded: start begins the first run and returns — it never runs a batch
     * on its caller's thread (a start that did would wait here on a case's locked table).
     */
    static void start(Retention r) {
        java.util.concurrent.CompletableFuture<Void> started = new java.util.concurrent.CompletableFuture<>();
        Thread caller = Thread.ofVirtual().name("retention-it-start").start(() -> {
            try {
                r.start();
                started.complete(null);
            } catch (Throwable t) {
                started.completeExceptionally(t);
            }
        });
        try {
            started.get(BOUND.toSeconds(), TimeUnit.SECONDS);
        } catch (TimeoutException stillInStart) {
            fail("start() did not return within " + BOUND + ": it waits in " + Arrays.toString(caller.getStackTrace()));
        } catch (java.util.concurrent.ExecutionException e) {
            fail("start() threw", e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fail("interrupted while start() ran", e);
        }
    }

    static String outcome(Retention.Run r) {
        return r.outcome().name();
    }

    // --- seeding: every row is recorded in `seeded` under its label

    static OffsetDateTime at(Instant i) {
        return OffsetDateTime.ofInstant(i, ZoneOffset.UTC);
    }

    /** A messages row of {@code id} at {@code step} created {@code at}, carrying {@code keys} ({@code name=value}), and its key rows. */
    void message(String id, int step, Instant created, String... keys) {
        JsonObject k = new JsonObject();
        for (String kv : keys) {
            String[] p = kv.split("=", 2);
            k.put(p[0], p[1]);
        }
        db.preparedQuery("insert into messages(id, step, flow, keys, body_hash, body_key, created_at) values ($1, $2, 'shop/orders', $3, $4, $5, $6)")
                .execute(Tuple.of(id, step, k, HASH, id + "/" + step + "/body", at(created))).await();
        seeded.add("messages " + id + "@" + step);
        for (String kv : keys) {
            String[] p = kv.split("=", 2);
            RowSet<Row> added = db.preparedQuery("insert into message_keys(name, value, message_id, step) values ($1, $2, $3, $4) on conflict do nothing")
                    .execute(Tuple.of(p[0], p[1], id, step)).await();
            if (added.rowCount() == 1) seeded.add("key " + id + " " + kv);   // one row per (name, value, message), as the store writes them (V5)
        }
    }

    /** A bodies row {@code id/step/part} of {@code size} bytes created {@code at}. */
    void body(String id, int step, String part, Instant created, int size) {
        byte[] bytes = new byte[size];
        for (int i = 0; i < size; i++) bytes[i] = (byte) (i * 31 + id.hashCode());
        db.preparedQuery("insert into bodies(message_id, step, part, bytes, created_at) values ($1, $2, $3, $4, $5)")
                .execute(Tuple.of(id, step, part, Buffer.buffer(bytes), at(created))).await();
        seeded.add("body " + id + "/" + step + "/" + part);
    }

    void body(String id, int step, Instant created) {
        body(id, step, "body", created, 10);
    }

    /** A kept ref ({@code body_refs}, V12) of {@code id/step/body} on node-a created {@code at}: what a persist commits (CORE-4c2). */
    void bodyRef(String id, int step, Instant created) {
        db.preparedQuery("insert into body_refs(message_id, step, part, node, segment, position, length, created_at) values ($1, $2, 'body', 'node-a', 1, 64, 400, $3)")
                .execute(Tuple.of(id, step, at(created))).await();
        seeded.add("ref " + id + "/" + step + "/body");
    }

    /** An open work item of {@code id}; a held one has {@code held_at} set (D-055). */
    void work(String id, boolean held) {
        db.preparedQuery("insert into work(id, flow, step, held_at) values ($1, 'shop/orders', 0, $2)")
                .execute(Tuple.tuple().addValue(id).addValue(held ? at(clock.instant()) : null)).await();
        seeded.add("work " + id);
    }

    /** The phrase of attempt 1 of message {@code id}'s row at {@code step}. */
    void phrase(String id, int step) {
        db.preparedQuery("insert into message_phrases(id, step, attempt, phrase) values ($1, $2, 1, $3)")
                .execute(Tuple.of(id, step, new JsonObject().put("namespace", "platform").put("code", "x"))).await();
        seeded.add("phrase " + id + "@" + step + "#1");
    }

    /** An open DLQ row {@code id} naming {@code bodyKey} (null: none), parked {@code at}. */
    void dlq(String id, String bodyKey, Instant parked) {
        db.preparedQuery("insert into dlq(id, flow, stage, step, error, body_key, parked_at) values ($1, 'shop/orders', 'map', 1, 'boom', $2, $3)")
                .execute(Tuple.tuple().addValue(id).addValue(bodyKey).addValue(at(parked))).await();
        seeded.add("dlq " + id);
    }

    // --- reading

    /** Every row of the six tables, labelled as {@code seeded} labels them, sorted. */
    List<String> left() {
        List<String> rows = new ArrayList<>();
        for (Row r : db.query("select id, step from messages").execute().await()) rows.add("messages " + r.getString(0) + "@" + r.getInteger(1));
        for (Row r : db.query("select message_id, name, value from message_keys").execute().await()) {
            rows.add("key " + r.getString(0) + " " + r.getString(1) + "=" + r.getString(2));
        }
        for (Row r : db.query("select message_id, step, part from bodies").execute().await()) {
            rows.add("body " + r.getString(0) + "/" + r.getInteger(1) + "/" + r.getString(2));
        }
        for (Row r : db.query("select message_id, step, part from body_refs").execute().await()) {
            rows.add("ref " + r.getString(0) + "/" + r.getInteger(1) + "/" + r.getString(2));
        }
        for (Row r : db.query("select id from dlq").execute().await()) rows.add("dlq " + r.getString(0));
        for (Row r : db.query("select id from work").execute().await()) rows.add("work " + r.getString(0));
        for (Row r : db.query("select id, step, attempt from message_phrases").execute().await()) {
            rows.add("phrase " + r.getString(0) + "@" + r.getInteger(1) + "#" + r.getInteger(2));
        }
        rows.sort(null);
        return rows;
    }

    /** The seeded rows of message {@code id}: its messages, key and bodies rows (not its work or DLQ rows). */
    List<String> rowsOf(String id) {
        List<String> of = seeded.stream().filter(l -> l.startsWith("messages " + id + "@") || l.startsWith("key " + id + " ")
                || l.startsWith("body " + id + "/") || l.startsWith("phrase " + id + "@")).toList();
        assertFalse(of.isEmpty(), "fixture: rows seeded for " + id);
        return of;
    }

    /** The seeded rows minus {@code gone} (each must have been seeded), sorted. */
    List<String> seededWithout(List<String> gone) {
        for (String g : gone) assertTrue(seeded.contains(g), "fixture: '" + g + "' was seeded: " + seeded);
        List<String> rows = new ArrayList<>(seeded);
        rows.removeAll(gone);
        rows.sort(null);
        return rows;
    }

    List<String> seededWithout(String... gone) {
        return seededWithout(Arrays.asList(gone));
    }

    static List<String> concat(List<String>... lists) {
        List<String> all = new ArrayList<>();
        for (List<String> l : lists) all.addAll(l);
        return all;
    }

    /** Backends of the case database waiting on a lock of {@code kind} ({@code relation}, {@code advisory}). */
    long waiting(String kind) {
        return observer.preparedQuery("select count(*) from pg_stat_activity where datname = $1 and wait_event_type = 'Lock' and wait_event = $2")
                .execute(Tuple.of(database, kind)).await().iterator().next().getLong(0);
    }

    /** A session of its own holding {@code table} in access exclusive mode until {@link Held#release}: every statement on it waits. */
    Held lock(String table) {
        PgConnection s = PgConnection.connect(vertx, options(database)).await();
        sessions.add(s);
        Transaction tx = s.begin().await();
        s.query("lock table " + table + " in access exclusive mode").execute().await();
        return new Held(tx);
    }

    record Held(Transaction tx) {
        void release() { tx.rollback().await(); }
    }

    /** Spins (yielding, never sleeping) until {@code condition} holds; fails after 20 s naming what never happened. */
    static void until(BooleanSupplier condition, String what) {
        long deadline = System.nanoTime() + BOUND.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) fail("not within " + BOUND + ": " + what);
            Thread.onSpinWait();
            Thread.yield();
        }
    }

    /** The records the store package logs, with the thread that logged each ({@code publish} runs on it). */
    static final class Logs extends Handler {
        record Line(Level level, String text, String thread, boolean virtual, Throwable thrown) {
            /** The text and the thrown cause chain. */
            String all() {
                StringBuilder b = new StringBuilder(text);
                for (Throwable t = thrown; t != null; t = t.getCause()) b.append(" | ").append(t);
                return b.toString();
            }
        }

        final List<Line> lines = new CopyOnWriteArrayList<>();
        final Logger store = Logger.getLogger("dev.rail8.runtime.store");   // System.Logger delegates to java.util.logging
        final SimpleFormatter formatter = new SimpleFormatter();

        void attach() {
            setLevel(Level.ALL);
            store.addHandler(this);
        }

        void detach() { store.removeHandler(this); }

        @Override
        public void publish(LogRecord r) {
            if (r.getLoggerName() == null || !r.getLoggerName().startsWith("dev.rail8.runtime.store")) return;
            Thread t = Thread.currentThread();
            lines.add(new Line(r.getLevel(), formatter.formatMessage(r), t.getName(), t.isVirtual(), r.getThrown()));
        }

        List<Line> at(Level level) {
            return lines.stream().filter(l -> l.level().equals(level)).toList();
        }

        @Override public void flush() {}

        @Override public void close() {}
    }

    /** Whether {@code text} has the number {@code n} on its own, grouped (1,000) or not. */
    static boolean saysNumber(String text, long n) {
        String ungrouped = text.replaceAll("(?<=\\d)[,'\u00a0\u202f](?=\\d{3})", "");
        return Pattern.compile("(?<![\\d.])" + n + "(?![\\d.])").matcher(ungrouped).find();
    }

    // --- the cases

    /** Every {@code table.column} of type bytea in the case database holding {@code value} in some row, sorted. */
    List<String> holding(Buffer value) {
        List<String> found = new ArrayList<>();
        for (Row c : db.query("select table_name, column_name from information_schema.columns where table_schema = 'public' and data_type = 'bytea' "
                + "order by table_name, column_name").execute().await()) {
            String table = c.getString(0), column = c.getString(1);
            long n = db.preparedQuery("select count(*) from " + table + " where " + column + " = $1").execute(Tuple.of(value)).await().iterator().next().getLong(0);
            if (n > 0) found.add(table + "." + column);
        }
        return found;
    }

    /**
     * P2-07c (D-097, F-23): a message the store wrote — through its own snapshot write, at the server's now, aged under the case's
     * clock — is deleted by a run, and nothing of its body hash is left in any table: the hash went with its messages row.
     */
    @Test
    void aRunLeavesNothingOfAnAgedMessagesHash() {
        long value = 0x0123456789abcdefL;
        Buffer aged = Buffer.buffer(java.nio.ByteBuffer.allocate(Long.BYTES).putLong(value).array());
        try (PgMessageStore store = new PgMessageStore(db, new dev.rail8.runtime.time.VertxTimer(vertx),
                new dev.rail8.core.batch.BatchingWriter.Options(1, Duration.ZERO, 1, 10))) {
            await(store.record(new dev.rail8.core.record.Snapshot("m-aged", "shop/orders", 0, "ingress", dev.rail8.core.record.Snapshot.Outcome.OK,
                    java.util.Optional.empty(), clock.instant().minus(MAX_AGE).minus(DAY), 0, 0, dev.rail8.api.Headers.empty(), dev.rail8.api.Props.empty(),
                    dev.rail8.api.Keys.empty(), new dev.rail8.api.Hash("sha256-64", value), 10, java.util.Optional.empty(), java.util.Map.of())), "the snapshot write");
        }
        assertTrue(holding(aged).contains("messages.body_hash"), "fixture: the store wrote the hash into messages: " + holding(aged));
        Retention.Run run = run(job(1000));

        assertEquals(List.of("DONE", "1"), List.of(outcome(run), Long.toString(run.messages())), "the run deleted the aged message: " + run);
        assertEquals(List.of(), holding(aged), "nothing of the aged message's hash is left in any table");
    }

    @Test
    void oneRunDeletesEveryRowOlderThanTheRetention() {
        for (int step = 0; step < 3; step++) {
            Instant created = cutoff.minus(DAY.multipliedBy(3 - step));
            message("m-old", step, created, "invoiceId=4711", "orderNo=o-9");
            body("m-old", step, "body", created, 100 * (step + 1));
        }
        body("m-old", 2, "attachment", cutoff.minus(DAY), 400);
        message("m-new", 0, cutoff.plus(DAY), "invoiceId=4711");   // the same key value, another message
        body("m-new", 0, cutoff.plus(DAY));
        Retention r = job(1000);

        Retention.Run run = run(r);

        assertEquals(rowsOf("m-new").stream().sorted().toList(), left(), "only the newer message is left, with its key and body");
        assertEquals("DONE", outcome(run));
        assertEquals(cutoff, run.cutoff(), "the injected clock minus the max age");
        assertEquals(List.of(3L, 2L, 4L, 1000L, 0L), List.of(run.messages(), run.keys(), run.bodies(), run.bodyBytes(), run.kept()),
                "messages, keys, bodies, bodyBytes, kept");
        assertEquals(10, run.batches(), "one batch per phase, ten phases: each scans fewer rows than the batch");
        Retention.Totals t = r.totals();
        assertEquals(List.of(1L, 0L, 0L, 3L, 2L, 4L, 1000L), List.of((long) t.runs(), (long) t.skipped(), (long) t.failed(), (long) t.messages(),
                (long) t.keys(), (long) t.bodies(), (long) t.bodyBytes()),
                "runs, skipped, failed, messages, keys, bodies, bodyBytes");
        List<Logs.Line> info = logs.at(Level.INFO);
        assertEquals(1, info.size(), "one INFO line per run: " + logs.lines);
        Logs.Line line = info.get(0);
        assertTrue(line.virtual() && line.thread().equals("rail8-retention"),
                "the run ran on a virtual thread named rail8-retention, not the caller's: " + line.thread() + ", virtual " + line.virtual());
        for (long n : new long[] {3, 2, 4, 1000}) assertTrue(saysNumber(line.text(), n), "the line has the count " + n + ": " + line.text());
        assertEquals(List.of(), logs.at(Level.WARNING), "nothing failed");
    }

    /**
     * Rows retention deletes that the feed has not shipped, those with {@code tx} above a stream's {@code shipped}, are added to that
     * stream's {@code dropped}; rows at or below it, and the other streams, are left as they are.
     */
    @Test
    void theFeedsUnshippedRowsItDeletesAreCountedAsDropped() {
        for (int step = 0; step < 3; step++) message("m-old", step, cutoff.minus(DAY));
        message("m-new", 0, cutoff.plus(DAY));
        long first = db.query("select min(tx) from messages").execute().await().iterator().next().getLong(0);
        db.preparedQuery("insert into feed_streams (stream, epoch, shipped, dropped) values ('history', 'e', $1, 5), ('keys', 'e', 0, 0)")
                .execute(Tuple.of(first)).await();

        run(job(1000));

        Row history = db.query("select dropped, shipped from feed_streams where stream = 'history'").execute().await().iterator().next();
        assertEquals(List.of(7L, first), List.of(history.getLong("dropped"), history.getLong("shipped")),
                "the two rows above shipped are added to the five, and shipped stays");
        assertEquals(0L, db.query("select dropped from feed_streams where stream = 'keys'").execute().await().iterator().next().getLong(0),
                "another stream's count is its own");
        db.query("update feed_streams set shipped = 0, rebuilt = 9223372036854775807 where stream = 'history'").execute().await();
        message("m-old2", 0, cutoff.minus(DAY));
        run(job(1000));
        assertEquals(7L, db.query("select dropped from feed_streams where stream = 'history'").execute().await().iterator().next().getLong(0),
                "a row that had shipped before a rebuild is not dropped while the rebuild ships everything again");
    }

    @Test
    void newerRowsStay() {
        message("m-new", 0, cutoff.plusSeconds(1), "invoiceId=1");
        message("m-new", 1, cutoff.plus(DAY), "invoiceId=1");
        body("m-new", 0, cutoff.plusSeconds(1));
        body("m-new", 1, cutoff.plus(DAY));
        body("o-new", 0, cutoff.plus(MICRO));        // an orphan body, a microsecond younger than the cutoff
        message("m-old", 0, cutoff.minus(DAY), "invoiceId=2");   // the witness: the run deletes what is older
        body("m-old", 0, cutoff.minus(DAY));

        Retention.Run run = run(job(1000));

        assertEquals(seededWithout(rowsOf("m-old")), left(), "every row younger than the cutoff stays");
        assertEquals(List.of(1L, 1L, 1L), List.of(run.messages(), run.keys(), run.bodies()), "the witness's rows only");
    }

    @Test
    void aRowExactlyAtTheCutoffStays() {
        message("m-at", 0, cutoff);
        message("m-before", 0, cutoff.minus(MICRO));
        body("o-at", 0, cutoff);
        body("o-before", 0, cutoff.minus(MICRO));

        Retention.Run run = run(job(1000));

        assertEquals(seededWithout("messages m-before@0", "body o-before/0/body"), left(),
                "older than the cutoff goes, a row at it stays: for messages and bodies");
        assertEquals(cutoff, run.cutoff());
        assertEquals(List.of(1L, 1L), List.of(run.messages(), run.bodies()));
        assertEquals(0L, run.kept(), "m-at is not older than the cutoff: the scan never reads it, so it is not a kept row either");
    }

    @Test
    void aMessageStraddlingTheCutoffStaysWhole() {
        message("s-at", 0, cutoff.minus(DAY), "invoiceId=1");
        message("s-at", 1, cutoff, "invoiceId=1");                 // its last step exactly at the cutoff: not older
        body("s-at", 0, cutoff.minus(DAY));
        body("s-at", 1, cutoff);
        message("s-after", 0, cutoff.minus(DAY), "invoiceId=2");
        message("s-after", 1, cutoff.plus(Duration.ofHours(1)), "invoiceId=2");
        body("s-after", 0, cutoff.minus(DAY));
        message("gone", 0, cutoff.minus(DAY), "invoiceId=3");     // the witness: every row older, a microsecond for the last
        message("gone", 1, cutoff.minus(MICRO), "invoiceId=3");
        body("gone", 0, cutoff.minus(DAY));

        Retention.Run run = run(job(1000));

        assertEquals(seededWithout(rowsOf("gone")), left(), "a message with a row at or after the cutoff keeps every row, its key and bodies");
        assertEquals(2L, run.messages(), "the witness's two rows");
    }

    @Test
    void anOpenWorkItemKeepsItsMessageAndBodies() {
        message("w-open", 0, cutoff.minus(DAY.multipliedBy(2)), "invoiceId=1");
        message("w-open", 1, cutoff.minus(DAY), "invoiceId=1");
        body("w-open", 0, cutoff.minus(DAY.multipliedBy(2)));
        body("w-open", 1, cutoff.minus(DAY));
        work("w-open", false);
        message("w-held", 0, cutoff.minus(DAY), "invoiceId=2");   // held for a human (D-055): still open
        body("w-held", 0, cutoff.minus(DAY));
        work("w-held", true);
        body("w-body-only", 0, cutoff.minus(DAY));                 // a work item whose ingress row is not there: its body stays
        work("w-body-only", false);
        message("done", 0, cutoff.minus(DAY), "invoiceId=3");      // the witness: no work item
        body("done", 0, cutoff.minus(DAY));

        Retention.Run run = run(job(1000));

        assertEquals(seededWithout(rowsOf("done")), left(), "a work item, held or not, keeps its message, keys and bodies");
        assertEquals(List.of(1L, 1L), List.of(run.messages(), run.bodies()));
    }

    @Test
    void aFailuresPhraseGoesWithItsMessageAndStaysWhileItsMessageIsInWorkOrTheDlq() {
        message("gone", 0, cutoff.minus(DAY), "invoiceId=1");
        message("gone", 1, cutoff.minus(DAY));
        phrase("gone", 1);
        message("working", 0, cutoff.minus(DAY));
        phrase("working", 0);
        work("working", false);
        message("parked", 0, cutoff.minus(DAY));
        phrase("parked", 0);
        dlq("parked", null, cutoff.minus(DAY));

        Retention.Run run = run(job(1000));

        assertEquals(seededWithout(rowsOf("gone")), left(), "the aged message goes with its phrase; work and a DLQ row keep theirs");
        assertEquals(2L, run.messages(), "both rows of the aged message");
    }

    /** A step labels document of {@code flow} under {@code commit}, retired {@code at} (null: live). */
    void labels(String flow, String commit, Instant retired) {
        db.preparedQuery("insert into step_labels(flow, commit, labels, written_at, retired_at) values ($1, $2, '{}', $3, $4)")
                .execute(Tuple.tuple().addValue(flow).addValue(commit).addValue(at(cutoff.minus(DAY.multipliedBy(30))))
                        .addValue(retired == null ? null : at(retired))).await();
    }

    /** The arrival row of message {@code id} of {@code shop/orders}, recorded now under {@code commit}. */
    void ranUnder(String id, String commit) {
        db.preparedQuery("insert into messages(id, step, flow, body_hash, versions, created_at) values ($1, 0, 'shop/orders', $2, $3, $4)")
                .execute(Tuple.of(id, HASH, new JsonObject().put("commit", commit), at(clock.instant()))).await();
    }

    /** The step labels documents left, as {@code <flow> <commit>}, sorted. */
    List<String> labelsLeft() {
        List<String> left = new ArrayList<>();
        db.query("select flow || ' ' || commit from step_labels order by 1").execute().await().forEach(r -> left.add(r.getString(0)));
        return left;
    }

    /**
     * A step labels document retired before the cutoff goes, unless a message of its flow in the DLQ or in work was recorded
     * under its commit, as the message's arrival row names it; a live one and one retired since the cutoff stay.
     */
    @Test
    void aRetiredStepLabelsDocumentGoesUnlessAParkedOrQueuedMessageRanItsCommit() {
        labels("shop/orders", "c-parked", cutoff.minus(DAY));
        labels("shop/orders", "c-queued", cutoff.minus(DAY));
        labels("shop/orders", "c-old", cutoff.minus(DAY));
        labels("shop/orders", "c-recent", cutoff.plus(DAY));
        labels("shop/orders", "c-live", null);
        labels("shop/audit", "c-parked", cutoff.minus(DAY));   // another flow under the parked message's commit
        ranUnder("p-1", "c-parked");
        dlq("p-1", null, clock.instant());
        ranUnder("w-1", "c-queued");
        work("w-1", false);

        Retention.Run run = run(job(1000));

        assertEquals(List.of("shop/orders c-live", "shop/orders c-parked", "shop/orders c-queued", "shop/orders c-recent"), labelsLeft());
        assertEquals(2, run.stepLabels());
    }

    @Test
    void anOpenDlqRowKeepsItsMessage() {
        message("p-1", 0, cutoff.minus(DAY.multipliedBy(2)), "invoiceId=1");
        message("p-1", 1, cutoff.minus(DAY), "invoiceId=1");
        body("p-1", 0, cutoff.minus(DAY.multipliedBy(2)));
        body("p-1", 1, cutoff.minus(DAY));
        dlq("p-1", "p-1/1/body", cutoff.minus(DAY.multipliedBy(30)));   // parked long ago: a DLQ row never ages out
        message("p-2", 0, cutoff.minus(DAY), "invoiceId=2");
        body("p-2", 0, cutoff.minus(DAY));
        dlq("p-2", null, clock.instant());                              // a DLQ row naming no body: its id alone keeps the message
        dlq("lost", "lost/0/body", cutoff.minus(DAY.multipliedBy(60)));  // no message, no body left: the row stays all the same
        message("done", 0, cutoff.minus(DAY), "invoiceId=3");          // the witness: no DLQ row
        body("done", 0, cutoff.minus(DAY));

        Retention.Run run = run(job(1000));

        assertEquals(seededWithout(rowsOf("done")), left(), "a DLQ row keeps its message whole; every DLQ row stays");
        assertEquals(List.of(1L, 1L), List.of(run.messages(), run.bodies()));
    }

    @Test
    void aDlqRowKeepsTheBodyItNamesUnderAnotherMessage() {
        message("orig", 0, cutoff.minus(DAY.multipliedBy(2)), "invoiceId=1");
        message("orig", 1, cutoff.minus(DAY), "invoiceId=1");
        body("orig", 0, cutoff.minus(DAY.multipliedBy(2)));
        body("orig", 1, cutoff.minus(DAY));
        dlq("retry", "orig/0/body", cutoff.minus(DAY));   // a row parked with another message's step-0 body (Parking keeps the body's key as given)

        Retention.Run run = run(job(1000));

        assertEquals(seededWithout("messages orig@0", "messages orig@1", "key orig invoiceId=1", "body orig/1/body"), left(),
                "the original goes — no work item, no DLQ row has its id — but the body the DLQ row names stays");
        assertEquals(List.of(2L, 1L, 1L), List.of(run.messages(), run.keys(), run.bodies()));
    }

    @Test
    void anOrphanBodyOlderThanTheRetentionGoes() {
        body("orphan", 0, "body", cutoff.minus(DAY), 10);
        body("orphan", 0, "invoice.pdf", cutoff.minus(DAY), 20);   // an attachment part: a body row like any other
        body("young", 0, cutoff.plus(DAY));                        // an orphan younger than the cutoff
        message("live", 0, cutoff.plus(Duration.ofHours(1)));
        body("live", 0, cutoff.minus(Duration.ofHours(1)));        // older than the cutoff, its message is not: stays

        Retention.Run run = run(job(1000));

        assertEquals(seededWithout("body orphan/0/body", "body orphan/0/invoice.pdf"), left(),
                "a body no message, work item or DLQ row names goes once it is older than the cutoff");
        assertEquals(List.of(2L, 30L, 0L), List.of(run.bodies(), run.bodyBytes(), run.messages()));
    }

    @Test
    void batchesAreBoundedAndTheRunFinishes() {
        noteDeletes("messages", "bodies");
        for (int i = 1; i <= 4; i++) {
            Instant created = cutoff.minus(DAY.multipliedBy(5 - i));
            message("m-" + i, 0, created, "invoiceId=" + i);
            body("o-" + i, 0, created);          // orphan bodies
        }

        Retention.Run run = run(job(2));

        assertEquals(List.of(), left(), "all four messages with their keys and all four bodies are gone");
        assertEquals("DONE", outcome(run));
        assertEquals(List.of(4L, 4L, 4L), List.of(run.messages(), run.keys(), run.bodies()), "messages, keys, bodies");
        List<String> perTransaction = new ArrayList<>();
        for (Row r : db.query("select tbl, count(*) from deleted_in group by tbl, tx order by min(tx)").execute().await()) {
            perTransaction.add(r.getString(0) + " " + r.getLong(1));
        }
        assertEquals(List.of("messages 2", "messages 2", "bodies 2", "bodies 2"), perTransaction,
                "two rows per transaction, one table per transaction, phase after phase: the batch bounds every delete");
        long unlocked = db.query("select count(*) from deleted_in where not advisory").execute().await().iterator().next().getLong(0);
        assertEquals(0L, unlocked, "every deleting transaction held the advisory lock while it deleted");
        assertEquals(14, run.batches(), "3 batches per phase of messages and bodies: 2 rows, 2 rows, then 0 rows (fewer than the batch ends "
                + "the phase); one empty batch for each of the audit, the sessions, the tokens, the devices, the login limit, the "
                + "configuration history and the removed configuration objects, and one for the step labels");
    }

    /**
     * The audit table {@code deleted_in}: every row deleted from {@code tables} notes its table, its message's id ({@code id} or
     * {@code message_id}), its transaction, and whether that transaction held an advisory lock.
     */
    void noteDeletes(String... tables) {
        db.query("create table deleted_in (tbl text not null, id text, tx bigint not null, advisory boolean not null)").execute().await();
        db.query("create function note_delete() returns trigger language plpgsql as $$ begin insert into deleted_in values (TG_TABLE_NAME, "
                + "coalesce(to_jsonb(old)->>'id', to_jsonb(old)->>'message_id'), txid_current(), "
                + "exists (select 1 from pg_locks where locktype = 'advisory' and pid = pg_backend_pid() and granted)); return old; end $$").execute().await();
        for (String table : tables) {
            db.query("create trigger note_delete after delete on " + table + " for each row execute function note_delete()").execute().await();
        }
    }

    /** A message goes whole in one batch's transaction, also when its rows and another message's interleave in the scan (review r1). */
    @Test
    void aMessageGoesWholeInOneBatchTransaction() {
        noteDeletes("messages", "message_keys");
        message("a", 0, cutoff.minus(DAY.multipliedBy(4)), "invoiceId=a");   // by created_at: a@0 < b@0 < a@1 < b@1
        message("b", 0, cutoff.minus(DAY.multipliedBy(3)), "invoiceId=b");
        message("a", 1, cutoff.minus(DAY.multipliedBy(2)), "invoiceId=a");
        message("b", 1, cutoff.minus(DAY), "invoiceId=b");

        Retention.Run run = run(job(2));   // the first batch scans a@0 and b@0: a@1 and b@1 lie beyond it

        assertEquals(List.of(), left(), "both messages are gone, with their key rows");
        List<String> perMessage = new ArrayList<>();
        for (Row r : db.query("select id, count(*), count(distinct tx) from deleted_in group by id order by id").execute().await()) {
            perMessage.add(r.getString(0) + ": " + r.getLong(1) + " rows in " + r.getLong(2) + " transaction(s)");
        }
        assertEquals(List.of("a: 3 rows in 1 transaction(s)", "b: 3 rows in 1 transaction(s)"), perMessage,
                "each message's two messages rows and its key row are deleted in one transaction, never split across batches");
        assertEquals("DONE", outcome(run));
        assertEquals(List.of(4L, 2L, 0L), List.of(run.messages(), run.keys(), run.kept()), "messages, keys, kept");
        assertEquals(11, run.batches(), "messages: the batch that scanned a@0 and b@0 took both messages whole, then one empty batch; "
                + "one for bodies, one for each of the audit, the sessions, the tokens, the devices, the login limit, the configuration "
                + "history and the removed configuration objects, and one for the step labels");
    }

    @Test
    void keptRowsAtTheHeadDoNotStallTheRun() {
        for (int i = 1; i <= 3; i++) {   // the three oldest rows are kept: more than a batch at the head of the scan
            message("k-" + i, 0, cutoff.minus(DAY.multipliedBy(11 - i)));
            work("k-" + i, false);
        }
        message("d-1", 0, cutoff.minus(DAY.multipliedBy(2)));
        message("d-2", 0, cutoff.minus(DAY));

        Retention.Run run = run(job(2));   // bounded: a cursor that does not pass the kept rows scans them again and again

        assertEquals(seededWithout("messages d-1@0", "messages d-2@0"), left(), "the rows behind the kept head go");
        assertEquals("DONE", outcome(run));
        assertEquals(List.of(2L, 3L), List.of(run.messages(), run.kept()), "messages, kept");
        assertEquals(12, run.batches(), "messages in 3 batches (2 kept; 1 kept and 1 deleted; 1 deleted), then one for bodies, then one "
                + "for each of the audit, the sessions, the tokens, the devices, the login limit, the configuration history and the "
                + "removed configuration objects, and one for the step labels");
    }

    /** The bodies phase passes kept rows the same way: its cursor moves past the head it keeps. */
    @Test
    void keptBodiesAtTheHeadDoNotStallTheRun() {
        for (int i = 1; i <= 3; i++) {   // young messages whose body is old: kept, at the head of the scan
            message("k-" + i, 0, cutoff.plus(DAY));
            body("k-" + i, 0, cutoff.minus(DAY.multipliedBy(11 - i)));
        }
        body("o-1", 0, cutoff.minus(DAY.multipliedBy(2)));
        body("o-2", 0, cutoff.minus(DAY));

        Retention.Run run = run(job(2));   // bounded, as above

        assertEquals(seededWithout("body o-1/0/body", "body o-2/0/body"), left(), "the rows behind the kept head go");
        assertEquals("DONE", outcome(run));
        assertEquals(List.of(0L, 2L), List.of(run.messages(), run.bodies()), "messages, bodies");
        assertEquals(12, run.batches(), "one empty messages batch, then 5 rows in batches of 2 for bodies (k-1 k-2 | k-3 o-1 | o-2): "
                + "a cursor that went back would scan more batches; then one for each of the audit, the sessions, the tokens, the devices, "
                + "the login limit, the configuration history and the removed configuration objects, and one for the step labels");
    }

    /**
     * CORE-4c2 (packet scope 7): the bodies phase removes a kept ref ({@code body_refs}) with its message, by the rule a
     * {@code bodies} row goes by — older than the cutoff, and no messages row, no work row and no DLQ row naming it — so a kept
     * ref outlives no message and no message loses its ref while it stays. The journal's bytes go later, with their segment
     * (CORE-4d's sweeper).
     */
    @Test
    void bodyRefsGoWithTheirMessage() {
        message("gone", 0, cutoff.minus(DAY));               // an old message: it goes, its ref with it
        bodyRef("gone", 0, cutoff.minus(DAY));
        bodyRef("orphan", 0, cutoff.minus(DAY));             // an old ref whose message went before: it goes
        message("young", 0, cutoff.plus(DAY));               // a young message keeps its old ref
        bodyRef("young", 0, cutoff.minus(DAY));
        message("queued", 0, cutoff.minus(DAY));             // a work row keeps the message and its ref
        bodyRef("queued", 0, cutoff.minus(DAY));
        work("queued", false);
        message("parked", 1, cutoff.minus(DAY));             // a DLQ row naming the ref keeps it (D-062: a DLQ row needs its body)
        bodyRef("parked", 0, cutoff.minus(DAY));
        dlq("parked", "parked/0/body", cutoff.minus(DAY));
        bodyRef("recent", 0, cutoff.plus(DAY));              // a young ref without a message: kept by its age

        Retention.Run run = run(job(1000));

        assertEquals("DONE", outcome(run));
        assertEquals(seededWithout("messages gone@0", "ref gone/0/body", "ref orphan/0/body"), left(),
                "a kept ref goes with its message, by the bodies rule, and only then");
    }

    /**
     * Each clause of the refs delete keeps a ref on its own (in {@link #bodyRefsGoWithTheirMessage} the messages row keeps both the
     * queued and the parked ref, so the work and DLQ clauses were never the only keeper): an old ref whose message row is gone stays
     * while a work row has its message's id, and while a DLQ row — under another id, a replay's — names it. The refs twin of
     * {@code w-body-only} in {@link #anOpenWorkItemKeepsItsMessageAndBodies} and of
     * {@link #aDlqRowKeepsTheBodyItNamesUnderAnotherMessage}. The witness, an old ref nothing names, goes in the same run.
     */
    @Test
    void aWorkRowOrADlqRowAloneKeepsAnOldRefWhoseMessageIsGone() {
        bodyRef("w-ref-only", 0, cutoff.minus(DAY));      // no messages row: only its work row keeps it
        work("w-ref-only", false);
        bodyRef("orig", 0, cutoff.minus(DAY));            // no messages row, no work row: only the DLQ row naming it keeps it
        dlq("retry", "orig/0/body", cutoff.minus(DAY));
        bodyRef("orphan", 0, cutoff.minus(DAY));          // the witness: nothing names it

        Retention.Run run = run(job(1000));

        assertEquals("DONE", outcome(run));
        assertEquals(seededWithout("ref orphan/0/body"), left(),
                "a work row alone, and a DLQ row naming it alone, keep an old ref whose message is gone; an unnamed one goes");
    }

    @Test
    void bodyBytesCountsBytesNotRows() {
        body("o-1", 0, "body", cutoff.minus(DAY), 1);
        body("o-2", 0, "body", cutoff.minus(DAY), 3000);        // above the toast threshold: stored out of line (V6)
        body("o-3", 0, "body", cutoff.minus(DAY), 200_000);
        body("o-4", 0, "body", cutoff.plus(DAY), 10);           // younger: neither deleted nor counted

        Retention r = job(1000);
        Retention.Run run = run(r);

        assertEquals(seededWithout("body o-1/0/body", "body o-2/0/body", "body o-3/0/body"), left());
        assertEquals(3L, run.bodies(), "rows");
        assertEquals(203_001L, run.bodyBytes(), "the deleted bodies' bytes: 1 + 3000 + 200000");
        assertEquals(List.of(3L, 203_001L), List.of((long) r.totals().bodies(), (long) r.totals().bodyBytes()), "the totals count the same: bodies, bodyBytes");
    }

    @Test
    void anotherSessionHoldingTheLockSkipsTheRun() {
        message("m-1", 0, cutoff.minus(DAY), "invoiceId=1");
        Held messages = lock("messages");
        Retention first = job(1000);
        Future<Retention.Run> inFlight = first.runOnce();
        until(() -> waiting("relation") == 1, "the first job's batch took the advisory lock and waits on the locked messages table");
        Retention second = job(newPool(), 1000);   // another node: a pool of its own

        Retention.Run skipped = run(second);   // bounded: a blocking lock would wait for the first job's transaction

        assertEquals("SKIPPED", outcome(skipped), "the lock is taken: the run is skipped");
        assertEquals(cutoff, skipped.cutoff());
        assertEquals(List.of(0L, 0L, 0L, 0L), List.of(skipped.messages(), skipped.keys(), skipped.bodies(), skipped.bodyBytes()));
        assertEquals(List.of(1L, 1L, 0L), List.of((long) second.totals().runs(), (long) second.totals().skipped(), (long) second.totals().failed()),
                "runs, skipped, failed");
        assertEquals(1, waiting("relation"), "the skipped run left no statement waiting on the table: only the first job's batch waits");
        assertFalse(inFlight.isComplete(), "the first job's run is still in its batch");
        messages.release();
        Retention.Run done = await(inFlight, "the first job's run");
        assertEquals("DONE", outcome(done));
        assertEquals(1L, done.messages());
        assertEquals(seededWithout(rowsOf("m-1")), left());
    }

    @Test
    void aLockTakenBetweenBatchesEndsTheRunEarly() {
        message("m-1", 0, cutoff.minus(DAY));          // phase 1
        body("orphan", 0, cutoff.minus(DAY));          // phase 2
        Held messages = lock("messages");
        Retention r = job(1000);
        Future<Retention.Run> running = r.runOnce();
        until(() -> waiting("relation") == 1, "the messages batch took the advisory lock and waits on the locked messages table");
        Row held = observer.preparedQuery("select l.classid::bigint, l.objid::bigint, l.objsubid from pg_locks l join pg_stat_activity a on a.pid = l.pid "
                + "where a.datname = $1 and a.wait_event_type = 'Lock' and l.locktype = 'advisory' and l.granted").execute(Tuple.of(database)).await().iterator().next();
        assertEquals(1, held.getInteger(2), "fixture: the lock is taken by one bigint key (objsubid 1)");
        long key = (held.getLong(0) << 32) | held.getLong(1);
        PgConnection rival = PgConnection.connect(vertx, options(database)).await();
        sessions.add(rival);
        Future<RowSet<Row>> taken = rival.preparedQuery("select pg_advisory_lock($1)").execute(Tuple.of(key));
        until(() -> waiting("advisory") == 1, "another session queues for the lock the messages batch holds");
        messages.release();
        await(taken, "the other session's lock");   // granted when the messages batch committed

        Retention.Run early = await(running, "the run");

        assertEquals("SKIPPED", outcome(early), "the next batch found the lock taken by the other session: the run ends there");
        assertEquals(List.of(1L, 0L), List.of(early.messages(), early.bodies()), "what the committed batches deleted");
        assertEquals(List.of("body orphan/0/body"), left(), "the orphan body waits for the next run");
        rival.query("select pg_advisory_unlock_all()").execute().await();
        Retention.Run next = run(r);
        assertEquals("DONE", outcome(next));
        assertEquals(1L, next.bodies());
        assertEquals(List.of(), left());
    }

    @Test
    void theNextRunIsScheduledOnlyAfterARunEnds() {
        message("m-1", 0, cutoff.minus(DAY));
        Held messages = lock("messages");
        Retention r = job(1000);

        start(r);
        clock.advance(Duration.ZERO);   // a first run scheduled with no delay fires now; one start() began itself is running already
        until(() -> waiting("relation") == 1, "the first run starts at once: its batch waits on the locked messages table");

        assertEquals(0, timer.pending(), "nothing is scheduled while the run is in flight");
        clock.advance(INTERVAL);
        assertEquals(0, timer.pending(), "an interval later still nothing: the next run waits for this one to end");
        messages.release();
        until(() -> r.totals().runs() == 1 && timer.pending() == 1, "the run ends, then the next one is scheduled");
        assertEquals(INTERVAL, timer.nextDelay(), "one interval after the run ended (the clock stood still since)");
        assertEquals(seededWithout(rowsOf("m-1")), left());

        message("m-2", 0, clock.instant().minus(MAX_AGE).minus(DAY));
        clock.advance(INTERVAL.minusNanos(1));
        assertEquals(1, timer.pending(), "not before the interval is over");
        String advancing = Thread.currentThread().getName();
        clock.advance(Duration.ofNanos(1));   // the timer's task runs here, on this thread: it only starts the run
        until(() -> r.totals().runs() == 2 && timer.pending() == 1 && logs.at(Level.INFO).size() == 2,
                "the timer started the second run; it ended, logged and scheduled the third");

        assertEquals(seededWithout(concat(rowsOf("m-1"), rowsOf("m-2"))), left());
        assertEquals(2L, r.totals().messages(), "the totals sum both runs");
        assertEquals(INTERVAL, timer.nextDelay());
        Logs.Line second = logs.at(Level.INFO).get(1);
        assertTrue(second.virtual() && second.thread().equals("rail8-retention"), "the timer's task, run on " + advancing
                + ", started the run on a virtual thread rail8-retention and did not run it itself: " + second.thread() + ", virtual " + second.virtual());
    }

    @Test
    void closeCancelsAndWaitsForTheBatch() {
        message("m-1", 0, cutoff.minus(DAY));
        Held messages = lock("messages");
        Retention r = job(1000);
        start(r);
        clock.advance(Duration.ZERO);
        until(() -> waiting("relation") == 1, "the first run's batch waits on the locked messages table");

        Future<Void> closed = r.close();

        assertEquals(1, waiting("relation"), "fixture: the batch still waits");
        assertFalse(closed.isComplete(), "close waits for the batch in flight: " + closed);
        messages.release();
        await(closed, "close");
        assertEquals(seededWithout(rowsOf("m-1")), left(), "the batch in flight ran to its commit: close let it finish");
        assertEquals(0, timer.pending(), "and nothing is scheduled after close");
    }

    @Test
    void closeBetweenRunsCancelsTheNextRun() {
        Retention r = job(1000);
        start(r);
        clock.advance(Duration.ZERO);
        until(() -> r.totals().runs() == 1 && timer.pending() == 1, "the first run ended and scheduled the next");

        await(r.close(), "close");

        assertEquals(0, timer.pending(), "close cancelled the scheduled run");
        assertEquals(1L, r.totals().runs());
    }

    @Test
    void closeDuringARunEndsItSkippedAfterTheBatchInFlight() {
        message("m-1", 0, cutoff.minus(DAY));    // phase 1: its batch is in flight when close comes
        body("orphan", 0, cutoff.minus(DAY));    // phase 2
        Held messages = lock("messages");
        Retention r = job(1000);
        Future<Retention.Run> running = r.runOnce();
        until(() -> waiting("relation") == 1, "the run's first batch waits on the locked messages table");

        Future<Void> closed = r.close();

        assertFalse(closed.isComplete(), "fixture: close waits for the batch in flight: " + closed);
        messages.release();
        await(closed, "close");
        Retention.Run run = await(running, "the run");
        assertEquals("SKIPPED", outcome(run), "closed while a batch ran: the run ends after that batch and begins no other");
        assertEquals(List.of(1L, 0L, 1), List.of(run.messages(), run.bodies(), run.batches()), "messages, bodies, batches");
        assertEquals(seededWithout(rowsOf("m-1")), left(), "the batch in flight committed; the orphan body stays");
        assertEquals(List.of(1L, 1L, 0L), List.of(r.totals().runs(), r.totals().skipped(), r.totals().failed()), "runs, skipped, failed");
    }

    @Test
    void aClosedJobRefusesToRunAndToStart() {
        message("m-1", 0, cutoff.minus(DAY));
        Retention r = job(1000);
        await(r.close(), "close");

        Future<Retention.Run> refused = r.runOnce();

        assertTrue(refused.failed() && refused.cause() instanceof IllegalStateException,
                "runOnce after close fails at once with IllegalStateException: " + refused);
        assertThrows(IllegalStateException.class, r::start, "start after close");
        assertEquals(0, timer.pending(), "nothing is scheduled");
        assertEquals(0L, r.totals().runs(), "no run ended");
        assertEquals(seededWithout(), left());
    }

    @Test
    void aJobStartsOnlyOnce() {
        Retention r = job(1000);
        start(r);

        assertThrows(IllegalStateException.class, r::start, "a second start");

        clock.advance(Duration.ZERO);
        until(() -> r.totals().runs() == 1 && timer.pending() == 1, "the first start's run ended and scheduled the next one");
        assertEquals(INTERVAL, timer.nextDelay());
    }

    @Test
    void aBatchThatFindsTheLockTakenRollsBack() {
        message("m-1", 0, cutoff.minus(DAY));
        db.query("alter database \"" + database + "\" set log_statement = 'all'").execute().await();   // the sessions opened from here on
        PgConnection rival = PgConnection.connect(vertx, options(database)).await();
        sessions.add(rival);
        // the rival takes the key by its literal (ASCII r a i l 8 = 72 61 69 6C 38, then three zero bytes), not by Retention.LOCK_KEY:
        // a production key changed to another would then find the lock free and this case would fail (FIX-218)
        rival.preparedQuery("select pg_advisory_lock($1)").execute(Tuple.of(0x7261696C38000000L)).await();
        Retention r = job(newPool(), 1000);   // a pool opened after the setting: its sessions log their statements

        Retention.Run run = run(r);

        assertEquals("SKIPPED", outcome(run), "fixture: another session holds the lock");
        assertEquals(1, run.batches(), "the one batch that tried the lock");
        assertEquals(seededWithout(), left());
        until(() -> afterTheLockTry(pg.getLogs()) != null, "the server logged the statement after the batch's lock try");
        assertEquals("ROLLBACK", afterTheLockTry(pg.getLogs()), "the batch's transaction ends rolled back, never committed");
    }

    /**
     * In the server's log ({@code log_line_prefix} {@code '%m [%p] '}): the first statement the session that last tried the
     * retention lock ran after that try, or null while none is logged.
     */
    static String afterTheLockTry(String serverLog) {
        List<String> lines = serverLog.lines().toList();
        int at = -1;
        for (int i = 0; i < lines.size(); i++) if (lines.get(i).contains("pg_try_advisory_xact_lock")) at = i;
        if (at < 0) return null;
        java.util.regex.Matcher pid = Pattern.compile("\\[(\\d+)]").matcher(lines.get(at));
        assertTrue(pid.find(), "fixture: the server log names the session: " + lines.get(at));
        String session = "[" + pid.group(1) + "]";
        for (String line : lines.subList(at + 1, lines.size())) {
            if (!line.contains(session)) continue;
            int s = line.indexOf("statement: ");
            if (s >= 0) return line.substring(s + "statement: ".length()).strip();
            int e = line.indexOf("execute ");
            if (e >= 0) return line.substring(e).strip();
        }
        return null;
    }

    @Test
    void aTimerThatRefusesTheNextRunIsAWarningAndTheRunStillCounts() {
        message("m-1", 0, cutoff.minus(DAY));
        IllegalStateException refusal = new IllegalStateException("the fixture's timer refuses every schedule");
        AtomicInteger asked = new AtomicInteger();
        dev.rail8.api.Timer refusing = (delay, task) -> {
            asked.incrementAndGet();
            throw refusal;
        };
        Retention r = new Retention(pool, clock, refusing, new Retention.Config(MAX_AGE, INTERVAL, 1000));
        jobs.add(r);

        start(r);   // the first run begins at once; scheduling the next one is refused

        until(() -> r.totals().runs() == 1 && !logs.at(Level.WARNING).isEmpty(), "the run ended and the refused schedule was logged");
        List<Logs.Line> warnings = logs.at(Level.WARNING);
        assertEquals(1, warnings.size(), "one WARNING: " + logs.lines);
        assertTrue(warnings.get(0).thrown() == refusal && warnings.get(0).text().contains("timer"),
                "it names the timer and carries its refusal as the cause: " + warnings.get(0).all());
        assertEquals(1, asked.get(), "the next run was asked for once");
        assertEquals(List.of(1L, 0L, 0L, 1L), List.of(r.totals().runs(), r.totals().skipped(), r.totals().failed(), r.totals().messages()),
                "the run itself ended DONE and counted: runs, skipped, failed, messages");
        assertEquals(seededWithout(rowsOf("m-1")), left());
    }

    @Test
    void aFailedBatchIsCountedAndTheNextRunComes() {
        message("m-1", 0, cutoff.minus(DAY));
        db.query("create function refuse_delete() returns trigger language plpgsql as $$ begin "
                + "raise exception 'the fixture refuses deletes on messages'; end $$").execute().await();
        db.query("create trigger refuse_delete before delete on messages for each statement execute function refuse_delete()").execute().await();
        Retention once = job(1000);

        Retention.Run failed = run(once);

        assertEquals("FAILED", outcome(failed), "the batch failed: so did the run (its future completes, with the outcome)");
        assertEquals(cutoff, failed.cutoff());
        assertEquals(List.of(1L, 1L, 0L), List.of((long) once.totals().runs(), (long) once.totals().failed(), (long) once.totals().skipped()),
                "runs, failed, skipped");
        List<Logs.Line> warnings = logs.at(Level.WARNING);
        assertEquals(1, warnings.size(), "one WARNING for the failed batch: " + logs.lines);
        assertTrue(warnings.get(0).all().contains("the fixture refuses deletes on messages"), "it carries the cause: " + warnings.get(0).all());
        assertEquals(seededWithout(), left(), "the failed batch rolled back");

        FakeTimer own = new FakeTimer(clock);   // the scheduled job's timer alone: what it has pending is what it scheduled
        Retention scheduled = new Retention(pool, clock, own, new Retention.Config(MAX_AGE, INTERVAL, 1000));
        jobs.add(scheduled);
        start(scheduled);
        clock.advance(Duration.ZERO);
        until(() -> scheduled.totals().runs() == 1 && own.pending() == 1, "the scheduled run fails too, and the next one is scheduled all the same");
        assertEquals(1L, scheduled.totals().failed());
        assertEquals(INTERVAL, own.nextDelay(), "on schedule: an interval after the failed run");
        db.query("drop trigger refuse_delete on messages").execute().await();
        clock.advance(INTERVAL);
        until(() -> scheduled.totals().runs() == 2 && own.pending() == 1, "the next run comes, ends and schedules its own successor");

        assertEquals(seededWithout(rowsOf("m-1")), left(), "the next run deleted what the failed ones could not");
        assertEquals(List.of(1L, 1L), List.of((long) scheduled.totals().failed(), (long) scheduled.totals().messages()), "failed, messages");
        assertEquals(2, logs.at(Level.WARNING).size(), "one WARNING per failed run: " + logs.lines);
    }

    @Test
    void theCutoffComesFromTheInjectedClock() {
        for (int i = 1; i <= 4; i++) message("m-" + i, 0, cutoff.minus(DAY.multipliedBy(5 - i)));   // ~390 days after the server's now()
        message("m-mid", 0, cutoff.plus(DAY));   // younger than this run's cutoff, older than the next run's
        Held messages = lock("messages");
        Retention r = job(2);
        Future<Retention.Run> running = r.runOnce();
        until(() -> waiting("relation") == 1, "the run's first batch waits on the locked messages table");
        clock.advance(Duration.ofDays(10));   // the clock moves on while the run is in its first batch
        messages.release();

        Retention.Run first = await(running, "the run");

        assertEquals(cutoff, first.cutoff(), "the clock at the run's start minus the max age");
        assertEquals(4L, first.messages(), "the rows older than it, though every one is younger than the server's now() minus the max age");
        assertEquals(seededWithout(concat(rowsOf("m-1"), rowsOf("m-2"), rowsOf("m-3"), rowsOf("m-4"))), left(),
                "m-mid stays: the later batches kept the run's cutoff although the clock had moved");
        Retention.Run second = run(r);
        assertEquals(cutoff.plus(Duration.ofDays(10)), second.cutoff(), "the next run takes the clock again");
        assertEquals(1L, second.messages());
        assertEquals(List.of(), left());
    }

    // --- P2-07b2 (D-096, F-20): a body a park holds is passed, never waited for; the delete re-checks under a later snapshot

    /** A session of its own on the case database, closed (its locks with it) before the jobs close. */
    PgConnection session() {
        PgConnection s = PgConnection.connect(vertx, options(database)).await();
        sessions.add(s);
        return s;
    }

    /** The case database's backends waiting on a lock, each as "{@code wait_event}: {@code query}". */
    List<String> lockWaits() {
        List<String> waits = new ArrayList<>();
        for (Row r : observer.preparedQuery("select wait_event, query from pg_stat_activity where datname = $1 and wait_event_type = 'Lock'")
                .execute(Tuple.of(database)).await()) {
            waits.add(r.getString(0) + ": " + r.getString(1).strip().replaceAll("\\s+", " "));
        }
        return waits;
    }

    /**
     * One run of {@code r} that must never wait on a lock: spins (no sleep) until it ended and fails at once when a backend of
     * the case database is seen waiting on a lock while it runs — a run that waited behind the park would end only with it.
     */
    Retention.Run runWithoutWaiting(Retention r, String what) {
        Future<Retention.Run> running = r.runOnce();
        long deadline = System.nanoTime() + BOUND.toNanos();
        while (!running.isComplete()) {
            List<String> waits = lockWaits();
            if (!waits.isEmpty() && !running.isComplete()) fail(what + " waits on a lock instead of passing the locked row: " + waits);
            if (System.nanoTime() > deadline) fail(what + " did not end within " + BOUND);
            Thread.onSpinWait();
            Thread.yield();
        }
        if (running.failed()) fail(what + " failed", running.cause());
        return running.result();
    }

    /** {@code part 'body'} of {@code id} at step 0 can be locked {@code for key share} now, as a park would lock it (D-096). */
    boolean keyShareable(String id) {
        return db.preparedQuery("select 1 from bodies where message_id = $1 and step = 0 and part = 'body' for key share skip locked")
                .execute(Tuple.of(id)).await().size() == 1;
    }

    @Test
    void aBodyAParkHoldsIsPassedWhileHeldAndKeptOnceItsDlqRowCommits() {
        body("before", 0, cutoff.minus(DAY.multipliedBy(3)));   // aged orphans, oldest first: before < held < after
        body("held", 0, cutoff.minus(DAY.multipliedBy(2)));     // its original aged out; a replay's park is naming it
        body("after", 0, cutoff.minus(DAY));
        PgConnection park = session();   // stands for PgDlq.park's statement: it holds the body row for key share until it commits
        Transaction tx = park.begin().await();
        assertEquals(1, park.preparedQuery("select 1 from bodies where message_id = 'held' and step = 0 and part = 'body' for key share")
                .execute().await().size(), "fixture: the park holds the body row");
        Retention r = job(3);   // one batch scans the three aged bodies

        Retention.Run first = runWithoutWaiting(r, "the run beside the park");

        assertEquals("DONE", outcome(first));
        assertEquals(seededWithout("body before/0/body", "body after/0/body"), left(),
                "the held body is passed and kept; the batch's other aged bodies, either side of it, go");
        assertEquals(List.of(2L, 20L), List.of(first.bodies(), first.bodyBytes()), "bodies, bodyBytes");
        park.preparedQuery("insert into dlq(id, flow, stage, step, error, body_key, parked_at) values ('retry', 'shop/orders', 'map', 1, 'boom', 'held/0/body', $1)")
                .execute(Tuple.of(at(cutoff.minus(DAY)))).await();
        tx.commit().await();
        seeded.add("dlq retry");

        Retention.Run second = runWithoutWaiting(r, "the next run");

        assertEquals("DONE", outcome(second));
        assertEquals(0L, second.bodies(), "the committed DLQ row names the body: the next run keeps it");
        assertEquals(seededWithout("body before/0/body", "body after/0/body"), left(), "the body stays with the DLQ row that names it");
    }

    @Test
    void aBodyNamedByADlqRowCommittedAfterTheBatchSelectIsKept() {
        body("named", 0, cutoff.minus(DAY.multipliedBy(2)));   // an aged orphan the DLQ row below names
        body("other", 0, cutoff.minus(DAY));                   // an aged orphan nothing names
        PgConnection writer = session();
        Transaction tx = writer.begin().await();
        // a DLQ row written without a lock on the body row; committed only once the batch selected its rows
        writer.preparedQuery("insert into dlq(id, flow, stage, step, error, body_key, parked_at) values ('late', 'shop/orders', 'map', 1, 'boom', 'named/0/body', $1)")
                .execute(Tuple.of(at(cutoff.minus(DAY)))).await();
        // share mode admits the batch's select (row share) and stops its delete (row exclusive) before the delete's snapshot
        writer.query("lock table bodies in share mode").execute().await();
        Retention r = job(1000);
        Future<Retention.Run> running = r.runOnce();
        until(() -> waiting("relation") == 1, "the bodies batch waits on the bodies table the writer holds in share mode");
        assertFalse(keyShareable("named"), "the batch select already holds the named body for update while its delete waits: "
                + "the DLQ row commits after the batch selected it");
        tx.commit().await();
        seeded.add("dlq late");

        Retention.Run run = await(running, "the run");

        assertEquals("DONE", outcome(run));
        assertEquals(seededWithout("body other/0/body"), left(),
                "the delete checks the DLQ under a snapshot taken after the select: the body the late DLQ row names stays");
        assertEquals(1L, run.bodies());
    }

    /**
     * CORE-4d carry (4c2/4c3 reviews): a BODIES batch holds at most {@code batch} rows FOR UPDATE — the rows it returns — not
     * {@code batch} of {@code bodies} and {@code batch} of {@code body_refs} besides. Five old bodies rows and five old refs,
     * interleaved by created_at, a batch of 3; the batch is held at its delete (an AFTER DELETE trigger waiting on an advisory
     * lock this case holds); the rows it holds are those another session cannot take FOR KEY SHARE SKIP LOCKED.
     */
    @Test
    void aBodiesBatchLocksAtMostItsLimit() {
        int batch = 3;
        Instant old = cutoff.minus(Duration.ofDays(1));
        for (int i = 0; i < 5; i++) {
            body("m-b" + i, 0, old.plusSeconds(2L * i));
            bodyRef("m-r" + i, 0, old.plusSeconds(2L * i + 1));
        }
        db.query("create function hold_delete() returns trigger language plpgsql as $$ begin perform pg_advisory_xact_lock(4747); return old; end $$").execute().await();
        db.query("create trigger hold_bodies after delete on bodies for each row execute function hold_delete()").execute().await();
        db.query("create trigger hold_refs after delete on body_refs for each row execute function hold_delete()").execute().await();
        PgConnection gate = session();
        gate.query("select pg_advisory_lock(4747)").execute().await();

        Future<Retention.Run> running = job(batch).runOnce();
        until(() -> waiting("advisory") == 1, "the BODIES batch reached its delete and waits, its rows held");
        long lockable = db.query("select (select count(*) from (select 1 from bodies for key share skip locked) b)"
                + " + (select count(*) from (select 1 from body_refs for key share skip locked) r)").execute().await().iterator().next().getLong(0);
        long held = 10 - lockable;
        gate.query("select pg_advisory_unlock(4747)").execute().await();
        await(running, "the run");

        assertEquals(batch, held, "the batch holds exactly its " + batch + " rows: never " + batch + " per table");
    }

    // --- the audit, the expired sessions, tokens and devices, and the login limit go by age

    /**
     * Audit rows older than the clock minus the audit's max age go, and sessions that expired longer ago than that, tokens that
     * expired or were revoked longer ago than that, and devices that expired longer ago than that; a row of the login limit goes
     * a day after its last failure. A row exactly at its cutoff stays; batches of 2 bound every delete.
     */
    @Test
    void theAuditExpiredSessionsTokensAndDevicesAndOldLoginLimitsGoByAge() {
        Duration auditAge = Duration.ofDays(30);
        Instant auditCutoff = clock.instant().minus(auditAge);
        Instant limitCutoff = clock.instant().minus(Duration.ofHours(24));
        for (int i = 1; i <= 3; i++) audit("old-" + i, auditCutoff.minus(MICRO.multipliedBy(i)));
        audit("at-cutoff", auditCutoff);
        audit("new", auditCutoff.plus(MICRO));
        long anna = user("anna");
        for (int i = 1; i <= 3; i++) session("000000000000000" + i, anna, auditCutoff.minus(MICRO.multipliedBy(i)));
        session("00000000000000a0", anna, auditCutoff);
        session("00000000000000b0", anna, auditCutoff.plus(MICRO));
        Instant later = clock.instant().plus(Duration.ofDays(30));
        token("00000000000000c1", anna, auditCutoff.minus(MICRO), Optional.empty());
        token("00000000000000c2", anna, auditCutoff, Optional.empty());
        token("00000000000000c3", anna, later, Optional.of(auditCutoff.minus(MICRO)));
        token("00000000000000c4", anna, later, Optional.of(auditCutoff));
        token("00000000000000c5", anna, later, Optional.empty());
        for (int i = 1; i <= 3; i++) device("00000000000000d" + i, anna, auditCutoff.minus(MICRO.multipliedBy(i)));
        device("00000000000000e0", anna, auditCutoff);
        device("00000000000000f0", anna, later);
        limit("anna", "", limitCutoff.minus(MICRO));
        limit("bob", "0123456789abcdef", limitCutoff.minus(DAY));
        limit("carol", "", limitCutoff);
        limit("*", "*", limitCutoff.plus(MICRO));

        Retention r = new Retention(pool, clock, timer, new Retention.Config(MAX_AGE, auditAge, INTERVAL, 2));
        jobs.add(r);
        Retention.Run run = run(r);

        assertEquals("DONE", outcome(run));
        assertEquals(List.of("at-cutoff", "new"), strings("select subject from audit order by at"), "the audit at and after its cutoff");
        assertEquals(List.of("00000000000000a0", "00000000000000b0"), strings("select id from sessions order by expires_at"),
                "the sessions that expired at the audit's cutoff or later");
        assertEquals(List.of("carol", "*"), strings("select name from login_limits order by last_failure_at"),
                "the rows of the login limit with a failure in the last 24 hours");
        assertEquals(List.of("00000000000000c2", "00000000000000c4", "00000000000000c5"), strings("select id from tokens order by id"),
                "the tokens that expired, or were revoked, at the audit's cutoff or later, and the live one");
        assertEquals(List.of("00000000000000e0", "00000000000000f0"), strings("select id from devices order by expires_at"),
                "the devices that expire at the audit's cutoff or later");
        assertEquals(List.of(3L, 3L, 2L, 3L, 2L), List.of(run.audit(), run.sessions(), run.tokens(), run.devices(), run.limits()),
                "audit, sessions, tokens, devices, limits");
        assertEquals(15, run.batches(), "one batch each for messages and bodies; the audit, the sessions and the devices in 2 batches "
                + "(2 rows, then 1); the tokens and the login limit in 2 each (2 rows, then 0); one each for the configuration history "
                + "and the removed configuration objects, and one for the step labels");
    }

    /** An audit row of {@code subject} at {@code at}. */
    void audit(String subject, Instant at) {
        db.preparedQuery("insert into audit (at, actor, action, subject, detail) values ($1, 'ops', 'message.cancel', $2, '{}'::jsonb)")
                .execute(Tuple.of(at(at), subject)).await();
    }

    /** A person named {@code name}: its id. */
    long user(String name) {
        return db.preparedQuery("insert into users (name, kind, source, created_at, created_by) values ($1, 'person', 'rail8', $2, 'ops') returning id")
                .execute(Tuple.of(name, at(clock.instant()))).await().iterator().next().getLong(0);
    }

    /** A session {@code id} of {@code user} that expires at {@code expires}. */
    void session(String id, long user, Instant expires) {
        OffsetDateTime created = at(expires.minus(Duration.ofHours(12)));
        db.preparedQuery("insert into sessions (id, user_id, fingerprint, first_password, created_at, last_seen_at, expires_at) "
                        + "values ($1, $2, $3, false, $4, $4, $5)")
                .execute(Tuple.of(id, user, Buffer.buffer(new byte[32]), created, at(expires))).await();
    }

    /** A token {@code id}, named by its id, of {@code user} that expires at {@code expires}, revoked at {@code revoked} when given. */
    void token(String id, long user, Instant expires, Optional<Instant> revoked) {
        db.preparedQuery("insert into tokens (id, user_id, name, fingerprint, created_at, created_by, expires_at, revoked_at, revoked_by)"
                        + " values ($1, $2, $1, $3, $4, 'ops', $5, $6, $7)")
                .execute(Tuple.of(id, user, Buffer.buffer(new byte[32]), at(expires.minus(DAY)), at(expires),
                        revoked.map(RetentionIT::at).orElse(null), revoked.map(r -> "ops").orElse(null))).await();
    }

    /** A device {@code id} of {@code user} that expires at {@code expires}, issued 90 days before. */
    void device(String id, long user, Instant expires) {
        db.preparedQuery("insert into devices (id, user_id, fingerprint, generation, created_at, expires_at) values ($1, $2, $3, 0, $4, $5)")
                .execute(Tuple.of(id, user, Buffer.buffer(new byte[32]), at(expires.minus(Duration.ofDays(90))), at(expires))).await();
    }

    /** A row of the login limit for {@code name} on {@code device}, its last failure at {@code last}. */
    void limit(String name, String device, Instant last) {
        db.preparedQuery("insert into login_limits (name, device, failures, last_failure_at) values ($1, $2, 3, $3)")
                .execute(Tuple.of(name, device, at(last))).await();
    }

    /** The first column of {@code sql}'s rows, as text. */
    List<String> strings(String sql) {
        List<String> values = new ArrayList<>();
        for (Row r : db.query(sql).execute().await()) values.add(r.getString(0));
        return values;
    }
}
