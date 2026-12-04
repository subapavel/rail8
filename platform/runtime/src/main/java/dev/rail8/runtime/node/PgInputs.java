package dev.rail8.runtime.node;

import dev.rail8.core.node.Inputs;
import dev.rail8.runtime.pg.PgTx;
import io.vertx.core.Future;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * The Postgres {@link Inputs} on V42's {@code inputs} table and its sequence {@code input_holdings}, beside V14's {@code nodes},
 * on the node's pool. Time is the database's.
 *
 * <p>A tick is one transaction. Its first statement locks the claimant's own row in {@code nodes} {@code for key share}, which
 * conflicts with the {@code for update} a join of the same node id takes first, and then the claimed rows {@code for update skip
 * locked}, in key order; it answers the keys it locked. Then the incarnation's holdings that the node has not adopted are
 * released. Then the last statement grants only the keys the first one locked, reading a snapshot taken after those locks:
 * a join or a claimant that committed meanwhile is seen and never overwritten, and a join that came after waits for this
 * transaction and then stamps what it granted. A renew does not wait for the key share: it changes no key.
 *
 * @since 0.1
 */
public final class PgInputs implements Inputs {

    /** The claimant's own row first, live and of its epoch, then the claimed rows, skipping those another claimant has locked. */
    private static final String LOCK = """
            select i.place
              from (select 1 from nodes where node = $1 and epoch = $2 and lease_until is not null for key share) me, inputs i
             where i.place = any($3)
             order by i.place
               for update of i skip locked""";

    /** The incarnation's holdings it has not adopted: the orphans of answers it never took. */
    private static final String ORPHANS = """
            with orphan as (select place, holding from inputs where holder_node = $1 and holder_epoch = $2 and holding <> all($3) for update)
            update inputs i set holder_node = null, holder_epoch = null, holding = null
              from orphan o
             where i.place = o.place
            returning o.place, o.holding""";

    /**
     * The keys {@link #LOCK} locked, each with the revision claimed: granted when the row is in use, of that revision, a
     * connection's, free or held by an incarnation whose row is released or replaced (a lease that merely ran out keeps it), and
     * past its {@code free_after}.
     */
    private static final String GRANT = """
            update inputs i set holder_node = $1, holder_epoch = $2, holding = nextval('input_holdings')
              from unnest($3::text[], $4::text[]) c(place, revision)
             where i.place = c.place and i.revision = c.revision and not i.gone and i.mode = 'connection'
               and (i.free_after is null or i.free_after <= now())
               and (i.holder_node is null or not exists (select 1 from nodes n
                     where n.node = i.holder_node and n.epoch = i.holder_epoch and n.lease_until is not null))
            returning i.place, i.holding""";

    private static final String RELEASE = """
            update inputs set holder_node = null, holder_epoch = null, holding = null
             where place = $1 and holder_node = $2 and holder_epoch = $3 and holding = $4""";

    private final Pool pool;

    public PgInputs(Pool pool) {
        this.pool = Objects.requireNonNull(pool, "pool");
    }

    @Override public Future<Tick> tick(String node, long epoch, List<Claim> claims, Set<Long> adopted) {
        Objects.requireNonNull(node, "node");
        Map<String, String> wanted = new TreeMap<>();
        for (Claim c : claims) wanted.putIfAbsent(c.place(), c.revision());
        Long[] used = adopted.toArray(Long[]::new);
        return PgTx.inTransaction(pool, conn -> lock(conn, node, epoch, wanted)
                .compose(locked -> conn.preparedQuery(ORPHANS).execute(Tuple.of(node, epoch, used)).map(PgInputs::holdings)
                        .compose(released -> grant(conn, node, epoch, wanted, locked).map(granted -> new Tick(released, granted)))));
    }

    @Override public Future<Boolean> release(String node, long epoch, Holding holding) {
        return pool.preparedQuery(RELEASE).execute(Tuple.of(holding.place(), node, epoch, holding.token())).map(rows -> rows.rowCount() == 1);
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
    private static Future<List<Holding>> grant(SqlConnection conn, String node, long epoch, Map<String, String> wanted, List<String> locked) {
        if (locked.isEmpty()) return Future.succeededFuture(List.of());
        String[] places = locked.toArray(String[]::new);
        String[] revisions = locked.stream().map(wanted::get).toArray(String[]::new);
        return conn.preparedQuery(GRANT).execute(Tuple.of(node, epoch, places, revisions)).map(PgInputs::holdings);
    }

    private static List<Holding> holdings(RowSet<Row> rows) {
        List<Holding> holdings = new ArrayList<>();
        for (Row r : rows) holdings.add(new Holding(r.getString(0), r.getLong(1)));
        return holdings;
    }
}
