package dev.rail8.runtime.pg;

import io.vertx.core.Future;
import io.vertx.core.VertxException;
import io.vertx.core.http.ConnectionPoolTooBusyException;
import io.vertx.pgclient.PgException;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;

import java.util.Set;
import java.util.function.Function;

/**
 * A transaction on a pooled connection, the pool's refusal told apart from everything after it, and the error replies a
 * {@code COMMIT} is refused with told apart from every other failure of it. The acquire is
 * {@code pool.getConnection()}; whatever fails it — before any statement ran — fails the result with a
 * {@link PoolRefusedException}, its cause kept, by where it failed, never by its type or message.
 *
 * @since 0.1
 */
public final class PgTx {

    /**
     * The SQLSTATE classes a {@code COMMIT} is refused with as an ERROR, after which the transaction is rolled back and the session
     * goes on: a data exception (22), an integrity constraint violation (23), a transaction rollback (40), a syntax error or access
     * rule violation (42) and a PL/pgSQL error (P0), as a deferred constraint or trigger, or a serialization check, raises them
     * before the commit is written. A reply of any other class is not read as a refusal: those that end the session (FATAL,
     * PANIC) come with others, such as 57P01 or XX000.
     */
    private static final Set<String> REFUSING_CLASSES = Set.of("22", "23", "40", "42", "P0");

    /** Each transaction id's status: committed, aborted, in progress, or null for one too old to be known. */
    public static final String XACT_STATUS = "select x, pg_xact_status(x::xid8) from unnest($1::text[]) x";

    /** What the status of a transaction says of its {@code COMMIT}, answered with an error a commit is refused with. */
    public enum Settled {
        /** The transaction aborted: the refusal holds, nothing of it was written. */
        ABORTED,
        /** The transaction committed: the commit landed after all. */
        COMMITTED,
        /** Neither is known: whether the commit landed is unknown. */
        UNKNOWN
    }

    private PgTx() {
    }

    /**
     * {@code fn} in one transaction on a connection of {@code pool}, as {@link Pool#withTransaction(Function)} runs it: begun, then
     * {@code fn}; committed when its future succeeds, rolled back when it fails or {@code fn} throws; the connection closed in every
     * case once the outcome is known. A refused acquire fails the result with a {@link PoolRefusedException} and {@code fn} never
     * runs; a failure of the begin, of {@code fn}, or of the commit is the result's failure as it was, never wrapped — a failed
     * rollback too leaves {@code fn}'s failure the result's.
     */
    public static <T> Future<T> inTransaction(Pool pool, Function<SqlConnection, Future<T>> fn) {
        return acquire(pool).compose(conn -> conn.begin()
                .compose(tx -> Future.succeededFuture(conn).compose(fn)   // a chain from a completed future: a throw in fn rolls back
                        .compose(result -> tx.commit().map(result),
                                failed -> tx.rollback().transform(rolledBack -> Future.<T>failedFuture(failed))))
                .onComplete(outcome -> conn.close()));
    }

    /** A connection of {@code pool}; whatever fails the acquire fails the result with a {@link PoolRefusedException}, its cause kept. */
    public static Future<SqlConnection> acquire(Pool pool) {
        return pool.getConnection().recover(refused -> Future.failedFuture(new PoolRefusedException(refused)));
    }

    /**
     * The node's Postgres pool refused the caller a connection, retryable: a transaction's acquire refused
     * ({@link PoolRefusedException}), its wait queue full ({@link ConnectionPoolTooBusyException}), or a statement on the pool
     * failed with exactly a {@link VertxException} — the pool's wait for a connection elapsed, or the pool is closed because the
     * node stops (by the client's type, never by its message). A subclass of {@link VertxException} (a closed connection, a
     * server's error) is no refusal, and neither is a refusal carried only as a cause.
     */
    public static boolean refusedByThePool(Throwable failed) {
        return failed instanceof PoolRefusedException || failed instanceof ConnectionPoolTooBusyException || failed.getClass() == VertxException.class;
    }

    /**
     * Whether {@code failure}, the failure of a {@code COMMIT}, is a server's error reply whose SQLSTATE is of a class a
     * {@code COMMIT} is refused with as an ERROR. Anything else — another class, no SQLSTATE, a failure that is no server reply
     * (the connection lost, a throw) — is not: the commit may have landed. The SQLSTATE decides because the client reads the
     * severity of a reply only as the server's language writes it ({@code FEHLER}, {@code ERREUR}), never the field the protocol
     * keeps untranslated. Such a reply does not prove by itself that nothing was written: the server can send one of these classes
     * after the commit landed (an error delivering a notification, 22P05), so a caller that must know asks the transaction's
     * status.
     */
    public static boolean commitRefused(Throwable failure) {
        return failure instanceof PgException reply && reply.getSqlState() != null && reply.getSqlState().length() == 5
                && REFUSING_CLASSES.contains(reply.getSqlState().substring(0, 2));
    }

    /**
     * What became of the transaction {@code xid} (as {@code pg_current_xact_id()} answers it, in text), whose {@code COMMIT} was
     * answered with an error {@link #commitRefused} accepts: its status by {@code pg_xact_status}, asked on {@code client}, which
     * is not the commit's connection. Aborted is {@link Settled#ABORTED}, committed {@link Settled#COMMITTED}; anything else
     * — in progress, too old to be known, the ask failing or throwing — {@link Settled#UNKNOWN}. Never fails.
     */
    public static Future<Settled> afterRefusal(SqlClient client, String xid) {
        return Future.<Void>succeededFuture().compose(start -> client.preparedQuery(XACT_STATUS).execute(Tuple.tuple().addArrayOfString(new String[]{xid})))
                .transform(asked -> {
                    String status = asked.succeeded() && asked.result().iterator().hasNext() ? asked.result().iterator().next().getString(1) : null;
                    if ("aborted".equals(status)) return Future.succeededFuture(Settled.ABORTED);
                    return Future.succeededFuture("committed".equals(status) ? Settled.COMMITTED : Settled.UNKNOWN);
                });
    }
}
