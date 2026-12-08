package dev.rail8.runtime.copies;

import dev.rail8.api.Timer;
import dev.rail8.runtime.access.Caller;
import dev.rail8.runtime.git.CopiesCache;
import dev.rail8.runtime.git.GitSettings;
import dev.rail8.runtime.secret.SecretStore;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import java.time.Clock;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * The node's working copies: their rows in the pool's Postgres, on a pool of the copies' own, and the node's object cache. Made
 * only where {@code RAIL8_COPIES_DIR} is set; they are on once an administrator sets the pool's row. Blocking: called on a
 * virtual thread.
 *
 * @since 0.1
 */
public final class PgCopies implements Copies, AutoCloseable {

    /** The connections of the copies' pool on a node. */
    public static final int POOL_SIZE = 2;
    /** The callers that wait for one of them; the pool refuses the rest at once. */
    public static final int POOL_QUEUE = 16;
    /** How long one statement of the copies runs at most. */
    public static final Duration STATEMENT_TIMEOUT = Duration.ofSeconds(5);
    /** How long a statement of the copies waits for a lock at most. */
    public static final Duration LOCK_TIMEOUT = Duration.ofSeconds(2);

    private final RowCopies copies;

    PgCopies(Pool pool, CopiesCache cache, CopiesLimits limits, Clock clock, Timer timer) {
        this.copies = new RowCopies(new PgCopyRows(pool, clock), cache, limits, clock, timer);
    }

    /**
     * The node's copies, with their object cache in {@code dir}.
     *
     * @param pool the copies' own pool: {@link #POOL_SIZE} connections of {@link #session} at most, {@link #POOL_QUEUE} waiting
     * @param git the node's git base and package folder
     * @param dir {@code RAIL8_COPIES_DIR}
     * @param cacheMaxBytes the most bytes of the object cache
     * @param limits the bounds
     * @param clock the node's clock
     * @param timer the node's timer
     * @param credentials the pool's read credentials of the git host, read for each fetch
     */
    public static PgCopies of(Pool pool, GitSettings git, Path dir, long cacheMaxBytes, CopiesLimits limits, Clock clock, Timer timer,
                              Supplier<Optional<SecretStore.Held>> credentials) {
        return new PgCopies(pool, new CopiesCache(git, dir, cacheMaxBytes, clock, timer, credentials), limits, clock, timer);
    }

    /** {@code connect} with the session pins of the copies' pool: {@code statement_timeout} and {@code lock_timeout}. */
    public static PgConnectOptions session(PgConnectOptions connect) {
        return connect.addProperty("statement_timeout", Long.toString(STATEMENT_TIMEOUT.toMillis()))
                .addProperty("lock_timeout", Long.toString(LOCK_TIMEOUT.toMillis()));
    }

    /** The bounds of the copies' pool, with {@code wait} the longest a caller waits for a connection. */
    public static PoolOptions bounds(Duration wait) {
        return new PoolOptions().setMaxSize(POOL_SIZE).setMaxWaitQueueSize(POOL_QUEUE).setConnectionTimeout(Math.toIntExact(wait.toMillis()))
                .setConnectionTimeoutUnit(java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    @Override
    public <T> T read(Caller caller, Query<T> query) throws CopyRefused {
        return copies.read(caller, query);
    }

    @Override
    public Changed change(Caller caller, String remote, Change change) throws CopyRefused {
        return copies.change(caller, remote, change);
    }

    @Override
    public PoolState configure(Caller caller, String remote, PoolState.Setting setting) throws CopyRefused {
        return copies.configure(caller, remote, setting);
    }

    /** Whether the copies' pool row names another git base or package folder than this node's, for the node's health. */
    public boolean originDiffers() throws CopyRefused {
        return copies.originDiffers();
    }

    /** Stops the computing threads; the pool is the node's to close. */
    @Override
    public void close() {
        copies.close();
    }
}
