package dev.rail8.runtime.feed;

import java.util.List;
import java.util.Objects;

/**
 * One stream: an insert-only Postgres table and the ClickHouse table its rows fill. The table has a {@code tx bigint} column
 * filled by the default {@code pg_current_xact_id()} and a {@code created_at timestamptz} stamped by the database; its rows are
 * inserted once and never updated.
 *
 * @param name      the stream's name, its row in {@code feed_streams}, such as {@code history}
 * @param table     the Postgres table
 * @param json      an SQL expression over the alias {@code r} that yields one JSON object as text: one line of the insert
 * @param key       the table's primary key columns: the order inside a transaction and the walk of the backfill
 * @param holdBack  an SQL condition over the alias {@code r}, true while the row waits for another row to commit; null for none.
 *                  A row waits at most {@link Feed#HOLD_BACK}; after that it ships and is counted as an orphan
 * @param target    the ClickHouse table the rows are inserted into
 * @param batchRows rows a batch, 1 to 100 000; a transaction is never split, so a batch can hold more
 */
public record FeedStream(String name, String table, String json, List<String> key, String holdBack, String target, int batchRows) {

    /** The most rows a batch is cut at. */
    public static final int BATCH_ROWS_MAX = 100_000;

    public FeedStream {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(table, "table");
        Objects.requireNonNull(json, "json");
        key = List.copyOf(key);
        if (key.isEmpty()) throw new IllegalArgumentException("a stream's table needs a primary key");
        Objects.requireNonNull(target, "target");
        if (batchRows < 1 || batchRows > BATCH_ROWS_MAX) throw new IllegalArgumentException("batchRows must be 1 to " + BATCH_ROWS_MAX + ", was " + batchRows);
    }
}
