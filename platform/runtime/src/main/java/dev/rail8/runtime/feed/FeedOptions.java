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
 * @param catchUp  the most rows a second a stream ships while it is behind ({@code RAIL8_FEED_CATCH_UP}, 1 000 to 1 000 000,
 *                 10 000): after a full round the loop pauses for what is left of the time its batch takes at this rate, so a
 *                 backlog drains beside the messages instead of in front of them; a round that is not full waits the interval.
 *                 It must stay above the rows a second the node writes at its peak, or a stream that fell behind stays behind
 * @param historyMaxAge how long ClickHouse keeps a message's rows after its arrival ({@code RAIL8_HISTORY_MAX_AGE}, P1D to P3660D,
 *                 P31D), in whole days: the time to live of every table the feed fills, set when the schema is applied
 */
public record FeedOptions(Duration interval, Duration lease, Duration timeout, Duration lagWarn, long gapMax, long catchUp,
                          Duration historyMaxAge) {

    public static final FeedOptions DEFAULTS = new FeedOptions(Duration.ofMillis(200), Duration.ofSeconds(10), Duration.ofSeconds(30),
            Duration.ofMinutes(1), 200_000, 10_000, Duration.ofDays(31));

    public FeedOptions {
        positive(interval, "interval");
        positive(lease, "lease");
        positive(timeout, "timeout");
        positive(lagWarn, "lagWarn");
        if (gapMax < 1) throw new IllegalArgumentException("gapMax must be at least 1, was " + gapMax);
        if (catchUp < 1) throw new IllegalArgumentException("catchUp must be at least 1, was " + catchUp);
        Objects.requireNonNull(historyMaxAge, "historyMaxAge");
        if (historyMaxAge.toDays() < 1) throw new IllegalArgumentException("historyMaxAge must be at least a day, was " + historyMaxAge);
    }

    private static void positive(Duration d, String name) {
        Objects.requireNonNull(d, name);
        if (d.isNegative() || d.isZero()) throw new IllegalArgumentException(name + " must be above zero, was " + d);
    }
}
