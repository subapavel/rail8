package dev.rail8.runtime.copies;

import java.time.Duration;
import java.util.Objects;

/**
 * The bounds of the working copies of the installation and of one node. Every one is finite. The installation's are checked
 * exactly, under the lock of the pool's row in the transaction of each open and save.
 *
 * @param copiesOfPerson the copies one person keeps
 * @param copiesOfPool the copies of the installation
 * @param changedPaths the changed paths of one copy a save may bring it to
 * @param copyBytes the bytes of one copy's changed files
 * @param poolBytes the bytes of every copy, {@code RAIL8_COPIES_MAX_BYTES}
 * @param savesPerMinute the saves of one person in a minute
 * @param bytesPerMinute the saved bytes of one person in a minute
 * @param poolBytesPerMinute the saved bytes of every copy in a minute
 * @param poolBytesPerHour the saved bytes of every copy in an hour
 * @param answerBytes the bytes of a list's, a listing's or a bulk read's answer
 * @param computing the copy requests that compute at once on a node (JGit, hashing, a tree walk, the unpacking of a fetch), on
 *                  threads of their own
 * @param computingWait how long the next one waits for a thread
 * @param computingQueue how many wait for one at most; the next is refused at once
 * @param gitCalls the calls to the git host at once on a node
 * @param gitWait how long the next one waits
 * @param gitQueue how many wait for one at most; the next is refused at once
 * @since 0.1
 */
public record CopiesLimits(int copiesOfPerson, int copiesOfPool, int changedPaths, long copyBytes, long poolBytes, int savesPerMinute,
                           long bytesPerMinute, long poolBytesPerMinute, long poolBytesPerHour, long answerBytes, int computing,
                           Duration computingWait, int computingQueue, int gitCalls, Duration gitWait, int gitQueue) {

    /** {@code RAIL8_COPIES_MAX_BYTES} when it is not set: 4 GiB. */
    public static final long DEFAULT_POOL_BYTES = 4L << 30;
    /** The least {@code RAIL8_COPIES_MAX_BYTES}: 64 MiB. */
    public static final long MIN_POOL_BYTES = 64L << 20;
    /** The most {@code RAIL8_COPIES_MAX_BYTES}: 64 GiB. */
    public static final long MAX_POOL_BYTES = 64L << 30;

    public CopiesLimits {
        positive(copiesOfPerson, "copiesOfPerson");
        positive(copiesOfPool, "copiesOfPool");
        positive(changedPaths, "changedPaths");
        positive(copyBytes, "copyBytes");
        positive(poolBytes, "poolBytes");
        positive(savesPerMinute, "savesPerMinute");
        positive(bytesPerMinute, "bytesPerMinute");
        positive(poolBytesPerMinute, "poolBytesPerMinute");
        positive(poolBytesPerHour, "poolBytesPerHour");
        positive(answerBytes, "answerBytes");
        positive(computing, "computing");
        positive(computingQueue, "computingQueue");
        positive(gitCalls, "gitCalls");
        positive(gitQueue, "gitQueue");
        Objects.requireNonNull(computingWait, "computingWait");
        Objects.requireNonNull(gitWait, "gitWait");
        if (copiesOfPool > 1000) throw new IllegalArgumentException("copiesOfPool is at most 1000, was " + copiesOfPool);
        if (changedPaths > 1000) throw new IllegalArgumentException("changedPaths is at most 1000, was " + changedPaths);
        if (copyBytes > 32L << 20) throw new IllegalArgumentException("copyBytes is at most 32 MiB, was " + copyBytes);
    }

    /** The starting values, with {@code RAIL8_COPIES_MAX_BYTES} {@code poolBytes}. */
    public static CopiesLimits defaults(long poolBytes) {
        return new CopiesLimits(20, 1000, 1000, 32L << 20, poolBytes, 120, 16L << 20, 32L << 20, 256L << 20, 4L << 20, 2,
                Duration.ofSeconds(2), 16, 2, Duration.ofSeconds(5), 16);
    }

    private static void positive(long value, String name) {
        if (value <= 0) throw new IllegalArgumentException(name + " must be positive, was " + value);
    }
}
