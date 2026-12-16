package dev.rail8.xslt;

import java.util.List;

/**
 * What a run gives back, and so how much of the result it computes: the effective boolean value, or the string values of
 * the first items.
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

    private static final Want<Boolean> TRUTH = new Want<>(Kind.TRUTH, 0);

    private final Kind kind;
    private final int max;

    private Want(Kind kind, int max) {
        this.kind = kind;
        this.max = max;
    }

    /** The result's effective boolean value. */
    public static Want<Boolean> truth() { return TRUTH; }

    /**
     * The string values of the result's first items: at most {@code max} + 1 of them, so that one past {@code max} shows
     * that there were more. A function item, map or array among them is the error FOTY0014.
     */
    public static Want<List<String>> strings(int max) {
        if (max < 0 || max == Integer.MAX_VALUE) throw new IllegalArgumentException("max must be from 0 below " + Integer.MAX_VALUE);
        return new Want<>(Kind.STRINGS, max);
    }

    public Kind kind() { return kind; }

    /** For {@link Kind#STRINGS}, the number of items wanted. */
    int max() { return max; }
}
