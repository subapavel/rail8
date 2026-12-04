package dev.rail8.runtime.node;

import dev.rail8.api.adapter.Mode;
import dev.rail8.core.node.Inputs;
import dev.rail8.core.node.Schedule;
import dev.rail8.runtime.pg.PgTx;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * The Postgres {@link Inputs} on V42's and V43's {@code inputs} table and its sequence {@code input_holdings}, beside V14's {@code nodes},
 * on the node's pool. Time is the database's.
 *
 * <p>A tick is one transaction, which the server ends once it has run for the claimant's fence from its first statement (its
 * {@code transaction_timeout}, idle time between statements included), so a tick the node abandoned keeps its locks and its
 * connection no longer than that; one that still commits after the node gave up on it releases nothing a later call granted. Its first
 * statement after that locks the claimant's own row in {@code nodes} {@code for key share}, which conflicts with the {@code for
 * update} a join of the same node id takes first, and then the claimed rows {@code for update skip locked},
 * in key order; it answers the keys it locked. Then the incarnation's holdings that the node has not adopted, granted by an
 * earlier call than this one, are released, skipping those another transaction holds (a later tick releases them). Then the last
 * statement grants only the keys the first one locked, reading a snapshot taken after those locks: a join or a claimant that
 * committed meanwhile is seen and never overwritten, and a join that came after waits for this transaction. A renew and a peer's
 * release do not wait for the key share: they change no key. So a grant can still go to an incarnation a peer released while it
 * ran; that holder is fenced already, and whoever takes the place from it next waits for its fence.
 *
 * @since 0.1
 */
public final class PgInputs implements Inputs {

    /** The server ends the tick's transaction once it has run this long, in ms ($1, text). */
    private static final String BOUND = "select set_config('transaction_timeout', $1, true)";

    /** The claimant's own row first, live and of its epoch, then the claimed rows, skipping those another claimant has locked. */
    private static final String LOCK = """
            select i.place
              from (select 1 from nodes where node = $1 and epoch = $2 and lease_until is not null for key share) me, inputs i
             where i.place = any($3)
             order by i.place
               for update of i skip locked""";

    /**
     * The incarnation's holdings that it has not adopted and that an earlier call granted: the orphans of answers it never took. One
     * another transaction holds is skipped. A released orphan keeps the wait it was granted with: its holder never used it; and a
     * run now its grant consumed is pending again.
     */
    private static final String ORPHANS = """
            with orphan as (select place, holding from inputs
                             where holder_node = $1 and holder_epoch = $2 and holder_attempt < $3 and holding <> all($4)
                               for update skip locked)
            update inputs i set holder_node = null, holder_epoch = null, holding = null, holder_attempt = null, holder_fence_ms = null,
                   run_now = i.run_now or i.round_run_now, round_run_now = false
              from orphan o
             where i.place = o.place
            returning o.place, o.holding""";

    /**
     * The keys {@link #LOCK} locked, each with the revision and mode claimed: granted when the row is in use, of that revision and
     * mode, free or held by an incarnation whose row is released or replaced (a lease that merely ran out keeps it), past its
     * {@code free_after}, and, in rounds, with a run now pending or not paused and due. Each answers its wait: what the row kept
     * from a forced handoff before, and at least the old holder's fence when it takes the place from a holder released or
     * replaced. A grant in rounds starts its round now and consumes a pending run now, answering the plan, schedule, last slot,
     * start, pause and whether it consumed one.
     */
    private static final String GRANT = """
            update inputs i set holder_node = $1, holder_epoch = $2, holding = nextval('input_holdings'), holder_attempt = $3,
                   holder_fence_ms = $4,
                   handoff_ms = case when i.holder_node is null then i.handoff_ms else greatest(i.handoff_ms, i.holder_fence_ms) end,
                   started_at = case when c.mode = 'rounds' then now() else i.started_at end,
                   round_run_now = c.mode = 'rounds' and i.run_now,
                   run_now = c.mode <> 'rounds' and i.run_now
              from unnest($5::text[], $6::text[], $7::text[]) c(place, revision, mode)
             where i.place = c.place and i.revision = c.revision and not i.gone and i.mode = c.mode
               and (i.free_after is null or i.free_after <= now())
               and (i.holder_node is null or not exists (select 1 from nodes n
                     where n.node = i.holder_node and n.epoch = i.holder_epoch and n.lease_until is not null))
               and (c.mode <> 'rounds' or i.run_now or (not i.paused and i.next_at <= now()))
            returning i.place, i.holding, i.handoff_ms, i.mode, i.plan, i.schedule, i.last_slot, i.started_at, i.paused, i.round_run_now""";

