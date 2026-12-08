package dev.rail8.runtime.feed;

import dev.rail8.api.Timer;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.buffer.Buffer;
import io.vertx.sqlclient.Cursor;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PreparedStatement;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Transaction;
import io.vertx.sqlclient.Tuple;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Carries the rows of each stream from Postgres to ClickHouse, behind the message's path. The node that holds a stream's lease
 * runs one loop for it on a virtual thread of the feed's own, over the feed's own pool; one batch of a stream is in flight at a
 * time, and no Postgres transaction is open while ClickHouse is written. A round: take or renew the lease; read the horizon (every
 * transaction below it has ended) and the database's origin; cut the next range of transaction ids above {@code shipped} and below
 * the horizon, lowered before a row that waits for another; read it into memory, at most {@link #BATCH_BYTES}, whole transactions;
 * plan it as {@code pending}; insert it under a token named by the range; on success move {@code shipped} to its end. A crash, a
 * takeover or a failed insert leaves {@code pending}, and the next round sends exactly that range under the same token again, which
 * ClickHouse stores once. Rows from before the {@code tx} column existed are shipped once by a walk over the primary key.
 *
 * <p>A changed origin (a promoted standby, a restore) stops the stream: nothing is shipped, the status says {@code RECOVERING} or
 * {@code RENUMBERED}, and {@code error} says why. Nothing on a message's thread calls this class or shares its connections.
 */
public final class Feed {

    /** The most bytes of rows a batch holds in memory. */
    public static final long BATCH_BYTES = 64L * 1024 * 1024;
    /** The longest a row waits for the row its hold-back names; after it the row ships as an orphan. */
    public static final Duration HOLD_BACK = Duration.ofSeconds(60);
    /** The first back-off after a failure; it doubles up to {@link #BACKOFF_MAX}. */
    public static final Duration BACKOFF_MIN = Duration.ofSeconds(1);
    public static final Duration BACKOFF_MAX = Duration.ofSeconds(60);
    /** How often the holder renews its leases. */
    public static final Duration RENEW = Duration.ofSeconds(3);
    /** Rows a cursor fetches at a time. */
    static final int FETCH = 500;
    /** The longest an error kept in {@code feed_streams} is. */
    static final int ERROR_MAX = 2_000;

    /** The ClickHouse schema files, in order of their version. */
    static final List<String> SCHEMA = List.of("V1__history.sql", "V2__step_path.sql");

    private static final System.Logger LOG = System.getLogger(Feed.class.getName());
    private static final Pattern NAME = Pattern.compile("[a-z_][a-z0-9_]{0,62}");

    /**
     * The arrival row of row {@code r}'s message, as the {@code from} and {@code where} of a subquery over the alias {@code a}: the
     * row with the same id, step 0 and attempt 1. The attempt is compared with {@code (select 1)}, not with the literal 1, so that
     * the planner cannot serve the lookup from the partial index {@code messages_arrivals (started_at, id) where step = 0 and
     * attempt = 1}. With statistics in which every row arrived in the same microsecond (a table analyzed right after one statement
     * filled it), a skip scan of that index costs within a hair of the primary key's lookup; chosen, it reads the whole index for
     * every row. Every other index that holds {@code id} costs at least one page more than the primary key, whatever the statistics,
     * so the lookup stays one descent of the primary key.
     */
    private static final String ARRIVAL = "from messages a where a.id = r.id and a.step = 0 and a.attempt = (select 1)";

    /** The message history: every row of {@code messages}, with its message's arrival time, into {@code message_rows}. */
    public static final FeedStream HISTORY = new FeedStream("history", "messages", """
            json_build_object('id', r.id, 'step', r.step, 'attempt', r.attempt,
              'arrived_at', to_char(coalesce((select a.started_at %s), r.started_at) at time zone 'UTC', 'YYYY-MM-DD HH24:MI:SS.US'),
              'flow', r.flow, 'step_path', r.step_path, 'outcome', r.outcome, 'error', coalesce(r.error, ''),
              'started_at', to_char(r.started_at at time zone 'UTC', 'YYYY-MM-DD HH24:MI:SS.US'),
              'wall_ns', r.wall_ns, 'cpu_ns', coalesce(r.cpu_ns, 0),
              'headers', r.headers::text, 'props', r.props::text, 'keys', r.keys, 'log', coalesce(r.log::text, ''),
              'body_hash', encode(r.body_hash, 'hex'), 'hash_algorithm', r.hash_algorithm, 'body_key', coalesce(r.body_key, ''),
              'body_size', coalesce(r.body_size, 0), 'versions', r.versions::text, 'tx', coalesce(r.tx, 0))::text""".formatted(ARRIVAL),
            List.of("id", "step", "attempt"),
            "not (r.step = 0 and r.attempt = 1) and not exists (select 1 " + ARRIVAL + ")",
            "message_rows", 20_000);

    private final Pool pool;
    private final Pool builds;
    private final FeedTarget target;
    private final Clock clock;
    private final Timer timer;
    private final String nodeId;
    private final Map<String, FeedStream> streams;
    private final FeedOptions options;
    private final SecureRandom random = new SecureRandom();
    private final AtomicBoolean stopping = new AtomicBoolean();
    private final List<Thread> loops = new ArrayList<>();
    private final Map<String, Promise<Void>> wakes = new LinkedHashMap<>();
    private final Set<String> indexed = ConcurrentHashMap.newKeySet();
    private volatile boolean schemaApplied;
    private volatile Timer.Cancellable renewal;

    /**
     * @param pool    the feed's own pool, three connections: never the work pool, the intake's or the counts'
     * @param builds  one connection for the builds of the feed's indexes, which may wait minutes on open transactions: no idle
     *                timeout may close it while a build waits
     * @param target  ClickHouse
     * @param clock   the node's clock, for how long a round took: leases and ages are judged by the database's clock
     * @param timer   paces the rounds, the back-off and the renewal of the leases
     * @param nodeId  this node, the holder it writes into a lease
     * @param streams the streams, each name once
     * @param options how the feed paces itself
     */
    public Feed(Pool pool, Pool builds, FeedTarget target, Clock clock, Timer timer, String nodeId, List<FeedStream> streams, FeedOptions options) {
        this.pool = Objects.requireNonNull(pool, "pool");
        this.builds = Objects.requireNonNull(builds, "builds");
        this.target = Objects.requireNonNull(target, "target");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.timer = Objects.requireNonNull(timer, "timer");
        this.nodeId = Objects.requireNonNull(nodeId, "nodeId");
        this.options = Objects.requireNonNull(options, "options");
        Map<String, FeedStream> byName = new LinkedHashMap<>();
        for (FeedStream s : streams) {
            if (!NAME.matcher(s.table()).matches() || !NAME.matcher(s.target()).matches()) {
                throw new IllegalArgumentException("stream " + s.name() + ": table and target must be plain lower-case names");
            }
            if (byName.put(s.name(), s) != null) throw new IllegalArgumentException("stream " + s.name() + " is named twice");
        }
        this.streams = Map.copyOf(byName);
    }

    /** Starts one loop a stream, each on a virtual thread of its own, and the renewal of the leases; returns at once. */
    public synchronized void start() {
        if (!loops.isEmpty() || stopping.get()) throw new IllegalStateException("the feed starts once, before it stopped");
        for (FeedStream s : streams.values()) {
            loops.add(Thread.ofVirtual().name("rail8-feed-" + s.name()).start(() -> loop(s)));
        }
        scheduleRenewal();
    }

    /**
     * Stops the loops: each ends after the batch in flight, or is abandoned when that takes longer than the insert's time-out, and
     * the leases this node holds are given back. Completes when that is done.
     */
    public Future<Void> stop() {
        List<Thread> running;
        synchronized (this) {
            stopping.set(true);
            wakes.values().forEach(Promise::tryComplete);
            Timer.Cancellable r = renewal;
            if (r != null) r.cancel();
            running = List.copyOf(loops);
        }
        Promise<Void> done = Promise.promise();
        Thread.ofVirtual().name("rail8-feed-stop").start(() -> {
            try {
                long deadline = System.nanoTime() + options.timeout().toNanos();
                for (Thread t : running) {
                    long left = deadline - System.nanoTime();
                    if (left > 0) t.join(Duration.ofNanos(left));
                }
                pool.preparedQuery("update feed_streams set holder = null, lease_until = null where holder = $1")
                        .execute(Tuple.of(nodeId)).await(options.timeout().toMillis(), TimeUnit.MILLISECONDS);
                done.complete();
            } catch (Exception failed) {
                done.tryFail(failed);
            }
        });
        return done.future();
    }

    // --- the loop

    /** What one round found. */
    enum Outcome {
        /** A batch went and more rows wait: the next round starts at once. */
        FULL,
        /** Nothing more to ship now: the next round after the interval. */
        IDLE,
        /** Another node holds the stream, or this node lost it: the next round after the interval. */
        LOST,
        /** The round failed: the next after the back-off. */
        FAILED
    }

    private void loop(FeedStream s) {
        Duration backoff = Duration.ZERO;
        while (!stopping.get()) {
            Outcome outcome;
            long began = clock.millis();
            try {
                outcome = round(s);
            } catch (RuntimeException failed) {
                outcome = Outcome.FAILED;
                LOG.log(System.Logger.Level.DEBUG, "feed round of " + s.name() + " failed", failed);
                try {
                    fail(s, String.valueOf(failed.getMessage()));   // so the status reads DOWN: ClickHouse or Postgres failed outside an insert
                } catch (RuntimeException unrecorded) {
                    LOG.log(System.Logger.Level.DEBUG, "the failure of a feed round of " + s.name() + " was not recorded", unrecorded);
                }
            }
            Duration wait;
            if (outcome == Outcome.FAILED) {
                backoff = backoff.isZero() ? BACKOFF_MIN : min(backoff.multipliedBy(2), BACKOFF_MAX);
                wait = backoff;
            } else {
                backoff = Duration.ZERO;
                wait = outcome == Outcome.FULL ? catchUpPause(s, Duration.ofMillis(clock.millis() - began)) : options.interval();
            }
            if (!wait.isZero()) pause(s, wait);
        }
    }

    /** After a full round that took {@code took}: what is left of the time a full batch of {@code s} takes at the catch-up rate. */
    private Duration catchUpPause(FeedStream s, Duration took) {
        return max(Duration.ofNanos(Math.multiplyExact((long) s.batchRows(), 1_000_000_000L) / options.catchUp()).minus(took), Duration.ZERO);
    }

    /** Waits {@code wait} on the timer, or until the feed stops. */
    private void pause(FeedStream s, Duration wait) {
        Promise<Void> wake = Promise.promise();
        synchronized (this) {
            if (stopping.get()) return;
            wakes.put(s.name(), wake);
        }
        Timer.Cancellable scheduled = timer.schedule(wait, wake::tryComplete);
        try {
            wake.future().await();
        } finally {
            scheduled.cancel();
            synchronized (this) { wakes.remove(s.name(), wake); }
        }
    }

    private void scheduleRenewal() {
        synchronized (this) {
            if (stopping.get()) return;
            renewal = timer.schedule(RENEW, () -> {
                // no await here: the timer's thread may be an event loop
                pool.preparedQuery("update feed_streams set lease_until = now() + $2::bigint * interval '1 millisecond' where holder = $1 and lease_until >= now()")
                        .execute(Tuple.of(nodeId, interval(options.lease())))
                        .onComplete(done -> scheduleRenewal());
            });
        }
    }

    // --- one round

    /** The stream's row in {@code feed_streams} as the lease returned it. */
    record State(long shipped, Long pending, String epoch, String origin, boolean backfillDone, String backfillKey, String backfillPending) {}

    /** Where the database stands. */
    record Where(long horizon, String origin) {}

    /** One batch read into memory: its rows, the end of its range, and how many of its rows ship without the row they waited for. */
    record Batch(Buffer rows, long count, long hi, long orphans, String lastKey) {}

    /** One round of the stream named {@code stream}, on the caller's thread, which may block: a test's. */
    Outcome round(String stream) {
        return round(Objects.requireNonNull(streams.get(stream), stream));
    }

    /** One round of {@code s}, on the caller's thread, which may block: the loop's. */
    private Outcome round(FeedStream s) {
        State st = lease(s);
        if (st == null) return Outcome.LOST;
        Where where = where();
        if (st.origin() == null) {
            if (!update(s, "origin = $3", "origin is null", where.origin())) return Outcome.LOST;
        } else if (!st.origin().equals(where.origin())) {
            fail(s, "the database's history changed under the feed (origin " + st.origin() + ", now " + where.origin()
                    + "): nothing ships until it is dealt with");
            return Outcome.FAILED;
        }
        if (!indexed.contains(s.name())) {
            if (!indexes(s)) return Outcome.IDLE;
            indexed.add(s.name());
        }
        if (!schemaApplied) applySchema();
        String origin = where.origin();
        Outcome cursor = shipCursor(s, st, where, origin);
        if (cursor == Outcome.LOST || cursor == Outcome.FAILED) return cursor;
        Outcome backfill = st.backfillDone() ? Outcome.IDLE : shipBackfill(s, st, origin);
        if (backfill == Outcome.LOST || backfill == Outcome.FAILED) return backfill;
        return cursor == Outcome.FULL || backfill == Outcome.FULL ? Outcome.FULL : Outcome.IDLE;
    }

    private Outcome shipCursor(FeedStream s, State st, Where where, String origin) {
        long shipped = st.shipped();
        Batch batch;
        if (st.pending() != null) {
            batch = read(s, cursorRange(s), Tuple.of(shipped, st.pending()), st.pending());
            if (batch.hi() != st.pending()) throw new IllegalStateException("the planned range of " + s.name() + " no longer fits in a batch");
        } else {
            Long hi = cut(s, shipped, where.horizon());
            if (hi == null) return Outcome.IDLE;
            batch = read(s, cursorRange(s), Tuple.of(shipped, hi), hi);
            if (!update(s, "pending = $4", "shipped = $3 and pending is null", shipped, batch.hi())) return Outcome.LOST;
        }
        String token = s.name() + ":" + origin + ":" + st.epoch() + ":" + shipped + ":" + batch.hi();
        if (batch.count() > 0 && !send(s, token, batch)) return Outcome.FAILED;
        if (!update(s, "shipped = $4, pending = null, shipped_at = now(), error = null, error_at = null, orphans = orphans + $5",
                "shipped = $3 and pending = $4", shipped, batch.hi(), batch.orphans())) {
            return Outcome.LOST;
        }
        return batch.count() >= s.batchRows() ? Outcome.FULL : Outcome.IDLE;
    }

    private Outcome shipBackfill(FeedStream s, State st, String origin) {
        String from = st.backfillKey();
        Batch batch;
        if (st.backfillPending() != null) {
            batch = read(s, backfillRange(s, from != null, true), from == null ? Tuple.of(st.backfillPending()) : Tuple.of(st.backfillPending(), from), null);
        } else {
            batch = read(s, backfillRange(s, from != null, false) + " limit " + s.batchRows(), from == null ? Tuple.tuple() : Tuple.of(from), null);
            if (batch.count() == 0) {
                return update(s, "backfill_done = true", "backfill_key is not distinct from $3 and backfill_pending is null", from)
                        ? Outcome.IDLE : Outcome.LOST;
            }
            if (!update(s, "backfill_pending = $4", "backfill_key is not distinct from $3 and backfill_pending is null", from, batch.lastKey())) {
                return Outcome.LOST;
            }
        }
        if (batch.count() == 0) {   // the planned rows are gone (retention): move on
            return update(s, "backfill_key = $3, backfill_pending = null", "backfill_pending = $3", st.backfillPending()) ? Outcome.FULL : Outcome.LOST;
        }
        String token = s.name() + ":" + origin + ":" + st.epoch() + ":b:" + md5(from == null ? "" : from);
        if (!send(s, token, batch)) return Outcome.FAILED;
        String done = st.backfillPending() != null ? st.backfillPending() : batch.lastKey();
        if (!update(s, "backfill_key = $3, backfill_pending = null, orphans = orphans + $4, error = null, error_at = null", "backfill_pending = $3",
                done, batch.orphans())) {
            return Outcome.LOST;
        }
        return Outcome.FULL;
    }

    /** Takes or renews the lease of {@code s} by the database's clock; null when another node holds it. */
    private State lease(FeedStream s) {
        pool.preparedQuery("insert into feed_streams (stream, epoch) values ($1, $2) on conflict do nothing")
                .execute(Tuple.of(s.name(), epoch())).await();
        RowSet<Row> rows = pool.preparedQuery("""
                        update feed_streams set holder = $2, lease_until = now() + $3::bigint * interval '1 millisecond'
                         where stream = $1 and (holder = $2 or holder is null or lease_until < now())
                        returning shipped, pending, epoch, origin, backfill_done, backfill_key, backfill_pending""")
                .execute(Tuple.of(s.name(), nodeId, interval(options.lease()))).await();
        if (rows.size() == 0) return null;
        Row r = rows.iterator().next();
        return new State(r.getLong("shipped"), r.getLong("pending"), r.getString("epoch"), r.getString("origin"),
                r.getBoolean("backfill_done"), r.getString("backfill_key"), r.getString("backfill_pending"));
    }

    /** The horizon and the origin, in one statement. */
    private Where where() {
        Row r = pool.query("""
                        select pg_snapshot_xmin(pg_current_snapshot())::text::bigint as horizon,
                               (select system_identifier from pg_control_system())::text || '/'
                                 || substr(pg_walfile_name(pg_current_wal_insert_lsn()), 1, 8) as origin""")
                .execute().await().iterator().next();
        return new Where(r.getLong("horizon"), r.getString("origin"));
    }

    /**
     * The end of the next range above {@code shipped}: the transaction of the {@code batchRows}-th row below the horizon, else the
     * last one below it; lowered to just before the first transaction whose row waits for another, younger than {@link #HOLD_BACK}.
     * Null when nothing is to ship.
     */
    private Long cut(FeedStream s, long shipped, long horizon) {
        Long hi = pool.preparedQuery("select coalesce((select tx from " + s.table() + " where tx > $1 and tx < $2 order by tx offset $3 limit 1),"
                        + " (select max(tx) from " + s.table() + " where tx > $1 and tx < $2)) as hi")
                .execute(Tuple.of(shipped, horizon, s.batchRows() - 1)).await().iterator().next().getLong("hi");
        if (hi == null || s.holdBack() == null) return hi;
        Long held = pool.preparedQuery("select min(r.tx) as held from " + s.table() + " r where r.tx > $1 and r.tx <= $2 and (" + s.holdBack()
                        + ") and r.created_at > now() - $3::bigint * interval '1 millisecond'")
                .execute(Tuple.of(shipped, hi, interval(HOLD_BACK))).await().iterator().next().getLong("held");
        if (held == null) return hi;
        return held - 1 > shipped ? held - 1 : null;
    }

    private static String cursorRange(FeedStream s) {
        return " where r.tx > $1 and r.tx <= $2 order by r.tx, " + keyColumns(s);
    }

    private static String backfillRange(FeedStream s, boolean from, boolean upTo) {
        StringBuilder where = new StringBuilder(" where r.tx is null");
        String key = "(" + keyColumns(s) + ")";
        String typed = "(select " + s.key().stream().map(k -> "k." + k).collect(Collectors.joining(", ")) + " from jsonb_populate_record(null::"
                + s.table() + ", %s::text::jsonb) k)";
        if (upTo) where.append(" and ").append(key).append(" <= ").append(typed.formatted("$1"));
        if (from) where.append(" and ").append(key).append(" > ").append(typed.formatted(upTo ? "$2" : "$1"));
        return where.append(" order by ").append(keyColumns(s)).toString();
    }

    private static String keyColumns(FeedStream s) {
        return s.key().stream().map(k -> "r." + k).collect(Collectors.joining(", "));
    }

    /**
     * Reads the rows {@code range} selects into one buffer, in a read-only transaction that ends before anything is sent. A cursor
     * batch ends after the last transaction read whole once the next row would pass {@link #BATCH_BYTES}; a backfill batch after the
     * last row. A first transaction or row above that bound fails the round.
     */
    private Batch read(FeedStream s, String range, Tuple args, Long end) {
        boolean backfill = end == null;
        boolean truncated = false;
        String sql = "select r.tx, " + s.json() + " as line, " + (s.holdBack() == null ? "false" : "(" + s.holdBack() + ")") + " as orphan, "
                + "json_build_object(" + s.key().stream().map(k -> "'" + k + "', r." + k).collect(Collectors.joining(", ")) + ")::text as key"
                + " from " + s.table() + " r" + range;
        Buffer rows = Buffer.buffer();
        long count = 0, orphans = 0, hi = 0;
        String lastKey = null;
        // where the last whole transaction ends: the buffer's length, the rows and orphans in it, its tx
        int wholeBytes = 0;
        long wholeCount = 0, wholeOrphans = 0, wholeTx = 0;
        long currentTx = Long.MIN_VALUE;
        SqlConnection conn = pool.getConnection().await();
        try {
            Transaction tx = conn.begin().await();
            PreparedStatement statement = conn.prepare(sql).await();
            Cursor cursor = statement.cursor(args);
            try {
                read:
                do {
                    for (Row r : cursor.read(FETCH).await()) {
                        long rowTx = r.getLong("tx") == null ? 0 : r.getLong("tx");
                        byte[] line = r.getString("line").getBytes(StandardCharsets.UTF_8);
                        if (!backfill && rowTx != currentTx) {
                            wholeBytes = rows.length();
                            wholeCount = count;
                            wholeOrphans = orphans;
                            wholeTx = currentTx;
                            currentTx = rowTx;
                        }
                        if ((long) rows.length() + line.length + 1 > BATCH_BYTES) {
                            if (backfill ? count == 0 : wholeCount == 0) {
                                throw new IllegalStateException("one " + (backfill ? "row" : "transaction") + " of " + s.name()
                                        + " is above the batch's " + BATCH_BYTES + " bytes");
                            }
                            if (!backfill) {
                                rows = rows.slice(0, wholeBytes);
                                count = wholeCount;
                                orphans = wholeOrphans;
                                hi = wholeTx;
                                truncated = true;
                            }
                            break read;
                        }
                        rows.appendBytes(line).appendByte((byte) '\n');
                        count++;
                        if (Boolean.TRUE.equals(r.getBoolean("orphan"))) orphans++;
                        lastKey = r.getString("key");
                    }
                } while (cursor.hasMore());
                cursor.close().await();
                tx.commit().await();
            } catch (RuntimeException failed) {
                tx.rollback().otherwiseEmpty().await();   // the cause is the read's failure, not the rollback's
                throw failed;
            }
        } finally {
            conn.close().await();
        }
        return new Batch(rows, count, backfill ? 0 : truncated ? hi : end, orphans, lastKey);
    }

    /** Inserts the batch; on failure writes {@code error} and answers false. */
    private boolean send(FeedStream s, String token, Batch batch) {
        try {
            target.insert(s.target(), token, batch.rows()).await();
            return true;
        } catch (RuntimeException failed) {
            fail(s, failed.getMessage() == null ? failed.toString() : failed.getMessage());
            return false;
        }
    }

    private void fail(FeedStream s, String error) {
        String kept = error.length() > ERROR_MAX ? error.substring(0, ERROR_MAX) : error;
        update(s, "error = $3, error_at = now()", "true", kept);
    }

    /**
     * {@code update feed_streams set <set> where stream = $1 and holder = $2 and <where>}, with {@code values} as $3 on; true when
     * the row was updated, false when this node no longer holds the stream or the row is not as it expected.
     */
    private boolean update(FeedStream s, String set, String where, Object... values) {
        Tuple args = Tuple.of(s.name(), nodeId);
        for (Object v : values) args.addValue(v);
        return pool.preparedQuery("update feed_streams set " + set + " where stream = $1 and holder = $2 and " + where)
                .execute(args).await().rowCount() == 1;
    }

    /** Applies each ClickHouse schema file above the version the target records, in order, and records it. */
    private void applySchema() {
        int version = target.schemaVersion().await();
        for (int i = version; i < SCHEMA.size(); i++) {
            List<String> statements = new ArrayList<>(statements(SCHEMA.get(i)));
            statements.add("insert into schema_version values (" + (i + 1) + ", now())");
            target.apply(statements).await();
        }
        schemaApplied = true;
    }

    /** The statements of a packaged schema file: separated by a {@code ;} at a line's end, comment lines left out. */
    static List<String> statements(String file) {
        String text;
        try (InputStream in = Feed.class.getResourceAsStream("/clickhouse/" + file)) {
            if (in == null) throw new IllegalStateException("the ClickHouse schema " + file + " is not packaged: the runtime jar is incomplete");
            text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        String code = text.lines().filter(l -> !l.strip().startsWith("--")).collect(Collectors.joining("\n"));
        List<String> out = new ArrayList<>();
        for (String part : code.split(";\\s*(\\n|$)")) {
            if (!part.isBlank()) out.add(part.strip());
        }
        return out;
    }

    /**
     * Makes the stream's two indexes valid, each built concurrently on the build pool so no insert waits for it: {@code <table>_tx}
     * over {@code tx}, which the cut, the reads of a range and the status use, and {@code <table>_untxed} over the key of the rows
     * without {@code tx}, which the backfill walks; new rows carry {@code tx}, so they never enter it. An index a cut-short build
     * left invalid is dropped and built again; one another session is still building is left to it.
     *
     * @return whether both are valid: false while another session builds one, and the round ships nothing until it is
     */
    private boolean indexes(FeedStream s) {
        String[][] all = {
                {s.table() + "_tx", "(tx) where tx is not null"},
                {s.table() + "_untxed", "(" + String.join(", ", s.key()) + ") where tx is null"}};
        for (String[] index : all) {
            Row state = pool.preparedQuery("select (select i.indisvalid from pg_index i join pg_class c on c.oid = i.indexrelid where c.relname = $1) as valid,"
                            + " exists (select 1 from pg_stat_progress_create_index p join pg_class c on c.oid = p.index_relid where c.relname = $1) as building")
                    .execute(Tuple.of(index[0])).await().iterator().next();
            if (Boolean.TRUE.equals(state.getBoolean("valid"))) continue;
            if (state.getBoolean("building")) {
                LOG.log(System.Logger.Level.INFO, "the feed waits for another session's build of the index " + index[0]);
                return false;
            }
            builds.query("drop index concurrently if exists " + index[0]).execute().await();
            builds.query("create index concurrently " + index[0] + " on " + s.table() + " " + index[1]).execute().await();
            LOG.log(System.Logger.Level.INFO, "the feed built the index " + index[0] + " for the stream " + s.name());
        }
        return true;
    }

    // --- status

    /** Where each stream stands; one read of {@code feed_streams} and one bounded count a stream. Works on every node. */
    public Future<List<FeedStatus>> status() {
        Promise<List<FeedStatus>> done = Promise.promise();
        Thread.ofVirtual().name("rail8-feed-status").start(() -> {
            try {
                List<FeedStatus> all = new ArrayList<>();
                for (FeedStream s : streams.values()) all.add(status(s));
                done.complete(all);
            } catch (RuntimeException failed) {
                done.fail(failed);
            }
        });
        return done.future();
    }

    /** Whether the index named by the status's third parameter is valid; a scalar subquery, read once a statement. */
    private static final String INDEXED = "coalesce((select i.indisvalid from pg_index i join pg_class c on c.oid = i.indexrelid where c.relname = $3), false)";

    private FeedStatus status(FeedStream s) {
        // until the index on tx is valid, the two reads of the stream's table would scan all of it: they are skipped
        RowSet<Row> rows = pool.preparedQuery("select f.*, now() as db_now,"
                        + " case when " + INDEXED + " then (select count(*) from (select 1 from " + s.table() + " w where w.tx > f.shipped limit $2) c)"
                        + "   else 0 end as waiting,"
                        + " case when " + INDEXED + " then (select w.created_at from " + s.table() + " w where w.tx > f.shipped order by w.tx limit 1) end as oldest,"
                        + " (select system_identifier from pg_control_system())::text || '/'"
                        + "   || substr(pg_walfile_name(pg_current_wal_insert_lsn()), 1, 8) as origin_now,"
                        + " pg_snapshot_xmin(pg_current_snapshot())::text::bigint as horizon,"
                        + " (select a.pid from pg_stat_activity a where a.backend_xid is not null order by age(a.backend_xid) desc limit 1) as oldest_pid"
                        + " from feed_streams f where f.stream = $1")
                .execute(Tuple.of(s.name(), options.gapMax() + 1, s.table() + "_tx")).await();
        if (rows.size() == 0) {
            return new FeedStatus(s.name(), FeedStatus.State.BEHIND, 0, 0, Duration.ZERO, false, 0, 0, null, null, null, "not started yet", null);
        }
        Row r = rows.iterator().next();
        OffsetDateTime now = r.getOffsetDateTime("db_now");
        OffsetDateTime oldest = r.getOffsetDateTime("oldest");
        Duration lag = oldest == null ? Duration.ZERO : max(Duration.between(oldest, now), Duration.ZERO);
        long shipped = r.getLong("shipped");
        String origin = r.getString("origin");
        String originNow = r.getString("origin_now");
        FeedStatus.State state;
        Long blockedBy = null;
        if (origin != null && !origin.equals(originNow)) {
            boolean sameSystem = origin.substring(0, origin.indexOf('/')).equals(originNow.substring(0, originNow.indexOf('/')));
            state = sameSystem || r.getLong("horizon") > shipped ? FeedStatus.State.RECOVERING : FeedStatus.State.RENUMBERED;
        } else if (r.getString("error") != null) {
            state = FeedStatus.State.DOWN;
        } else if (lag.compareTo(options.lagWarn()) > 0) {
            state = FeedStatus.State.BEHIND;
            blockedBy = r.getInteger("oldest_pid") == null ? null : r.getInteger("oldest_pid").longValue();
        } else {
            state = FeedStatus.State.OK;
        }
        OffsetDateTime shippedAt = r.getOffsetDateTime("shipped_at");
        OffsetDateTime errorAt = r.getOffsetDateTime("error_at");
        return new FeedStatus(s.name(), state, shipped, r.getLong("waiting"), lag, r.getBoolean("backfill_done"), r.getLong("dropped"),
                r.getLong("orphans"), r.getString("holder"), shippedAt == null ? null : shippedAt.toInstant(), blockedBy, r.getString("error"),
                errorAt == null ? null : errorAt.toInstant());
    }

    // --- helpers

    private String epoch() {
        byte[] bytes = new byte[8];
        random.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private static String md5(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** {@code d} in milliseconds, the parameter of {@code $n::bigint * interval '1 millisecond'}. */
    private static long interval(Duration d) {
        return d.toMillis();
    }

    private static Duration min(Duration a, Duration b) {
        return a.compareTo(b) <= 0 ? a : b;
    }

    private static Duration max(Duration a, Duration b) {
        return a.compareTo(b) >= 0 ? a : b;
    }
}
