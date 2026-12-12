package dev.rail8.runtime.store;

import dev.rail8.api.Timer;
import dev.rail8.runtime.journal.JournalConfig;
import dev.rail8.runtime.journal.TraceArchive;
import dev.rail8.runtime.node.Node;
import dev.rail8.runtime.node.NodeConfig;
import io.vertx.core.Vertx;
import io.vertx.pgclient.PgBuilder;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.Tuple;

import java.io.IOException;
import java.time.Clock;
import java.time.ZoneOffset;

/** Expires owned observations and then reclaims immutable generations with no remaining reader entitlement. */
public final class VisitRetention implements AutoCloseable {
    private static final String OLD_VISITS = """
            delete from trace_visits where id in (
                select v.id from trace_visits v where v.started_at < $1
                and not exists (select 1 from work w where w.id=v.message_id)
                and not exists (select 1 from dlq d where d.id=v.message_id)
                and not exists (select 1 from messages m where m.id=v.message_id and m.created_at >= $1)
                order by v.started_at,v.id limit $2 for update skip locked)
            """;
    private static final String OLD_EXECUTIONS = """
            delete from trace_executions where id in (
                select e.id from trace_executions e where e.started_at < $1
                and not exists (select 1 from trace_visits v where v.execution=e.id)
                and not exists (select 1 from work w where w.id=e.message_id)
                and not exists (select 1 from dlq d where d.id=e.message_id)
                order by e.started_at,e.id limit $2 for update skip locked)
            """;
    private static final String OLD_TERMINALS = """
            delete from trace_terminals where execution in (
                select t.execution from trace_terminals t where t.ended_at < $1
                and not exists (select 1 from trace_executions e where e.id=t.execution)
                and not exists (select 1 from trace_visits v where v.execution=t.execution)
                order by t.ended_at,t.execution limit $2 for update skip locked)
            """;
    private final Pool pool;
    private final TraceArchive journal;
    private final Retention.Config config;
    private final Clock clock;
    private final Timer timer;
    private Timer.Cancellable next;
    private Thread worker;
    private volatile boolean closed;

    VisitRetention(Pool pool, TraceArchive journal, Retention.Config config, Clock clock, Timer timer) {
        this.pool = pool;
        this.journal = journal;
        this.config = config;
        this.clock = clock;
        this.timer = timer;
    }

    /** Runs one retention sweep against this holder while a previous binary owns its delivery journal. */
    public static void main(String[] args) throws IOException {
        if (args.length != 0) throw new IllegalArgumentException("VisitRetention uses the holder's environment");
        var config = NodeConfig.from(System.getenv());
        var vertx = Vertx.vertx();
        try {
            var pg = config.pg();
            var pool = PgBuilder.pool().connectingTo(Node.connectOptions(pg, "trace-expiry", config.nodeId()))
                    .with(new PoolOptions().setMaxSize(2).setConnectionTimeout(Math.toIntExact(pg.poolWait().toMillis()))
                            .setConnectionTimeoutUnit(java.util.concurrent.TimeUnit.MILLISECONDS).setMaxWaitQueueSize(pg.poolQueue()))
                    .using(vertx).build();
            try { expireOnly(pool, config.journal(), config.retention(), Clock.systemUTC()); }
            finally { pool.close().await(); }
        } finally { vertx.close().await(); }
    }

    static void expireOnly(Pool pool, JournalConfig config, Retention.Config retention, Clock clock) throws IOException {
        var rows = pool.preparedQuery("select journal_id from journal_nodes where node=$1").execute(Tuple.of(config.node())).await();
        if (rows.size() != 1) throw new IOException("no registered journal for the retention worker");
        var archive = TraceArchive.expiryOnly(config, rows.iterator().next().getUUID(0));
        new VisitRetention(pool, archive, retention, clock, null).sweep();
    }

    synchronized void start() {
        if (closed) return;
        worker = Thread.ofVirtual().name("rail8-visit-retention").start(() -> {
            try {
                sweep();
            } catch (IOException | RuntimeException failed) {
                System.getLogger(VisitRetention.class.getName()).log(System.Logger.Level.WARNING, "Visit retention could not finish", failed);
            } finally {
                synchronized (this) {
                    worker = null;
                    notifyAll();
                    if (!closed) next = timer.schedule(config.interval(), this::start);
                }
            }
        });
    }

    void sweep() throws IOException {
        int batch = config.batch();
        var bound = Tuple.of(clock.instant().minus(config.maxAge()).atOffset(ZoneOffset.UTC), batch);
        for (String sql : java.util.List.of(OLD_VISITS, OLD_EXECUTIONS, OLD_TERMINALS)) {
            while (!closed && pool.preparedQuery(sql).execute(bound).await().rowCount() >= batch) {
                // Continue in a fresh transaction, releasing locks between batches.
            }
        }
        long after = 0;
        while (!closed) {
            int limit = Math.min(batch, 200);
            var candidates = new java.util.TreeSet<>(journal.traceGenerations(after, limit));
            var absent = pool.preparedQuery("""
                    select id from trace_versions b where node=$1 and journal_id=$2 and id>$3
                    and not exists (select 1 from trace_details where input_version=b.id or output_version=b.id)
                    order by id limit $4
                    """).execute(Tuple.of(journal.node(), journal.traceId(), after, limit)).await();
            for (var row : absent) candidates.add(row.getLong(0));
            if (candidates.isEmpty()) return;
            for (long generation : candidates.stream().limit(limit).toList()) {
                if (closed) return;
                reclaim(generation);
                after = generation;
            }
        }
    }

    private void reclaim(long generation) throws IOException {
        boolean orphan = false;
        var conn = pool.getConnection().await();
        try {
            var tx = conn.begin().await();
            try {
                boolean locked = conn.preparedQuery("select pg_try_advisory_xact_lock($1::bigint)")
                        .execute(Tuple.of(-generation)).await().iterator().next().getBoolean(0);
                if (locked) {
                    var version = Tuple.of(generation, journal.node(), journal.traceId());
                    var rows = conn.preparedQuery("select node,journal_id from trace_versions where id=$1 for update")
                            .execute(Tuple.of(generation)).await();
                    var owner = rows.size() == 0 ? null : rows.iterator().next();
                    boolean local = owner == null || journal.node().equals(owner.getString(0)) && journal.traceId().equals(owner.getUUID(1));
                    if (local && conn.preparedQuery("""
                            select 1 from trace_details where input_version=$1 or output_version=$1 limit 1
                            """).execute(Tuple.of(generation)).await().size() == 0) {
                        conn.preparedQuery("delete from trace_versions where id=$1 and node=$2 and journal_id=$3").execute(version).await();
                        orphan = true;
                    }
                }
                tx.commit().await();
            } catch (RuntimeException failed) {
                tx.rollback().await();
                throw failed;
            }
        } finally {
            conn.close().await();
        }
        if (orphan) journal.deleteTrace(generation);
    }

    @Override public synchronized void close() {
        closed = true;
        if (next != null) next.cancel();
        boolean interrupted = false;
        while (worker != null) {
            try { wait(); }
            catch (InterruptedException stopped) { interrupted = true; }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }
}
