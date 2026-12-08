package dev.rail8.runtime.node;

import dev.rail8.runtime.feed.FeedConfig;
import dev.rail8.runtime.feed.FeedOptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;

import static dev.rail8.runtime.node.NodeConfigTest.minimal;
import static dev.rail8.runtime.node.NodeConfigTest.with;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@code RAIL8_CLICKHOUSE_*} and {@code RAIL8_FEED_*} keys: without a URL the node has no feed; with one, the server and its
 * database as the URL's path, the user ({@code default} unless set), the password, the CA of an https server, and the feed's
 * interval, time-out, lag that warns and catch-up rate, each within its range. No refusal repeats the URL, and the configuration's string never
 * shows the password.
 */
class NodeConfigFeedTest {

    private static final String PASSWORD = "ch-Secret-4711";

    private static IllegalArgumentException refused(Map<String, String> env) {
        return assertThrows(IllegalArgumentException.class, () -> NodeConfig.from(env));
    }

    @Test
    void withoutAUrlTheNodeHasNoFeed() {
        assertEquals(Optional.empty(), NodeConfig.from(minimal()).feed());
        assertEquals(Optional.empty(), NodeConfig.from(with(minimal(), "RAIL8_CLICKHOUSE_PASSWORD", PASSWORD)).feed());
    }

    @Test
    void theKeysAreReadUnderTheirNamesWithTheirDefaults() {
        FeedConfig feed = NodeConfig.from(with(minimal(), "RAIL8_CLICKHOUSE_URL", "http://clickhouse:8123/rail8")).feed().orElseThrow();
        assertEquals(new FeedConfig(URI.create("http://clickhouse:8123/rail8"), "default", "", Optional.empty(), FeedOptions.DEFAULTS), feed);
        assertEquals("rail8", feed.database());

        Map<String, String> env = with(minimal(), "RAIL8_CLICKHOUSE_URL", "https://history.example.com:8443/rail8_history");
        with(env, "RAIL8_CLICKHOUSE_USER", "rail8");
        with(env, "RAIL8_CLICKHOUSE_PASSWORD", PASSWORD);
        with(env, "RAIL8_CLICKHOUSE_SSL_ROOT_CERT", "/etc/rail8/clickhouse-ca.pem");
        with(env, "RAIL8_FEED_INTERVAL", "PT1S");
        with(env, "RAIL8_FEED_TIMEOUT", "PT2M");
        with(env, "RAIL8_FEED_LAG_WARN", "PT5M");
        with(env, "RAIL8_FEED_CATCH_UP", "20000");
        with(env, "RAIL8_HISTORY_MAX_AGE", "P90D");
        FeedConfig set = NodeConfig.from(env).feed().orElseThrow();
        FeedOptions d = FeedOptions.DEFAULTS;
        assertEquals(new FeedConfig(URI.create("https://history.example.com:8443/rail8_history"), "rail8", PASSWORD,
                Optional.of(Path.of("/etc/rail8/clickhouse-ca.pem")),
                new FeedOptions(Duration.ofSeconds(1), d.lease(), Duration.ofMinutes(2), Duration.ofMinutes(5), d.gapMax(), 20_000, Duration.ofDays(90))), set);
        assertFalse(set.toString().contains(PASSWORD), set.toString());
        assertFalse(NodeConfig.from(env).toString().contains(PASSWORD), "the node's configuration does not show it either");
    }

    /** ClickHouse holds the history after Postgres let it go: a history kept shorter than Postgres's messages is refused. */
    @Test
    void aHistoryShorterThanTheMessagesRetentionIsRefused() {
        Map<String, String> env = with(minimal(), "RAIL8_CLICKHOUSE_URL", "http://clickhouse:8123/rail8");
        with(env, "RAIL8_RETENTION_MAX_AGE", "P40D");
        IllegalArgumentException e = refused(env);
        assertTrue(e.getMessage().contains("RAIL8_HISTORY_MAX_AGE") && e.getMessage().contains("RAIL8_RETENTION_MAX_AGE"), e.getMessage());
        with(env, "RAIL8_HISTORY_MAX_AGE", "P40D");
        assertEquals(Duration.ofDays(40), NodeConfig.from(env).feed().orElseThrow().options().historyMaxAge());
        assertEquals(Optional.empty(), NodeConfig.from(with(with(minimal(), "RAIL8_RETENTION_MAX_AGE", "P40D"), "RAIL8_HISTORY_MAX_AGE", "P2D")).feed(),
                "without ClickHouse the key is not read");
    }

    @ParameterizedTest
    @ValueSource(strings = {"clickhouse:8123/rail8", "ftp://clickhouse/rail8", "http://clickhouse:8123", "http://clickhouse:8123/",
            "http://clickhouse:8123/rail-8", "http://clickhouse:8123/rail8/x", "http://rail8:" + PASSWORD + "@clickhouse:8123/rail8",
            "http://clickhouse:8123/rail8?password=" + PASSWORD, "http://clickhouse:8123/rail8#" + PASSWORD, "http://clickhouse:8123/ra il8"})
    void aUrlThatIsNotAServerAndADatabaseIsRefusedWithoutShowingIt(String url) {
        IllegalArgumentException e = refused(with(minimal(), "RAIL8_CLICKHOUSE_URL", url));
        assertTrue(e.getMessage().contains("RAIL8_CLICKHOUSE_URL"), e.getMessage());
        assertFalse(e.getMessage().contains(PASSWORD) || e.getMessage().contains("clickhouse:8123"), "the value is not shown: " + e.getMessage());
    }

    @ParameterizedTest
    @CsvSource({"RAIL8_FEED_INTERVAL, PT0.01S", "RAIL8_FEED_INTERVAL, PT11S", "RAIL8_FEED_TIMEOUT, PT0.5S", "RAIL8_FEED_TIMEOUT, PT11M",
            "RAIL8_FEED_LAG_WARN, PT0.5S", "RAIL8_FEED_LAG_WARN, P2D", "RAIL8_FEED_INTERVAL, soon",
            "RAIL8_FEED_CATCH_UP, 999", "RAIL8_FEED_CATCH_UP, 1000001", "RAIL8_FEED_CATCH_UP, fast",
            "RAIL8_HISTORY_MAX_AGE, PT23H", "RAIL8_HISTORY_MAX_AGE, P3661D", "RAIL8_HISTORY_MAX_AGE, long"})
    void aValueOutsideItsRangeIsRefusedNamingItsKey(String key, String value) {
        IllegalArgumentException e = refused(with(with(minimal(), "RAIL8_CLICKHOUSE_URL", "http://clickhouse:8123/rail8"), key, value));
        assertTrue(e.getMessage().contains(key), e.getMessage());
    }
}
