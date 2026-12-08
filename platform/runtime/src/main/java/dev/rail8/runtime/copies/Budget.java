package dev.rail8.runtime.copies;

import java.util.concurrent.atomic.AtomicLong;

/**
 * The bytes of the copies' request bodies and answers a node holds at once: a request that would pass the bound is refused 503
 * {@code busy} at once, before it reads or writes anything.
 *
 * @since 0.1
 */
public final class Budget {

    /** The bytes a node holds in flight for the copies, reads included. */
    public static final long DEFAULT_BYTES = 32L << 20;

    private final long max;
    private final AtomicLong held = new AtomicLong();

    public Budget(long max) {
        if (max <= 0) throw new IllegalArgumentException("max must be positive, was " + max);
        this.max = max;
    }

    /** {@code bytes} of the budget, given back when the answer is closed; 503 {@code busy} when they are not free. */
    public Taken take(long bytes) throws CopyRefused {
        if (bytes < 0) throw new IllegalArgumentException("bytes must not be negative, was " + bytes);
        long now = held.addAndGet(bytes);
        if (now > max) {
            held.addAndGet(-bytes);
            throw CopyRefused.busy("with the bytes of other requests of working copies");
        }
        return new Taken(bytes);
    }

    /** The bytes held now. */
    public long held() {
        return held.get();
    }

    /** Bytes taken from the budget until closed. */
    public final class Taken implements AutoCloseable {

        private long bytes;

        private Taken(long bytes) {
            this.bytes = bytes;
        }

        @Override
        public void close() {
            held.addAndGet(-bytes);
            bytes = 0;
        }
    }
}
