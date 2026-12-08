package dev.rail8.runtime;

import dev.rail8.components.http.HttpAdapter;
import dev.rail8.runtime.adapter.AdapterComponent;
import dev.rail8.runtime.deploy.GitRepos;
import dev.rail8.runtime.node.Node;
import dev.rail8.runtime.node.NodeConfig;
import dev.rail8.runtime.node.OnVirtualThread;
import dev.rail8.runtime.node.TestJournalKey;
import dev.rail8.steps.validate.XsdValidate;
import dev.rail8.steps.xslt.SaxonXml;
import dev.rail8.testkit.SharedPostgres;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServer;
import io.vertx.core.json.JsonObject;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The feed of message history on a node against a real Postgres and a stand-in for ClickHouse's HTTP interface. With a
 * ClickHouse that takes the connection and never answers, invoices are still accepted, delivered and recorded, {@code /health}
 * stays 200, and the feed ships nothing and reads {@code DOWN}. With one that answers, the rows of a delivered invoice reach it
 * in an insert into {@code message_rows} under a token of the stream {@code history}, and the feed reads {@code OK}.
 *
 * <p>The package is the demo with {@code invoice-async}, its partner a local HTTP server that answers the demo's ack at once.
 * Every case runs on a database of its own.
 */
class NodeFeedIT {

    static final SharedPostgres pg = SharedPostgres.database();
    static final AtomicInteger cases = new AtomicInteger();
    static Vertx vertx;

