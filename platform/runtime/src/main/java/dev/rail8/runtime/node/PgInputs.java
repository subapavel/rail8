package dev.rail8.runtime.node;

import dev.rail8.core.node.Inputs;
import dev.rail8.runtime.pg.PgTx;
import io.vertx.core.Future;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * The Postgres {@link Inputs} on V42's {@code inputs} table and its sequence {@code input_holdings}, beside V14's {@code nodes},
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
     * another transaction holds is skipped. A released orphan keeps the wait it was granted with: its holder never used it.
     */
    private static final String ORPHANS = """
            with orphan as (select place, holding from inputs
                             where holder_node = $1 and holder_epoch = $2 and holder_attempt < $3 and holding <> all($4)
                               for update skip locked)
            update inputs i set holder_node = null, holder_epoch = null, holding = null, holder_attempt = null, holder_fence_ms = null
              from orphan o
             where i.place = o.place
            returning o.place, o.holding""";

    /**
     * The keys {@link #LOCK} locked, each with the revision claimed: granted when the row is in use, of that revision, a
     * connection's, free or held by an incarnation whose row is released or replaced (a lease that merely ran out keeps it), and
     * past its {@code free_after}. Each answers its wait: what the row kept from a forced handoff before, and at least the old
     * holder's fence when it takes the place from a holder released or replaced.
     */
    private static final String GRANT = """
            update inputs i set holder_node = $1, holder_epoch = $2, holding = nextval('input_holdings'), holder_attempt = $3,
                   holder_fence_ms = $4,
                   handoff_ms = case when i.holder_node is null then i.handoff_ms else greatest(i.handoff_ms, i.holder_fence_ms) end
              from unnest($5::text[], $6::text[]) c(place, revision)
             where i.place = c.place and i.revision = c.revision and not i.gone and i.mode = 'connection'
               and (i.free_after is null or i.free_after <= now())
               and (i.holder_node is null or not exists (select 1 from nodes n
                     where n.node = i.holder_node and n.epoch = i.holder_epoch and n.lease_until is not null))
            returning i.place, i.holding, i.handoff_ms""";

    /** A voluntary release by the exact holder and token: the next grant waits for nothing. */
    private static final String RELEASE = """
            update inputs set holder_node = null, holder_epoch = null, holding = null, holder_attempt = null, holder_fence_ms = null,
                   handoff_ms = 0
             where place = $1 and holder_node = $2 and holder_epoch = $3 and holding = $4""";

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
        Map<String, String> wanted = new TreeMap<>();
        for (Claim c : claims) wanted.putIfAbsent(c.place(), c.revision());
        Long[] used = adopted.toArray(Long[]::new);
        return PgTx.inTransaction(pool, conn -> conn.preparedQuery(BOUND).execute(Tuple.of(Long.toString(fenceMs)))
                .compose(bounded -> lock(conn, node, epoch, wanted))
                .compose(locked -> conn.preparedQuery(ORPHANS).execute(Tuple.of(node, epoch, attempt, used)).map(PgInputs::released)
                        .compose(released -> grant(conn, node, epoch, attempt, fenceMs, wanted, locked).map(granted -> new Tick(released, granted)))));
    }

    @Override public Future<Boolean> release(String node, long epoch, Holding holding) {
        return pool.preparedQuery(RELEASE).execute(Tuple.of(holding.place(), node, epoch, holding.token())).map(rows -> rows.rowCount() == 1);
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
    private static Future<List<String>> lock(SqlConnection conn, String node, long epoch, Map<String, String> wanted) {
        if (wanted.isEmpty()) return Future.succeededFuture(List.of());
        return conn.preparedQuery(LOCK).execute(Tuple.of(node, epoch, wanted.keySet().toArray(String[]::new))).map(rows -> {
            List<String> keys = new ArrayList<>();
            for (Row r : rows) keys.add(r.getString(0));
            return keys;
        });
    }

    /** Grants among {@code locked} — and only those — what {@link #GRANT} allows; none locked, nothing sent. */
    private static Future<List<Grant>> grant(SqlConnection conn, String node, long epoch, long attempt, long fenceMs, Map<String, String> wanted,
                                             List<String> locked) {
        if (locked.isEmpty()) return Future.succeededFuture(List.of());
        String[] places = locked.toArray(String[]::new);
        String[] revisions = locked.stream().map(wanted::get).toArray(String[]::new);
        return conn.preparedQuery(GRANT).execute(Tuple.of(node, epoch, attempt, fenceMs, places, revisions)).map(rows -> {
            List<Grant> granted = new ArrayList<>();
            for (Row r : rows) granted.add(new Grant(new Holding(r.getString(0), r.getLong(1)), Duration.ofMillis(r.getLong(2))));
            return granted;
        });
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
