package dev.rail8.runtime.feed;

import dev.rail8.runtime.db.Migrations;
import dev.rail8.runtime.time.VertxTimer;
import dev.rail8.testkit.FakeClock;
import dev.rail8.testkit.FakeTimer;
import dev.rail8.testkit.SharedPostgres;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The feed's HTTP target against a real ClickHouse, the compose file's version, with schema V1 applied in a database of each
 * case's own: an insert is visible when it returns even under a profile that turns asynchronous inserts on; an answer carrying
 * ClickHouse's exception is a failure with its code; a send whose view failed after the table took the rows, sent again under
 * its token, leaves each row once in the table and in the view's table; one batch under two tokens leaves two copies that
 * {@code final} collapses; and the feed itself carries a message's rows from Postgres into the three tables.
 */
class FeedClickHouseIT {

    static final String IMAGE = "clickhouse/clickhouse-server:25.8.33.6";
    static final String USER = "rail8";
    static final String PASSWORD = "rail8-test";
    static final AtomicInteger cases = new AtomicInteger();

    @SuppressWarnings("resource")   // stopped in stop()
    static final GenericContainer<?> clickhouse = new GenericContainer<>(DockerImageName.parse(IMAGE)).withExposedPorts(8123)
            .withEnv("CLICKHOUSE_USER", USER).withEnv("CLICKHOUSE_PASSWORD", PASSWORD).withEnv("CLICKHOUSE_DEFAULT_ACCESS_MANAGEMENT", "1")
            .waitingFor(Wait.forHttp("/ping").forPort(8123).withStartupTimeout(Duration.ofMinutes(2)));
    static Vertx vertx;
    static HttpClient http;

    String database;
    HttpFeedTarget target;
    final List<AutoCloseable> closing = new ArrayList<>();

    @BeforeAll
    static void start() {
        clickhouse.start();
        vertx = Vertx.vertx();
        http = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
    }

    @AfterAll
    static void stop() {
        http.close();
        vertx.close().await();
        clickhouse.stop();
    }

    @BeforeEach
    void createTheCaseDatabase() {
        database = "feed_" + cases.incrementAndGet();
        query("default", USER, PASSWORD, "create database " + database);
        target = target(USER, PASSWORD);
        for (String file : Feed.SCHEMA) target.apply(Feed.statements(file)).await();
    }

    @AfterEach
    void closeEverything() throws Exception {
        for (AutoCloseable c : closing.reversed()) c.close();
    }

    // --- fixture

    HttpFeedTarget target(String user, String password) {
        URI url = URI.create("http://" + clickhouse.getHost() + ":" + clickhouse.getMappedPort(8123) + "/" + database);
        HttpFeedTarget t = new HttpFeedTarget(vertx, new FeedConfig(url, user, password, Optional.empty(), FeedOptions.DEFAULTS), 1, new VertxTimer(vertx));
        closing.add(t);
        return t;
    }

    /** {@code sql} on the case's database as the test's own user; the answer's body, trimmed. */
    String query(String sql) {
        return query(database, USER, PASSWORD, sql);
    }

