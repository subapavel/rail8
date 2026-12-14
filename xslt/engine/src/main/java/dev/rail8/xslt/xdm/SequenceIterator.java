package dev.rail8.xslt.xdm;

/** A pull iterator over a sequence's items: no object per step, null at the end. */
@FunctionalInterface
public interface SequenceIterator {

    /** The next item, or null once the sequence is exhausted; null again on every later call. */
    Item next();

    /** The iterator over no item. */
    SequenceIterator EMPTY = () -> null;
}
