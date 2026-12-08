package dev.rail8.runtime.feed;

import java.time.Instant;
import java.util.Objects;

/**
 * Where the feed stands on one stream, as a reader needs it. A reader reads this first, then ClickHouse's rows with {@code tx} at
 * or below {@code shipped} and Postgres's rows above it: the two are disjoint and together hold every committed row, each once, when
 * {@code usable}.
 *
 * @param shipped every committed row with {@code tx} at or below it is in ClickHouse
 * @param waiting rows above {@code shipped}, counted up to {@link FeedOptions#gapMax()} plus one
 * @param since   the {@code created_at} of the oldest waiting row; null when none waits
 * @param usable  whether the two sides can be merged exactly: false while the backfill runs, while more than
 *                {@link FeedOptions#gapMax()} rows wait, before the index on {@code tx} is valid, and in the states
 *                {@code RECOVERING}, {@code RENUMBERED} and {@code OFF}
 * @param state   the stream's state
 */
public record Gap(long shipped, long waiting, Instant since, boolean usable, FeedStatus.State state) {

    public Gap {
        Objects.requireNonNull(state, "state");
    }
}
