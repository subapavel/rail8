package dev.rail8.bench;

import dev.rail8.runtime.access.Access;
import dev.rail8.runtime.access.Action;
import dev.rail8.runtime.access.Argon2id;
import dev.rail8.runtime.access.Caller;
import dev.rail8.runtime.access.Decision;
import dev.rail8.runtime.access.HashPlaces;
import dev.rail8.runtime.access.ObjectKind;
import dev.rail8.runtime.access.PgAccess;
import dev.rail8.runtime.access.Ref;
import dev.rail8.runtime.db.Migrations;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.Tuple;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The cost of the access check's one statement, per caller of {@link AccessCallers}, on a pool of two connections as the node's
 * access pool has: for a GET (no protected mark read) and for a request that changes something, the latency of one request alone
 * (the statement's time and its round trip) and of {@value #AT_ONCE} at once (the difference is the wait for a connection of the
 * pool), and the bytes the statement's access part returns. Then a revoke: an assignment deleted through one node's pool and the
 * next request on another node's, which must not hold it.
 *
 * <p>Arguments: BenchMain's {@code --host --port --db --user --password}, {@code --requests} (2000 a caller and a kind of request),
 * {@code --out} (bench/out/access.json), {@code --commit}. The database's name must contain {@code bench}: the run empties its
 * users and the access model. Exit 0, or 3 when a request was refused or the revoke was not seen.
 */
public final class AccessBenchMain {

    /** The requests sent at once to measure the pool's wait. */
    static final int AT_ONCE = 16;

    private AccessBenchMain() {}

    public static void main(String[] args) throws Exception {
        System.exit(run(args));
    }

    static int run(String[] args) throws Exception {
        Map<String, String> a = BenchMain.parse(args);
        String db = a.getOrDefault("db", "rail8_bench");
        if (!db.contains("bench")) throw new IllegalArgumentException("--db '" + db + "' does not name a bench database: the run empties its users");
        String host = a.getOrDefault("host", "localhost");
        int port = Integer.parseInt(a.getOrDefault("port", "5432"));
        String user = a.getOrDefault("user", "rail8");
        String password = a.getOrDefault("password", "rail8");
        int requests = Integer.parseInt(a.getOrDefault("requests", "2000"));
        Path out = Path.of(a.getOrDefault("out", "bench/out/access.json"));
        Migrations.migrate("jdbc:postgresql://" + host + ":" + port + "/" + db, user, password);
        Vertx vertx = Vertx.vertx();
        PgConnectOptions connect = new PgConnectOptions().setHost(host).setPort(port).setDatabase(db).setUser(user).setPassword(password);
        Pool setup = PgBuilder.pool().connectingTo(connect).with(new PoolOptions().setMaxSize(1)).using(vertx).build();
        Pool poolA = PgBuilder.pool().connectingTo(connect).with(new PoolOptions().setMaxSize(2)).using(vertx).build();
        Pool poolB = PgBuilder.pool().connectingTo(connect).with(new PoolOptions().setMaxSize(2)).using(vertx).build();
        try {
            return measure(a, setup, poolA, poolB, requests, out);
        } finally {
            setup.close().await();
            poolA.close().await();
            poolB.close().await();
            vertx.close().await();
        }
    }

