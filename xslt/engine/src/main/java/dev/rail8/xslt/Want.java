package dev.rail8.xslt;

import java.io.OutputStream;
import java.util.List;
import java.util.Objects;
import java.util.function.IntFunction;

/**
 * What a run gives back, and so how much of the result it computes: the effective boolean value, the string values of
 * the first items, the result serialized to a stream, or each item of the result serialized to a stream of its own.
 *
 * @param <R> the type of what the run returns
 */
public final class Want<R> {

    /** The kinds of result a run can give. */
    public enum Kind {
        /** The effective boolean value. */
        TRUTH,
        /** The string values of the result's items, up to a number. */
        STRINGS,
        /** The result serialized to a stream. */
        SERIALIZED,
        /** The result's items, each serialized to a stream of its own. */
        PARTS
    }

    private static final Want<Boolean> TRUTH = new Want<>(Kind.TRUTH, 0, null, null, 0);

    private final Kind kind;
    private final int max;
    private final OutputStream out;
    private final IntFunction<OutputStream> part;
    private final long maxBytes;

    private Want(Kind kind, int max, OutputStream out, IntFunction<OutputStream> part, long maxBytes) {
        this.kind = kind;
        this.max = max;
        this.out = out;
        this.part = part;
        this.maxBytes = maxBytes;
    }

    /** The result's effective boolean value. */
    public static Want<Boolean> truth() { return TRUTH; }

    /**
     * The string values of the result's first items: at most {@code max} + 1 of them, so that one past {@code max} shows
     * that there were more. A function item, map or array among them is the error FOTY0014.
     */
    public static Want<List<String>> strings(int max) {
        if (max < 0 || max == Integer.MAX_VALUE) throw new IllegalArgumentException("max must be from 0 below " + Integer.MAX_VALUE);
        return new Want<>(Kind.STRINGS, max, null, null, 0);
    }

    /**
     * The result serialized to {@code out} with the program's output parameters, at most {@code maxBytes} of it: more is
     * the limit {@code LIMIT-OUTPUT}. The run writes to {@code out} as the result is made, except that output made deep in
     * its templates is held until the run comes back up, and flushes it at the end, but does not close it. A run that ends with an error may have written part of the result already: the caller discards it.
     */
    public static Want<Serialized> serialized(OutputStream out, long maxBytes) {
        Objects.requireNonNull(out, "out");
        if (maxBytes < 0) throw new IllegalArgumentException("maxBytes must not be negative");
        return new Want<>(Kind.SERIALIZED, 0, out, null, maxBytes);
    }

    /**
     * Each item of the result, a node, serialized on its own with the xml method and no XML declaration to the stream
     * {@code part} gives for its index from 0, at most {@code maxBytesEach} bytes each and at most {@code maxParts} parts;
     * gives the number of parts. An item that is not a node is the type error XPTY0004; more parts is the limit
     * {@code LIMIT-PARTS}, a larger part {@code LIMIT-OUTPUT}. The run flushes each stream, but does not close it.
     */
    public static Want<Integer> parts(IntFunction<OutputStream> part, long maxBytesEach, int maxParts) {
        Objects.requireNonNull(part, "part");
        if (maxBytesEach < 0) throw new IllegalArgumentException("maxBytesEach must not be negative");
        if (maxParts < 0) throw new IllegalArgumentException("maxParts must not be negative");
        return new Want<>(Kind.PARTS, maxParts, null, part, maxBytesEach);
    }

    public Kind kind() { return kind; }

    /** For {@link Kind#STRINGS}, the number of items wanted; for {@link Kind#PARTS}, the most parts. */
    int max() { return max; }

    /** For {@link Kind#SERIALIZED}, the stream. */
    OutputStream out() { return out; }

    /** For {@link Kind#PARTS}, the stream of each part. */
    IntFunction<OutputStream> part() { return part; }

    /** For {@link Kind#SERIALIZED}, the most bytes; for {@link Kind#PARTS}, the most bytes of each part. */
    long maxBytes() { return maxBytes; }
}
