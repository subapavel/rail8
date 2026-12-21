package dev.rail8.xslt.xdm;

import java.math.BigInteger;

/**
 * The integers from one to another, both included, in ascending order: what {@code a to b} gives. It holds its two ends
 * and makes an item only when one is read, so its count, an item at a position and a run of it cost the same whatever its
 * length. It has at least two items: a range of none or one is that sequence. Reading it item by item calls its meter
 * once for each item, so a run pays for the items it reads as it would for any other sequence.
 */
public final class IntegerRange implements Sequence {

    private static final BigInteger LONG_MIN = BigInteger.valueOf(Long.MIN_VALUE);
    private static final BigInteger LONG_MAX = BigInteger.valueOf(Long.MAX_VALUE);

    /** The first integer when every integer of the range is a long. */
    private final long first;
    /** The first integer when some integer of the range is not a long; null when every one is. */
    private final BigInteger big;
    private final long count;
    /** Called before each item an iteration gives; null when reading costs nothing. */
    private final Runnable meter;

    private IntegerRange(long first, BigInteger big, long count, Runnable meter) {
        this.first = first;
        this.big = big;
        this.count = count;
        this.meter = meter;
    }

    /**
     * The integers from {@code from} to {@code to}: the empty sequence when {@code from} is greater, the one integer when
     * they are equal; null when the range has more than {@link Long#MAX_VALUE} items. {@code meter}, when not null, is
     * called before each item an iteration of the range, or of a slice of it, gives.
     */
    public static Sequence of(IntegerValue from, IntegerValue to, Runnable meter) {
        int c = from.compareTo(to);
        if (c > 0) return Items.EMPTY;
        if (c == 0) return from;
        if (from.isLong() && to.isLong()) {
            long a = from.longValue();
            long b = to.longValue();
            long n = b - a + 1;
            // b - a overflows only past Long.MAX_VALUE items
            return n <= 0 ? null : new IntegerRange(a, null, n, meter);
        }
        BigInteger n = to.bigValue().subtract(from.bigValue()).add(BigInteger.ONE);
        if (n.compareTo(LONG_MAX) > 0) return null;
        return new IntegerRange(0, from.bigValue(), n.longValueExact(), meter);
    }

    /** The integer at {@code index}, counted from 0 and below {@link #count()}. */
    private IntegerValue at(long index) {
        if (big == null) return IntegerValue.of(first + index);
        long bits = big.bitLength() + 1L;
        Charges.charge(Charges.linear(bits), bits);
        BigInteger v = big.add(BigInteger.valueOf(index));
        return v.compareTo(LONG_MIN) >= 0 && v.compareTo(LONG_MAX) <= 0 ? IntegerValue.of(v.longValue()) : IntegerValue.of(v);
    }

    /** The first integer. */
    public IntegerValue min() { return at(0); }

    /** The last integer. */
    public IntegerValue max() { return at(count - 1); }

    /**
     * The {@code n} integers from {@code index}, counted from 0; {@code index} and {@code n} are 0 or more and end at or
     * before the last.
     */
    public Sequence slice(long index, long n) {
        if (n <= 0) return Items.EMPTY;
        if (n == 1) return at(index);
        if (big == null) return new IntegerRange(first + index, null, n, meter);
        return new IntegerRange(0, big.add(BigInteger.valueOf(index)), n, meter);
    }

    @Override
    public SequenceIterator iterate() {
        return new SequenceIterator() {
            private long i;

            @Override
            public Item next() {
                if (i >= count) return null;
                if (meter != null) meter.run();
                return at(i++);
            }
        };
    }

    @Override public long count() { return count; }

    @Override public Item first() { return at(0); }

    @Override public Item itemAt(long index) { return index >= 0 && index < count ? at(index) : null; }

    @Override public boolean isEmpty() { return false; }
}
