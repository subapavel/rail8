package dev.rail8.runtime.deploy;

import dev.rail8.api.Secret;
import dev.rail8.api.Timer;
import dev.rail8.core.audit.Actor;
import dev.rail8.core.node.Inputs;
import dev.rail8.core.node.Schedule;
import dev.rail8.runtime.db.Deadlines;
import dev.rail8.runtime.db.PgConnect;
import dev.rail8.runtime.node.PgInputs;
import dev.rail8.runtime.pg.PgTx;
import dev.rail8.runtime.secret.SecretStore;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The {@link DeploymentStore} over the {@code deployments} and {@code deploy_pool} tables: one row per package and the pool's
 * generation, shared by the pool's nodes. A save is an upsert that replaces every column, the pins included (a JSON array of
 * {@code {"name", "version", "content", "repository", "commit"}}); a read is sorted here, by {@link String#compareTo}, since the
 * database's collation (en_US ignores a dash) is not the order {@code Deployments} lists its packages in. The audit row of a
 * deploy or an undeploy goes into the {@code audit} table, stamped with the database's {@code now()}: a save's or a delete's as
 * the last statement of its transaction, a refused deploy's on {@code pool}.
 *
 * <p>The flows the pool retires are rows of {@code retiring}, one per flow, each with a copy of the record it ran under: a save
 * marks each flow the replaced row ran at-least-once and the new one does not, by an {@code insert ... select} from the old row
 * before the upsert, and deletes the marks of the flows the new row runs at-least-once; a delete marks every flow the row ran
 * at-least-once. {@link #endMarks} runs on {@code pool}, one transaction per mark, so it never holds one mark's row while it waits
 * for another's and cannot deadlock with a save that revives two of them. In each: the flow's exclusive admission lock
 * {@code (295, hashtext(flow))} ({@code 0x0127}), taken without waiting, and in a later statement — its snapshot taken after the
 * lock, under READ COMMITTED — the mark deleted when no {@code work} row of the flow is left. A write of a message holds that lock
 * shared from before its admission check to its commit, so a mark never ends between a message's admission and its commit.
 *
 * <p>The exclusive inputs a package's flows run are rows of {@code inputs}, one per place: a save given them marks the package's
 * other rows gone and upserts its own ({@link PgInputs#deploy}: flow, revision, mode and schedule replaced, the gone mark cleared,
 * the holding never touched), and a delete marks every row of the package's flows gone and no longer paused, each in the write's
 * transaction. {@link #ensureInput} makes the row of an
 * input deployed before deploys wrote them, on {@code pool}: only when its place has none, then under
 * {@code pg_try_advisory_xact_lock(294, 0)}, which conflicts with the pool's lock, and only while the package's record still has
 * the content that runs it.
 *
 * <p>The pool's lock is the session advisory lock {@code (294, 0)} ({@code 0x0126}), taken with {@code pg_try_advisory_lock} on
 * a connection of its own, opened for the one holder and never pooled: its writes run on that connection, and closing it frees
 * the lock, so a node that vanishes frees it once the server sees the connection gone. Reads run on {@code pool}. A store built
 * with a timer and a bound ({@link #PgDeploymentStore(Pool, Supplier, SecretStore, Timer, Duration)}) bounds each step on that
 * connection — the connect, the lock, each read and write, the unlock: one not answered within the bound fails with a {@link
 * java.util.concurrent.TimeoutException} and closes the connection, which frees the lock once the server sees it gone; each later
 * step of that holder fails at once, without being sent. A write whose {@code COMMIT} was sent fails instead with {@link
 * DeploymentStore.RecordUnknown} when its answer is lost: no reply, a FATAL or PANIC reply, or its bound passing. An error reply
 * of a class a commit is refused with is read on {@code pool} by the token the write drew into the pool's row and the status of its
 * transaction: its token there is the written record; else its transaction aborted is the refusal; anything else is {@link
 * DeploymentStore.RecordUnknown}, and the lock is retired.
 *
 * <p>What each node runs are rows of {@code node_packages}, written on {@code pool}. A node's write is one transaction: its row of
 * {@code nodes} locked {@code for key share} — a join of the node, which locks that row {@code for update}, waits for the write,
 * while a renew or a release does not — and read to carry the epoch written with and a lease that was not released; then the node's
 * rows of every epoch deleted with those of every node whose epoch moved on or whose lease was released, and its new rows inserted.
 * {@link #listings} reads the records, the rows of the nodes whose lease holds by the database clock, of their current epoch, and
 * the nodes whose lease ended unreleased, in one read-only transaction at repeatable read: the three reads see one snapshot.
 *
 * @since 0.1
 */
public final class PgDeploymentStore implements DeploymentStore {

    /** The generation, every mark with its copy of the record as one JSON array, and each record, one per row. */
    private static final String READ = "select p.generation, (select coalesce(jsonb_agg(jsonb_build_object('flow', r.flow, 'package', r.package, "
            + "'version', r.version, 'repository', r.repository, 'commit', r.commit, 'content', r.content, 'dependencies', r.dependencies, "
            + "'deployed_at', r.deployed_at)), '[]') from retiring r) as marks, "
            + "d.package, d.version, d.repository, d.commit, d.content, d.deployed_at, d.dependencies, d.at_least_once "
            + "from deploy_pool p left join deployments d on true";
    private static final String TRY_LOCK = "select pg_try_advisory_lock(294, 0)";
    private static final String UNLOCK = "select pg_advisory_unlock(294, 0)";
    /** Raises the generation $1 and draws the write's token, answering the new generation, the transaction's id and the token. */
    private static final String RAISE = "update deploy_pool set generation = generation + 1, write_token = gen_random_uuid() where generation = $1 "
            + "returning generation, pg_current_xact_id()::text, write_token::text";
    /**
     * Whether the pool's row holds the token $2, as the statement's snapshot, taken before anything else of it runs, sees it; and
     * the status of the transaction $1: committed, aborted, in progress, or null for one too old to be known.
     */
    private static final String WRITTEN = "select coalesce((select write_token = $2::uuid from deploy_pool), false), pg_xact_status($1::xid8)";
    private static final String SAVE = "insert into deployments (package, version, repository, commit, content, deployed_at, dependencies, at_least_once) "
            + "values ($1, $2, $3, $4, $5, $6, $7, $8) "
            + "on conflict (package) do update set version = excluded.version, repository = excluded.repository, commit = excluded.commit, "
            + "content = excluded.content, deployed_at = excluded.deployed_at, dependencies = excluded.dependencies, at_least_once = excluded.at_least_once";
    private static final String DELETE = "delete from deployments where package = $1";
    /** Every row of a flow of package $1 in use marked gone and no longer paused: never granted again; its holding stays. */
    private static final String INPUTS_GONE = "update inputs set gone = true, paused = false where starts_with(flow, $1 || '/') and not gone";
    /** The flows of package $1 whose exclusive input is in use and paused. */
    private static final String INPUTS_PAUSED = "select distinct flow from inputs where starts_with(flow, $1 || '/') and not gone and paused order by flow";
    /** Whether the pool's lock was free, taken until the transaction ends. */
    private static final String TRY_LOCK_TX = "select pg_try_advisory_xact_lock(294, 0)";
    /** Whether the place $1 has a row, and the database's clock. */
    private static final String HAS_ROW = "select exists (select 1 from inputs where place = $1), now()";
    /**
     * The row of an exclusive input ($1 place, $2 flow, $3 revision, $4 mode, $5 schedule, $6 last slot, $7 next round) when it
     * has none and package $8's record has content $9.
     */
    private static final String INPUT_MISSING = "insert into inputs (place, flow, revision, mode, schedule, last_slot, next_at) select $1, $2, $3, $4, $5, $6, $7 "
            + "where exists (select 1 from deployments where package = $8 and content = $9) on conflict (place) do nothing";
    /** Marks each flow package $1's row runs at-least-once that is not in $2, with a copy of the row. */
    private static final String MARK = "insert into retiring (flow, package, version, repository, commit, content, dependencies, deployed_at, marked_at) "
            + "select f, d.package, d.version, d.repository, d.commit, d.content, d.dependencies, d.deployed_at, now() "
            + "from deployments d cross join unnest(d.at_least_once) as u(f) where d.package = $1 and not (f = any($2::text[])) on conflict (flow) do nothing";
    /** Ends the marks of the flows in $1: a new row runs them at-least-once again. */
    private static final String REVIVE = "delete from retiring where flow = any($1::text[])";
    private static final String MARKED = "select flow from retiring order by flow";
    private static final String TRY_FLOW = "select pg_try_advisory_xact_lock(295, hashtext($1))";
    private static final String END = "delete from retiring where flow = $1 and not exists (select 1 from work where flow = $1)";
    private static final String AUDIT = "insert into audit (at, actor, action, subject, detail, user_id, via, credential)"
            + " values (now(), $1, $2, $3, $4, $5, $6, $7)";

    /** Whether the writing node's row carries the epoch $2 with a lease not released; locked so that a join of the node waits. */
    private static final String OWN = "select epoch = $2 and lease_until is not null from nodes where node = $1 for key share";
    /** The rows of node $1, of every epoch, and those of every node whose epoch moved on or whose lease was released. */
    private static final String SWEEP = "delete from node_packages p where p.node = $1 or not exists "
            + "(select 1 from nodes n where n.node = p.node and n.epoch = p.epoch and n.lease_until is not null)";
    private static final String LIST = "insert into node_packages (node, epoch, package, version, repository, commit, deployed_at, state, behind) "
            + "values ($1, $2, $3, $4, $5, $6, $7, $8, $9)";
    private static final String SNAPSHOT = "set transaction isolation level repeatable read, read only";
    /** The records, as {@link #READ} reads them, one more than a read of the listings takes: so a pool that holds more shows. */
    private static final String RECORDS = READ + " limit " + (LISTINGS_MAX + 1);
    /** Each node whose lease holds by the database clock, with each of its rows of its current epoch; one row with no package for a node that wrote none. */
    private static final String LISTED = "select n.node, p.package, p.version, p.repository, p.commit, p.deployed_at, p.state, p.behind "
            + "from nodes n left join node_packages p on p.node = n.node and p.epoch = n.epoch where n.lease_until >= now() limit " + (LISTINGS_MAX + 1);

    /** Each node whose lease ended by the database clock and that nobody released, as many as a read of the listings takes and one more. */
    private static final String ENDED = "select node from nodes where lease_until < now() order by node limit " + (LISTINGS_MAX + 1);

    /** The flows of package $1 marked to drain. */
    private static final String DRAINING = "select flow from retiring where package = $1";
    /** Marks package $1's record as one whose secret uses are known. */
    private static final String KNOWN = "update deployments set secret_uses_known = true where package = $1";
    /** Whether the record of package $1 with content $2 still has its secret uses to write; locked for the backfill's transaction. */
    private static final String UNKNOWN = "select not secret_uses_known from deployments where package = $1 and content = $2 for update";

    private static final String CONNECTION_USES = "select deployment, flow, step, connection, adapter, direction, address, polled"
            + " from deployment_connection_uses order by deployment, flow, step, connection, direction";
    /** The configuration's generation, locked for share: an activation, which locks it for update, waits for the deploy's commit. */
    private static final String CONFIG_GENERATION = "select generation from config_store for share";
    private static final String REACHED = "select key, activation, stopped_at is not null as stopped from config_objects"
            + " where kind = 'connection' and key = any($1::text[]) and body is not null";
    private static final String NAMED = "select key from config_objects where kind = 'system' and key = any($1::text[]) and body is not null";
    private static final String CHECKED = "update deployments set config_generation = $2 where package = $1";
    /** The uses kept under the qualified ids of the flows in $1, which a new row runs at-least-once again. */
    private static final String USES_REVIVED = "delete from deployment_connection_uses where deployment = any($1::text[])";
    /**
     * The uses of each flow package $1's row runs at-least-once that is not in $2 move under the flow's qualified id, until its
     * mark ends; read before the row is replaced or deleted.
     */
    private static final String USES_RETIRE = "update deployment_connection_uses set deployment = flow where deployment = $1 and flow in "
            + "(select f from deployments d cross join unnest(d.at_least_once) as u(f) where d.package = $1 and not (f = any($2::text[])))";
    private static final String USES_DELETE = "delete from deployment_connection_uses where deployment = $1";
    /** The live step labels documents of package $1's flows retired, but those of the flows and commits $2 and $3 pair. */
    private static final String LABELS_RETIRE = "update step_labels set retired_at = now() where retired_at is null and starts_with(flow, $1 || '/')"
            + " and (flow, commit) not in (select f, c from unnest($2::text[], $3::text[]) as k(f, c))";
    /** Each document of the flows, commits and labels $1, $2 and $3 pair written, or made live with its labels kept. */
    private static final String LABELS_WRITE = "insert into step_labels (flow, commit, labels, written_at)"
            + " select f, c, l::jsonb, now() from unnest($1::text[], $2::text[], $3::text[]) as d(f, c, l)"
            + " on conflict (flow, commit) do update set retired_at = null";
    /** As {@link #LABELS_WRITE}, but a document already there takes the new labels. */
    private static final String LABELS_REPLACE = "insert into step_labels (flow, commit, labels, written_at)"
            + " select f, c, l::jsonb, now() from unnest($1::text[], $2::text[], $3::text[]) as d(f, c, l)"
            + " on conflict (flow, commit) do update set labels = excluded.labels, written_at = excluded.written_at, retired_at = null";
    /** As {@link #LABELS_WRITE}, but a document already there stays as it is. */
    private static final String LABELS_ADD = "insert into step_labels (flow, commit, labels, written_at)"
            + " select f, c, l::jsonb, now() from unnest($1::text[], $2::text[], $3::text[]) as d(f, c, l)"
            + " on conflict (flow, commit) do nothing";
    /** The live documents of package $1's flows under the empty commit retired, but those of the flows in $2. */
    private static final String LABELS_RETIRE_UNCOMMITTED = "update step_labels set retired_at = now() where retired_at is null and commit = ''"
            + " and starts_with(flow, $1 || '/') and not (flow = any($2::text[]))";
    private static final String LABELS_READ = "select l.flow, l.commit, l.labels from step_labels l"
            + " join unnest($1::text[], $2::text[]) as k(f, c) on l.flow = k.f and l.commit = k.c";
    private static final String USE = "insert into deployment_connection_uses (deployment, flow, step, connection, adapter, direction, address, polled)"
            + " values ($1, $2, $3, $4, $5, $6, $7, $8)";

    private final Pool pool;
    private final Supplier<Future<SqlConnection>> connect;
    /** Where the record of secret uses is written; null: no record of uses is kept. */
    private final SecretStore secrets;
    private final Timer timer;         // null: the steps on the pool's lock connection are not bounded
    private final Duration bound;      // the longest one such step waits; meaningful with a timer

    /**
     * A store that keeps no record of secret uses.
     *
     * @param pool where the reads and the audit rows of the deploys that wrote no record go
     * @param connect opens a fresh connection for one holder of the pool's lock, its own to close
     */
    public PgDeploymentStore(Pool pool, Supplier<Future<SqlConnection>> connect) {
        this(pool, connect, null);
    }

    /**
     * As the constructor above, with the record of the secrets each deployed flow uses written through {@code secrets} in the
     * transaction of each save and delete.
     */
    public PgDeploymentStore(Pool pool, Supplier<Future<SqlConnection>> connect, SecretStore secrets) {
        this(pool, connect, secrets, null, null);
    }

    /**
     * As the constructor above, and each step on the pool's lock connection that has not answered {@code bound} after it was
     * sent, on {@code timer}, fails and closes that connection; both null: no step is bounded.
     */
    public PgDeploymentStore(Pool pool, Supplier<Future<SqlConnection>> connect, SecretStore secrets, Timer timer, Duration bound) {
        this.pool = Objects.requireNonNull(pool, "pool");
        this.connect = Objects.requireNonNull(connect, "connect");
        this.secrets = secrets;
        if ((timer == null) != (bound == null)) throw new IllegalArgumentException("a timer and a bound are given together");
        this.timer = timer;
        this.bound = bound;
    }

    /**
     * A store whose lock holders each open a connection of their own to {@code options}, and whose attempt to open it is given up,
     * its socket closed, when it takes longer than {@code bound} on {@code timer}; each step on it is bound as the constructor
     * above says.
     */
    public static PgDeploymentStore connecting(Pool pool, Vertx vertx, PgConnectOptions options, SecretStore secrets, Timer timer, Duration bound) {
        Objects.requireNonNull(vertx, "vertx");
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(timer, "timer");
        Objects.requireNonNull(bound, "bound");
        return new PgDeploymentStore(pool, () -> PgConnect.open(vertx, options, timer, bound).map(c -> c), secrets, timer, bound);
    }

    /** A new connection for one holder of the pool's lock; one that answers after the bound is closed. */
    private Future<SqlConnection> opened() {
        Future<SqlConnection> opening = connect.get();
        return timer == null ? opening
                : Deadlines.within(timer, bound, opening, "opening the deploy connection", () -> opening.onSuccess(SqlConnection::close));
    }

    /**
     * {@code done} once {@code conn} is closed, or once a close has not answered within the bound: a connection that a timed-out
     * step closed while the client still waited for an answer to a statement never answers a second close. A step that timed out
     * closed it already, so that one is not waited for.
     */
    private <T> Future<T> closedAfter(SqlConnection conn, Future<T> done) {
        return done.transform(result -> {
            if (result.failed() && result.cause() instanceof TimeoutException) return Future.<T>failedFuture(result.cause());
            Future<Void> closing = timer == null ? conn.close()
                    : Deadlines.within(timer, bound, conn.close(), "closing the deploy connection", () -> { });
            return closing.transform(closed -> result.succeeded() ? Future.succeededFuture(result.result()) : Future.<T>failedFuture(result.cause()));
        });
    }

    /** {@code step} on {@code conn}, which is closed when it has not answered within the bound. */
    private <T> Future<T> bounded(SqlConnection conn, String step, Future<T> call) {
        return timer == null ? call : Deadlines.within(timer, bound, call, step + " on the deploy connection", conn::close);
    }

    @Override
    public Future<Boolean> ensureInput(String name, String content, Inputs.Placed input) {
        return PgTx.inTransaction(pool, conn -> conn.preparedQuery(HAS_ROW).execute(Tuple.of(input.place())).compose(has -> {
            Row read = has.iterator().next();
            if (read.getBoolean(0)) return Future.succeededFuture(true);   // nothing to write: a deploy's lock is left alone
            Instant now = read.getOffsetDateTime(1).toInstant();
            Schedule schedule = input.schedule();
            OffsetDateTime anchor = schedule == null ? null : schedule.anchor(now).atOffset(ZoneOffset.UTC);
            OffsetDateTime next = schedule == null ? null : schedule.next(schedule.anchor(now)).atOffset(ZoneOffset.UTC);
            return conn.query(TRY_LOCK_TX).execute().compose(taken -> {
                if (!taken.iterator().next().getBoolean(0)) return Future.succeededFuture(false);
                return conn.preparedQuery(INPUT_MISSING).execute(Tuple.of(input.place(), input.flow(), input.revision(), PgInputs.mode(input.mode()),
                        schedule == null ? null : schedule.canonical(), anchor, next, name, content)).map(true);
            });
        }));
    }

    @Override
    public Future<Boolean> backfillUses(String name, String content, Map<String, Map<String, Set<Secret.Kind>>> uses) {
        if (secrets == null) return Future.succeededFuture(true);
        return opened().compose(conn -> closedAfter(conn, bounded(conn, "the write of the secret uses", conn.query(TRY_LOCK).execute().compose(taken -> {
            if (!taken.iterator().next().getBoolean(0)) return Future.succeededFuture(false);
            Future<Boolean> written = conn.begin().compose(tx -> conn.preparedQuery(UNKNOWN).execute(Tuple.of(name, content)).compose(rows -> {
                if (!rows.iterator().hasNext() || !rows.iterator().next().getBoolean(0)) return Future.<Void>succeededFuture();
                return knownUses(conn, name, uses);
            }).compose(done -> tx.commit().map(true), failed -> tx.rollback().transform(rolledBack -> Future.<Boolean>failedFuture(failed))));
            return written.eventually(() -> conn.query(UNLOCK).execute());
        }))));
    }

    /**
     * The record of {@code name}'s uses replaced, its flows marked to drain now keeping theirs as {@code drain} rows, and marked
     * known, in {@code conn}'s transaction; failed, writing nothing, on a problem.
     */
    private Future<Void> knownUses(SqlConnection conn, String name, Map<String, Map<String, Set<Secret.Kind>>> uses) {
        return replaced(conn, name, uses).compose(problems -> problems.isEmpty()
                ? conn.preparedQuery(KNOWN).execute(Tuple.of(name)).<Void>mapEmpty()
                : Future.failedFuture(new SecretUsesRefused(problems)));
    }

    /** {@link SecretStore#replacePackageUses} of {@code name} with {@code uses}, and the package's flows marked to drain now. */
    private Future<List<String>> replaced(SqlConnection conn, String name, Map<String, Map<String, Set<Secret.Kind>>> uses) {
        return conn.preparedQuery(DRAINING).execute(Tuple.of(name)).compose(rows -> {
            Set<String> draining = new TreeSet<>();
            rows.forEach(r -> draining.add(r.getString(0)));
            return secrets.replacePackageUses(conn, name, uses, draining);
        });
    }

    @Override
    public Future<Snapshot> read() {
        return pool.query(READ).execute().map(PgDeploymentStore::snapshot);
    }

    @Override
    public Future<List<ConnectionUse>> connectionUses() {
        return pool.query(CONNECTION_USES).execute().map(PgDeploymentStore::uses);
    }


    /** The connection uses of the rows of {@link #CONNECTION_USES}. */
    private static List<ConnectionUse> uses(RowSet<Row> rows) {
        List<ConnectionUse> uses = new ArrayList<>();
        for (Row r : rows) {
            uses.add(new ConnectionUse(r.getString("deployment"), r.getString("flow"), r.getString("step"), r.getString("connection"),
                    r.getString("adapter"), r.getString("direction"), r.getBoolean("address"), Optional.ofNullable(r.getString("polled"))));
        }
        return uses;
    }

    @Override
    public Future<Boolean> writeListing(String node, long epoch, List<NodePackage> packages) {
        List<Tuple> rows = packages.stream().map(p -> Tuple.of(node, epoch, p.name(), p.version(), p.repository(), p.commit(),
                p.deployedAt().atOffset(ZoneOffset.UTC), p.state().name(), p.behind().toArray(String[]::new))).toList();
        return pool.withTransaction(tx -> tx.preparedQuery(OWN).execute(Tuple.of(node, epoch)).compose(own -> {
            if (!own.iterator().hasNext() || !own.iterator().next().getBoolean(0)) return Future.succeededFuture(false);
            Future<?> swept = tx.preparedQuery(SWEEP).execute(Tuple.of(node));
            return swept.compose(deleted -> rows.isEmpty() ? Future.succeededFuture() : tx.preparedQuery(LIST).executeBatch(rows)).map(true);
        }));
    }

    @Override
    public Future<Listings> listings() {
        return pool.withTransaction(tx -> tx.query(SNAPSHOT).execute().compose(set -> tx.query(RECORDS).execute())
                .compose(records -> tx.query(LISTED).execute().compose(rows -> tx.query(ENDED).execute()
                        .compose(ended -> listings(snapshot(records).records(), rows, ended)))));
    }

    /**
     * The listings of {@code records}, the rows {@link #LISTED} read and the nodes {@link #ENDED} read; failed, naming the limit,
     * when they are more than it.
     */
    private static Future<Listings> listings(List<DeploymentRecord> records, RowSet<Row> rows, RowSet<Row> ended) {
        if ((long) records.size() + rows.size() + ended.size() > LISTINGS_MAX) return Future.failedFuture(new IllegalStateException("the pool holds more than " + LISTINGS_MAX
                + " records and rows of what each node runs together, the most one read takes"));
        SortedMap<String, List<NodePackage>> nodes = new TreeMap<>();
        for (Row r : rows) {
            List<NodePackage> packages = nodes.computeIfAbsent(r.getString("node"), node -> new ArrayList<>());
            if (r.getString("package") == null) continue;   // a node that wrote none
            packages.add(new NodePackage(r.getString("package"), r.getString("version"), r.getString("repository"), r.getString("commit"),
                    r.getOffsetDateTime("deployed_at").toInstant(), DeployedPackage.State.valueOf(r.getString("state")), List.of(r.getArrayOfStrings("behind"))));
        }
        nodes.values().forEach(packages -> packages.sort(Comparator.comparing(NodePackage::name)));
        SortedSet<String> leaseEnded = new TreeSet<>();
        for (Row r : ended) leaseEnded.add(r.getString("node"));
        return Future.succeededFuture(new Listings(records, nodes, leaseEnded));
    }

    @Override
    public Future<Optional<PoolLock>> lock() {
        return opened().compose(conn -> bounded(conn, "taking the lock and reading the records", conn.query(TRY_LOCK).execute().compose(taken -> {
            if (!taken.iterator().next().getBoolean(0)) return conn.close().map(Optional.<PoolLock>empty());
            return conn.query(READ).execute().map(rows -> Optional.<PoolLock>of(new Held(conn, snapshot(rows))));
        })).recover(failed -> closedAfter(conn, Future.<Optional<PoolLock>>failedFuture(failed))));
    }

    @Override
    public Future<Void> endMarks() {
        return pool.query(MARKED).execute().compose(marks -> {
            Future<Void> ended = Future.succeededFuture();
            for (Row mark : marks) {
                String flow = mark.getString(0);
                ended = ended.compose(n -> pool.withTransaction(tx -> tx.preparedQuery(TRY_FLOW).execute(Tuple.of(flow)).compose(locked -> {
                    if (!locked.iterator().next().getBoolean(0)) return Future.<Void>succeededFuture();   // a write of a message for it is open
                    return tx.preparedQuery(END).execute(Tuple.of(flow)).compose(deleted -> {
                        if (deleted.rowCount() == 0) return Future.<Void>succeededFuture();
                        Future<Void> uses = tx.preparedQuery(USES_DELETE).execute(Tuple.of(flow)).mapEmpty();
                        return secrets == null ? uses : uses.compose(gone -> secrets.endDrain(tx, flow));
                    });
                })));
            }
            return ended;
        });
    }

    @Override
    public Future<Void> audit(Actor by, String repository, JsonObject detail) {
        return pool.preparedQuery(AUDIT).execute(audit(by, "deploy", "repository/" + repository, detail)).mapEmpty();
    }

    @Override
    public Future<Void> auditUndeploy(Actor by, String name, JsonObject detail) {
        return pool.preparedQuery(AUDIT).execute(audit(by, "undeploy", "package/" + name, detail)).mapEmpty();
    }

    @Override
    public Future<Map<StepLabels.Key, JsonObject>> stepLabels(Collection<StepLabels.Key> keys) {
        if (keys.isEmpty()) return Future.succeededFuture(Map.of());
        String[] flows = keys.stream().map(StepLabels.Key::flow).toArray(String[]::new);
        String[] commits = keys.stream().map(StepLabels.Key::commit).toArray(String[]::new);
        return pool.preparedQuery(LABELS_READ).execute(Tuple.of((Object) flows, (Object) commits)).map(rows -> {
            Map<StepLabels.Key, JsonObject> found = new HashMap<>();
            for (Row row : rows) found.put(new StepLabels.Key(row.getString("flow"), row.getString("commit")), (JsonObject) row.getValue("labels"));
            return Map.copyOf(found);
        });
    }

    @Override
    public Future<Void> replaceStepLabels(String name, List<StepLabels> documents) {
        Tuple written = labels(documents);
        return pool.withTransaction(tx -> tx.preparedQuery(LABELS_RETIRE_UNCOMMITTED).execute(Tuple.of(name, written.getValue(0)))
                .compose(retired -> documents.isEmpty() ? Future.<Void>succeededFuture() : tx.preparedQuery(LABELS_REPLACE).execute(written).<Void>mapEmpty()));
    }

    @Override
    public Future<Void> addStepLabels(List<StepLabels> documents) {
        if (documents.isEmpty()) return Future.succeededFuture();
        return pool.preparedQuery(LABELS_ADD).execute(labels(documents)).mapEmpty();
    }

    /** The parameters of {@link #LABELS_WRITE}, {@link #LABELS_REPLACE} and {@link #LABELS_ADD}: the documents' flows, commits and labels. */
    private static Tuple labels(List<StepLabels> documents) {
        return Tuple.of((Object) documents.stream().map(StepLabels::flow).toArray(String[]::new),
                (Object) documents.stream().map(StepLabels::commit).toArray(String[]::new), (Object) documents.stream().map(d -> d.labels().encode()).toArray(String[]::new));
    }

    /** The parameters of {@link #AUDIT}: who acted, the action, its subject and its detail. */
    private static Tuple audit(Actor by, String action, String subject, JsonObject detail) {
        return Tuple.of(by.name(), action, subject, detail, by.userOrNull(), by.via(), by.credential().orElse(null));
    }

    /** The generation of a {@link #READ} and its records, sorted by name; no row means no {@code deploy_pool} row: a failure. */
    private static Snapshot snapshot(RowSet<Row> rows) {
        Long generation = null;
        SortedMap<String, DeploymentRecord> marks = new TreeMap<>();
        List<DeploymentRecord> records = new ArrayList<>();
        for (Row r : rows) {
            if (generation == null) {
                for (Object o : (JsonArray) r.getValue("marks")) {
                    JsonObject m = (JsonObject) o;
                    DeploymentRecord ran = new DeploymentRecord(m.getString("package"), m.getString("version"), m.getString("repository"),
                            m.getString("commit"), m.getString("content"), OffsetDateTime.parse(m.getString("deployed_at")).toInstant(),
                            pins(m.getJsonArray("dependencies")), List.of());
                    marks.put(m.getString("flow"), Snapshot.copy(ran, m.getString("flow")));
                }
            }
            generation = r.getLong("generation");
            if (r.getString("package") == null) continue;   // the pool's row alone: no record
            records.add(new DeploymentRecord(r.getString("package"), r.getString("version"), r.getString("repository"), r.getString("commit"),
                    r.getString("content"), r.getOffsetDateTime("deployed_at").toInstant(), pins(r.getJsonArray("dependencies")),
                    List.of(r.getArrayOfStrings("at_least_once"))));
        }
        if (generation == null) throw new IllegalStateException("the table deploy_pool has no row: the database is not migrated to V27");
        records.sort(Comparator.comparing(DeploymentRecord::name));
        return new Snapshot(generation, records, marks);
    }

    /** The pins of a record's {@code dependencies}: a JSON array of {@code {"name", "version", "content", "repository", "commit"}}. */
    private static List<DeploymentRecord.Pin> pins(JsonArray dependencies) {
        List<DeploymentRecord.Pin> pins = new ArrayList<>();
        for (Object o : dependencies) {
            JsonObject p = (JsonObject) o;
            pins.add(new DeploymentRecord.Pin(p.getString("name"), p.getString("version"), p.getString("content"), p.getString("repository"),
                    p.getString("commit")));
        }
        return pins;
    }

    /** What a write's raise of the generation answered: the id of its transaction and the token it drew, both as text. */
    private record Raised(String xid, String token) { }

    /** Where a write stands: its COMMIT not sent yet, sent, past its bound before an answer, or answered. */
    private enum Stand { PENDING, COMMITTING, EXPIRED, ANSWERED }

    /** The pool's lock on its own connection: each write one transaction on it. */
    private final class Held implements PoolLock {
        private final SqlConnection conn;
        private final Snapshot snapshot;
        /** The generation the next write raises: the one read, then the one the last write committed. */
        private volatile long generation;
        /** Set when a step on the connection did not answer within the bound and closed it: no later step is sent. */
        private volatile boolean lost;
        /**
         * The answer of the last write on this lock. A write is admitted only once it is complete, so at most one write runs per
         * lock from before anything of it is sent until its answer is given; the generation is published before the answer.
         */
        private final AtomicReference<Future<Long>> lastAnswer = new AtomicReference<>(Future.succeededFuture());
        /** The paused inputs the last save that wrote the package's inputs read in its own transaction. */
        private volatile List<String> paused = List.of();

        Held(SqlConnection conn, Snapshot snapshot) {
            this.conn = conn;
            this.snapshot = snapshot;
            this.generation = snapshot.generation();
        }

        @Override
        public Snapshot snapshot() {
            return snapshot;
        }

        @Override
        public Future<List<ConnectionUse>> connectionUses() {
            return step("the read of the connection uses", () -> conn.query(CONNECTION_USES).execute().map(PgDeploymentStore::uses));
        }

        @Override
        public Future<Optional<Duration>> barrier(String flow, String revision, @Nullable String place) {
            return step("the read of the start barrier", () -> PgInputs.barrier(conn, flow, revision, place));
        }

        @Override
        public List<String> paused() {
            return paused;
        }

        /**
         * {@code call} sent on the lock's connection, and closing it when it has not answered within the bound; once a step timed
         * out, a failure at once, without sending it: the connection is closed, and a step queued behind the silent one would
         * otherwise wait for its own bound.
         */
        private <T> Future<T> step(String what, Supplier<Future<T>> call) {
            if (lost) return Future.failedFuture(new IllegalStateException(what + " was not sent: an earlier step timed out and closed the deploy connection"));
            if (timer == null) return call.get();
            Future<T> sent = call.get();
            try {
                return Deadlines.within(timer, bound, sent, what + " on the deploy connection", () -> {
                    lost = true;
                    conn.close();
                });
            } catch (RuntimeException refused) {   // no bound to wait within: the connection is closed now
                lost = true;
                conn.close();
                return Future.failedFuture(refused);
            }
        }

        @Override
        public Future<Long> save(DeploymentRecord r, Actor by, JsonObject detail) {
            return save(r, null, by, detail);
        }

        @Override
        public Future<Long> save(DeploymentRecord r, Map<String, Map<String, Set<Secret.Kind>>> uses, Actor by, JsonObject detail) {
            return save(r, uses, null, by, detail);
        }

        @Override
        public Future<Long> save(DeploymentRecord r, Map<String, Map<String, Set<Secret.Kind>>> uses, Configuration configuration, Actor by,
                                 JsonObject detail) {
            return save(r, uses, configuration, null, by, detail);
        }

        @Override
        public Future<Long> save(DeploymentRecord r, Map<String, Map<String, Set<Secret.Kind>>> uses, Configuration configuration,
                                 List<Inputs.Placed> inputs, Actor by, JsonObject detail) {
            return save(r, uses, configuration, inputs, null, by, detail);
        }

        @Override
        public Future<Long> save(DeploymentRecord r, Map<String, Map<String, Set<Secret.Kind>>> uses, Configuration configuration,
                                 List<Inputs.Placed> inputs, List<StepLabels> labels, Actor by, JsonObject detail) {
            JsonArray pins = new JsonArray();
            for (DeploymentRecord.Pin p : r.dependencies()) {
                pins.add(new JsonObject().put("name", p.name()).put("version", p.version()).put("content", p.content()).put("repository", p.repository())
                        .put("commit", p.commit()));
            }
            String[] runs = r.atLeastOnce().toArray(String[]::new);
            List<Map.Entry<String, Tuple>> statements = new ArrayList<>(List.of(Map.entry(MARK, Tuple.of(r.name(), (Object) runs))));
            if (configuration != null) statements.add(Map.entry(USES_RETIRE, Tuple.of(r.name(), (Object) runs)));   // a save without one keeps the uses
            statements.addAll(List.of(Map.entry(REVIVE, Tuple.of((Object) runs)),
                    Map.entry(SAVE, Tuple.of(r.name(), r.version(), r.repository(), r.commit(), r.content(), r.deployedAt().atOffset(ZoneOffset.UTC), pins, runs))));
            if (labels != null) {   // a save without them keeps the documents as they are
                Tuple written = labels(labels);
                statements.add(Map.entry(LABELS_RETIRE, Tuple.of(r.name(), written.getValue(0), written.getValue(1))));
                statements.add(Map.entry(LABELS_WRITE, written));
            }
            statements.add(Map.entry(AUDIT, audit(by, "deploy", "repository/" + r.repository(), detail)));
            AtomicReference<List<String>> read = new AtomicReference<>();
            Future<Long> saved = write(statements,
                    conn -> {
                        Future<Void> written = configuration == null ? Future.succeededFuture() : configuration(conn, r, configuration);
                        if (inputs != null) {   // a save without them keeps the rows
                            written = written.compose(done -> PgInputs.deploy(conn, r.name(), inputs))
                                    .compose(done -> conn.preparedQuery(INPUTS_PAUSED).execute(Tuple.of(r.name()))).map(rows -> {
                                        List<String> flows = new ArrayList<>();
                                        for (Row row : rows) flows.add(row.getString(0));
                                        read.set(List.copyOf(flows));
                                        return null;
                                    });
                        }
                        return secrets == null || uses == null ? written : written.compose(done -> knownUses(conn, r.name(), uses));
                    });
            return saved.map(generation -> {
                if (read.get() != null) paused = read.get();
                return generation;
            });
        }

        /**
         * The package's connection uses replaced and its generation written, under the configuration's lock for share;
         * when the configuration's generation moved since the check, each reached connection and system compared again first.
         */
        private Future<Void> configuration(SqlConnection conn, DeploymentRecord r, Configuration c) {
            String[] runs = r.atLeastOnce().toArray(String[]::new);
            return conn.query(CONFIG_GENERATION).execute().compose(head -> {
                long now = head.iterator().next().getLong(0);
                return now == c.generation() ? Future.<Void>succeededFuture() : compared(conn, c);
            }).compose(same -> conn.preparedQuery(CHECKED).execute(Tuple.of(r.name(), c.generation())))
                    .compose(done -> conn.preparedQuery(USES_REVIVED).execute(Tuple.of((Object) runs)))
                    .compose(done -> conn.preparedQuery(USES_DELETE).execute(Tuple.of(r.name())))
                    .compose(done -> c.uses().isEmpty() ? Future.<Void>succeededFuture() : conn.preparedQuery(USE).executeBatch(c.uses().stream()
                            .map(u -> Tuple.of(r.name(), u.flow(), u.step(), u.connection(), u.adapter(), u.direction(), u.address(), u.polled().orElse(null)))
                            .toList()).mapEmpty());
        }

        /** Fails with {@link ConfigurationChanged} when a reached connection or system is not what the check read. */
        private Future<Void> compared(SqlConnection conn, Configuration c) {
            String[] keys = c.connections().keySet().toArray(String[]::new);
            String[] systems = c.named().keySet().toArray(String[]::new);
            return conn.preparedQuery(REACHED).execute(Tuple.of((Object) keys)).compose(reached -> conn.preparedQuery(NAMED).execute(Tuple.of((Object) systems))
                    .compose(named -> {
                        Map<String, Reached> now = new TreeMap<>();
                        for (Row row : reached) now.put(row.getString("key"), new Reached(row.getLong("activation"), row.getBoolean("stopped")));
                        Set<String> inForce = new TreeSet<>();
                        for (Row row : named) inForce.add(row.getString("key"));
                        List<String> changed = new ArrayList<>();
                        new TreeMap<>(c.connections()).forEach((key, read) -> {
                            if (!read.equals(now.get(key))) changed.add("connection '" + key + "' changed while the deploy checked it: deploy again");
                        });
                        new TreeMap<>(c.named()).forEach((key, had) -> {
                            if (had != inForce.contains(key)) changed.add("system '" + key + "' changed while the deploy checked it: deploy again");
                        });
                        return changed.isEmpty() ? Future.<Void>succeededFuture() : Future.<Void>failedFuture(new ConfigurationChanged(changed));
                    }));
        }

        @Override
        public Future<Long> delete(String name, Actor by, JsonObject detail) {
            String[] none = new String[0];
            return write(List.of(Map.entry(MARK, Tuple.of(name, (Object) none)), Map.entry(USES_RETIRE, Tuple.of(name, (Object) none)),
                    Map.entry(DELETE, Tuple.of(name)), Map.entry(INPUTS_GONE, Tuple.of(name)), Map.entry(USES_DELETE, Tuple.of(name)),
                    Map.entry(LABELS_RETIRE, Tuple.of(name, (Object) none, (Object) none)),
                    Map.entry(AUDIT, audit(by, "undeploy", "package/" + name, detail))),
                    secrets == null ? null : conn -> replaced(conn, name, Map.of()).<Void>mapEmpty());
        }

        /**
         * Each of {@code statements}, in order, then {@code last} when given, with the generation raised, in one transaction; a
         * generation that moved writes nothing, and neither does a lock that was freed: its connection is closed, and the client's
         * throw is the write's failure; nor does a {@code last} that fails.
         *
         * <p>The answer is decided by where the write stood, never by the type of a failure. The bound is armed before anything is
         * sent: one that cannot be armed fails the write, nothing sent. The transaction is opened and ended by SQL on the
         * connection, so closing the connection never ends it there and then: a statement still answering when the bound passes
         * is never followed by one outside it. Until the {@code COMMIT} is sent the write is pending, and every failure is known:
         * nothing was written. The bound passing while it is pending closes the connection, and the {@code COMMIT} is never sent,
         * so the server rolls back. Once the {@code COMMIT} is sent, an error reply whose SQLSTATE is of a refusing class
         * ({@link PgTx#commitRefused}) is read by {@link #afterRefusal}, as the server can send such a reply after the commit
         * landed. Any other reply, among them FATAL and PANIC, no reply, a call that throws, or the bound passing is {@link
         * RecordUnknown}.
         * The client reads the severity only as the server's language writes it, so the SQLSTATE decides, which the protocol
         * never translates. One write runs at a time on a lock: one called before the last has answered sends nothing and fails.
         */
        private Future<Long> write(List<Map.Entry<String, Tuple>> statements, Function<SqlConnection, Future<Void>> last) {
            Promise<Long> answer = Promise.promise();
            Future<Long> lastOne = lastAnswer.get();
            if (!lastOne.isComplete() || !lastAnswer.compareAndSet(lastOne, answer.future())) {
                return Future.failedFuture(new IllegalStateException("the write was not sent: another write on this lock has not answered"));
            }
            // admitted: every way out below gives this write's answer, which admits the next one
            if (lost) {
                answer.fail(new IllegalStateException("the write was not sent: an earlier step timed out and closed the deploy connection"));
                return answer.future();
            }
            long expected = generation;
            AtomicReference<Stand> stand = new AtomicReference<>(Stand.PENDING);
            AtomicReference<Raised> raised = new AtomicReference<>();   // the write's transaction and token, once the generation is raised
            Timer.Cancellable deadline;
            try {
                deadline = timer == null ? () -> false : timer.schedule(bound, () -> expire(stand, answer));
            } catch (RuntimeException refused) {
                answer.fail(new IllegalStateException("the write was not sent: its bound could not be armed on the node's timer", refused));
                return answer.future();
            }
            Future.<Void>succeededFuture().compose(start -> conn.query("BEGIN").execute()).compose(begun -> conn.preparedQuery(RAISE).execute(Tuple.of(expected))).compose(rowsRaised -> {
                if (rowsRaised.rowCount() == 0) {
                    return Future.<Long>failedFuture(new IllegalStateException("the pool's generation is no longer " + expected));
                }
                Row row = rowsRaised.iterator().next();
                long next = row.getLong(0);
                raised.set(new Raised(row.getString(1), row.getString(2)));
                Future<Void> done = Future.succeededFuture();
                for (Map.Entry<String, Tuple> st : statements) done = done.compose(previous -> conn.preparedQuery(st.getKey()).execute(st.getValue()).mapEmpty());
                if (last != null) done = done.compose(previous -> last.apply(conn));
                return done.map(next);
            }).transform(done -> {
                if (done.failed()) return conn.query("ROLLBACK").execute().transform(rolledBack -> Future.<Long>failedFuture(done.cause()));
                if (!stand.compareAndSet(Stand.PENDING, Stand.COMMITTING)) {   // the bound passed first: the connection closes, the server rolls back
                    return Future.<Long>failedFuture(new IllegalStateException("the COMMIT was not sent: the bound passed before it"));
                }
                Future<RowSet<Row>> commit;
                try {
                    commit = conn.query("COMMIT").execute();
                } catch (Throwable thrown) {   // it may have been handed on before the throw
                    return Future.<Long>failedFuture(new RecordUnknown("the call that sends the COMMIT of the write threw: whether the write landed is unknown", thrown));
                }
                return commit.transform(committed -> {
                    if (committed.succeeded()) return Future.succeededFuture(done.result());
                    Throwable reply = committed.cause();
                    if (!PgTx.commitRefused(reply)) {
                        return Future.<Long>failedFuture(new RecordUnknown("the COMMIT of the write was sent and its answer lost: whether the write landed is unknown", reply));
                    }
                    return afterRefusal(reply, raised.get(), done.result());
                });
            }).onComplete(result -> {
                deadline.cancel();
                if (stand.getAndUpdate(was -> was == Stand.EXPIRED ? was : Stand.ANSWERED) == Stand.EXPIRED) return;   // the bound answered it
                if (result.succeeded()) {
                    generation = result.result();
                    answer.complete(result.result());
                } else {
                    answer.fail(result.cause());
                }
            });
            return answer.future();
        }

        /**
         * The answer of a write whose {@code COMMIT} was answered with {@code reply}, an error of a class a commit is refused with,
         * after {@code raised}, which raised the generation to {@code next}: read on {@code pool} in one statement ({@link
         * #WRITTEN}). The write's token in the pool's row is the written record, answering {@code next}. Else its transaction
         * aborted is the refusal, failing with {@code reply}: the token is not there and the id reads aborted, so the write did
         * not commit and never will — an id given again after a crash is one whose first transaction the crash ended. Anything
         * else (in progress, committed without the token, too old to be known, the read failing or throwing) is {@link
         * RecordUnknown}, and the lock is retired: its connection, which may still be in the transaction, closes, and no later
         * step is sent. Never fails otherwise.
         */
        private Future<Long> afterRefusal(Throwable reply, Raised raised, long next) {
            return Future.<Void>succeededFuture().compose(start -> pool.preparedQuery(WRITTEN).execute(Tuple.of(raised.xid(), raised.token())))
                    .transform(read -> {
                        Row row = read.succeeded() && read.result().iterator().hasNext() ? read.result().iterator().next() : null;
                        if (row != null && Boolean.TRUE.equals(row.getBoolean(0))) return Future.succeededFuture(next);
                        if (row != null && "aborted".equals(row.getString(1))) return Future.<Long>failedFuture(reply);
                        lost = true;
                        conn.close();
                        return Future.<Long>failedFuture(new RecordUnknown("the COMMIT of the write was answered with an error, and neither its token "
                                + "nor its transaction's status shows whether it landed: whether the write landed is unknown", reply));
                    });
        }

        /**
         * The write's bound passed: unless it was answered, the connection is closed — a pending write's {@code COMMIT} is then
         * never sent — and the write fails, known while pending, {@link RecordUnknown} once its {@code COMMIT} was sent.
         */
        private void expire(AtomicReference<Stand> stand, Promise<Long> answer) {
            Stand was = stand.getAndUpdate(now -> now == Stand.ANSWERED ? now : Stand.EXPIRED);
            if (was == Stand.ANSWERED) return;
            lost = true;
            try {
                conn.close();
            } finally {
                answer.fail(was == Stand.COMMITTING
                        ? new RecordUnknown("the COMMIT of the write was sent and not answered within " + bound + ": whether the write landed is unknown", null)
                        : new TimeoutException("the write did not answer within " + bound + " on the deploy connection; its COMMIT was not sent: nothing of it was written"));
            }
        }

        @Override
        public Future<Void> close() {
            return closedAfter(conn, step("freeing the lock", () -> Future.<Void>succeededFuture().compose(start -> conn.query(UNLOCK).execute().<Void>mapEmpty())))
                    .otherwiseEmpty();
        }
    }
}
