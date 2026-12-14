package dev.rail8.xslt;

/**
 * The engine's limits. A step may lower any of them, never raise one. Compiling an expression is bounded by the size of
 * its source.
 */
public final class Limits {

    private static final Limits DEFAULTS = new Limits(64L << 20);

    private final long sourceBytes;

    private Limits(long sourceBytes) {
        this.sourceBytes = sourceBytes;
    }

    /** The default limits. */
    public static Limits defaults() { return DEFAULTS; }

    /** The most source a compile reads, in UTF-8 bytes: 64 MiB by default. */
    public long sourceBytes() { return sourceBytes; }

    /** These limits with at most {@code bytes} of source; it must be from 0 up to the current limit. */
    public Limits sourceBytes(long bytes) {
        if (bytes < 0 || bytes > sourceBytes) {
            throw new IllegalArgumentException("a limit can only be lowered: " + bytes + " > " + sourceBytes);
        }
        return new Limits(bytes);
    }

    /** The lower of each limit in these and in {@code other}. */
    public Limits lower(Limits other) { return new Limits(Math.min(sourceBytes, other.sourceBytes)); }
}
