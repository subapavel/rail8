package dev.rail8.runtime.deploy;

import dev.rail8.api.Secret;
import dev.rail8.core.audit.Actor;
import dev.rail8.runtime.queue.NotAdmittedException;
import dev.rail8.runtime.secret.SecretStore;
import io.vertx.core.Future;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The {@link FlowRecordStore} over the tables {@code deployed_flows}, {@code draining_flows}, {@code flow_connection_uses},
 * {@code ran}, {@code node_flows} and {@code node_reports}, the generation of {@code deploy_pool} and the rows of kinds
 * {@code flow} and {@code drain} of {@code secret_uses}, written through the secret store, which checks each flow's names. Its
 * stamps (when a row was written, a flow marked or remembered, a node reported, and the audit rows' {@code at}) come from its
 * clock, to the microsecond.
 *
 * <p>The pool's lock is the session advisory lock {@code (294, 0)}, the one the record per package takes too: one holder across
 * the pool, whichever store it writes. It is taken with {@code pg_try_advisory_lock} on a connection opened for the one holder and
 * never pooled; its reads and writes run on that connection, and closing it frees the lock, so a node that vanishes frees it once
 * the server sees the connection gone. Every other read runs on {@code pool}, each in one read-only transaction at repeatable read.
 *
 * <p>A flow's admission lock is the transaction advisory lock {@code (295, hashtext(flow))}. {@link #admit} takes it shared in the
 * caller's transaction, held until that ends; a mark's end takes it exclusive without waiting, and in a later statement, whose
 * snapshot follows the lock, deletes the mark only when no {@code work} row of the flow is left. So a mark never ends between a
 * message's admission and its commit.
 *
 * @since 0.5
 */
public final class PgFlowRecordStore implements FlowRecordStore {

    private static final String TRY_LOCK = "select pg_try_advisory_lock(294, 0)";
    private static final String UNLOCK = "select pg_advisory_unlock(294, 0)";
    private static final String SNAPSHOT = "set transaction isolation level repeatable read, read only";
    private static final String GENERATION = "select generation from deploy_pool";
    private static final String RAISE = "update deploy_pool set generation = generation + 1 where generation = $1 returning generation";

    private static final String FLOWS = "select flow, repository, root, commit, commit_at, commit_subject, content, delivery, written, deployed_at, deployed_by"
            + " from deployed_flows";
    private static final String MARKS = "select flow, repository, root, commit, content, marked, marked_at from draining_flows";
    private static final String USES = "select holder, flow, step, connection, direction, adapter, address, polled from flow_connection_uses";
    private static final String SECRET_USES = "select user_kind, user_id, name, kinds from secret_uses where user_kind in ('flow', 'drain')";

    /** Marks each flow of $1 whose row runs it at-least-once: its row copied, marked by generation $2 at $3. */
    private static final String MARK = "insert into draining_flows (flow, repository, root, commit, content, marked, marked_at)"
            + " select flow, repository, root, commit, content, $2, $3 from deployed_flows where delivery = 'at-least-once' and flow = any($1::text[])"
            + " returning flow";
    /** The uses of the rows of the flows of $1 copied to their drains. */
    private static final String MARK_USES = "insert into flow_connection_uses (holder, flow, step, connection, direction, adapter, address, polled)"
            + " select 'drain', flow, step, connection, direction, adapter, address, polled from flow_connection_uses where holder = 'flow' and flow = any($1::text[])";
    /** The secrets the rows of the flows of $1 use. */
    private static final String FLOW_SECRETS = "select user_id, name, kinds from secret_uses where user_kind = 'flow' and user_id = any($1::text[])";
    private static final String REVIVE = "delete from draining_flows where flow = any($1::text[])";
    private static final String REVIVE_USES = "delete from flow_connection_uses where holder = 'drain' and flow = any($1::text[])";
    private static final String DELETE_FLOWS = "delete from deployed_flows where flow = any($1::text[])";
    private static final String DELETE_FLOW_USES = "delete from flow_connection_uses where holder = 'flow' and flow = any($1::text[])";
    private static final String UPSERT = "insert into deployed_flows (flow, repository, root, commit, commit_at, commit_subject, content, delivery, written,"
            + " deployed_at, deployed_by) values ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11) on conflict (flow) do update set repository = excluded.repository,"
            + " root = excluded.root, commit = excluded.commit, commit_at = excluded.commit_at, commit_subject = excluded.commit_subject,"
            + " content = excluded.content, delivery = excluded.delivery, written = excluded.written, deployed_at = excluded.deployed_at,"
            + " deployed_by = excluded.deployed_by";
    private static final String USE = "insert into flow_connection_uses (holder, flow, step, connection, direction, adapter, address, polled)"
            + " values ('flow', $1, $2, $3, $4, $5, $6, $7)";
    /** Each flow of $1 remembered as deployed at $2, or its last line moved to $2. */
    private static final String RAN = "insert into ran (flow, first_at, last_at) select f, $2, $2 from unnest($1::text[]) as u(f)"
            + " on conflict (flow) do update set last_at = excluded.last_at";
    /** Forgets the oldest flows by their last line that have no row, until at most $1 are remembered, and moves {@code ran_since}. */
    private static final String FORGET = "with doomed as (select r.flow from ran r where not exists (select 1 from deployed_flows d where d.flow = r.flow)"
            + " order by r.last_at, r.flow collate \"C\" limit greatest((select count(*) from ran) - $1, 0)),"
            + " gone as (delete from ran where flow in (select flow from doomed) returning last_at)"
            + " update deploy_pool set ran_since = greatest(ran_since, (select max(last_at) from gone)) where exists (select 1 from gone)";
    private static final String COUNTS = "select (select count(*) from deployed_flows) as flows, (select count(*) from draining_flows) as marks";
    private static final String AUDIT = "insert into audit (at, actor, action, subject, detail, user_id, via, credential) values ($1, $2, $3, $4, $5, $6, $7, $8)";

    private static final String TRY_FLOW = "select pg_try_advisory_xact_lock(295, hashtext($1))";
    private static final String END = "delete from draining_flows where flow = $1 and not exists (select 1 from work where flow = $1)";
    /** The admission lock of each flow of $1, shared, once each and in hash order. */
    private static final String ADMIT_LOCK = "select pg_advisory_xact_lock_shared(295, h) from (select distinct hashtext(f) as h from unnest($1::text[]) as u(f) order by h) s";
    /** The flows of $1 that have neither a row that runs them at-least-once nor a mark. */
    private static final String REFUSED = "select distinct f from unnest($1::text[]) as u(f)"
            + " where not exists (select 1 from deployed_flows d where d.flow = f and d.delivery = 'at-least-once')"
            + " and not exists (select 1 from draining_flows m where m.flow = f)";

    private static final String RAN_SINCE = "select ran_since from deploy_pool";
    private static final String RAN_OF = "select flow, first_at, last_at from ran where flow = any($1::text[])";

    /** Whether the writing node's row carries the epoch $2 with a lease not released; locked so that a join of the node waits. */
    private static final String OWN = "select epoch = $2 and lease_until is not null from nodes where node = $1 for key share";
    private static final String SWEEP_FLOWS = "delete from node_flows f where f.node = $1 or not exists "
            + "(select 1 from nodes n where n.node = f.node and n.epoch = f.epoch and n.lease_until is not null)";
    private static final String SWEEP_REPORTS = "delete from node_reports r where r.node = $1 or not exists "
            + "(select 1 from nodes n where n.node = r.node and n.epoch = r.epoch and n.lease_until is not null)";
    private static final String NODE_FLOW = "insert into node_flows (node, flow, part, epoch, commit, written, state, reason, reported_at)"
            + " values ($1, $2, $3, $4, $5, $6, $7, $8, $9)";
    private static final String REPORT = "insert into node_reports (node, epoch, reported_at) values ($1, $2, $3)";
    /** Each node whose lease holds by the database clock, its report of its epoch, and its rows of flow $1 of that epoch. */
    private static final String NODES = "select n.node, r.reported_at, f.part, f.commit, f.written, f.state, f.reason from nodes n"
            + " left join node_reports r on r.node = n.node and r.epoch = n.epoch"
            + " left join node_flows f on f.node = n.node and f.epoch = n.epoch and f.flow = $1"
            + " where n.lease_until >= now() limit " + (2 * NODES_MAX + 2);

    private final Pool pool;
    private final Supplier<Future<SqlConnection>> connect;
    private final SecretStore secrets;
    private final Clock clock;
    private final long ranMax;

    /**
     * A store that remembers at most {@link #RAN_MAX} flows.
     *
     * @param pool    where every read but the lock's and every node's write go
     * @param connect opens a fresh connection for one holder of the pool's lock, its own to close
     * @param secrets where the secrets each flow and mark uses are written, each flow's names checked
     * @param clock   the store's stamps
     */
    public PgFlowRecordStore(Pool pool, Supplier<Future<SqlConnection>> connect, SecretStore secrets, Clock clock) {
        this(pool, connect, secrets, clock, RAN_MAX);
    }

    /** As the constructor above, remembering at most {@code ranMax} flows. */
    public PgFlowRecordStore(Pool pool, Supplier<Future<SqlConnection>> connect, SecretStore secrets, Clock clock, long ranMax) {
        this.pool = Objects.requireNonNull(pool, "pool");
        this.connect = Objects.requireNonNull(connect, "connect");
        this.secrets = Objects.requireNonNull(secrets, "secrets");
        this.clock = Objects.requireNonNull(clock, "clock");
        if (ranMax < 1) throw new IllegalArgumentException("the store remembers at least one flow");
        this.ranMax = ranMax;
    }

    /**
     * Admits the messages {@code tx} writes for {@code flows}: takes each flow's admission lock shared on {@code tx} until it ends,
     * then, in a later statement whose snapshot follows the locks, fails with {@link NotAdmittedException} when a flow has neither a
     * row that runs it at-least-once nor a mark. Both are sent before any reply. No flow: nothing is sent.
     */
    public Future<Void> admit(SqlClient tx, Collection<String> flows) {
        if (flows.isEmpty()) return Future.succeededFuture();
        Tuple asked = Tuple.of((Object) flows.toArray(String[]::new));
        Future<?> locked = tx.preparedQuery(ADMIT_LOCK).execute(asked);
        Future<RowSet<Row>> refused = tx.preparedQuery(REFUSED).execute(asked);
        return locked.compose(held -> refused).compose(rows -> {
            if (rows.rowCount() == 0) return Future.succeededFuture();
            TreeSet<String> gone = new TreeSet<>();
            rows.forEach(r -> gone.add(r.getString(0)));
            return Future.failedFuture(new NotAdmittedException(List.copyOf(gone)));
        });
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static OffsetDateTime at(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    @Override
    public Future<Long> generation() {
        return pool.query(GENERATION).execute().map(rows -> rows.iterator().next().getLong(0));
    }

    @Override
    public Future<Record> read() {
        return pool.withConnection(PgFlowRecordStore::snapshot);
    }

    /** The record, read on {@code conn} in one read-only transaction at repeatable read. */
    private static Future<Record> snapshot(SqlConnection conn) {
        return inSnapshot(conn, c -> c.query(GENERATION).execute().compose(gen -> c.query(FLOWS).execute()
                .compose(flows -> c.query(MARKS).execute()
                        .compose(marks -> c.query(USES).execute()
                                .compose(uses -> c.query(SECRET_USES).execute()
                                        .map(secretUses -> record(gen.iterator().next().getLong(0), flows, marks, uses, secretUses)))))));
    }

    /** {@code read} on {@code conn} in one read-only transaction at repeatable read, which then ends. */
    private static <T> Future<T> inSnapshot(SqlConnection conn, Function<SqlConnection, Future<T>> read) {
        return conn.begin().compose(tx -> conn.query(SNAPSHOT).execute().compose(set -> read.apply(conn))
                .compose(result -> tx.commit().map(result), failed -> tx.rollback().transform(rolledBack -> Future.<T>failedFuture(failed))));
    }

    /** The record of the rows of {@link #FLOWS}, {@link #MARKS}, {@link #USES} and {@link #SECRET_USES}. */
    private static Record record(long generation, RowSet<Row> flowRows, RowSet<Row> markRows, RowSet<Row> useRows, RowSet<Row> secretRows) {
        Map<String, List<Use>> uses = new HashMap<>();
        for (Row r : useRows) {
            uses.computeIfAbsent(r.getString("holder") + " " + r.getString("flow"), k -> new ArrayList<>()).add(new Use(r.getString("step"),
                    r.getString("connection"), r.getString("direction"), r.getString("adapter"), r.getBoolean("address"), Optional.ofNullable(r.getString("polled"))));
        }
        Map<String, Map<String, Set<Secret.Kind>>> used = new HashMap<>();
        for (Row r : secretRows) used.computeIfAbsent(r.getString(0) + " " + r.getString(1), k -> new TreeMap<>()).put(r.getString(2), kinds(r.getArrayOfStrings(3)));
        SortedMap<String, Flow> flows = new TreeMap<>();
        for (Row r : flowRows) {
            String flow = r.getString("flow");
            String key = Part.FLOW.id() + " " + flow;
            Deployed d = new Deployed(r.getString("repository"), r.getString("root"), r.getString("commit"), r.getOffsetDateTime("commit_at").toInstant(),
                    r.getString("commit_subject"), r.getString("content"), r.getString("delivery"), uses.getOrDefault(key, List.of()), used.getOrDefault(key, Map.of()));
            flows.put(flow, new Flow(flow, d, r.getLong("written"), r.getOffsetDateTime("deployed_at").toInstant(), r.getString("deployed_by")));
        }
        SortedMap<String, Mark> marks = new TreeMap<>();
        for (Row r : markRows) {
            String flow = r.getString("flow");
            String key = Part.DRAIN.id() + " " + flow;
            marks.put(flow, new Mark(flow, r.getString("repository"), r.getString("root"), r.getString("commit"), r.getString("content"), r.getLong("marked"),
                    r.getOffsetDateTime("marked_at").toInstant(), uses.getOrDefault(key, List.of()), used.getOrDefault(key, Map.of())));
        }
        return new Record(generation, flows, marks);
    }

    /** The kinds of a secret use as {@code secret_uses} stores them. */
    private static Set<Secret.Kind> kinds(String[] ids) {
        Set<Secret.Kind> kinds = EnumSet.noneOf(Secret.Kind.class);
        for (String id : ids) kinds.add(Secret.Kind.valueOf(id.toUpperCase(Locale.ROOT).replace('-', '_')));
        return kinds;
    }

    @Override
    public Future<Ran> ran(Collection<String> flows) {
        if (flows.size() > RAN_ASKED_MAX) return Future.failedFuture(new IllegalArgumentException("at most " + RAN_ASKED_MAX + " flows are asked about at once"));
        return pool.withConnection(conn -> inSnapshot(conn, c -> c.query(RAN_SINCE).execute().compose(since -> c.preparedQuery(RAN_OF)
                .execute(Tuple.of((Object) flows.toArray(String[]::new))).map(rows -> {
                    SortedMap<String, Span> known = new TreeMap<>();
                    for (Row r : rows) known.put(r.getString(0), new Span(r.getOffsetDateTime(1).toInstant(), r.getOffsetDateTime(2).toInstant()));
                    OffsetDateTime s = since.iterator().next().getOffsetDateTime(0);
                    return new Ran(Optional.ofNullable(s).map(OffsetDateTime::toInstant), known);
                }))));
    }

    @Override
    public Future<Optional<PoolLock>> lock() {
        return connect.get().compose(conn -> conn.query(TRY_LOCK).execute().compose(taken -> {
            if (!taken.iterator().next().getBoolean(0)) return conn.close().map(Optional.<PoolLock>empty());
            return snapshot(conn).map(read -> Optional.<PoolLock>of(new Held(conn, read)));
        }).recover(failed -> conn.close().transform(closed -> Future.<Optional<PoolLock>>failedFuture(failed))));
    }

    @Override
    public Future<Boolean> writeNode(String node, long epoch, List<NodeFlow> rows) {
        try {
            FlowRecordRules.checkPass(rows);
        } catch (IllegalArgumentException refused) {
            return Future.failedFuture(refused);
        }
        OffsetDateTime now = at(now());
        List<Tuple> inserts = rows.stream().map(r -> Tuple.of(node, r.flow(), r.part().id(), epoch, r.commit().orElse(null), r.written(), r.state().name(),
                r.reason().orElse(null), now)).toList();
        return pool.withTransaction(tx -> tx.preparedQuery(OWN).execute(Tuple.of(node, epoch)).compose(own -> {
            if (!own.iterator().hasNext() || !own.iterator().next().getBoolean(0)) return Future.succeededFuture(false);
            return tx.preparedQuery(SWEEP_FLOWS).execute(Tuple.of(node))
                    .compose(swept -> tx.preparedQuery(SWEEP_REPORTS).execute(Tuple.of(node)))
                    .compose(swept -> inserts.isEmpty() ? Future.succeededFuture() : tx.preparedQuery(NODE_FLOW).executeBatch(inserts))
                    .compose(written -> tx.preparedQuery(REPORT).execute(Tuple.of(node, epoch, now)))
                    .map(true);
        }));
    }

    @Override
    public Future<SortedMap<String, NodeReport>> nodes(String flow) {
        return pool.withConnection(conn -> inSnapshot(conn, c -> c.preparedQuery(NODES).execute(Tuple.of(flow)))).compose(rows -> {
            SortedMap<String, Optional<Instant>> reported = new TreeMap<>();
            Map<String, List<NodeFlow>> parts = new HashMap<>();
            for (Row r : rows) {
                String node = r.getString("node");
                OffsetDateTime at = r.getOffsetDateTime("reported_at");
                reported.put(node, Optional.ofNullable(at).map(OffsetDateTime::toInstant));
                List<NodeFlow> mine = parts.computeIfAbsent(node, n -> new ArrayList<>());
                if (r.getString("part") == null) continue;   // no row of the flow
                mine.add(new NodeFlow(flow, Part.of(r.getString("part")), Optional.ofNullable(r.getString("commit")), r.getLong("written"),
                        State.valueOf(r.getString("state")), Optional.ofNullable(r.getString("reason"))));
            }
            if (reported.size() > NODES_MAX) {
                return Future.failedFuture(new IllegalStateException("the pool has more than " + NODES_MAX + " live nodes, the most one read takes"));
            }
            SortedMap<String, NodeReport> reports = new TreeMap<>();
            reported.forEach((node, at) -> reports.put(node, new NodeReport(at, parts.get(node))));
            return Future.succeededFuture(reports);
        });
    }

    /** The pool's lock on its own connection: each write one transaction on it. */
    private final class Held implements PoolLock {
        private final SqlConnection conn;
        private final Record read;
        /** The generation the next write raises: the one read, then the one the last write committed. */
        private volatile long expected;

        Held(SqlConnection conn, Record read) {
            this.conn = conn;
            this.read = read;
            this.expected = read.generation();
        }

        @Override
        public Record record() {
            return read;
        }

        /**
         * {@code body} with the generation raised, in one transaction on the lock's connection, which commits when the body answers a
         * value and rolls back when it answers empty or fails; a generation that moved writes nothing and fails.
         */
        private <T> Future<Optional<T>> transaction(Function<Long, Future<Optional<T>>> body) {
            long from = expected;
            return conn.begin().compose(tx -> conn.preparedQuery(RAISE).execute(Tuple.of(from)).compose(raised -> {
                if (raised.rowCount() == 0) return Future.<Optional<T>>failedFuture(new IllegalStateException("the pool's generation is no longer " + from));
                return body.apply(raised.iterator().next().getLong(0));
            }).compose(result -> result.isPresent() ? tx.commit().map(result) : tx.rollback().map(result),
                    failed -> tx.rollback().transform(rolledBack -> Future.<Optional<T>>failedFuture(failed))));
        }

        @Override
        public Future<Long> write(String request, Actor by, List<Line> lines) {
            try {
                FlowRecordRules.checkLines(lines);
            } catch (IllegalArgumentException refused) {
                return Future.failedFuture(refused);
            }
            return transaction(next -> written(request, by, lines, next).map(Optional::of)).map(Optional::orElseThrow).onSuccess(next -> expected = next);
        }

        /** The statements of a write that raises the generation to {@code next}, in the order {@link PoolLock#write} gives. */
        private Future<Long> written(String request, Actor by, List<Line> lines, long next) {
            Instant now = now();
            String[] all = lines.stream().map(Line::flow).toArray(String[]::new);
            String[] marking = lines.stream().filter(l -> !l.bringsAtLeastOnce()).map(Line::flow).toArray(String[]::new);
            String[] reviving = lines.stream().filter(Line::bringsAtLeastOnce).map(Line::flow).toArray(String[]::new);
            String[] removed = lines.stream().filter(l -> l.deployed().isEmpty()).map(Line::flow).toArray(String[]::new);
            String[] deployed = lines.stream().filter(l -> l.deployed().isPresent()).map(Line::flow).toArray(String[]::new);
            List<Tuple> rows = new ArrayList<>();
            List<Tuple> uses = new ArrayList<>();
            for (Line l : lines) {
                if (l.deployed().isEmpty()) continue;
                Deployed d = l.deployed().get();
                rows.add(Tuple.from(List.of(l.flow(), d.repository(), d.root(), d.commit(), at(d.commitAt()), d.subject(), d.content(), d.delivery(), next,
                        at(now), by.name())));
                for (Use u : d.uses()) {
                    uses.add(Tuple.from(new ArrayList<>(java.util.Arrays.asList(l.flow(), u.step(), u.connection(), u.direction(), u.adapter(), u.address(),
                            u.polled().orElse(null)))));
                }
            }
            List<Tuple> audits = lines.stream().map(l -> Tuple.from(new ArrayList<>(java.util.Arrays.asList(at(now), by.name(),
                    l.deployed().isPresent() ? "deploy" : "undeploy", "artifact/" + l.flow(), FlowRecordRules.detail(request, next, l), by.userOrNull(), by.via(),
                    by.credential().orElse(null))))).toList();

            return conn.preparedQuery(MARK).execute(Tuple.of(marking, next, at(now))).compose(markedRows -> {
                List<String> marked = new ArrayList<>();
                markedRows.forEach(r -> marked.add(r.getString(0)));
                String[] markedIds = marked.toArray(String[]::new);
                return conn.preparedQuery(MARK_USES).execute(Tuple.of((Object) markedIds))
                        .compose(copied -> conn.preparedQuery(FLOW_SECRETS).execute(Tuple.of((Object) markedIds)))
                        .compose(drained -> conn.preparedQuery(REVIVE).execute(Tuple.of((Object) reviving))
                                .compose(done -> conn.preparedQuery(REVIVE_USES).execute(Tuple.of((Object) reviving)))
                                .compose(done -> conn.preparedQuery(DELETE_FLOWS).execute(Tuple.of((Object) removed)))
                                .compose(done -> rows.isEmpty() ? Future.succeededFuture() : conn.preparedQuery(UPSERT).executeBatch(rows))
                                .compose(done -> conn.preparedQuery(DELETE_FLOW_USES).execute(Tuple.of((Object) all)))
                                .compose(done -> uses.isEmpty() ? Future.succeededFuture() : conn.preparedQuery(USE).executeBatch(uses))
                                .compose(done -> secretUses(lines, marked, reviving, drained)));
            }).compose(done -> conn.preparedQuery(RAN).execute(Tuple.of(deployed, at(now))))
                    .compose(done -> conn.preparedQuery(FORGET).execute(Tuple.of(ranMax)))
                    .compose(done -> conn.query(COUNTS).execute())
                    .compose(counts -> {
                        Row c = counts.iterator().next();
                        long flows = c.getLong("flows");
                        long marks = c.getLong("marks");
                        if (flows > FLOWS_MAX) return Future.failedFuture(new IllegalStateException("the pool would hold " + flows + " flows, more than " + FLOWS_MAX));
                        if (marks > MARKS_MAX) return Future.failedFuture(new IllegalStateException("the pool would hold " + marks + " marks, more than " + MARKS_MAX));
                        return conn.preparedQuery(AUDIT).executeBatch(audits);
                    })
                    .map(next);
        }

        /**
         * The secret uses of the write, in one call of the secret store: each marked flow's drain takes the uses its row had
         * ({@code drained}), each revived flow's drain loses its uses, and each line's flow takes the uses its row brings, or none.
         */
        private Future<Void> secretUses(List<Line> lines, List<String> marked, String[] reviving, RowSet<Row> drained) {
            Map<String, Map<String, Set<Secret.Kind>>> had = new TreeMap<>();
            for (Row r : drained) had.computeIfAbsent(r.getString(0), f -> new TreeMap<>()).put(r.getString(1), kinds(r.getArrayOfStrings(2)));
            List<SecretStore.Uses> users = new ArrayList<>();
            for (String f : marked) users.add(new SecretStore.Uses(Part.DRAIN.id(), f, had.getOrDefault(f, Map.of())));
            for (String f : reviving) users.add(new SecretStore.Uses(Part.DRAIN.id(), f, Map.of()));
            for (Line l : lines) users.add(new SecretStore.Uses(Part.FLOW.id(), l.flow(), l.deployed().map(Deployed::secrets).orElse(Map.of())));
            return secrets.replaceUses(conn, users).compose(problems -> problems.isEmpty() ? Future.<Void>succeededFuture()
                    : Future.<Void>failedFuture(new SecretUsesRefused(problems)));
        }

        @Override
        public Future<OptionalLong> endMark(String flow) {
            Future<Optional<Long>> ended = transaction(next -> conn.preparedQuery(TRY_FLOW).execute(Tuple.of(flow)).compose(locked -> {
                if (!locked.iterator().next().getBoolean(0)) return Future.succeededFuture(Optional.<Long>empty());   // an admitted write is open
                return conn.preparedQuery(END).execute(Tuple.of(flow)).compose(deleted -> {
                    if (deleted.rowCount() == 0) return Future.succeededFuture(Optional.<Long>empty());   // no mark, or work left
                    return conn.preparedQuery(REVIVE_USES).execute(Tuple.of((Object) new String[] {flow}))
                            .compose(gone -> secrets.endDrain(conn, flow))
                            .map(gone -> Optional.of(next));
                });
            }));
            return ended.onSuccess(next -> next.ifPresent(n -> expected = n)).map(next -> next.map(OptionalLong::of).orElse(OptionalLong.empty()));
        }

        @Override
        public Future<Void> close() {
            return conn.query(UNLOCK).execute().<Void>mapEmpty().eventually(conn::close).otherwiseEmpty();
        }
    }
}
