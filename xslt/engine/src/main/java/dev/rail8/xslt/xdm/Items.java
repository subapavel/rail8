package dev.rail8.xslt.xdm;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Sequences held in memory: the empty one, and items in an array. A sequence of one item is that item. Every size is
 * bounded by what the caller built, which the run's limits bound.
 */
public final class Items implements Sequence {

    /** The empty sequence. */
    public static final Items EMPTY = new Items(new Item[0], 0, 0);

    private final Item[] items;
    private final int from;
    private final int to;

    private Items(Item[] items, int from, int to) {
        this.items = items;
        this.from = from;
        this.to = to;
    }

    /** The sequence of {@code items}, in order; the array is not copied and must not change. */
    public static Sequence wrap(Item[] items, int from, int to) {
        Objects.checkFromToIndex(from, to, items.length);
        if (to - from == 0) return EMPTY;
        if (to - from == 1) return items[from];
        return new Items(items, from, to);
    }

    /** The sequence of {@code items}, in order. */
    public static Sequence of(Item... items) { return wrap(items.clone(), 0, items.length); }

    /** The sequence of {@code items}, in order. */
    public static Sequence of(List<? extends Item> items) { return wrap(items.toArray(new Item[0]), 0, items.size()); }

    /** Every item {@code it} gives, read now and held. */
    public static Sequence read(SequenceIterator it) {
        Item first = it.next();
        if (first == null) return EMPTY;
        Item second = it.next();
        if (second == null) return first;
        Item[] buffer = new Item[8];
        buffer[0] = first;
        buffer[1] = second;
        int n = 2;
        for (Item item; (item = it.next()) != null; ) {
            if (n == buffer.length) buffer = Arrays.copyOf(buffer, n + (n >> 1));
            buffer[n++] = item;
        }
        return new Items(buffer, 0, n);
    }

    /** {@code s} held in memory: as it is when it is already, else read through once. */
    public static Sequence hold(Sequence s) {
        return s instanceof Item || s instanceof Items ? s : read(s.iterate());
    }

    @Override
    public SequenceIterator iterate() {
        return new SequenceIterator() {
            private int i = from;

            @Override
            public Item next() { return i < to ? items[i++] : null; }
        };
    }

    @Override
    public long count() { return to - from; }

    @Override
    public Item first() { return to > from ? items[from] : null; }

    @Override
    public Item itemAt(long index) { return index >= 0 && index < to - from ? items[from + (int) index] : null; }

    @Override
    public boolean isEmpty() { return to == from; }
}
