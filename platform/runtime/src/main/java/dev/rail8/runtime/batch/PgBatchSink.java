package dev.rail8.runtime.batch;

import dev.rail8.core.batch.BatchSink;
import dev.rail8.runtime.pg.PgTx;
import io.vertx.core.Future;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.Tuple;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * A {@link BatchSink} that commits one batch as one Postgres transaction. Each {@link Statement}
 * is fixed-shape SQL over {@code unnest} arrays, so the statement text never changes with the batch
 * size and the client's prepared-statement cache applies; the statements the batch needs
 * ({@link #statements}) run in order inside the transaction and a failure rolls the whole batch back. {@link #write(SqlClient, List)} runs the same
 * statements inside a transaction the caller holds, all sent before the first reply.
 *
 * @param <T> the item type
 * @since 0.1
 */
public final class PgBatchSink<T> implements BatchSink<T> {

    /**
     * One statement of the batch: SQL with array parameters, the function that turns the batch into those arrays, and
     * whether a batch needs it: a batch it does not apply to never sends it.
     *
     * @since 0.1
     */
    public record Statement<T>(String sql, Function<List<T>, Tuple> arrays, Predicate<List<T>> applies) {
        public Statement {
            Objects.requireNonNull(sql, "sql");
            Objects.requireNonNull(arrays, "arrays");
            Objects.requireNonNull(applies, "applies");
        }

        /** A statement every batch sends. */
        public Statement(String sql, Function<List<T>, Tuple> arrays) {
            this(sql, arrays, batch -> true);
        }
    }

    private final Pool pool;
    private final List<Statement<T>> statements;

    public PgBatchSink(Pool pool, List<Statement<T>> statements) {
        this.pool = Objects.requireNonNull(pool, "pool");
        this.statements = List.copyOf(statements);
        if (this.statements.isEmpty()) throw new IllegalArgumentException("no statements");
    }

    @Override public Future<Void> write(List<T> batch) {
        if (batch.isEmpty()) return Future.succeededFuture();
        List<Statement<T>> sent = statements(batch);
        return PgTx.inTransaction(pool, conn -> run(conn, batch, sent, 0));
    }

    /**
     * Sends the statements over {@code batch}, in order, on {@code client} — a transaction's connection the caller commits or
     * rolls back — each before any reply (pipelined); answers once every reply came: failed with the first failed
     * statement's cause in statement order, so a statement refused after an earlier one failed (the transaction aborted) never
     * names the failure. Every statement's arrays are built before any is sent.
     */
    public Future<Void> write(SqlClient client, List<T> batch) {
        List<Statement<T>> sent = statements(batch);
        List<Tuple> arrays = sent.stream().map(s -> s.arrays().apply(batch)).toList();
        List<Future<?>> replies = new ArrayList<>(sent.size());
        for (int i = 0; i < sent.size(); i++) replies.add(client.preparedQuery(sent.get(i).sql()).execute(arrays.get(i)));
        return Future.join(replies).mapEmpty();
    }

    /** The statements {@code batch} sends, in order: those it applies to. */
    public List<Statement<T>> statements(List<T> batch) {
        List<Statement<T>> sent = new ArrayList<>(statements.size());
        for (Statement<T> s : statements) if (s.applies().test(batch)) sent.add(s);
        return sent;
    }

    private Future<Void> run(SqlClient conn, List<T> batch, List<Statement<T>> sent, int index) {
        if (index == sent.size()) return Future.succeededFuture();
        Statement<T> s = sent.get(index);
        return conn.preparedQuery(s.sql()).execute(s.arrays().apply(batch))
                .compose(rows -> run(conn, batch, sent, index + 1));
    }
}
