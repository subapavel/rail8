package dev.rail8.runtime.feed;

import java.time.Duration;
import java.util.Objects;

/**
 * How the feed paces itself.
 *
 * @param interval the pause between rounds that were not full ({@code RAIL8_FEED_INTERVAL}, PT0.05S to PT10S, PT0.2S)
 * @param lease    how long a node holds a stream after its last renewal, by the database's clock (10 s); renewed every
 *                 {@link Feed#RENEW}
 * @param timeout  one insert into ClickHouse ({@code RAIL8_FEED_TIMEOUT}, PT1S to PT10M, PT30S); also how long {@link Feed#stop()}
 *                 waits for the batch in flight
 * @param lagWarn  above it a stream is {@code BEHIND} ({@code RAIL8_FEED_LAG_WARN}, PT1M)
 * @param gapMax   the rows above {@code shipped} that a status counts, at most; it counts up to this plus one
 */
public record FeedOptions(Duration interval, Duration lease, Duration timeout, Duration lagWarn, long gapMax) {

    public static final FeedOptions DEFAULTS = new FeedOptions(Duration.ofMillis(200), Duration.ofSeconds(10), Duration.ofSeconds(30),
            Duration.ofMinutes(1), 200_000);

    public FeedOptions {
        positive(interval, "interval");
        positive(lease, "lease");
        positive(timeout, "timeout");
        positive(lagWarn, "lagWarn");
        if (gapMax < 1) throw new IllegalArgumentException("gapMax must be at least 1, was " + gapMax);
    }

    private static void positive(Duration d, String name) {
        Objects.requireNonNull(d, name);
        if (d.isNegative() || d.isZero()) throw new IllegalArgumentException(name + " must be above zero, was " + d);
    }
}
