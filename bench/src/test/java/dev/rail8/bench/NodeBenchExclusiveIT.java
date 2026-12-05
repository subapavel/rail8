package dev.rail8.bench;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.rail8.testkit.SharedPostgres;
import io.vertx.core.json.JsonObject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The node bench's scenarios of an input that receives on one node at a time: the bench's feed input alone, beside the http
 * input, and beside it with the node's fence closed once mid-window. Each run exits 0 with its record, and every message it
 * counts accepted is saved under its own flow.
 */
@Timeout(value = 300, unit = TimeUnit.SECONDS)
class NodeBenchExclusiveIT {

    static final SharedPostgres pg = SharedPostgres.database();
    static final AtomicInteger cases = new AtomicInteger();

    @TempDir Path dir;

    @BeforeAll static void start() { pg.start(); }

    @AfterAll static void stop() { pg.stop(); }

    @Test
    void theFeedInputAloneSavesEveryMessageItPushes() throws Exception {
        String db = database();
        JsonObject json = run(db, "exclusive", 200, 8);
        assertEquals(200, json.getInteger("messages"), json.encode());
        assertEquals(0, json.getInteger("failed"), json.encode());
        assertEquals(0L, json.getLong("refusedBusy"), "nothing closed the gate: " + json.encode());
        assertTrue(json.getDouble("throughputPerSecond") > 0 && json.getDouble("p99Ms") >= json.getDouble("p50Ms"), json.encode());
        assertTrue(json.getDouble("commitsPerMessage") >= 1, "each accepted message is at least one commit: " + json.encode());
        assertNull(json.getValue("http"), "no http input beside it: " + json.encode());
        assertEquals(220, count(db, "select count(distinct id) from messages where flow = 'bench/feed'"), "the warm-up's and the window's");
        assertEquals(0, count(db, "select count(*) from messages where flow = 'bench/bench'"));
    }

    @Test
    void besideTheHttpInputEachInputSavesItsHalf() throws Exception {
        String db = database();
        JsonObject json = run(db, "exclusive-mixed", 200, 8);
        assertEquals(100, json.getInteger("messages"), "the feed input's half: " + json.encode());
        JsonObject http = json.getJsonObject("http");
        assertNotNull(http, json.encode());
        assertEquals(100, http.getInteger("messages"), "the http input's half: " + json.encode());
        assertEquals(0, json.getInteger("failed"), json.encode());
        assertTrue(json.getDouble("totalThroughputPerSecond") > json.getDouble("throughputPerSecond") * 0.5, json.encode());
        assertEquals(120, count(db, "select count(distinct id) from messages where flow = 'bench/feed'"));
        assertEquals(120, count(db, "select count(distinct id) from messages where flow = 'bench/bench'"));
    }

    @Test
    void aClosedFenceRefusesTheFeedInputsMembersBusyWhileTheHttpInputsSave() throws Exception {
        String db = database();
        // the feed must still push after the fence closed: up to half a lease after the lock, a third into its messages
        JsonObject json = run(db, "exclusive-fenced", 12_000, 64);
        assertTrue(json.getLong("refusedBusy") > 0, "deliveries refused BUSY while the fence was closed: " + json.encode());
        assertTrue(json.getLong("arriveBusy") > 0, "and arrivals refused at the closed gate: " + json.encode());
        assertEquals(0, json.getInteger("failed"), "every message of both inputs saved in the end: " + json.encode());
        assertEquals(0, json.getJsonObject("http").getInteger("failed"), json.encode());
        assertEquals(6_020, count(db, "select count(distinct id) from messages where flow = 'bench/feed'"),
                "each feed message saved once: a refused delivery saved nothing");
        assertEquals(6_020, count(db, "select count(distinct id) from messages where flow = 'bench/bench'"));
    }

    /** One run of {@code scenario} on {@code db}, 20 warm-up messages an input; exits 0; its record. */
    JsonObject run(String db, String scenario, int messages, int concurrency) throws Exception {
        Path out = dir.resolve(scenario + ".json");
        String[] args = {"--host", pg.getHost(), "--port", String.valueOf(pg.getMappedPort(5432)), "--db", db, "--user", pg.getUsername(),
                "--password", pg.getPassword(), "--scenario", scenario, "--messages", String.valueOf(messages), "--warmup", "20",
                "--concurrency", String.valueOf(concurrency), "--name", "it-" + scenario, "--out", out.toString(), "--commit", "test"};
        assertEquals(0, NodeBenchMain.run(args), "the " + scenario + " run exits 0");
        return new JsonObject(Files.readString(out));
    }

    /** A fresh database for the case; the harness migrates it. */
    static String database() throws SQLException {
        String db = "exclusive_bench_" + cases.incrementAndGet();
        try (Connection c = connect(pg.getDatabaseName()); Statement s = c.createStatement()) {
            s.execute("CREATE DATABASE \"" + db + "\"");
        }
        return db;
    }

    static Connection connect(String db) throws SQLException {
        return DriverManager.getConnection("jdbc:postgresql://" + pg.getHost() + ":" + pg.getMappedPort(5432) + "/" + db,
                pg.getUsername(), pg.getPassword());
    }

    static long count(String db, String query) throws SQLException {
        try (Connection c = connect(db); Statement s = c.createStatement(); ResultSet r = s.executeQuery(query)) {
            assertTrue(r.next(), query);
            return r.getLong(1);
        }
    }
}