    private static int measure(Map<String, String> a, Pool setup, Pool poolA, Pool poolB, int requests, Path out) throws Exception {
        setup.query("truncate audit, sessions, tokens, devices, direct_roles, assignments, group_mappings, group_members, groups,"
                + " team_administrators, owner_marks, protected_objects, teams, roles, login_limits, users restart identity").execute().await();
        Map<String, String> tokens = AccessCallers.seed(setup);
        Access nodeA = new PgAccess(poolA, Clock.systemUTC(), new Argon2id(new SecureRandom()), new HashPlaces(), new SecureRandom(), Optional.empty());
        Access nodeB = new PgAccess(poolB, Clock.systemUTC(), new Argon2id(new SecureRandom()), new HashPlaces(), new SecureRandom(), Optional.empty());
        JsonObject callers = new JsonObject();
        int failed = 0;
        for (String caller : AccessCallers.NAMES) {
            JsonObject of = new JsonObject();
            for (boolean changes : new boolean[] {false, true}) {
                String token = tokens.get(caller);
                LatencyStats alone = new LatencyStats(requests);
                for (int i = 0; i < Math.min(200, requests); i++) nodeA.authenticate(Optional.of("Bearer " + token), Optional.empty(), changes);
                for (int i = 0; i < requests; i++) {
                    long t0 = System.nanoTime();
                    nodeA.authenticate(Optional.of("Bearer " + token), Optional.empty(), changes);
                    alone.record(System.nanoTime() - t0);
                }
                LatencyStats together = new LatencyStats(requests);
                try (ExecutorService senders = Executors.newVirtualThreadPerTaskExecutor()) {
                    java.util.concurrent.atomic.AtomicInteger next = new java.util.concurrent.atomic.AtomicInteger();
                    for (int s = 0; s < AT_ONCE; s++) {
                        senders.execute(() -> {
                            while (next.getAndIncrement() < requests) {
                                long t0 = System.nanoTime();
                                nodeA.authenticate(Optional.of("Bearer " + token), Optional.empty(), changes);
                                together.record(System.nanoTime() - t0);
                            }
                        });
                    }
                }
                long bytes = setup.preparedQuery("select octet_length(row_to_json(acc)::text) from users u " + PgAccess.ACCESS + " where u.name = $1")
                        .execute(Tuple.of(AccessCallers.account(caller), changes)).await().iterator().next().getLong(0);
                of.put(changes ? "change" : "get", new JsonObject()
                        .put("aloneP50Ms", alone.percentileMillis(50)).put("aloneP99Ms", alone.percentileMillis(99))
                        .put("atOnceP50Ms", together.percentileMillis(50)).put("atOnceP99Ms", together.percentileMillis(99))
                        .put("poolWaitP50Ms", together.percentileMillis(50) - alone.percentileMillis(50))
                        .put("bytes", bytes));
            }
            callers.put(caller, of);
        }
        JsonObject revoke = revoke(setup, poolA, nodeA, nodeB, tokens.get("prefix-few"));
        if (!revoke.getBoolean("seenOnB")) failed++;
        JsonObject json = new JsonObject().put("name", "access").put("requests", requests).put("atOnce", AT_ONCE).put("callers", callers)
                .put("revoke", revoke).put("machine", BenchMain.machine()).put("date", Instant.now().toString())
                .put("commit", a.getOrDefault("commit", System.getenv().getOrDefault("GIT_COMMIT", "unknown")));
        Files.createDirectories(out.toAbsolutePath().getParent());
        Files.writeString(out, json.encodePrettily() + "\n");
        System.out.println(json.encodePrettily());
        return failed == 0 ? 0 : 3;
    }

    /**
     * An assignment over {@code package:revoked} added for the caller of {@code token}, read on node B, deleted through node A's
     * pool {@code poolA}, and the next request on B: {@code heldBefore}, {@code seenOnB} (the next request no longer holds it) and the time from
     * the delete's commit to B's answer.
     */
    private static JsonObject revoke(Pool setup, Pool poolA, Access nodeA, Access nodeB, String token) {
        Ref revoked = new Ref(ObjectKind.PACKAGE, "revoked");
        long id = setup.preparedQuery("insert into assignments (user_id, role, kind, pattern, granted_at, granted_by)"
                + " select id, 'developer', 'package', 'revoked', now(), 'bench' from users where name = $1 returning id")
                .execute(Tuple.of(AccessCallers.account("prefix-few"))).await().iterator().next().getLong(0);
        boolean before = deploys(nodeB, token, revoked);
        poolA.preparedQuery("delete from assignments where id = $1").execute(Tuple.of(id)).await();
        long t0 = System.nanoTime();
        boolean after = deploys(nodeB, token, revoked);
        double ms = (System.nanoTime() - t0) / 1_000_000.0;
        boolean onA = deploys(nodeA, token, revoked);
        return new JsonObject().put("heldBefore", before).put("seenOnB", before && !after && !onA).put("nextRequestOnBMs", ms);
    }

    private static boolean deploys(Access node, String token, Ref on) {
        Caller caller = node.authenticate(Optional.of("Bearer " + token), Optional.empty(), true);
        return caller.decide(Action.PACKAGE_DEPLOY, Optional.of(on)) instanceof Decision.Granted;
    }
}
