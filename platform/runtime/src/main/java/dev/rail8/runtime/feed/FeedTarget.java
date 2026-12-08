package dev.rail8.runtime.feed;

import io.vertx.core.Future;
import io.vertx.core.buffer.Buffer;

import java.util.List;

/** The ClickHouse side of the feed. The real one speaks HTTP ({@link HttpFeedTarget}); the tests' one keeps tables in memory. */
public interface FeedTarget {

    /**
     * Inserts {@code rows}, one JSON object a line, into {@code table} under {@code token}: a token the target has seen recently
     * stores nothing again. Completes when the rows are visible to the next query, the tables its materialized views fill included;
     * fails with {@link TargetFailure} otherwise.
     */
    Future<Void> insert(String table, String token, Buffer rows);

    /** Runs each statement in order, the next once the one before it succeeded. */
    Future<Void> apply(List<String> statements);

    /** The highest schema version recorded in the target's {@code schema_version}, creating that table when it is missing; 0 when empty. */
    Future<Integer> schemaVersion();
}