    @TempDir Path data;
    String database;
    Pool db;
    final List<Node> nodes = new CopyOnWriteArrayList<>();
    final List<HttpServer> servers = new CopyOnWriteArrayList<>();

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
    void createTheCaseDatabase() throws SQLException {
        database = "feed_" + cases.incrementAndGet();
        try (Connection admin = DriverManager.getConnection(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
             Statement create = admin.createStatement()) {
            create.execute("CREATE DATABASE \"" + database + "\"");
        }
        db = PgBuilder.pool().connectingTo(new PgConnectOptions().setHost(pg.getHost()).setPort(pg.getMappedPort(5432)).setDatabase(database)
                .setUser(pg.getUsername()).setPassword(pg.getPassword())).with(new PoolOptions().setMaxSize(2)).using(vertx).build();
    }

    @AfterEach
    void closeEverything() throws Exception {
        for (Node n : nodes) OnVirtualThread.call(() -> { n.close(); return null; });
        for (HttpServer s : servers) s.close().await();
        db.close().await();
    }

    // --- fixture

    /** One request to the stand-in: its URL parameters' raw query and its body. */
    record Request(String query, String body) { }

    /**
     * A stand-in for ClickHouse's HTTP interface that records every request; it answers each with {@code 200} and an empty
     * body ({@code 0} for the schema's version), or, when {@code answers} is false, reads the request and never answers.
     */
    HttpServer clickHouse(List<Request> saw, boolean answers) {
        HttpServer server = vertx.createHttpServer().requestHandler(req -> req.body().onSuccess(b -> {
            String body = b.toString(StandardCharsets.UTF_8);
            saw.add(new Request(req.query() == null ? "" : req.query(), body));
            if (answers) req.response().end(body.startsWith("select max(") ? "0\n" : "");
        })).listen(0, "127.0.0.1").await();
        servers.add(server);
        return server;
    }

    /** A partner that answers the demo's ack to each request at once and counts them. */
    HttpServer partner(AtomicInteger saw) throws IOException {
        Buffer ack = Buffer.buffer(Files.readAllBytes(InvoiceAsyncIT.DEMO.resolve("fixtures/partner-ack.xml")));
        HttpServer server = vertx.createHttpServer().requestHandler(req -> req.body().onSuccess(b -> {
            saw.incrementAndGet();
            req.response().putHeader("content-type", "application/xml").end(ack);
        })).listen(0, "127.0.0.1").await();
        servers.add(server);
        return server;
    }

    /** Node {@code node-feed} on the case database, its feed shipping to {@code clickHouse} with a time-out of one second. */
    Node startNode(HttpServer clickHouse) throws Exception {
        Map<String, String> env = new HashMap<>();
        env.put("RAIL8_ENV", "ci");
        env.put("RAIL8_INSTALLATION", "test");
        GitRepos.with(env);
        env.put("RAIL8_NODE_ID", "node-feed");
        env.put("RAIL8_ADMIN_PORT", "0");
        env.put("RAIL8_PEER_PORT", "0");
        env.put("RAIL8_HTTP_PORT", "0");
        env.put("RAIL8_DATA_DIR", Files.createDirectories(data.resolve("node-feed")).toString());
        env.put("RAIL8_PG_HOST", pg.getHost());
        env.put("RAIL8_PG_PORT", String.valueOf(pg.getMappedPort(5432)));
        env.put("RAIL8_PG_DATABASE", database);
        env.put("RAIL8_PG_USER", pg.getUsername());
        env.put("RAIL8_PG_PASSWORD", pg.getPassword());
        env.put("RAIL8_PG_POOL_SIZE", "4");
        env.put("RAIL8_CLICKHOUSE_URL", "http://127.0.0.1:" + clickHouse.actualPort() + "/rail8");
        env.put("RAIL8_CLICKHOUSE_USER", "rail8");
        env.put("RAIL8_CLICKHOUSE_PASSWORD", "ch-pass");
        env.put("RAIL8_FEED_TIMEOUT", "PT1S");
        TestJournalKey.with(env);
        SaxonXml xml = new SaxonXml();
        NodeConfig config = NodeConfig.from(env);
        Node node = OnVirtualThread.call(() -> Node.start(config, vertx, ctx -> List.of(AdapterComponent.begun(new HttpAdapter(), ctx)),
                Stream.concat(xml.steps().stream(), new XsdValidate().steps().stream()).toList(), xml.languages()));
        nodes.add(node);
        return node;
    }

    /** {@code GET /admin/feed}'s stream {@code history}. */
    static JsonObject history(Node node) {
        try {
            HttpResponse<String> feed = NodeIT.get(node.adminPort(), "/admin/feed");
            assertEquals(200, feed.statusCode(), feed.body());
            return new JsonObject(feed.body()).getJsonArray("items").getJsonObject(0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    long count(String sql) {
        return db.query(sql).execute().await().iterator().next().getLong(0);
    }

    /** Sends {@code n} invoices to the node; each is accepted (202) and the message ids are returned. */
    static List<String> sendInvoices(HttpClient client, Node node, int n) throws Exception {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            HttpResponse<String> accepted = NodeIT.send(client, "POST", node.httpPort(), "/http/in", InvoiceAsyncIT.invoice("F-" + i, "S-" + i),
                    "application/xml");
            assertEquals(202, accepted.statusCode(), accepted.body());
            ids.add(accepted.headers().firstValue(HttpAdapter.H_MESSAGE_ID).orElseThrow());
        }
        return ids;
    }

    // --- cases

    @Test
    void aClickHouseThatNeverAnswersHoldsNoMessageBack() throws Exception {
        List<Request> saw = new CopyOnWriteArrayList<>();
        HttpServer clickHouse = clickHouse(saw, false);
        AtomicInteger delivered = new AtomicInteger();
        HttpServer partner = partner(delivered);
        try (HttpClient client = NodeIT.http()) {
            Node node = startNode(clickHouse);
            InvoiceAsyncIT.deploy(client, node, InvoiceAsyncIT.asyncFiles("http://127.0.0.1:" + partner.actualPort()));

            List<String> ids = sendInvoices(client, node, 20);

            NodeIT.until(() -> delivered.get() == 20 && count("select count(*) from work") == 0, "every invoice delivered and completed");
            assertEquals(20, count("select count(distinct id) from messages where id in ('" + String.join("','", ids) + "')"),
                    "every invoice is recorded");
            NodeIT.until(() -> "DOWN".equals(history(node).getString("state")), "the feed reads DOWN once its request timed out");
            JsonObject history = history(node);
            assertEquals(0L, history.getLong("shipped"), "nothing shipped: " + history.encode());
            assertTrue(history.getString("error").contains("ClickHouse did not answer"), history.encode());
            assertTrue(saw.stream().noneMatch(r -> r.query().contains("INSERT")), "no insert was sent while the schema went unanswered");
            HttpResponse<String> health = NodeIT.get(node.adminPort(), "/health");
            assertEquals(200, health.statusCode(), "the node works without ClickHouse: " + health.body());
            assertEquals("DOWN", new JsonObject(health.body()).getJsonObject("feed").getJsonObject("history").getString("state"), health.body());
        }
    }

    @Test
    void theRowsOfADeliveredInvoiceReachClickHouse() throws Exception {
        List<Request> saw = new CopyOnWriteArrayList<>();
        HttpServer clickHouse = clickHouse(saw, true);
        AtomicInteger delivered = new AtomicInteger();
        HttpServer partner = partner(delivered);
        try (HttpClient client = NodeIT.http()) {
            Node node = startNode(clickHouse);
            InvoiceAsyncIT.deploy(client, node, InvoiceAsyncIT.asyncFiles("http://127.0.0.1:" + partner.actualPort()));

            String id = sendInvoices(client, node, 1).get(0);

            NodeIT.until(() -> delivered.get() == 1 && count("select count(*) from work") == 0, "the invoice delivered and completed");
            long recorded = count("select count(*) from messages where id = '" + id + "'");
            NodeIT.until(() -> saw.stream().filter(r -> r.query().contains("INSERT%20INTO%20message_rows"))
                    .mapToLong(r -> r.body().lines().filter(l -> id.equals(new JsonObject(l).getString("id"))).count()).sum() == recorded,
                    "each recorded row of the invoice is in an insert into message_rows");
            assertTrue(saw.stream().filter(r -> r.query().contains("INSERT")).allMatch(r -> r.query().contains("insert_deduplication_token=history%3A")),
                    "every insert carries a token of the stream history");
            NodeIT.until(() -> "OK".equals(history(node).getString("state")) && history(node).getLong("shipped") > 0, "the feed reads OK");
        }
    }
}