    /** How long until the next round of an {@code inputs} row {@code i} is due, in ms: none while a run now is pending or it is due. */
    private static final String WAIT_MS = "case when i.run_now then 0 else greatest(ceil(extract(epoch from (i.next_at - now())) * 1000), 0) end::bigint";

    /** The rows in rounds among the places $1 claimed at the revisions $2, in use: when each one's next round is due. */
    private static final String DUE = """
            select i.place, %s, i.paused, i.run_now
              from inputs i, unnest($1::text[], $2::text[]) c(place, revision)
             where i.place = c.place and i.revision = c.revision and i.mode = 'rounds' and not i.gone""".formatted(WAIT_MS);

    /**
     * A voluntary release by the exact holder and token: the next grant waits for nothing. It ran no round: a run now its grant
     * consumed is pending again.
     */
    private static final String RELEASE = """
            update inputs set holder_node = null, holder_epoch = null, holding = null, holder_attempt = null, holder_fence_ms = null,
                   handoff_ms = 0, run_now = run_now or round_run_now, round_run_now = false
             where place = $1 and holder_node = $2 and holder_epoch = $3 and holding = $4""";

    /**
     * The voluntary release of a round ($1 place, $2 node, $3 epoch, $4 token) with its result ($5 found, $6 delivered, $7 outcome,
     * $8 error): recorded, with the failures in a row. While the plan is still the grant's ($9), the last slot becomes $10 and
     * the next round is due at the next slot $11, or earlier: at once after a cut, and after a failure the backoff of 1, 2, 4,
     * 8, 16 and then 30 s by the failures in a row. Answers when the next round is due.
     */
    private static final String FINISH = """
            update inputs i set holder_node = null, holder_epoch = null, holding = null, holder_attempt = null, holder_fence_ms = null,
                   handoff_ms = 0, round_run_now = false,
                   last_start = i.started_at, last_end = now(), last_found = $5, last_delivered = $6, last_outcome = $7, last_error = left($8, 1000),
                   failures = case when $7 = 'failed' then i.failures + 1 else 0 end,
                   last_slot = case when i.plan = $9 then $10 else i.last_slot end,
                   next_at = case when i.plan <> $9 then i.next_at
                                  when $7 = 'cut' then least($11, now())
                                  when $7 = 'failed' then least($11, now() + make_interval(secs => case when i.failures >= 5 then 30 else power(2, i.failures) end))
                                  else $11 end
             where i.place = $1 and i.holder_node = $2 and i.holder_epoch = $3 and i.holding = $4
            returning %s, i.paused, i.run_now""".formatted(WAIT_MS);

    /**
     * The start barrier of flow $1 at revision $2, its exclusive place $3 (null for none): whether that place's row is in use by
     * that flow and revision; whether a row naming the flow under another revision is in use or held by a live incarnation; and
     * the longest wait such rows leave: a released or replaced holder's fence, and what a forced handoff left unanswered.
     */
    private static final String BARRIER = """
            select ($3::text is null or exists (select 1 from inputs where place = $3 and flow = $1 and revision = $2 and not gone)) as mine,
                   exists (select 1 from inputs i
                            where i.flow = $1 and i.revision <> $2
                              and (not i.gone or (i.holder_node is not null and exists (select 1 from nodes n
                                    where n.node = i.holder_node and n.epoch = i.holder_epoch and n.lease_until is not null)))) as held,
                   coalesce((select max(case when i.holder_node is null then i.handoff_ms else greatest(i.handoff_ms, i.holder_fence_ms) end)
                               from inputs i where i.flow = $1 and i.revision <> $2), 0) as wait_ms""";

    private final Pool pool;

    public PgInputs(Pool pool) {
        this.pool = Objects.requireNonNull(pool, "pool");
    }

    @Override public Future<Tick> tick(String node, long epoch, long attempt, Duration fence, List<Claim> claims, Set<Long> adopted) {
        Objects.requireNonNull(node, "node");
        long fenceMs = millis(Objects.requireNonNull(fence, "fence"));
        Map<String, Claim> wanted = new TreeMap<>();
        for (Claim c : claims) wanted.putIfAbsent(c.place(), c);
        Long[] used = adopted.toArray(Long[]::new);
        return PgTx.inTransaction(pool, conn -> conn.preparedQuery(BOUND).execute(Tuple.of(Long.toString(fenceMs)))
                .compose(bounded -> lock(conn, node, epoch, wanted))
                .compose(locked -> conn.preparedQuery(ORPHANS).execute(Tuple.of(node, epoch, attempt, used)).map(PgInputs::released)
                        .compose(released -> grant(conn, node, epoch, attempt, fenceMs, wanted, locked)
                                .compose(granted -> due(conn, wanted, granted).map(due -> new Tick(released, granted, due))))));
    }

