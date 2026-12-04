package dev.rail8.bench;

import dev.rail8.api.adapter.Mode;
import dev.rail8.core.node.Inputs;
import dev.rail8.core.node.Schedule;
import dev.rail8.runtime.db.Migrations;
import dev.rail8.runtime.node.PgInputs;
import dev.rail8.runtime.node.PgMembership;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.Row;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

/**
 * The Postgres cost of inputs in rounds: {@code --inputs} inputs (100) at {@code every: --every} (1s) on {@code --nodes} nodes
 * (3), each node joined with its own membership connection and all of them on one pool of the store, its statements prepared
 * once per connection as the node's are. At each slot every node
 * sends the one tick a node's queue sends when its places come due, claiming every place, and releases each round it was
 * granted at once with its result, as a round that found nothing does. Renewals of the nodes' leases are left out: they cost
 * the same with no input. After {@code --warmup} (10 s) it measures for {@code --seconds} (60 s): the rounds granted, the
 * calls and their latency at the client, and from the database the commits, the WAL written and the updates of the
 * {@code inputs} rows, each per second. Writes the record to {@code --out} and prints it.
 *
 * <p>Arguments: {@code --host --port --db --user --password} of a database whose name contains {@code bench}, which it
 * migrates; {@code --out} (bench/out/rounds-cost.json).
 */
public final class RoundsCostMain {

    private RoundsCostMain() {}

    public static void main(String[] args) throws IOException {
        Map<String, String> a = BenchMain.parse(args);
        int inputs = Integer.parseInt(a.getOrDefault("inputs", "100"));
        int nodes = Integer.parseInt(a.getOrDefault("nodes", "3"));
        Duration every = Duration.parse("PT" + a.getOrDefault("every", "1s").toUpperCase());
        int warmup = Integer.parseInt(a.getOrDefault("warmup", "10"));
        int seconds = Integer.parseInt(a.getOrDefault("seconds", "60"));
        String db = a.getOrDefault("db", "rail8_bench_rounds");
        if (!db.contains("bench")) throw new IllegalArgumentException("--db '" + db + "' does not name a bench database (its name contains 'bench')");
        PgConnectOptions connect = new PgConnectOptions().setHost(a.getOrDefault("host", "localhost")).setPort(Integer.parseInt(a.getOrDefault("port", "5432")))
                .setDatabase(db).setUser(a.getOrDefault("user", "rail8")).setPassword(a.getOrDefault("password", "rail8"))
                .setCachePreparedStatements(true).setPreparedStatementCacheSqlLimit(8192);   // as the node connects
        Path out = Path.of(a.getOrDefault("out", "bench/out/rounds-cost.json"));
        Migrations.migrate("jdbc:postgresql://" + connect.getHost() + ":" + connect.getPort() + "/" + db, connect.getUser(), connect.getPassword());

        Vertx vertx = Vertx.vertx();
        Pool pool = PgBuilder.pool().connectingTo(connect).with(new PoolOptions().setMaxSize(4 * nodes)).using(vertx).build();
        try {
            pool.query("delete from inputs").execute().await();
            Schedule schedule = Schedule.parse(Map.of("every", a.getOrDefault("every", "1s")));
            List<Inputs.Placed> placed = new ArrayList<>();
            List<Inputs.Claim> claims = new ArrayList<>();
            for (int i = 0; i < inputs; i++) {
                placed.add(new Inputs.Placed("bench-input-" + i, "bench/flow-" + i, "r1", Mode.ROUNDS, schedule));
                claims.add(new Inputs.Claim("bench-input-" + i, "r1", Mode.ROUNDS, schedule));
            }
            PgInputs.deploy(pool, "bench", placed).await();
            PgInputs store = new PgInputs(pool);
            List<PgMembership> memberships = new ArrayList<>();
            List<Long> epochs = new ArrayList<>();
            for (int n = 0; n < nodes; n++) {
                PgMembership m = PgMembership.connecting(vertx, connect);
                memberships.add(m);
                epochs.add(m.join("bench-node-" + n, Duration.ofMinutes(10)).await());
            }

            Stats ticks = new Stats();
            Stats releases = new Stats();
            AtomicLong granted = new AtomicLong();
            long start = System.nanoTime();
            long end = start + Duration.ofSeconds(warmup + seconds).toNanos();
            long measureFrom = start + Duration.ofSeconds(warmup).toNanos();
            JsonObject before = null;
            List<Thread> threads = new ArrayList<>();
            for (int n = 0; n < nodes; n++) {
                String node = "bench-node-" + n;
                long epoch = epochs.get(n);
                threads.add(Thread.ofVirtual().start(() -> {
                    long attempt = 0;
                    for (long slot = start; slot < end; slot += every.toNanos()) {
                        LockSupport.parkNanos(slot - System.nanoTime());
                        boolean measured = slot >= measureFrom;
                        long t0 = System.nanoTime();
                        Inputs.Tick t = store.tick(node, epoch, ++attempt, Duration.ofSeconds(15), claims, Set.of()).await();
                        if (measured) ticks.add(System.nanoTime() - t0);
                        Set<Long> adopted = new HashSet<>();
                        for (Inputs.Grant g : t.granted()) {
                            adopted.add(g.holding().token());
                            if (measured) granted.incrementAndGet();
                            long r0 = System.nanoTime();
                            store.release(node, epoch, g.holding(), g.round(), new Inputs.Result(0, 0, Inputs.Outcome.DONE, null)).await();
                            if (measured) releases.add(System.nanoTime() - r0);
                        }
                    }
                }));
            }
            LockSupport.parkNanos(measureFrom - System.nanoTime());
            before = database(pool);
            for (Thread t : threads) t.join();
            JsonObject after = database(pool);

            JsonObject record = new JsonObject().put("name", "rounds-cost").put("machine", BenchMain.machine()).put("date", Instant.now().toString())
                    .put("commit", a.getOrDefault("commit", System.getenv().getOrDefault("GIT_COMMIT", "unknown")))
                    .put("inputs", inputs).put("nodes", nodes).put("every", every.toString()).put("seconds", seconds)
                    .put("roundsPerSecond", granted.get() / (double) seconds)
                    .put("ticksPerSecond", ticks.count() / (double) seconds).put("tickMs", ticks.json())
                    .put("releasesPerSecond", releases.count() / (double) seconds).put("releaseMs", releases.json());
            for (String field : List.of("commits", "walBytes", "updates", "hotUpdates")) {
                record.put(field + "PerSecond", (after.getLong(field) - before.getLong(field)) / (double) seconds);
            }
            record.put("deadTuplesAtEnd", after.getLong("dead")).put("liveTuplesAtEnd", after.getLong("live"));
            Files.createDirectories(out.toAbsolutePath().getParent());
            Files.writeString(out, record.encodePrettily() + "\n");
            System.out.println(record.encodePrettily());
            for (PgMembership m : memberships) m.close().await();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        } finally {
            pool.close().await();
            vertx.close().await();
        }
    }

