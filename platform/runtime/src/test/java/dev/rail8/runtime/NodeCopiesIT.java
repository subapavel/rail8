package dev.rail8.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.rail8.runtime.deploy.GitRepos;
import dev.rail8.runtime.node.Node;
import dev.rail8.runtime.node.NodeConfig;
import dev.rail8.runtime.node.OnVirtualThread;
import dev.rail8.runtime.node.TestJournalKey;
import dev.rail8.testkit.SharedPostgres;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The working copies on a node against a real Postgres. With {@code RAIL8_COPIES_DIR} the node opens the copies' own pool and shows the copies in {@code /health}: off until the pool's row is set,
 * on when the row reads the node's base and folder, and origin-differs when it reads others; it closes that pool on its stop. A
 * directory inside the deploys' git cache refuses the start. Every case runs on a database of its own.
 */
class NodeCopiesIT {

    static final SharedPostgres pg = SharedPostgres.database();
    static final AtomicInteger cases = new AtomicInteger();
    static Vertx vertx;

    @TempDir Path data;
    String database;
    Pool db;
    Node node;

    @BeforeAll
    static void start() {
        pg.start();
        vertx = Vertx.vertx();
    }

    @AfterAll
    static void stop() {
        vertx.close().await();
        pg.stop();
    }

    @BeforeEach
    void createTheCaseDatabase() throws Exception {
        database = "copies_" + cases.incrementAndGet();
        try (Connection admin = DriverManager.getConnection(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
             Statement create = admin.createStatement()) {
            create.execute("CREATE DATABASE \"" + database + "\"");
        }
        db = PgBuilder.pool().connectingTo(new PgConnectOptions().setHost(pg.getHost()).setPort(pg.getMappedPort(5432)).setDatabase(database)
                .setUser(pg.getUsername()).setPassword(pg.getPassword())).with(new PoolOptions().setMaxSize(2)).using(vertx).build();
    }

    @AfterEach
    void closeEverything() throws Exception {
        if (node != null) OnVirtualThread.call(() -> { node.close(); return null; });
        db.close().await();
    }

    Map<String, String> env(Path copies) throws Exception {
        Map<String, String> env = new HashMap<>();
        env.put("RAIL8_ENV", "ci");
        GitRepos.with(env);
        env.put("RAIL8_NODE_ID", "node-copies");
        env.put("RAIL8_ADMIN_PORT", "0");
        env.put("RAIL8_PEER_PORT", "0");
        env.put("RAIL8_HTTP_PORT", "0");
        env.put("RAIL8_DATA_DIR", Files.createDirectories(data.resolve("node")).toString());
        env.put("RAIL8_PG_HOST", pg.getHost());
        env.put("RAIL8_PG_PORT", String.valueOf(pg.getMappedPort(5432)));
        env.put("RAIL8_PG_DATABASE", database);
        env.put("RAIL8_PG_USER", pg.getUsername());
        env.put("RAIL8_PG_PASSWORD", pg.getPassword());
        env.put("RAIL8_PG_POOL_SIZE", "4");
        env.put("RAIL8_COPIES_DIR", copies.toString());
        TestJournalKey.with(env);
        return env;
    }

    Node startNode(Map<String, String> env) throws Exception {
        NodeConfig config = NodeConfig.from(env);
        return OnVirtualThread.call(() -> Node.start(config, vertx, ctx -> List.of(), List.of(), List.of()));
    }

    static String copiesHealth(Node node) throws Exception {
        HttpResponse<String> health = NodeIT.get(node.adminPort(), "/health");
        assertEquals(200, health.statusCode(), "the copies never turn health to 503: " + health.body());
        return new JsonObject(health.body()).getJsonObject("copies").getString("state");
    }

    void setPool(String base) {
        long root = db.query("insert into users (name, kind, source, created_at, created_by) values ('root', 'person', 'rail8', now(), 'ops')"
                + " on conflict (name) do update set name = excluded.name returning id").execute().await().iterator().next().getLong(0);
        db.preparedQuery("insert into copy_pool (state, base, folder, branch, set_by, set_at, minute_from, hour_from)"
                        + " values ('open', $1, '', 'refs/heads/main', $2, now(), now(), now())"
                        + " on conflict (id) do update set base = excluded.base")
                .execute(Tuple.of(base, root)).await();
    }

    @Test
    void aNodeWithCopiesShowsThemAndKeepsTheirSessionsOnTheirOwnPool() throws Exception {
        Path copies = data.resolve("copies");
        Map<String, String> env = env(copies);
        node = startNode(env);
        assertTrue(Files.isDirectory(copies), "the node made its copies' directory");
        assertEquals("OFF", copiesHealth(node), "no pool row: no copies");

        setPool(NodeConfig.from(env).git().orElseThrow().base().toString());
        assertEquals("OPEN", copiesHealth(node));
        setPool("file:///elsewhere/");
        assertEquals("ORIGIN_DIFFERS", copiesHealth(node));

        Row session = db.query("select count(*) from pg_stat_activity where application_name = 'rail8-copies@node-copies'").execute().await().iterator().next();
        assertTrue(session.getLong(0) >= 1 && session.getLong(0) <= 2, "the copies' own pool, of at most two: " + session.getLong(0));
        HttpResponse<String> unsigned = NodeIT.get(node.adminPort(), "/admin/copies");
        assertEquals(403, unsigned.statusCode(), unsigned.body());

        OnVirtualThread.call(() -> { node.close(); return null; });
        node = null;
        assertEquals(0L, db.query("select count(*) from pg_stat_activity where application_name = 'rail8-copies@node-copies'").execute().await()
                .iterator().next().getLong(0), "the stop closed the copies' pool");
    }

    @Test
    void aDirectoryInTheDeploysGitCacheRefusesTheStart() throws Exception {
        Map<String, String> env = env(data.resolve("node/git/copies"));
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> startNode(env));
        assertTrue(refused.getMessage().contains("RAIL8_COPIES_DIR"), refused.getMessage());
    }
}