    static String query(String database, String user, String password, String sql) {
        try {
            HttpResponse<String> answer = http.send(HttpRequest.newBuilder(URI.create("http://" + clickhouse.getHost() + ":" + clickhouse.getMappedPort(8123)
                            + "/?database=" + URLEncoder.encode(database, StandardCharsets.UTF_8)))
                    .header("X-ClickHouse-User", user).header("X-ClickHouse-Key", password)
                    .POST(HttpRequest.BodyPublishers.ofString(sql)).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, answer.statusCode(), sql + ": " + answer.body());
            return answer.body().trim();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    long count(String sql) {
        return Long.parseLong(query(sql));
    }

    /** When every row of {@link #rows} arrived: a row sent again carries the same arrival, as one read again from Postgres does. */
    static final String ARRIVED = Instant.now().toString();

    /** How many mutations of the rows the database holds: the schema's rename of a column is listed as one too, and is not counted. */
    static final String MUTATIONS = "select count() from system.mutations where database = currentDatabase() and command not ilike '%rename column%'";

    /** {@code n} rows of message_rows for messages {@code prefix-1} … as JSONEachRow, each an arrival row, arrived at {@link #ARRIVED}. */
    static Buffer rows(String prefix, int n) {
        StringBuilder b = new StringBuilder();
        String now = ARRIVED;
        for (int i = 1; i <= n; i++) {
            b.append("{\"id\":\"").append(prefix).append('-').append(i).append("\",\"step\":0,\"attempt\":1,\"arrived_at\":\"").append(now)
                    .append("\",\"flow\":\"f\",\"step_path\":\"\",\"outcome\":\"ok\",\"error\":\"\",\"started_at\":\"").append(now)
                    .append("\",\"wall_ns\":0,\"cpu_ns\":0,\"headers\":\"{}\",\"props\":\"{}\",\"keys\":{},\"log\":\"\",\"body_hash\":\"00\",")
                    .append("\"hash_algorithm\":\"sha256-64\",\"body_key\":\"\",\"body_size\":0,\"versions\":\"{}\",\"tx\":").append(i).append("}\n");
        }
        return Buffer.buffer(b.toString());
    }

    // --- cases

    @Test
    void anInsertIsVisibleWhenItReturnsUnderAProfileWithAsynchronousInserts() {
        query("create settings profile " + database + "_async settings async_insert = 1, wait_for_async_insert = 0");
        query("create user " + database + "_feeder identified with plaintext_password by 'feeder-pw' settings profile '" + database + "_async'");
        query("grant all on " + database + ".* to " + database + "_feeder");
        assertEquals("1", query(database, database + "_feeder", "feeder-pw", "select toUInt8(getSetting('async_insert'))"), "the profile is in force");
        HttpFeedTarget feeder = target(database + "_feeder", "feeder-pw");

        feeder.insert("message_rows", "t-1", rows("m", 50)).await();

        assertEquals(50, count("select count() from message_rows"), "every row is there as the insert returns");
        assertEquals(50, count("select count() from message_arrivals"), "and in the view's table");
    }

    @Test
    void anAnswerCarryingClickHousesExceptionIsAFailureWithItsCode() {
        TargetFailure malformed = assertThrows(TargetFailure.class,
                () -> target.insert("message_rows", "t-1", Buffer.buffer("{\"id\":\"m-1\",\"step\":\"not a number\"}\n")).await());
        assertTrue(malformed.exceptionCode() > 0, malformed.toString());
        assertTrue(malformed.getMessage().contains("exception code"), malformed.getMessage());

        TargetFailure missing = assertThrows(TargetFailure.class, () -> target.insert("no_such_table", "t-2", rows("m", 1)).await());
        assertEquals(60, missing.exceptionCode(), "UNKNOWN_TABLE: " + missing);
        assertEquals(0, count("select count() from message_rows"));
    }

    @Test
    void aSendWhoseViewFailedSentAgainLeavesEachRowOnceInBoth() {
        query("rename table message_arrivals to message_arrivals_away");   // the view's insert fails after the table took the rows
        assertThrows(TargetFailure.class, () -> target.insert("message_rows", "t-1", rows("m", 20)).await());
        query("rename table message_arrivals_away to message_arrivals");

        target.insert("message_rows", "t-1", rows("m", 20)).await();

        assertEquals(20, count("select count() from message_rows"), "the table holds each row once");
        assertEquals(20, count("select count() from message_arrivals"), "the view's table holds each row once");
        assertEquals(20, count("select uniqExact(id) from message_arrivals"));
    }

    @Test
    void oneBatchUnderTwoTokensLeavesTwoCopiesThatFinalCollapses() {
        target.insert("message_rows", "t-1", rows("m", 10)).await();
        target.insert("message_rows", "t-1", rows("m", 10)).await();
        assertEquals(10, count("select count() from message_rows"), "the same token stores nothing again");
        assertEquals(10, count("select count() from message_arrivals"), "nor in the view's table");

        target.insert("message_rows", "t-2", rows("m", 10)).await();

        assertEquals(20, count("select count() from message_rows"), "another token stores a copy");
        assertEquals(10, count("select count() from message_rows final"), "final collapses the copies by the row key");
        assertEquals(10, count("select count() from message_arrivals final"));
    }

    /** The stream's undo, with {@code shipped} 6, removes the rows of transactions 7 to 10 from each of the three tables and no other. */
    @Test
    void theUndoRemovesExactlyTheRowsAboveShippedFromTheThreeTables() {
        target.insert("message_rows", "t-1", Buffer.buffer(rows("m", 10).toString().replace("\"outcome\":\"ok\"", "\"outcome\":\"failed\""))).await();
        for (String table : List.of("message_rows", "message_arrivals", "message_attempts")) assertEquals(10, count("select count() from " + table), table);
        List<String> undo = Feed.HISTORY.undo().stream().map(u -> u.replace("{shipped}", "6")).toList();

        target.apply(undo).await();

        for (String table : List.of("message_rows", "message_arrivals", "message_attempts")) {
            assertEquals("1,2,3,4,5,6", query("select arrayStringConcat(groupArray(toString(tx)), ',') from (select tx from " + table + " order by tx)"), table);
        }
        long submitted = count(MUTATIONS);
        assertEquals(3, submitted, "one mutation a table");
        target.apply(undo).await();
        assertEquals(submitted, count(MUTATIONS), "nothing matches: none is submitted again");
    }

    /**
     * Every row stored twice, under two tokens, as after a rebuild: a count read with {@code final} counts each message once, a lookup
     * by key with {@code limit 1 by} gives one row a key, and copies are neighbours in the order key, so a page that keeps one row
     * of each key reads the same messages as from tables without copies.
     */
    @Test
    void theReadersAnswerAlikeOnTablesThatHoldEachRowTwice() {
        target.insert("message_rows", "t-1", rows("m", 30)).await();
        target.insert("message_rows", "t-2", rows("m", 30)).await();
        assertEquals(60, count("select count() from message_arrivals"), "each row twice");

        assertEquals(30, count("select count() from message_arrivals final where tx <= 30 settings do_not_merge_across_partitions_select_final = 1"));
        assertEquals("m-7/0/1", query("select id || '/' || toString(step) || '/' || toString(attempt) from message_rows where id = 'm-7'"
                + " order by arrived_at limit 1 by id, step, attempt format TabSeparated"));
        String page = query("select arrayStringConcat(groupArray(id), ',') from (select started_at, id from message_arrivals where tx <= 30"
                + " order by started_at desc, id desc limit 20)");
        List<String> kept = new ArrayList<>();
        for (String id : page.split(",")) if (kept.isEmpty() || !kept.getLast().equals(id)) kept.add(id);
        assertEquals(10, kept.size(), "twice the page's rows hold ten messages, each copy beside its twin: " + page);
        assertEquals(10, kept.stream().distinct().count());
    }

    @Test
    void theFeedCarriesAMessagesRowsIntoTheThreeTables() throws Exception {
        SharedPostgres pg = SharedPostgres.database();
        pg.start();
        closing.add(pg::stop);
        Migrations.migrate(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
        Pool db = PgBuilder.pool().connectingTo(new PgConnectOptions().setHost(pg.getHost()).setPort(pg.getMappedPort(5432))
                .setDatabase(pg.getDatabaseName()).setUser(pg.getUsername()).setPassword(pg.getPassword()))
                .with(new PoolOptions().setMaxSize(3)).using(vertx).build();
        closing.add(() -> db.close().await());
        db.query("insert into messages (id, step, attempt, flow, body_hash, outcome) values"
                + " ('m1', 0, 1, 'f', '\\x00'::bytea, 'ok'), ('m1', 1, 1, 'f', '\\x00'::bytea, 'failed'), ('m1', 1, 2, 'f', '\\x00'::bytea, 'ok'),"
                + " ('m2', 0, 1, 'f', '\\x00'::bytea, 'ok')").execute().await();
        FakeClock clock = FakeClock.at(Instant.now());
        Feed feed = new Feed(db, db, target, clock, new FakeTimer(clock), "node-a", List.of(Feed.HISTORY), FeedOptions.DEFAULTS);

        FeedContractIT.drain(feed);

        assertEquals("m1/0/1,m1/1/1,m1/1/2,m2/0/1", query("select arrayStringConcat(groupArray(r), ',') from"
                + " (select id || '/' || toString(step) || '/' || toString(attempt) as r from message_rows order by id, step, attempt)"));
        assertEquals("m1,m2", query("select arrayStringConcat(groupArray(id), ',') from (select id from message_arrivals order by id)"));
        assertEquals("m1/1/1/failed,m1/1/2/ok", query("select arrayStringConcat(groupArray(r), ',') from (select id || '/' || toString(step)"
                + " || '/' || toString(attempt) || '/' || toString(outcome) as r from message_attempts order by id, step, attempt)"));
        assertEquals(1, count("select uniqExact(arrived_at) from message_rows where id = 'm1'"), "every row of m1 carries its arrival time");
        assertEquals(count("select max(tx) from message_rows"),
                db.query("select shipped from feed_streams").execute().await().iterator().next().getLong(0).longValue(),
                "shipped stands at the last row's transaction");
        FeedContractIT.drain(feed);
        assertEquals(4, count("select count() from message_rows"), "a second drain sends nothing again");
    }
}
