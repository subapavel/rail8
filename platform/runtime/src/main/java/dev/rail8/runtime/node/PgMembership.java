package dev.rail8.runtime.node;

import dev.rail8.api.Timer;
import dev.rail8.core.node.Membership;
import dev.rail8.runtime.db.Deadlines;
import dev.rail8.runtime.db.PgConnect;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.pgclient.PgConnection;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The Postgres {@link Membership} on V14's {@code nodes} table, over one dedicated connection that is not the
 * pool's: a renew never waits behind the node's own statements for a pooled connection, and the pool's load never delays it. The
 * leases are measured by the database clock. A renew is one statement — the renew and what it found together — and releases
 * nothing; a release asks for expired rows only, so a renew and a release racing on two connections are serialised by the row
 * lock and exactly one of them wins; it locks them {@code for update}, so a grant of an exclusive input to one of them (V42)
 * commits before the release or finds the row released. A join is one transaction. A node id never seen is inserted as epoch 1, and that is all;
 * when the row exists already (also one another join inserted meanwhile), the old row is locked {@code for update}, the node's
 * own unheld work items moved to no earlier than the previous incarnation's lease end ({@code old lease_until}: its fence closed
 * by then whatever lease it ran under), the old incarnation's holdings of exclusive inputs (V42) stamped free with no grant
 * before that end, the row's epoch bumped and its lease started. A grant to the old incarnation locks this row {@code for key
 * share}, which the join's lock waits for: the stamp, a later statement, sees every grant that committed before it, and a grant
 * that came after finds the new epoch and grants nothing.
 *
 * <p>{@link #PgMembership(SqlConnection)} works on the connection it is given, its caller's to close; {@link #connecting} opens
 * its own on the first call and again on the call after it closed (Postgres restarted, the connection reset), so a node whose
 * renews failed for a while renews again once the database is back; {@link #reconnect} — asked by the node lease of a renew
 * unanswered half a lease after its send — closes it at once, failing the calls on it, so a renew hung on a black-holed
 * connection is not waited for: the next call opens another. A given connection is never reconnected (its caller's). {@link
 * #close} closes it and fails every later call.
 *
 * <p>A membership from the five-argument {@link #connecting} bounds each call: one not answered within the bound after it was made
 * fails with a {@link java.util.concurrent.TimeoutException} and reconnects, so a join, a renew, a release or a count on a
 * connection whose server went silent never waits without a limit.
 *
 * @since 0.1
 */
public final class PgMembership implements Membership {

    /** The old row, locked for the rest of the join: a grant to the old incarnation holds it {@code for key share} until it commits. */
    private static final String LOCK_OLD = "select 1 from nodes where node = $1 for update";

    /**
     * The old incarnation's holdings, free; no grant before its lease end (null: a released row), and the next grant waits for the
     * old holder's fence on its own monotonic clock, at least what an earlier forced handoff left: a forced handoff.
     */
    private static final String STAMP = "update inputs set holder_node = null, holder_epoch = null, holding = null, holder_attempt = null,"
            + " holder_fence_ms = null, handoff_ms = greatest(handoff_ms, holder_fence_ms),"
            + " free_after = (select lease_until from nodes where node = $1) where holder_node = $1";

    /**
     * The node's own unheld items wait for its previous incarnation's lease to end — that incarnation's fence closed half its own
     * lease before, a lease the new one need not share; the old row locked for the rest of the join. No old row, or a released one
     * ({@code lease_until} null), moves nothing.
     */
    private static final String RERUN_AFTER_OLD_LEASE = """
            with old as (select lease_until from nodes where node = $1 for update)
            update work set available_at = greatest(available_at, (select lease_until from old))
             where locked_by = $1 and held_at is null and exists (select 1 from old where lease_until is not null)""";

    /**
     * A node id never seen: its row inserted as epoch 1, its lease started, its peer address ($3, null: none) written (V18). No row
     * answered: the row exists, also when another join inserted it meanwhile (the insert waited for that join's commit).
     */
    private static final String FIRST = "insert into nodes(node, epoch, lease_until, peer_address) values ($1, 1, now() + make_interval(secs => $2), $3)"
            + " on conflict (node) do nothing returning epoch";

    /** The locked row's epoch bumped and its lease started; its peer address ($3, null: none) overwriting the last (V18). */
    private static final String BUMP = "update nodes set epoch = epoch + 1, lease_until = now() + make_interval(secs => $2), peer_address = $3"
            + " where node = $1 returning epoch";

    /**
     * Renews and reports in one statement: the SELECT reads the rows as they were before the UPDATE, so the renewing row is counted
     * by {@code me}; the live others' peer addresses and epochs come as three arrays in the same order (node, address, epoch), the
     * address-less left out (the epochs bound a holder's repl links).
     */
    private static final String RENEW = """
            with me as (update nodes set lease_until = now() + make_interval(secs => $3)
                         where node = $1 and epoch = $2 and lease_until is not null returning node),
            peers as (select node, peer_address, epoch from nodes where node <> $1 and lease_until >= now() and peer_address is not null)
            select (select count(*) from me) = 1,
                   ((select count(*) from me) + (select count(*) from nodes where node <> $1 and lease_until >= now()))::int,
                   array(select node from nodes where node <> $1 and lease_until < now() order by node),
                   array(select node from peers order by node), array(select peer_address from peers order by node),
                   array(select epoch from peers order by node)""";

    /**
     * The expired rows locked {@code for update} first, which waits for a grant holding one {@code for key share}: a grant to an
     * incarnation commits before its release or not at all.
     */
    private static final String RELEASE = """
            with expired as (select node from nodes where node = any($1) and lease_until < now() for update)
            update nodes n set lease_until = null from expired e where n.node = e.node returning n.node""";

    private static final String OTHERS = "select count(*)::int from nodes where node <> $1 and lease_until >= now()";

    private final Supplier<Future<SqlConnection>> connector;   // null: the one connection given
    private final String peerAddress;                           // null: none (a node without the peer link's address)
    private final Timer timer;                                  // null: the calls are not bounded
    private final Duration bound;                               // the longest a call waits; meaningful with a timer
    private Future<SqlConnection> connection;                   // guarded by this: null until the next call connects
    private boolean closed;                                     // guarded by this
    private volatile Map<String, String> peers = Map.of();      // the last renew's answer
    private volatile Map<String, Long> epochs = Map.of();       // the same renew's: the live peers' epochs
    private volatile long epoch;                                // the last join's answer

    /** A membership on {@code connection}, dedicated to it; closing it is the caller's. Its joins write no peer address. */
    public PgMembership(SqlConnection connection) {
        this(connection, null);
    }

    /**
     * A membership on {@code connection}, dedicated to it; closing it is the caller's. Its joins write {@code peerAddress}
     * ({@code host:port}, where this node's peer link listens; null: none) into the node's row (V18).
     */
    public PgMembership(SqlConnection connection, String peerAddress) {
        this.connector = null;
        this.peerAddress = peerAddress;
        this.timer = null;
        this.bound = null;
        this.connection = Future.succeededFuture(Objects.requireNonNull(connection, "connection"));
    }

    private PgMembership(Supplier<Future<SqlConnection>> connector, String peerAddress, Timer timer, Duration bound) {
        this.connector = connector;
        this.peerAddress = peerAddress;
        this.timer = timer;
        this.bound = bound;
    }

    /** A membership on a connection of its own to {@code options}, opened on the first call and again after it closed; no peer address. */
    public static PgMembership connecting(Vertx vertx, PgConnectOptions options) {
        return connecting(vertx, options, null);
    }

    /**
     * A membership on a connection of its own to {@code options}, opened on the first call and again after it closed; its joins
     * write {@code peerAddress} (null: none).
     */
    public static PgMembership connecting(Vertx vertx, PgConnectOptions options, String peerAddress) {
        Objects.requireNonNull(vertx, "vertx");
        Objects.requireNonNull(options, "options");
        return new PgMembership(() -> PgConnection.connect(vertx, options).map(c -> c), peerAddress, null, null);
    }

    /**
     * As {@link #connecting(Vertx, PgConnectOptions, String)}, and every call fails and reconnects when it has not answered
     * {@code bound} after it was made, on {@code timer}.
     */
    public static PgMembership connecting(Vertx vertx, PgConnectOptions options, String peerAddress, Timer timer, Duration bound) {
        Objects.requireNonNull(vertx, "vertx");
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(timer, "timer");
        if (!Objects.requireNonNull(bound, "bound").isPositive()) throw new IllegalArgumentException("bound " + bound + " must be positive");
        return new PgMembership(() -> PgConnect.open(vertx, options, timer, bound).map(c -> c), peerAddress, timer, bound);
    }

    @Override public Future<Long> join(String node, Duration lease) {
        Tuple joining = Tuple.of(node, seconds(lease), peerAddress);
        return call("the join", conn -> conn.begin().compose(tx -> conn.preparedQuery(FIRST).execute(joining)
                .compose(first -> first.size() == 1 ? Future.succeededFuture(first) : conn.preparedQuery(LOCK_OLD).execute(Tuple.of(node))
                        .compose(locked -> conn.preparedQuery(RERUN_AFTER_OLD_LEASE).execute(Tuple.of(node)))
                        .compose(moved -> conn.preparedQuery(STAMP).execute(Tuple.of(node)))
                        .compose(stamped -> conn.preparedQuery(BUMP).execute(joining)))
                .compose(rows -> tx.commit().map(rows.iterator().next().getLong(0)).onSuccess(e -> epoch = e),
                        failure -> tx.rollback().transform(rolledBack -> Future.<Long>failedFuture(failure)))));
    }

    @Override public Future<Renewal> renew(String node, long epoch, Duration lease) {
        return call("the renew", conn -> conn.preparedQuery(RENEW).execute(Tuple.of(node, epoch, seconds(lease)))).map(rows -> {
            Row r = rows.iterator().next();
            String[] nodes = r.getArrayOfStrings(3);
            String[] addresses = r.getArrayOfStrings(4);
            Long[] incarnations = r.getArrayOfLongs(5);
            Map<String, String> peers = new HashMap<>();
            Map<String, Long> epochs = new HashMap<>();
            for (int i = 0; i < nodes.length; i++) {
                peers.put(nodes[i], addresses[i]);
                epochs.put(nodes[i], incarnations[i]);
            }
            this.epochs = epochs;
            Renewal renewal = new Renewal(r.getBoolean(0), r.getInteger(1), List.of(r.getArrayOfStrings(2)), peers);
            this.peers = renewal.peers();
            return renewal;
        });
    }

    /** The epoch the last join answered; 0 before one did. */
    public long epoch() {
        return epoch;
    }

    /**
     * Where {@code node}'s peer link listens as the last answered renew found it ({@link Renewal#peers}): empty for this node, a
     * node whose lease ran out or that was released, one without an address, and before the first renew answered.
     */
    public Optional<String> peerAddress(String node) {
        return Optional.ofNullable(peers.get(node));
    }

    /**
     * {@code node}'s epoch as the last answered renew found it — a lower bound of its incarnation (a later join raises it) — or 0
     * when it did not answer one: this node, one whose lease ran out, was released or has no address, and before the first renew.
     */
    public long epochOf(String node) {
        return epochs.getOrDefault(node, 0L);
    }

    @Override public Future<List<String>> release(List<String> peers) {
        return call("the release", conn -> conn.preparedQuery(RELEASE).execute(Tuple.tuple().addArrayOfString(peers.toArray(String[]::new))))
                .map(PgMembership::nodes);
    }

    /** The members other than {@code node} whose lease runs now. */
    public Future<Integer> others(String node) {
        return call("the count of the other members", conn -> conn.preparedQuery(OTHERS).execute(Tuple.of(node))).map(rows -> rows.iterator().next().getInteger(0));
    }

    /** Drops the connection {@link #connecting} opened, failing the calls on it — closed once it opened, if it is opening; the next call opens another. */
    @Override public void reconnect() {
        Future<SqlConnection> dropped;
        synchronized (this) {
            dropped = connection;
        }
        if (dropped != null) drop(dropped);
    }

    /** Closes {@code used}, a connection {@link #connecting} opened, and opens another for the next call unless one has replaced it already. */
    private void drop(Future<SqlConnection> used) {
        synchronized (this) {
            if (connector == null) return;   // the given connection is its caller's
            if (connection == used) connection = null;
        }
        used.onSuccess(SqlConnection::close);
    }

    /** Closes the connection {@link #connecting} opened (one given to the constructor is its caller's); every later call fails. */
    public Future<Void> close() {
        Future<SqlConnection> open;
        synchronized (this) {
            closed = true;
            open = connector == null ? null : connection;
            connection = null;
        }
        return open == null ? Future.succeededFuture() : open.transform(c -> c.succeeded() ? c.result().close() : Future.succeededFuture());
    }

    /** {@code statement} on the connection of the next call, bounded when this membership has a timer: at the bound that connection is dropped. */
    private <T> Future<T> call(String what, Function<SqlConnection, Future<T>> statement) {
        Future<SqlConnection> used = connection();
        Future<T> answer = used.compose(statement);
        return timer == null ? answer : Deadlines.within(timer, bound, answer, what + " on the membership connection", () -> drop(used));
    }

    /** The connection of the next call: the one given, the one open, or a new one once the last closed. */
    private synchronized Future<SqlConnection> connection() {
        if (closed) return Future.failedFuture(new IllegalStateException("the membership is closed"));
        if (connection == null) {
            Future<SqlConnection> opening = connector.get();
            connection = opening;
            opening.onComplete(conn -> conn.closeHandler(gone -> dropped(opening)), failed -> dropped(opening));
        }
        return connection;
    }

    /** The connection {@code gone} closed or never opened: the next call opens another. */
    private synchronized void dropped(Future<SqlConnection> gone) {
        if (connection == gone) connection = null;
    }

    private static List<String> nodes(RowSet<Row> rows) {
        List<String> nodes = new ArrayList<>();
        for (Row r : rows) nodes.add(r.getString(0));
        return nodes;
    }

    private static double seconds(Duration d) {
        return d.toNanos() / 1e9;
    }
}
