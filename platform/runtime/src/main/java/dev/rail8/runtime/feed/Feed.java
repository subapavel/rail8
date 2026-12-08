package dev.rail8.runtime.feed;

import dev.rail8.api.Timer;
import dev.rail8.core.audit.Actor;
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
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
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
 * ClickHouse stores once. Rows from before the {@code tx} column existed are shipped once by a walk over the primary key. Every
 * send renews the lease and reads the origin first. Rows ClickHouse refuses halve the range, down to the one transaction that
 * {@code error} then names; {@link #skip} moves past it. One transaction above {@link #BATCH_BYTES} is sent alone in several bodies.
 *
 * <p>A changed history (a promoted standby, a restore to a point in time, a move that keeps the counter, or ClickHouse holding a
 * {@code tx} above what was shipped) starts the stream again: in one statement a new origin, a new epoch, no planned range and
 * {@code undo_at}; once the lease and the insert's time-out have passed since by the database's clock, so that every send begun
 * before has ended, the stream's {@code undo} removes from ClickHouse what the rows above {@code shipped} wrote (above what had
 * shipped before a rebuild, when that is more), and those rows ship again. A database restored into a new cluster whose counter is behind {@code shipped} stops the stream until {@link #renumber}.
 * Nothing on a message's thread calls this class or shares its connections.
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
    /** How {@code error} starts when ClickHouse refuses one transaction: {@link #skip} moves past it only then. */
    static final String REFUSED_TX = "ClickHouse refuses transaction ";
    /** How {@code error} starts when ClickHouse refuses one row of the backfill: {@link #skip} moves past it only then. */
    static final String REFUSED_ROW = "ClickHouse refuses the backfill's row ";
    /** How long {@link #renumber} waits for the lock that changes the stream's table. */
    static final Duration RENUMBER_LOCK = Duration.ofSeconds(2);

    /** The ClickHouse schema files, in order of their version. */
    static final List<String> SCHEMA = List.of("V1__history.sql", "V2__step_path.sql");

    /** A table the schema creates, and the column of the message's arrival its time to live counts from. */
    record Aged(String table, String column) {}

    /** Every table the schema creates: each keeps a message's rows {@link FeedOptions#historyMaxAge()} after its arrival. */
    static final List<Aged> AGED = List.of(new Aged("message_rows", "arrived_at"), new Aged("message_arrivals", "started_at"),
            new Aged("message_attempts", "arrived_at"));

    private static final System.Logger LOG = System.getLogger(Feed.class.getName());
    private static final Pattern NAME = Pattern.compile("[a-z_][a-z0-9_]{0,62}");
    /** Where ClickHouse's message names the row it refused, counted from 1. */
    private static final Pattern AT_ROW = Pattern.compile("\\(at row (\\d+)\\)");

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
            "message_rows",
            List.of("alter table message_rows delete where tx > {shipped}", "alter table message_arrivals delete where tx > {shipped}",
                    "alter table message_attempts delete where tx > {shipped}"),
            List.of("alter table message_rows update tx = 0 where tx > 0", "alter table message_arrivals update tx = 0 where tx > 0",
                    "alter table message_attempts update tx = 0 where tx > 0"),
            20_000);

    private final Pool pool;
    private final Pool builds;
    private final FeedTarget target;
    private final Clock clock;
    private final Timer timer;
    private final String nodeId;
    private final Map<String, FeedStream> streams;
    private final FeedOptions options;
    private final long batchBytes;
    private final SecureRandom random = new SecureRandom();
    private final AtomicBoolean stopping = new AtomicBoolean();
    private final List<Thread> loops = new ArrayList<>();
    private final Map<String, Promise<Void>> wakes = new LinkedHashMap<>();
    /** The streams whose ClickHouse this feed compared with what it shipped since it took their lease and Postgres last started. */
    private final Set<String> checked = ConcurrentHashMap.newKeySet();
    /** When the Postgres server this feed last talked to started; a new start (a restart, a restore) checks every stream again. */
    private String started;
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
        this(pool, builds, target, clock, timer, nodeId, streams, options, BATCH_BYTES);
    }

    /** As the public constructor, with the most bytes of rows a batch holds in memory: a test's smaller bound. */
    Feed(Pool pool, Pool builds, FeedTarget target, Clock clock, Timer timer, String nodeId, List<FeedStream> streams, FeedOptions options,
         long batchBytes) {
        if (batchBytes < 1) throw new IllegalArgumentException("batchBytes must be at least 1, was " + batchBytes);
        this.batchBytes = batchBytes;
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

    /**
     * The stream's row in {@code feed_streams} as the lease returned it, with what the round needs to know beside it: whether the
     * wait after a changed history is over, whether this node held a live lease before, whether both indexes are valid.
     */
    record State(long shipped, Long pending, String epoch, String origin, boolean backfillDone, String backfillKey, String backfillPending,
                 OffsetDateTime undoAt, boolean waited, long rebuilt, boolean kept, boolean indexed) {}

    /** Where the database stands, and when its server started. */
    record Where(long horizon, String origin, String started) {}

    /**
     * One batch read into memory: its rows, the end of its range, how many of its rows ship without the row they waited for, the
     * key of its last row, its transactions and every row's key in order; {@code big} when its first transaction alone is above
     * the bound (then it holds no rows), {@code more} when the bound cut it short.
     */
    record Batch(Buffer rows, long count, long hi, long orphans, String lastKey, List<Long> txs, List<String> keys, boolean big, boolean more) {}

    /** A send that did not go: the round's outcome, and ClickHouse's refusal of the rows when that is why. */
    private record NotSent(Outcome outcome, TargetFailure refusal) {}

    /** One round of the stream named {@code stream}, on the caller's thread, which may block: a test's. */
    Outcome round(String stream) {
        return round(stream(stream));
    }

    /** One round of {@code s}, on the caller's thread, which may block: the loop's. */
    private Outcome round(FeedStream s) {
        State st = lease(s);
        if (st == null) return Outcome.LOST;
        Where where = where();
        synchronized (this) {
            if (!where.started().equals(started)) {
                started = where.started();
                checked.clear();
            }
        }
        if (!st.kept()) checked.remove(s.name());
        if (st.origin() == null) {
            if (!update(s, "origin = $3", "origin is null", where.origin())) return Outcome.LOST;
        } else if (!st.origin().equals(where.origin())) {
            if (!sameSystem(st.origin(), where.origin()) && where.horizon() <= st.shipped()) {
                fail(s, "the database was restored into a new cluster (origin " + st.origin() + ", now " + where.origin()
                        + ") whose transaction ids are behind what the feed shipped: nothing ships until POST /admin/feed/" + s.name() + "/renumber");
                return Outcome.FAILED;
            }
            return recover(s, st, where.origin(), "the database's history changed under the feed (origin " + st.origin() + ", now " + where.origin() + ")");
        }
        if (!st.indexed() && !indexes(s)) return Outcome.IDLE;
        if (!schemaApplied) applySchema();
        if (st.undoAt() == null && !checked.contains(s.name())) {
            long known = Math.max(st.pending() != null ? st.pending() : st.shipped(), st.rebuilt());
            long held = target.maxTx(s.target()).await();
            if (held > known) {
                return recover(s, st, where.origin(), "ClickHouse holds transaction " + held + ", above the " + known
                        + " the feed shipped: the database was restored to an earlier state");
            }
            checked.add(s.name());
        }
        if (st.undoAt() != null) {
            if (!st.waited()) return Outcome.IDLE;
            for (String undo : s.undo()) {
                // each statement under a lease just renewed: a node that lost the lease while a mutation ran sends no further one
                // after another node has finished the undo and shipped again
                State now = lease(s);
                if (now == null || now.undoAt() == null || !now.undoAt().isEqual(st.undoAt()) || now.shipped() != st.shipped()) {
                    return Outcome.LOST;
                }
                target.apply(List.of(undo.replace("{shipped}", Long.toString(undoneAbove(st))))).await();
            }
            if (!update(s, "undo_at = null, error = null, error_at = null", "undo_at = $3 and shipped = $4", st.undoAt(), st.shipped())) {
                return Outcome.LOST;
            }
            checked.add(s.name());
            return Outcome.FULL;   // the rows above shipped wait to ship again
        }
        String origin = where.origin();
        Outcome cursor = shipCursor(s, st, where, origin);
        if (cursor == Outcome.LOST || cursor == Outcome.FAILED) return cursor;
        Outcome backfill = st.backfillDone() ? Outcome.IDLE : shipBackfill(s, st, origin);
        if (backfill == Outcome.LOST || backfill == Outcome.FAILED) return backfill;
        return cursor == Outcome.FULL || backfill == Outcome.FULL ? Outcome.FULL : Outcome.IDLE;
    }

    /**
     * Starts the stream again after its history changed, in one statement: the database's origin, a new epoch, no planned range,
     * {@code undo_at} now, and {@code why} in {@code error}. Nothing ships until the undo is done. {@code rebuilt} stays: it is in
     * the restored row only when the rebuild came before the change, so every row at or below it had shipped before the rebuild
     * and is history Postgres may no longer hold; the undo keeps it.
     */
    private Outcome recover(FeedStream s, State st, String origin, String why) {
        LOG.log(System.Logger.Level.WARNING, "feed stream " + s.name() + ": " + why);
        boolean done = update(s, "origin = $3, epoch = $4, pending = null, undo_at = now(), error = $5, error_at = now()",
                "origin is not distinct from $6", origin, epoch(),
                kept(why + ": the rows above " + undoneAbove(st) + " are removed from ClickHouse and shipped again"), st.origin());
        checked.remove(s.name());
        return done ? Outcome.IDLE : Outcome.LOST;
    }

    /** The undo removes the rows above this: what the stream shipped, or what it had shipped before a rebuild when that is more. */
    private static long undoneAbove(State st) {
        return Math.max(st.shipped(), st.rebuilt());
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
        long orphans = batch.orphans();
        if (batch.big()) {
            // one transaction above the bound: sent alone, in bodies cut between rows, each read anew so no read is open during a send;
            // a body's token names its first and last row, so a body cut differently after rows were deleted is never taken for one sent
            String from = null;
            Batch part;
            do {
                part = read(s, partRange(s, from != null), from == null ? Tuple.of(batch.hi()) : Tuple.of(batch.hi(), from), null);
                if (part.count() == 0) break;
                NotSent no = send(s, st, origin, token + ":" + md5(part.keys().getFirst()) + ":" + md5(part.lastKey()), part.rows());
                if (no != null) return no.refusal() == null ? no.outcome() : refusedTransaction(s, batch.hi(), part, no.refusal());
                orphans += part.orphans();
                from = part.lastKey();
            } while (part.more());
        } else if (batch.count() > 0) {
            NotSent no = send(s, st, origin, token, batch.rows());
            if (no != null) return no.refusal() == null ? no.outcome() : refused(s, shipped, batch, no.refusal());
        }
        if (!update(s, "shipped = $4, pending = null, shipped_at = now(), error = null, error_at = null, orphans = orphans + $5,"
                        + " rebuilt = case when rebuilt <= $4 then 0 else rebuilt end",
                "shipped = $3 and pending = $4", shipped, batch.hi(), orphans)) {
            return Outcome.LOST;
        }
        return batch.count() >= s.batchRows() || batch.more() ? Outcome.FULL : Outcome.IDLE;
    }

    /**
     * ClickHouse refused rows of the planned range {@code (shipped, batch.hi]}: a range of several transactions is planned anew as
     * its lower half, under a token of its own, and the next round sends that; one transaction stands, and {@code error} names it.
     */
    private Outcome refused(FeedStream s, long shipped, Batch batch, TargetFailure refusal) {
        List<Long> txs = batch.txs();
        if (txs.size() == 1) return refusedTransaction(s, batch.hi(), batch, refusal);
        long lower = txs.get(txs.size() / 2 - 1);
        boolean planned = update(s, "pending = $4, error = $5, error_at = now()", "shipped = $3 and pending = $6", shipped, lower,
                kept("ClickHouse refuses rows of the transactions above " + shipped + " up to " + batch.hi() + ", now sent up to " + lower
                        + " alone: " + message(refusal)), batch.hi());
        return planned ? Outcome.IDLE : Outcome.LOST;
    }

    /** ClickHouse refused the one transaction {@code tx}, of whose rows {@code sent} were in the refused body: {@code error} names it. */
    private Outcome refusedTransaction(FeedStream s, long tx, Batch sent, TargetFailure refusal) {
        fail(s, REFUSED_TX + tx + " (row " + refusedRow(sent, refusal) + "): " + message(refusal));
        return Outcome.FAILED;
    }

    /** The key of the row ClickHouse's message names in {@code sent}; the first row's when it names none. */
    private static String refusedRow(Batch sent, TargetFailure refusal) {
        Matcher at = AT_ROW.matcher(String.valueOf(refusal.getMessage()));
        int row = at.find() ? Integer.parseInt(at.group(1)) : 1;
        return sent.keys().get(row >= 1 && row <= sent.keys().size() ? row - 1 : 0);
    }

    private Outcome shipBackfill(FeedStream s, State st, String origin) {
        String from = st.backfillKey();
        Batch batch;
        String planned = st.backfillPending();
        if (planned != null) {
            batch = read(s, backfillRange(s, from != null, true), from == null ? Tuple.of(planned) : Tuple.of(planned, from), null);
        } else {
            batch = read(s, backfillRange(s, from != null, false) + " limit " + s.batchRows(), from == null ? Tuple.tuple() : Tuple.of(from), null);
            if (batch.count() == 0) {
                return update(s, "backfill_done = true", "backfill_key is not distinct from $3 and backfill_pending is null", from)
                        ? Outcome.IDLE : Outcome.LOST;
            }
            planned = batch.lastKey();
            if (!update(s, "backfill_pending = $4", "backfill_key is not distinct from $3 and backfill_pending is null", from, planned)) {
                return Outcome.LOST;
            }
        }
        if (batch.count() == 0) {   // the planned rows are gone (retention): move on
            return update(s, "backfill_key = $3, backfill_pending = null", "backfill_pending = $3", planned) ? Outcome.FULL : Outcome.LOST;
        }
        String token = s.name() + ":" + origin + ":" + st.epoch() + ":b:" + md5(from == null ? "" : from) + ":" + md5(planned);
        NotSent no = send(s, st, origin, token, batch.rows());
        if (no != null) {
            if (no.refusal() == null) return no.outcome();
            if (batch.count() == 1) {
                fail(s, REFUSED_ROW + planned + ": " + message(no.refusal()));
                return Outcome.FAILED;
            }
            String lower = batch.keys().get((int) (batch.count() / 2) - 1);
            return update(s, "backfill_pending = $4, error = $5, error_at = now()", "backfill_pending = $3", planned, lower,
                    kept("ClickHouse refuses rows of the backfill up to " + planned + ", now sent up to " + lower + " alone: " + message(no.refusal())))
                    ? Outcome.IDLE : Outcome.LOST;
        }
        if (!update(s, "backfill_key = $3, backfill_pending = null, orphans = orphans + $4, error = null, error_at = null", "backfill_pending = $3",
                planned, batch.orphans())) {
            return Outcome.LOST;
        }
        return Outcome.FULL;
    }

    /**
     * Takes or renews the lease of {@code s} by the database's clock; null when another node holds it. The answer says whether
     * this node held a live lease before, whether the wait after a changed history is over, and whether both indexes are valid.
     */
    private State lease(FeedStream s) {
        pool.preparedQuery("insert into feed_streams (stream, epoch) values ($1, $2) on conflict do nothing")
                .execute(Tuple.of(s.name(), epoch())).await();
        RowSet<Row> rows = pool.preparedQuery("""
                        with prev as (select holder = $2 and lease_until >= now() as kept from feed_streams where stream = $1)
                        update feed_streams set holder = $2, lease_until = now() + $3::bigint * interval '1 millisecond'
                         where stream = $1 and (holder = $2 or holder is null or lease_until < now())
                        returning shipped, pending, epoch, origin, backfill_done, backfill_key, backfill_pending, undo_at, rebuilt,
                                  coalesce(undo_at + $4::bigint * interval '1 millisecond' <= now(), false) as waited,
                                  coalesce((select kept from prev), false) as kept,
                                  (select count(*) from pg_index i join pg_class c on c.oid = i.indexrelid
                                    where c.relname in ($5, $6) and i.indisvalid) = 2 as indexed""")
                .execute(Tuple.of(s.name(), nodeId, interval(options.lease()), interval(options.lease().plus(options.timeout())),
                        s.table() + "_tx", s.table() + "_untxed")).await();
        if (rows.size() == 0) return null;
        Row r = rows.iterator().next();
        return new State(r.getLong("shipped"), r.getLong("pending"), r.getString("epoch"), r.getString("origin"),
                r.getBoolean("backfill_done"), r.getString("backfill_key"), r.getString("backfill_pending"), r.getOffsetDateTime("undo_at"),
                r.getBoolean("waited"), r.getLong("rebuilt"), r.getBoolean("kept"), r.getBoolean("indexed"));
    }

    /** The horizon, the origin and when the server started, in one statement. */
    private Where where() {
        Row r = pool.query("""
                        select pg_snapshot_xmin(pg_current_snapshot())::text::bigint as horizon,
                               (select system_identifier from pg_control_system())::text || '/'
                                 || substr(pg_walfile_name(pg_current_wal_insert_lsn()), 1, 8) as origin,
                               pg_postmaster_start_time()::text as started""")
                .execute().await().iterator().next();
        return new Where(r.getLong("horizon"), r.getString("origin"), r.getString("started"));
    }

    /** Whether two origins name one database system: their system identifiers, before the {@code /}, are the same. */
    private static boolean sameSystem(String a, String b) {
        return a.substring(0, a.indexOf('/')).equals(b.substring(0, b.indexOf('/')));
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

    /** The rows of the one transaction {@code $1}, after the key {@code $2} when {@code from}, in the order of the key. */
    private static String partRange(FeedStream s, boolean from) {
        return " where r.tx = $1" + (from ? " and (" + keyColumns(s) + ") > " + typedKey(s, "$2") : "") + " order by " + keyColumns(s);
    }

    private static String backfillRange(FeedStream s, boolean from, boolean upTo) {
        StringBuilder where = new StringBuilder(" where r.tx is null");
        String key = "(" + keyColumns(s) + ")";
        if (upTo) where.append(" and ").append(key).append(" <= ").append(typedKey(s, "$1"));
        if (from) where.append(" and ").append(key).append(" > ").append(typedKey(s, upTo ? "$2" : "$1"));
        return where.append(" order by ").append(keyColumns(s)).toString();
    }

    /** The key in the JSON text of parameter {@code param} as a row of the key's own types, to compare with the key's columns. */
    private static String typedKey(FeedStream s, String param) {
        return "(select " + s.key().stream().map(k -> "k." + k).collect(Collectors.joining(", ")) + " from jsonb_populate_record(null::"
                + s.table() + ", " + param + "::text::jsonb) k)";
    }

    private static String keyColumns(FeedStream s) {
        return s.key().stream().map(k -> "r." + k).collect(Collectors.joining(", "));
    }

    /**
     * Reads the rows {@code range} selects into one buffer, in a read-only transaction that ends before anything is sent. With an
     * {@code end}, a range of the cursor: the batch ends after the last transaction read whole once the next row would pass the
     * batch's bytes, and a first transaction above them gives a batch that is {@code big} and holds no rows. Without, the batch
     * ends after the last row that fits; a first row above the bound fails the round.
     */
    private Batch read(FeedStream s, String range, Tuple args, Long end) {
        boolean whole = end != null;
        boolean more = false, big = false;
        String sql = "select r.tx, " + s.json() + " as line, " + (s.holdBack() == null ? "false" : "(" + s.holdBack() + ")") + " as orphan, "
                + "json_build_object(" + s.key().stream().map(k -> "'" + k + "', r." + k).collect(Collectors.joining(", ")) + ")::text as key"
                + " from " + s.table() + " r" + range;
        Buffer rows = Buffer.buffer();
        long count = 0, orphans = 0, hi = 0;
        String lastKey = null;
        List<Long> txs = new ArrayList<>();
        List<String> keys = new ArrayList<>();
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
                        if (whole && rowTx != currentTx) {
                            wholeBytes = rows.length();
                            wholeCount = count;
                            wholeOrphans = orphans;
                            wholeTx = currentTx;
                            currentTx = rowTx;
                            txs.add(rowTx);
                        }
                        if ((long) rows.length() + line.length + 1 > batchBytes) {
                            more = true;
                            if (whole && wholeCount == 0) {
                                big = true;
                                hi = currentTx;
                            } else if (whole) {
                                rows = rows.slice(0, wholeBytes);
                                count = wholeCount;
                                orphans = wholeOrphans;
                                hi = wholeTx;
                                txs.removeLast();
                                keys = new ArrayList<>(keys.subList(0, Math.toIntExact(wholeCount)));
                            } else if (count == 0) {
                                throw new IllegalStateException("one row of " + s.name() + " is above the batch's " + batchBytes + " bytes");
                            }
                            break read;
                        }
                        rows.appendBytes(line).appendByte((byte) '\n');
                        count++;
                        if (Boolean.TRUE.equals(r.getBoolean("orphan"))) orphans++;
                        lastKey = r.getString("key");
                        keys.add(lastKey);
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
        if (big) return new Batch(Buffer.buffer(), 0, hi, 0, null, List.of(hi), List.of(), true, true);
        return new Batch(rows, count, !whole ? 0 : more ? hi : end, orphans, lastKey, txs, keys, false, more);
    }

    /**
     * Inserts {@code rows} under {@code token}, after renewing the lease and reading the origin again: nothing is sent without the
     * lease, with an origin other than {@code origin}, in an epoch other than the round's {@code st}, or while an undo waits. Null when the rows went. A failure other than a
     * refusal of the rows is written to {@code error}; a refusal is the caller's to handle.
     */
    private NotSent send(FeedStream s, State round, String origin, String token, Buffer rows) {
        State st = lease(s);
        if (st == null || st.undoAt() != null || !round.epoch().equals(st.epoch()) || !origin.equals(st.origin())
                || !origin.equals(where().origin())) {
            return new NotSent(Outcome.LOST, null);
        }
        try {
            target.insert(s.target(), token, rows).await();
            return null;
        } catch (RuntimeException failed) {
            TargetFailure t = failed instanceof TargetFailure f ? f : failed.getCause() instanceof TargetFailure f ? f : null;
            if (t != null && t.refused()) return new NotSent(Outcome.FAILED, t);
            fail(s, message(failed));
            return new NotSent(Outcome.FAILED, null);
        }
    }

    private static String message(Throwable failed) {
        return failed.getMessage() == null ? failed.toString() : failed.getMessage();
    }

    private void fail(FeedStream s, String error) {
        update(s, "error = $3, error_at = now()", "true", kept(error));
    }

    /** {@code error} cut to {@link #ERROR_MAX}. */
    private static String kept(String error) {
        return error.length() > ERROR_MAX ? error.substring(0, ERROR_MAX) : error;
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

    /**
     * Applies each ClickHouse schema file above the version the target records, in order, and records it; then sets the time to
     * live of every table to {@link FeedOptions#historyMaxAge()}, without rewriting a part: once a run of the feed.
     */
    private void applySchema() {
        int version = target.schemaVersion().await();
        for (int i = version; i < SCHEMA.size(); i++) {
            List<String> statements = new ArrayList<>(statements(SCHEMA.get(i)));
            statements.add("insert into schema_version values (" + (i + 1) + ", now())");
            target.apply(statements).await();
        }
        target.apply(ttl(options.historyMaxAge())).await();
        schemaApplied = true;
    }

    /** The statements that make every table of the schema keep a message's rows {@code age} after its arrival, in whole days. */
    static List<String> ttl(Duration age) {
        return AGED.stream().map(a -> "alter table " + a.table() + " modify ttl toDateTime(" + a.column() + ") + toIntervalDay(" + age.toDays()
                + ") settings materialize_ttl_after_modify = 0").toList();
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
        return onThread("rail8-feed-status", () -> {
            List<FeedStatus> all = new ArrayList<>();
            for (FeedStream s : streams.values()) all.add(seen(s).status());
            return all;
        });
    }

    /**
     * Where the stream named {@code stream} stands, as a reader needs it: one read of {@code feed_streams}, with the database's
     * origin read in the same statement, and one count bounded by {@link FeedOptions#gapMax()} plus one. Works on every node.
     */
    public Future<Gap> gap(String stream) {
        FeedStream s = stream(stream);
        return onThread("rail8-feed-gap", () -> {
            Seen seen = seen(s);
            FeedStatus st = seen.status();
            boolean usable = seen.indexed() && st.backfillDone() && st.waiting() <= options.gapMax()
                    && st.state() != FeedStatus.State.RECOVERING && st.state() != FeedStatus.State.RENUMBERED;
            return new Gap(st.shipped(), st.waiting(), seen.since(), usable, st.state());
        });
    }

    /** A stream's status, the {@code created_at} of its oldest waiting row (null when none waits), and whether its index on tx is valid. */
    private record Seen(FeedStatus status, Instant since, boolean indexed) {}

    /** Whether the index named by the status's third parameter is valid; a scalar subquery, read once a statement. */
    private static final String INDEXED = "coalesce((select i.indisvalid from pg_index i join pg_class c on c.oid = i.indexrelid where c.relname = $3), false)";

    private Seen seen(FeedStream s) {
        // until the index on tx is valid, the two reads of the stream's table would scan all of it: they are skipped
        RowSet<Row> rows = pool.preparedQuery("select f.*, now() as db_now, " + INDEXED + " as indexed,"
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
            return new Seen(new FeedStatus(s.name(), FeedStatus.State.BEHIND, 0, 0, Duration.ZERO, false, 0, 0, null, null, null, "not started yet", null),
                    null, false);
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
        if (r.getOffsetDateTime("undo_at") != null) {
            state = FeedStatus.State.RECOVERING;
        } else if (origin != null && !origin.equals(originNow)) {
            state = sameSystem(origin, originNow) || r.getLong("horizon") > shipped ? FeedStatus.State.RECOVERING : FeedStatus.State.RENUMBERED;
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
        FeedStatus status = new FeedStatus(s.name(), state, shipped, r.getLong("waiting"), lag, r.getBoolean("backfill_done"), r.getLong("dropped"),
                r.getLong("orphans"), r.getString("holder"), shippedAt == null ? null : shippedAt.toInstant(), blockedBy, r.getString("error"),
                errorAt == null ? null : errorAt.toInstant());
        return new Seen(status, oldest == null ? null : oldest.toInstant(), r.getBoolean("indexed"));
    }

    // --- the operator's calls

    /**
     * The audit row of an operator's call, in the statement of its change: a CTE {@code a} over the changed rows {@code f}, which
     * return {@code stream}; {@code detail} adds to the detail's {@code stream}, {@code call} and {@code remote}; {@code $p} on are
     * the actor's name, remote, user, way in and credential ({@link #actor}).
     */
    private static String audit(String call, String detail, int p) {
        return "a as (insert into audit (at, actor, action, subject, detail, user_id, via, credential)"
                + " select now(), $" + p + ", 'feed.repair', 'feed/' || f.stream, jsonb_build_object('stream', f.stream, 'call', '" + call + "'"
                + detail + ", 'remote', $" + (p + 1) + "::text), $" + (p + 2) + ", $" + (p + 3) + ", $" + (p + 4) + " from f)";
    }

    /** {@code args} with the actor's name, remote, user, way in and credential added, as {@link #audit} reads them. */
    private static Tuple actor(Tuple args, Actor by) {
        return args.addValue(by.name()).addValue(by.remote()).addValue(by.userOrNull()).addValue(by.via()).addValue(by.credential().orElse(null));
    }

    /**
     * Ships every row Postgres holds of the stream named {@code stream} again: {@code shipped} 0, no planned range, the backfill from
     * its start, a new epoch. ClickHouse keeps what it holds, so {@code rebuilt} keeps the end of what had been shipped, and the
     * check of ClickHouse's largest {@code tx} does not take those rows for a restore; it returns to 0 once {@code shipped} passes
     * it again. Audited as {@code feed.repair} by {@code by}, in the same statement. Refused with {@link IllegalStateException} while
     * the stream has not started, is {@code RECOVERING} or {@code RENUMBERED}.
     */
    public Future<Void> rebuild(String stream, Actor by) {
        FeedStream s = stream(stream);
        return onThread("rail8-feed-rebuild", () -> {
            long n = pool.preparedQuery("with f as (update feed_streams set shipped = 0, pending = null, backfill_done = false, backfill_key = null,"
                            + " backfill_pending = null, epoch = $2, rebuilt = greatest(rebuilt, coalesce(pending, shipped)), error = null, error_at = null"
                            + " where stream = $1 and undo_at is null and origin = " + ORIGIN + " returning stream), "
                            + audit("rebuild", "", 3) + " select count(*) from f")
                    .execute(actor(Tuple.of(s.name(), epoch()), by)).await().iterator().next().getLong(0);
            if (n != 1) throw new IllegalStateException("the stream " + s.name() + " has not started, or its history changed: it cannot be rebuilt now");
            LOG.log(System.Logger.Level.WARNING, "feed stream " + s.name() + " is rebuilt: every row Postgres holds ships again");
            return null;
        });
    }

    /** The database's origin, as an SQL expression. */
    private static final String ORIGIN = "((select system_identifier from pg_control_system())::text || '/'"
            + " || substr(pg_walfile_name(pg_current_wal_insert_lsn()), 1, 8))";

    /**
     * After a restore into a new cluster ({@code RENUMBERED}): sets {@code tx} to 0 in every ClickHouse table the stream fills, so
     * readers keep seeing those rows below {@code shipped}; then, in one transaction under a lock timeout of {@link #RENUMBER_LOCK},
     * drops and adds the stream table's {@code tx} column with its default, which rewrites no row and leaves every row's {@code tx}
     * null, starts the stream from 0 with the backfill from its start, a new epoch and the database's origin, and audits the call as
     * {@code feed.repair} by {@code by}. Everything ships once more. Refused with {@link IllegalStateException} in every other state.
     */
    public Future<Void> renumber(String stream, Actor by) {
        FeedStream s = stream(stream);
        return onThread("rail8-feed-renumber", () -> {
            RowSet<Row> rows = pool.preparedQuery("select origin, shipped, " + ORIGIN + " as origin_now,"
                    + " pg_snapshot_xmin(pg_current_snapshot())::text::bigint as horizon from feed_streams where stream = $1").execute(Tuple.of(s.name())).await();
            Row r = rows.size() == 0 ? null : rows.iterator().next();
            String origin = r == null ? null : r.getString("origin");
            if (origin == null || origin.equals(r.getString("origin_now")) || sameSystem(origin, r.getString("origin_now"))
                    || r.getLong("horizon") > r.getLong("shipped")) {
                throw new IllegalStateException("the stream " + s.name() + " is not RENUMBERED: nothing to renumber");
            }
            target.apply(s.renumber()).await();
            SqlConnection conn = pool.getConnection().await();
            try {
                Transaction tx = conn.begin().await();
                try {
                    conn.query("set local lock_timeout = '" + RENUMBER_LOCK.toMillis() + "ms'").execute().await();
                    conn.query("alter table " + s.table() + " drop column tx").execute().await();
                    conn.query("alter table " + s.table() + " add column tx bigint").execute().await();
                    conn.query("alter table " + s.table() + " alter column tx set default (pg_current_xact_id()::text::bigint)").execute().await();
                    long n = conn.preparedQuery("with f as (update feed_streams set shipped = 0, pending = null, backfill_done = false, backfill_key = null,"
                                    + " backfill_pending = null, epoch = $2, origin = " + ORIGIN + ", undo_at = null, rebuilt = 0, error = null, error_at = null"
                                    + " where stream = $1 and origin = $3 returning stream), " + audit("renumber", "", 4) + " select count(*) from f")
                            .execute(actor(Tuple.of(s.name(), epoch(), origin), by)).await().iterator().next().getLong(0);
                    if (n != 1) throw new IllegalStateException("the stream " + s.name() + " changed while it was renumbered: try again");
                    tx.commit().await();
                } catch (RuntimeException failed) {
                    tx.rollback().otherwiseEmpty().await();
                    throw failed;
                }
            } finally {
                conn.close().await();
            }
            LOG.log(System.Logger.Level.WARNING, "feed stream " + s.name() + " is renumbered: every row Postgres holds ships again");
            return null;
        });
    }

    /**
     * Moves past the one transaction, or the one row of the backfill, that ClickHouse refuses and {@code error} names: {@code shipped}
     * (or the backfill's place) moves past it, and its rows are added to {@code dropped}; audited as {@code feed.repair} by
     * {@code by}, with the rows, in the same statement. Refused with {@link IllegalStateException} when the stream does not stand
     * at such a refusal.
     */
    public Future<Void> skip(String stream, Actor by) {
        FeedStream s = stream(stream);
        return onThread("rail8-feed-skip", () -> {
            RowSet<Row> at = pool.preparedQuery("select shipped, pending from feed_streams where stream = $1 and starts_with(error, $2)")
                    .execute(Tuple.of(s.name(), REFUSED_TX)).await();
            Row r = at.size() == 0 ? null : at.iterator().next();
            if (r != null && r.getLong("pending") != null) {
                // the rows of the planned range, on the index over tx: all of them are of the one transaction it ends with
                long n = pool.preparedQuery("with n as (select count(*) as rows, min(r.tx) as low from " + s.table() + " r where r.tx > $3 and r.tx <= $4),"
                                + " f as (update feed_streams set shipped = $4, pending = null, shipped_at = now(), dropped = dropped + (select rows from n),"
                                + "   error = null, error_at = null"
                                + "   where stream = $1 and shipped = $3 and pending = $4 and starts_with(error, $2) and (select low from n) = $4 returning stream), "
                                + audit("skip", ", 'rows', (select rows from n)", 5) + " select count(*) from f")
                        .execute(actor(Tuple.of(s.name(), REFUSED_TX, r.getLong("shipped"), r.getLong("pending")), by)).await().iterator().next().getLong(0);
                if (n == 1) {
                    LOG.log(System.Logger.Level.WARNING, "feed stream " + s.name() + ": transaction " + r.getLong("pending") + " ClickHouse refused is skipped");
                    return null;
                }
            }
            long n = pool.preparedQuery("with f as (update feed_streams set backfill_key = backfill_pending, backfill_pending = null, dropped = dropped + 1,"
                            + " error = null, error_at = null where stream = $1 and backfill_pending is not null and starts_with(error, $2) returning stream), "
                            + audit("skip", ", 'rows', 1", 3) + " select count(*) from f")
                    .execute(actor(Tuple.of(s.name(), REFUSED_ROW), by)).await().iterator().next().getLong(0);
            if (n != 1) throw new IllegalStateException("the stream " + s.name() + " does not stand at a transaction or a row ClickHouse refuses");
            LOG.log(System.Logger.Level.WARNING, "feed stream " + s.name() + ": a row of the backfill ClickHouse refused is skipped");
            return null;
        });
    }

    /** Whether this feed has a stream named {@code name}. */
    public boolean has(String name) {
        return streams.containsKey(name);
    }

    /** The stream named {@code name}; {@link NoSuchElementException} when there is none. */
    private FeedStream stream(String name) {
        FeedStream s = streams.get(name);
        if (s == null) throw new NoSuchElementException("no feed stream " + name);
        return s;
    }

    /** Runs {@code work} on a virtual thread of its own, which may block; its result or its failure completes the future. */
    private static <T> Future<T> onThread(String name, Callable<T> work) {
        Promise<T> done = Promise.promise();
        Thread.ofVirtual().name(name).start(() -> {
            try {
                done.complete(work.call());
            } catch (Exception failed) {
                done.fail(failed);
            }
        });
        return done.future();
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
