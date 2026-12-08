package dev.rail8.runtime.feed;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * Where the feed stands on one stream, for {@code /health} and {@code GET /admin/feed}.
 *
 * @param stream       the stream's name
 * @param state        see {@link State}
 * @param shipped      every committed row with {@code tx} at or below it is in ClickHouse
 * @param waiting      rows above {@code shipped}, counted up to {@link FeedOptions#gapMax()} plus one
 * @param lag          now minus the {@code created_at} of the oldest waiting row; zero when none waits
 * @param backfillDone the rows from before the feed existed are shipped
 * @param dropped      rows retention deleted before they were shipped, and rows the operator skipped
 * @param orphans      rows shipped without the row they waited for
 * @param holder       the node that ships the stream while its lease runs; null when none
 * @param shippedAt    when {@code shipped} last moved; null before the first batch
 * @param blockedByPid the session whose open transaction holds the feed back, when {@code BEHIND}; null otherwise
 * @param error        the last failure; null after a success
 * @param errorAt      when it happened
 */
public record FeedStatus(String stream, State state, long shipped, long waiting, Duration lag, boolean backfillDone,
                         long dropped, long orphans, String holder, Instant shippedAt, Long blockedByPid, String error, Instant errorAt) {

    /** The state of a stream. */
    public enum State {
        /** Shipping, within the lag that warns. */
        OK,
        /** Rows wait longer than the lag that warns: an open transaction holds the horizon, or the feed does not keep up. */
        BEHIND,
        /** The last insert failed: ClickHouse is down, slow or refuses the rows; the feed retries after a back-off. */
        DOWN,
        /**
         * The database's history changed under the feed (a promoted standby, a restore to a point in time): the feed waits
         * until every send begun before the change has landed, removes from ClickHouse the rows above what it had shipped,
         * and ships again from there.
         */
        RECOVERING,
        /**
         * The database was restored into a new cluster whose transaction ids are behind {@code shipped}: nothing ships until
         * an operator calls {@code POST /admin/feed/{stream}/renumber}.
         */
        RENUMBERED,
        /** The node has no ClickHouse: {@code RAIL8_CLICKHOUSE_URL} is not set. */
        OFF
    }

    public FeedStatus {
        Objects.requireNonNull(stream, "stream");
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(lag, "lag");
    }

    /** A stream of a node without ClickHouse. */
    public static FeedStatus off(String stream) {
        return new FeedStatus(stream, State.OFF, 0, 0, Duration.ZERO, false, 0, 0, null, null, null, null, null);
    }
}
