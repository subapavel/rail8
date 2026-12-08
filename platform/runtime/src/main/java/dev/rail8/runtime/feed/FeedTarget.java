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

    /**
     * Runs each statement in order, the next once the one before it succeeded. A mutation, {@code alter table <t> delete where <c>}
     * or {@code alter table <t> update <assignments> where <c>}, is submitted only while a row of {@code <t>} matches {@code <c>},
     * once, and the statement completes when no mutation of {@code <t>} is running any more and no row matches. A mutation still
     * running after the insert's time-out fails the call; calling it again waits for that one instead of submitting another.
     */
    Future<Void> apply(List<String> statements);

    /** The largest {@code tx} that {@code table} holds; 0 when it is empty. */
    Future<Long> maxTx(String table);

    /** The highest schema version recorded in the target's {@code schema_version}, creating that table when it is missing; 0 when empty. */
    Future<Integer> schemaVersion();
}