    /** The database's cumulative counters: commits, WAL bytes, and the updates and tuples of {@code inputs}. */
    private static JsonObject database(Pool pool) {
        pool.query("select pg_stat_force_next_flush()").execute().await();
        Row r = pool.query("""
                select (select xact_commit from pg_stat_database where datname = current_database()) as commits,
                       (select wal_bytes from pg_stat_wal)::bigint as wal_bytes,
                       n_tup_upd, n_tup_hot_upd, n_dead_tup, n_live_tup
                  from pg_stat_user_tables where relname = 'inputs'""").execute().await().iterator().next();
        return new JsonObject().put("commits", r.getLong("commits")).put("walBytes", r.getLong("wal_bytes")).put("updates", r.getLong("n_tup_upd"))
                .put("hotUpdates", r.getLong("n_tup_hot_upd")).put("dead", r.getLong("n_dead_tup")).put("live", r.getLong("n_live_tup"));
    }

    /** Latencies in ns: their count, median, 99th percentile and largest, in ms. */
    private static final class Stats {
        private final ConcurrentLinkedQueue<Long> samples = new ConcurrentLinkedQueue<>();

        void add(long nanos) {
            samples.add(nanos);
        }

        long count() {
            return samples.size();
        }

        JsonObject json() {
            List<Long> sorted = samples.stream().sorted().toList();
            if (sorted.isEmpty()) return new JsonObject();
            return new JsonObject().put("p50", sorted.get(sorted.size() / 2) / 1e6).put("p99", sorted.get((int) (sorted.size() * 0.99)) / 1e6)
                    .put("max", sorted.getLast() / 1e6);
        }
    }
}
