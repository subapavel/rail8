package dev.rail8.runtime.copies;

import java.time.Duration;
import java.util.Objects;

/**
 * The bounds of the working copies of a pool and of one node. Every one is finite.
 *
 * @param copiesOfPerson the copies one person keeps
 * @param copiesOfPool the copies of the pool
 * @param changedPaths the changed paths of one copy a save may bring it to
 * @param copyBytes the bytes of one copy's changed files
 * @param poolBytes the bytes of every copy of the pool, {@code RAIL8_COPIES_MAX_BYTES}: summed by each node once a minute, so it can
 *                  be passed by what one minute's rate lets through
 * @param savesPerMinute the saves of one copy in a minute, counted in its row, so on every node
 * @param bytesPerMinute the saved bytes of one copy in a minute
 * @param poolBytesPerMinute the saved bytes of the pool in a minute: each node reads the sum of the copies' counters every
 *                           {@link #POOL_RATE_READ}
 * @param answerBytes the bytes of a list's, a listing's or a bulk read's answer
 * @param computing the copy requests that compute at once on a node (JGit, hashing, a tree walk, the unpacking of a fetch), on
 *                  threads of their own
 * @param computingWait how long the next one waits for a thread
 * @param gitCalls the calls to the git host at once on a node
 * @param gitWait how long the next one waits
 * @since 0.1
 */
public record CopiesLimits(int copiesOfPerson, int copiesOfPool, int changedPaths, long copyBytes, long poolBytes, int savesPerMinute,
                           long bytesPerMinute, long poolBytesPerMinute, long answerBytes, int computing, Duration computingWait,
                           int gitCalls, Duration gitWait) {

    /** {@code RAIL8_COPIES_MAX_BYTES} when it is not set: 4 GiB. */
    public static final long DEFAULT_POOL_BYTES = 4L << 30;
    /** The least {@code RAIL8_COPIES_MAX_BYTES}: 64 MiB. */
    public static final long MIN_POOL_BYTES = 64L << 20;
    /** The most {@code RAIL8_COPIES_MAX_BYTES}: 64 GiB. */
    public static final long MAX_POOL_BYTES = 64L << 30;
    /** How often a node reads the saved bytes of the whole pool. */
    public static final Duration POOL_RATE_READ = Duration.ofSeconds(5);
    /** How often a node sums the bytes of every copy. */
    public static final Duration POOL_BYTES_READ = Duration.ofMinutes(1);

    public CopiesLimits {
        positive(copiesOfPerson, "copiesOfPerson");
        positive(copiesOfPool, "copiesOfPool");
        positive(changedPaths, "changedPaths");
        positive(copyBytes, "copyBytes");
        positive(poolBytes, "poolBytes");
        positive(savesPerMinute, "savesPerMinute");
        positive(bytesPerMinute, "bytesPerMinute");
        positive(poolBytesPerMinute, "poolBytesPerMinute");
        positive(answerBytes, "answerBytes");
        positive(computing, "computing");
        positive(gitCalls, "gitCalls");
        Objects.requireNonNull(computingWait, "computingWait");
        Objects.requireNonNull(gitWait, "gitWait");
        if (changedPaths > 2000) throw new IllegalArgumentException("changedPaths is at most 2000, was " + changedPaths);
        if (copyBytes > 32L << 20) throw new IllegalArgumentException("copyBytes is at most 32 MiB, was " + copyBytes);
    }

    /** The starting values, with {@code RAIL8_COPIES_MAX_BYTES} {@code poolBytes}. */
    public static CopiesLimits defaults(long poolBytes) {
        return new CopiesLimits(20, 1000, 1000, 32L << 20, poolBytes, 120, 16L << 20, 32L << 20, 4L << 20, 2, Duration.ofSeconds(2), 2,
                Duration.ofSeconds(5));
    }

    private static void positive(long value, String name) {
        if (value <= 0) throw new IllegalArgumentException(name + " must be positive, was " + value);
    }
}
