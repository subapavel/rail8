package dev.rail8.xslt.tree;

/** Who pays for a table's memory and answers for its bounds: the parse, or the writer, that owns the table. */
public interface Budget {

    /** Charges {@code bytes} that a table is about to allocate; throws when the owner's budget is spent. */
    void charge(long bytes);

    /** The error for a table that is over its bound of entries or whose hashing is under attack. */
    RuntimeException full();
}