    @Override public Future<Boolean> release(String node, long epoch, Holding holding) {
        return pool.preparedQuery(RELEASE).execute(Tuple.of(holding.place(), node, epoch, holding.token())).map(rows -> rows.rowCount() == 1);
    }

    @Override public Future<Optional<Due>> release(String node, long epoch, Holding holding, Round round, Result result) {
        Tuple args = Tuple.of(holding.place(), node, epoch, holding.token(), result.found(), result.delivered(),
                result.outcome().name().toLowerCase(Locale.ROOT), result.error()).addLong(round.plan())
                .addValue(utc(round.consumed())).addValue(utc(round.nextSlot()));
        return pool.preparedQuery(FINISH).execute(args).map(rows -> {
            if (rows.rowCount() != 1) return Optional.empty();
            Row r = rows.iterator().next();
            return Optional.of(new Due(holding.place(), Duration.ofMillis(r.getLong(0)), r.getBoolean(1), r.getBoolean(2)));
        });
    }

    @Override public Future<Optional<Duration>> barrier(String flow, String revision, @Nullable String place) {
        return barrier(pool, flow, revision, place);
    }

    /**
     * {@link Inputs#barrier} read on {@code client}: the work pool for a node that follows the records, the pool lock's own
     * connection for the node that deploys. One statement for both, so they answer alike.
     */
    public static Future<Optional<Duration>> barrier(SqlClient client, String flow, String revision, @Nullable String place) {
        Objects.requireNonNull(flow, "flow");
        Objects.requireNonNull(revision, "revision");
        return client.preparedQuery(BARRIER).execute(Tuple.of(flow, revision, place)).map(rows -> {
            Row r = rows.iterator().next();
            if (!r.getBoolean("mine") || r.getBoolean("held")) return Optional.empty();
            return Optional.of(Duration.ofMillis(r.getLong("wait_ms")));
        });
    }

    /** The claimed keys {@link #LOCK} locked; none asked, none locked, and nothing sent. */
    private static Future<List<String>> lock(SqlConnection conn, String node, long epoch, Map<String, Claim> wanted) {
        if (wanted.isEmpty()) return Future.succeededFuture(List.of());
        return conn.preparedQuery(LOCK).execute(Tuple.of(node, epoch, wanted.keySet().toArray(String[]::new))).map(rows -> {
            List<String> keys = new ArrayList<>();
            for (Row r : rows) keys.add(r.getString(0));
            return keys;
        });
    }

    /** Grants among {@code locked} — and only those — what {@link #GRANT} allows; none locked, nothing sent. */
    private static Future<List<Grant>> grant(SqlConnection conn, String node, long epoch, long attempt, long fenceMs, Map<String, Claim> wanted,
                                             List<String> locked) {
        if (locked.isEmpty()) return Future.succeededFuture(List.of());
        String[] places = locked.toArray(String[]::new);
        String[] revisions = locked.stream().map(p -> wanted.get(p).revision()).toArray(String[]::new);
        String[] modes = locked.stream().map(p -> mode(wanted.get(p).mode())).toArray(String[]::new);
        return conn.preparedQuery(GRANT).execute(Tuple.of(node, epoch, attempt, fenceMs, places, revisions, modes)).map(rows -> {
            List<Grant> granted = new ArrayList<>();
            for (Row r : rows) {
                Round round = null;
                if ("rounds".equals(r.getString("mode"))) {
                    round = Round.of(r.getLong("plan"), schedule(r.getString("schedule")), r.getOffsetDateTime("last_slot").toInstant(),
                            r.getOffsetDateTime("started_at").toInstant(), r.getBoolean("paused"), r.getBoolean("round_run_now"));
                }
                granted.add(new Grant(new Holding(r.getString(0), r.getLong(1)), Duration.ofMillis(r.getLong(2)), round));
            }
            return granted;
        });
    }

    /** {@link #DUE}'s reading of the claims in rounds not {@code granted}; none, nothing sent. */
    private static Future<List<Due>> due(SqlConnection conn, Map<String, Claim> wanted, List<Grant> granted) {
        Set<String> taken = new java.util.HashSet<>();
        for (Grant g : granted) taken.add(g.holding().place());
        List<Claim> read = wanted.values().stream().filter(c -> c.mode() == Mode.ROUNDS && !taken.contains(c.place())).toList();
        if (read.isEmpty()) return Future.succeededFuture(List.of());
        return conn.preparedQuery(DUE).execute(Tuple.of((Object) read.stream().map(Claim::place).toArray(String[]::new), (Object) read.stream().map(Claim::revision).toArray(String[]::new)))
                .map(rows -> {
                    List<Due> due = new ArrayList<>();
                    for (Row r : rows) due.add(new Due(r.getString(0), Duration.ofMillis(r.getLong(1)), r.getBoolean(2), r.getBoolean(3)));
                    return due;
                });
    }

