package dev.rail8.xslt.xdm;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.function.LongConsumer;

/**
 * Sequences held in memory: the empty one, and items in an array. A sequence of one item is that item. Every size is
 * bounded by what the caller built, which the run's limits bound. Sequences that one owner builds by appending share
 * one array: a sequence that ends where the array is filled to is appended to in place, so a sequence built one item at
 * a time costs each item once.
 */
public final class Items implements Sequence {

    /** The empty sequence. */
    public static final Items EMPTY = new Items(new Item[0], 0, 0, null);

    /**
     * The array that sequences of one owner share, the slots it is filled from and to, and the owner, who alone adds to
     * it, before the first filled slot or after the last.
     */
    private static final class Shared {
        Item[] items;
        int lo;
        int hi;
        final Object owner;

        Shared(Item[] items, int lo, int hi, Object owner) {
            this.items = items;
            this.lo = lo;
            this.hi = hi;
            this.owner = owner;
        }
    }

    private final Item[] items;
    private final int from;
    private final int to;
    /** The array's owner and fill when it may be added to in place; null when it may not. */
    private final Shared shared;

    private Items(Item[] items, int from, int to, Shared shared) {
        this.items = items;
        this.from = from;
        this.to = to;
        this.shared = shared;
    }

    /** The sequence of {@code items}, in order; the array is not copied and must not change. */
    public static Sequence wrap(Item[] items, int from, int to) {
        Objects.checkFromToIndex(from, to, items.length);
        if (to - from == 0) return EMPTY;
        if (to - from == 1) return items[from];
        return new Items(items, from, to, null);
    }

    /**
     * The first {@code n} items of {@code items}, an array that {@code owner} alone uses from now on and may append to;
     * its slots past {@code n} are free.
     */
    public static Sequence owned(Item[] items, int n, Object owner) {
        if (n < 2) return wrap(items, 0, n);
        return new Items(items, 0, n, new Shared(items, 0, n, Objects.requireNonNull(owner, "owner")));
    }

    /**
     * {@code first} followed by {@code more}, both held, for {@code owner}: in place after {@code first} when
     * {@code owner} owns its array and {@code first} ends where the array is filled to, in place before {@code more} when
     * it starts where its array is filled from, else in a new array that {@code owner} owns. {@code built} is told the
     * bytes of each array slot added, 16 a slot; {@code copied} is told the number of items written into the result.
     */
    public static Sequence append(Sequence first, Sequence more, Object owner, LongConsumer built,
            LongConsumer copied) {
        long k = more.count();
        if (k == 0) return first;
        long j = first.count();
        if (j == 0) return more;
        if (j + k > Integer.MAX_VALUE - 8) throw new IllegalStateException("a sequence of more than 2^31 items");
        if (first instanceof Items s && s.shared != null && s.shared.owner == owner && s.shared.items == s.items
                && s.shared.hi == s.to) {
            Shared t = s.shared;
            int n = s.to + (int) k;
            if (n > t.items.length || n < 0) {
                int len = t.items.length;
                int grown = (int) Math.min(Integer.MAX_VALUE - 8, Math.max((long) n, len + (len >> 1)));
                built.accept(16L * (grown - len));
                t.items = Arrays.copyOf(t.items, grown);
            }
            copied.accept(k);
            fill(t.items, s.to, more);
            t.hi = n;
            return new Items(t.items, s.from, n, t);
        }
        if (more instanceof Items m && m.shared != null && m.shared.owner == owner && m.shared.items == m.items
                && m.shared.lo == m.from) {
            Shared t = m.shared;
            int from = m.from;
            int to = m.to;
            if (from < j) {
                int len = t.items.length;
                int grown = (int) Math.min(Integer.MAX_VALUE - 8, Math.max(len + j, len + (len >> 1)));
                int shift = grown - len;
                built.accept(16L * shift);
                Item[] a = new Item[grown];
                System.arraycopy(t.items, t.lo, a, t.lo + shift, t.hi - t.lo);
                t.items = a;
                t.lo += shift;
                t.hi += shift;
                from += shift;
                to += shift;
            }
            copied.accept(j);
            int start = from - (int) j;
            fill(t.items, start, first);
            t.lo = start;
            return new Items(t.items, start, to, t);
        }
        int n = (int) (j + k);
        int cap = (int) Math.min(Integer.MAX_VALUE - 8, Math.max(8, n + (long) (n >> 1)));
        built.accept(16L * cap);
        copied.accept(n);
        Item[] a = new Item[cap];
        int lo = (cap - n) / 2;
        fill(a, fill(a, lo, first), more);
        return new Items(a, lo, lo + n, new Shared(a, lo, lo + n, Objects.requireNonNull(owner, "owner")));
    }

    /** Copies the items of {@code s} into {@code a} from {@code at}; the index after the last. */
    private static int fill(Item[] a, int at, Sequence s) {
        if (s instanceof Items i) {
            System.arraycopy(i.items, i.from, a, at, i.to - i.from);
            return at + i.to - i.from;
        }
        SequenceIterator it = s.iterate();
        for (Item x; (x = it.next()) != null; ) a[at++] = x;
        return at;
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
        return new Items(buffer, 0, n, null);
    }

    /** {@code s} held in memory: as it is when it is already, a range included, else read through once. */
    public static Sequence hold(Sequence s) {
        return s instanceof Item || s instanceof Items || s instanceof IntegerRange ? s : read(s.iterate());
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
