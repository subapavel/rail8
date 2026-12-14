package dev.rail8.xslt.xdm;

/**
 * An XDM sequence: zero or more items, read through a pull iterator that may compute them as it goes. A sequence can be
 * read more than once; each {@link #iterate()} starts from its first item. An {@link Item} is the sequence of itself.
 */
public interface Sequence {

    /** A fresh iterator over the items, from the first. */
    SequenceIterator iterate();

    /** The number of items; a lazy sequence computes them all. */
    default long count() {
        SequenceIterator it = iterate();
        long n = 0;
        while (it.next() != null) n++;
        return n;
    }

    /** The first item, or null when the sequence is empty. */
    default Item first() { return iterate().next(); }

    /** The item at {@code index}, counted from 0, or null when there is none. */
    default Item itemAt(long index) {
        if (index < 0) return null;
        SequenceIterator it = iterate();
        Item item;
        long i = 0;
        while ((item = it.next()) != null) {
            if (i++ == index) return item;
        }
        return null;
    }

    /** Whether the sequence has no item. */
    default boolean isEmpty() { return first() == null; }
}