    /**
     * Writes the rows of the exclusive inputs a deploy of package {@code pkg} runs, on {@code client}, in the deploy's
     * transaction: as {@link dev.rail8.core.node.InMemoryInputs#deploy} does, on the database's clock, which it reads first.
     * Every other row of the package's flows that is in use is gone and no longer paused; its pause moves to the row its flow
     * now has. Each row of {@code inputs} is made, or its flow, revision, mode and schedule replaced and its gone mark cleared,
     * its holding kept; a schedule that differs from the row's raises its plan and sets its last slot to the schedule's anchor
     * and its next round to the slot after it. A place not in rounds is not paused.
     */
    public static Future<Void> deploy(SqlClient client, String pkg, List<Placed> inputs) {
        Objects.requireNonNull(pkg, "pkg");
        return client.query("select now()").execute().compose(now -> {
            Instant at = now.iterator().next().getOffsetDateTime(0).toInstant();
            return client.preparedQuery(DEPLOY).execute(Tuple.of(pkg, inputs.stream().map(Placed::place).toArray(String[]::new),
                    inputs.stream().map(Placed::flow).toArray(String[]::new), inputs.stream().map(Placed::revision).toArray(String[]::new),
                    inputs.stream().map(i -> mode(i.mode())).toArray(String[]::new),
                    inputs.stream().map(i -> i.schedule() == null ? null : i.schedule().canonical()).toArray(String[]::new))
                    .addValue(inputs.stream().map(i -> i.schedule() == null ? null : utc(i.schedule().anchor(at))).toArray(OffsetDateTime[]::new))
                    .addValue(inputs.stream().map(i -> i.schedule() == null ? null : utc(i.schedule().next(i.schedule().anchor(at)))).toArray(OffsetDateTime[]::new)));
        }).mapEmpty();
    }

    /**
     * The rows of a deploy of package $1: the in-use rows of its flows not among the places $2 marked gone and unpaused, then
     * each of $2 (flows $3, revisions $4, modes $5, schedules $6, anchors $7, next rounds $8) upserted, carrying the pause of
     * a gone row of its flow. Every row of $2 is outside the set the first part changes, so no row changes twice.
     */
    private static final String DEPLOY = """
            with old as (select place, flow, paused from inputs
                          where starts_with(flow, $1 || '/') and not gone and place <> all($2::text[]) for update),
                 gone as (update inputs i set gone = true, paused = false from old where i.place = old.place returning old.flow, old.paused)
            insert into inputs (place, flow, revision, mode, schedule, last_slot, next_at, paused)
            select n.place, n.flow, n.revision, n.mode, n.schedule, n.last_slot, n.next_at,
                   n.mode = 'rounds' and coalesce((select bool_or(g.paused) from gone g where g.flow = n.flow), false)
              from unnest($2::text[], $3::text[], $4::text[], $5::text[], $6::text[], $7::timestamptz[], $8::timestamptz[])
                   n(place, flow, revision, mode, schedule, last_slot, next_at)
            on conflict (place) do update set flow = excluded.flow, revision = excluded.revision, mode = excluded.mode, gone = false,
                   schedule = excluded.schedule,
                   plan = inputs.plan + case when inputs.schedule is distinct from excluded.schedule then 1 else 0 end,
                   last_slot = case when inputs.schedule is distinct from excluded.schedule then excluded.last_slot else inputs.last_slot end,
                   next_at = case when inputs.schedule is distinct from excluded.schedule then excluded.next_at else inputs.next_at end,
                   paused = excluded.mode = 'rounds' and (inputs.paused or excluded.paused)""";

    /** The stored text of a mode. */
    public static String mode(Mode mode) {
        return mode.name().toLowerCase(Locale.ROOT);
    }

    /** A schedule from its canonical text, as stored. */
    private static Schedule schedule(String canonical) {
        return Schedule.parse(new JsonObject(canonical).getMap());
    }

    private static OffsetDateTime utc(Instant at) {
        return at.atOffset(ZoneOffset.UTC);
    }

    private static List<Holding> released(RowSet<Row> rows) {
        List<Holding> holdings = new ArrayList<>();
        for (Row r : rows) holdings.add(new Holding(r.getString(0), r.getLong(1)));
        return holdings;
    }

    /** {@code d} in whole milliseconds, rounded up: a fence is never recorded shorter than it is. */
    private static long millis(Duration d) {
        long ms = d.toMillis();
        return d.equals(Duration.ofMillis(ms)) ? ms : ms + 1;
    }
}
