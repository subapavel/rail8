package dev.rail8.runtime.feed;

import dev.rail8.runtime.time.VertxTimer;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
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
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The HTTP target against a real ClickHouse, the compose file's version, passes the feed target's contract. */
class HttpFeedTargetIT extends FeedTargetContract {

    static final AtomicInteger cases = new AtomicInteger();

    @SuppressWarnings("resource")   // stopped in stop()
    static final GenericContainer<?> clickhouse = new GenericContainer<>(DockerImageName.parse(FeedClickHouseIT.IMAGE)).withExposedPorts(8123)
            .withEnv("CLICKHOUSE_USER", FeedClickHouseIT.USER).withEnv("CLICKHOUSE_PASSWORD", FeedClickHouseIT.PASSWORD)
            .withEnv("CLICKHOUSE_DEFAULT_ACCESS_MANAGEMENT", "1")
            .waitingFor(Wait.forHttp("/ping").forPort(8123).withStartupTimeout(Duration.ofMinutes(2)));
    static Vertx vertx;
    static HttpClient http;

    String database;
    HttpFeedTarget target;
    final List<HttpFeedTarget> closing = new ArrayList<>();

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
        database = "target_" + cases.incrementAndGet();
        target("default").apply(List.of("create database " + database)).await();
        target = target(database);
        for (String file : Feed.SCHEMA) target.apply(Feed.statements(file)).await();
    }

    @AfterEach
    void closeEverything() {
        closing.forEach(HttpFeedTarget::close);
    }

    HttpFeedTarget target(String db, String password) {
        URI url = URI.create("http://" + clickhouse.getHost() + ":" + clickhouse.getMappedPort(8123) + "/" + db);
        HttpFeedTarget t = new HttpFeedTarget(vertx, new FeedConfig(url, FeedClickHouseIT.USER, password, Optional.empty(), FeedOptions.DEFAULTS), 1,
                new VertxTimer(vertx));
        closing.add(t);
        return t;
    }

    HttpFeedTarget target(String db) {
        return target(db, FeedClickHouseIT.PASSWORD);
    }

    @Override FeedTarget target() {
        return target;
    }

    @Override FeedTarget withWrongPassword() {
        return target(database, "not-the-password");
    }

    @Override List<JsonObject> rows(String table) {
        return query("select * from " + table + " format JSONEachRow settings output_format_json_quote_64bit_integers = 0")
                .lines().filter(l -> !l.isBlank()).map(JsonObject::new).toList();
    }

    /** The mutations of the rows: the schema's rename of a column is listed as one too, and is not counted. */
    @Override long mutations(String table) {
        return Long.parseLong(query("select count() from system.mutations where database = currentDatabase() and table = '" + table + "'"
                + " and command not ilike '%rename column%'"));
    }

    @Test
    void eachRefusingCodeIsTheErrorItsNameSays() {
        Map<Integer, String> names = Map.ofEntries(Map.entry(6, "CANNOT_PARSE_TEXT"), Map.entry(25, "CANNOT_PARSE_ESCAPE_SEQUENCE"),
                Map.entry(26, "CANNOT_PARSE_QUOTED_STRING"), Map.entry(27, "CANNOT_PARSE_INPUT_ASSERTION_FAILED"), Map.entry(38, "CANNOT_PARSE_DATE"),
                Map.entry(41, "CANNOT_PARSE_DATETIME"), Map.entry(53, "TYPE_MISMATCH"), Map.entry(70, "CANNOT_CONVERT_TYPE"),
                Map.entry(72, "CANNOT_PARSE_NUMBER"), Map.entry(117, "INCORRECT_DATA"), Map.entry(130, "CANNOT_READ_ARRAY_FROM_TEXT"),
                Map.entry(131, "TOO_LARGE_STRING_SIZE"), Map.entry(321, "VALUE_IS_OUT_OF_RANGE_OF_DATA_TYPE"),
                Map.entry(349, "CANNOT_INSERT_NULL_IN_ORDINARY_COLUMN"), Map.entry(467, "CANNOT_PARSE_BOOL"));
        assertEquals(names.keySet(), TargetFailure.REFUSING);
        for (var code : names.entrySet()) assertEquals(code.getValue(), query("select errorCodeToName(" + code.getKey() + ")"));
    }

    @Test
    void aDateTimeThatDoesNotParseIsRefused() {
        TargetFailure refused = assertThrows(TargetFailure.class, () -> target.insert("message_rows", "a",
                Buffer.buffer(lines(1).toString().replace(ARRIVED, "garbage"))).await());
        assertTrue(refused.refused(), refused.getMessage());
        assertTrue(refused.getMessage().contains("(at row 1)"), refused.getMessage());
    }

    @Test
    void theHistorysAgeIsSetOnEveryTableWithoutAMutationAndAgainAsOften() {
        target.apply(Feed.ttl(Duration.ofDays(90))).await();
        target.apply(Feed.ttl(Duration.ofDays(90))).await();
        for (String table : List.of("message_rows", "message_arrivals", "message_attempts")) {
            String engine = query("select engine_full from system.tables where database = currentDatabase() and name = '" + table + "'");
            assertTrue(engine.contains("toIntervalDay(90)"), engine);
            assertEquals(0, mutations(table), table);
        }
    }

    String query(String sql) {
        try {
            HttpResponse<String> answer = http.send(HttpRequest.newBuilder(URI.create("http://" + clickhouse.getHost() + ":" + clickhouse.getMappedPort(8123)
                            + "/?database=" + database))
                    .header("X-ClickHouse-User", FeedClickHouseIT.USER).header("X-ClickHouse-Key", FeedClickHouseIT.PASSWORD)
                    .POST(HttpRequest.BodyPublishers.ofString(sql)).build(), HttpResponse.BodyHandlers.ofString());
            if (answer.statusCode() != 200) throw new IllegalStateException(sql + ": " + answer.body());
            return answer.body().trim();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
