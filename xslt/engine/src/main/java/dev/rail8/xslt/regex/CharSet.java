package dev.rail8.xslt.regex;

import java.util.Arrays;

/**
 * A set of code points: two longs for the code points below 128 and sorted, disjoint, non-adjacent ranges for all of
 * them, searched by halving above 127. Immutable. The static methods are the set operations of a compile: each counts one
 * unit of work per range it reads or writes and refuses a result that passes the program's bound.
 */
final class CharSet {

    static final int MAX = 0x10FFFF;
    static final int[] EMPTY = {};
    static final int[] ALL = {0, MAX};

    /** Pairs of first and last code point, inclusive. */
    final int[] ranges;
    private final long lo0;
    private final long lo1;
    /** The index of the first pair that ends at 128 or above. */
    private final int hiFrom;

    CharSet(int[] ranges) {
        this.ranges = ranges;
        long a = 0;
        long b = 0;
        int h = 0;
        for (int i = 0; i < ranges.length && ranges[i] < 128; i += 2) {
            int last = Math.min(ranges[i + 1], 127);
            for (int c = ranges[i]; c <= last; c++) {
                if (c < 64) a |= 1L << c;
                else b |= 1L << (c - 64);
            }
            if (ranges[i + 1] < 128) h = i + 2;
        }
        lo0 = a;
        lo1 = b;
        hiFrom = h;
    }

    boolean contains(int c) {
        if (c < 64) return (lo0 >>> c & 1) != 0;
        if (c < 128) return (lo1 >>> (c - 64) & 1) != 0;
        int lo = hiFrom >> 1;
        int hi = (ranges.length >> 1) - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (c < ranges[mid * 2]) hi = mid - 1;
            else if (c > ranges[mid * 2 + 1]) lo = mid + 1;
            else return true;
        }
        return false;
    }

    boolean isAll() { return ranges.length == 2 && ranges[0] == 0 && ranges[1] == MAX; }

    /** Whether this set and {@code o} share a code point. */
    boolean overlaps(CharSet o) {
        int i = 0;
        int j = 0;
        while (i < ranges.length && j < o.ranges.length) {
            if (ranges[i + 1] < o.ranges[j]) i += 2;
            else if (o.ranges[j + 1] < ranges[i]) j += 2;
            else return true;
        }
        return false;
    }

    /** The bytes this set retains. */
    long bytes() { return 48L + 4L * ranges.length; }

    @Override
    public boolean equals(Object o) { return o instanceof CharSet s && Arrays.equals(ranges, s.ranges); }

    /** The length and the first and last ranges: cheap for the large sets of categories, and equal sets hash alike. */
    @Override
    public int hashCode() {
        int n = ranges.length;
        int h = n;
        for (int i = 0; i < Math.min(n, 4); i++) h = 31 * h + ranges[i];
        for (int i = Math.max(4, n - 4); i < n; i++) h = 31 * h + ranges[i];
        return h;
    }

    /** {@code pairs[0..n)} sorted and merged. */
    static int[] normalize(int[] pairs, int n, Ctx ctx) throws RegexError {
        int count = n >> 1;
        ctx.work(count);
        long[] keyed = new long[count];
        for (int i = 0; i < count; i++) keyed[i] = (long) pairs[2 * i] << 32 | pairs[2 * i + 1] & 0xFFFFFFFFL;
        Arrays.sort(keyed);
        Ints out = new Ints(n);
        for (long k : keyed) add(out, (int) (k >> 32), (int) k);
        ctx.sized(out.n);
        return out.toArray();
    }

    private static void add(Ints out, int first, int last) {
        if (out.n > 0 && first <= out.a[out.n - 1] + 1) {
            if (last > out.a[out.n - 1]) out.a[out.n - 1] = last;
        } else {
            out.add(first, last);
        }
    }

    static int[] union(int[] a, int[] b, Ctx ctx) throws RegexError {
        ctx.work((a.length + b.length) >> 1);
        Ints out = new Ints(a.length + b.length);
        int i = 0;
        int j = 0;
        while (i < a.length || j < b.length) {
            if (j >= b.length || i < a.length && a[i] <= b[j]) {
                add(out, a[i], a[i + 1]);
                i += 2;
            } else {
                add(out, b[j], b[j + 1]);
                j += 2;
            }
        }
        ctx.sized(out.n);
        return out.toArray();
    }

    static int[] complement(int[] a, Ctx ctx) throws RegexError {
        ctx.work((a.length >> 1) + 1);
        Ints out = new Ints(a.length + 2);
        int next = 0;
        for (int i = 0; i < a.length; i += 2) {
            if (a[i] > next) out.add(next, a[i] - 1);
            next = a[i + 1] + 1;
        }
        if (next <= MAX) out.add(next, MAX);
        ctx.sized(out.n);
        return out.toArray();
    }

    static int[] intersect(int[] a, int[] b, Ctx ctx) throws RegexError {
        ctx.work((a.length + b.length) >> 1);
        Ints out = new Ints(Math.min(a.length + b.length, 64));
        int i = 0;
        int j = 0;
        while (i < a.length && j < b.length) {
            int first = Math.max(a[i], b[j]);
            int last = Math.min(a[i + 1], b[j + 1]);
            if (first <= last) out.add(first, last);
            if (a[i + 1] < b[j + 1]) i += 2;
            else j += 2;
        }
        ctx.sized(out.n);
        return out.toArray();
    }

    static int[] subtract(int[] a, int[] b, Ctx ctx) throws RegexError { return intersect(a, complement(b, ctx), ctx); }
}
