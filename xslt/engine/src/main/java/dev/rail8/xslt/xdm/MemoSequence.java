package dev.rail8.xslt.xdm;

import java.util.Arrays;

/**
 * A lazy sequence that can be read more than once: the items its source gives are kept as they are first read, so a
 * later reader reads them from memory and the source is read once, and only as far as a reader goes. It belongs to one
 * run and is read on that run's thread.
 */
public final class MemoSequence implements Sequence {

    private SequenceIterator source;
    private Item[] read = new Item[8];
    private int size;

    public MemoSequence(SequenceIterator source) { this.source = source; }

    /** The item at {@code i}, reading the source as far as needed; null past the end. */
    private Item get(int i) {
        while (i >= size) {
            if (source == null) return null;
            Item next = source.next();
            if (next == null) {
                source = null;
                return null;
            }
            if (size == read.length) read = Arrays.copyOf(read, size + (size >> 1));
            read[size++] = next;
        }
        return read[i];
    }

    @Override
    public SequenceIterator iterate() {
        return new SequenceIterator() {
            private int i;

            @Override
            public Item next() {
                Item item = get(i);
                if (item != null) i++;
                return item;
            }
        };
    }

    @Override
    public Item first() { return get(0); }

    @Override
    public Item itemAt(long index) { return index >= 0 && index < Integer.MAX_VALUE ? get((int) index) : null; }

    @Override
    public boolean isEmpty() { return get(0) == null; }
}
