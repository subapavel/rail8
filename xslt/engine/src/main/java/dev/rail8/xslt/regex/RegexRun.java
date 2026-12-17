package dev.rail8.xslt.regex;

/**
 * The scratch memory of one run: the backtrack stack, the linear matcher's lists, the counters, and the subject of the
 * call in progress. One per run, made on the run's first regex call; used by one thread. The scratch memory is used only
 * inside one {@code matches} or {@code Scan.next()} call, so a scan may stay open while other calls run on it, and the run
 * is usable again after a call that ended in an exception.
 */
public final class RegexRun {

    /** The ints the scratch arrays keep between calls together: 64 KiB. */
    static final int KEPT_INTS = 16_384;

    static final int AUTO = 0;
    static final int FORCE_VM = 1;
    static final int FORCE_LINEAR = 2;
    static final int FORCE_DFA = 3;

    final RegexLimits limits;
    /** The work the rule charges: the fixed parts, the units of the subject, the search's positions, the linear matcher. */
    final Work work;
    /** The work the rule does not charge: the VM and the automata on a linear pattern, builds and expansions. */
    final Work free;

    /** The matcher every new run forces: {@link #AUTO} unless the W3C runner's forced runs set another. */
    static volatile int forceEvery = AUTO;

    /**
     * Which matcher answers; {@link #AUTO} unless a test forces one. The VM forced alone has no allowance but keeps the
     * step bound, so a pattern it cannot finish ends in {@link RegexLimit}; a pattern it cannot run ignores it.
     */
    int force = forceEvery;
    /** Whether the VM ignores the possessive mode of its spans, for the tests. */
    boolean noPossessive;
    /** Whether a match's groups are taken by the VM even where the pass without a stack could, for the tests. */
    boolean noOnePass;
    /** The matches whose groups the pass without a stack took, for the tests. */
    long straightPasses;
    /** The shortest span on which a call searches the literal every match contains; tests set 0 or never. */
    int prefilterFrom = Literal.FROM;

    // the subject of the call in progress
    byte[] bytes;
    String text;
    int base;
    int end;
    boolean ascii;
    /** The units of the code point the last {@link #cp} or {@link #cpBefore} read. */
    int n;

    /** The frames the VM popped in this call. */
    long steps;
    /** The work the VM did against its allowance. */
    long used;
    /** The VM's allowance: {@link #used} may reach it, plus 16 per unit read beyond {@link #from} when {@link #grows}. */
    long allow = Long.MAX_VALUE;
    boolean grows;
    int from;
    /** Whether the VM's count is charged: on a pattern only the VM runs. */
    boolean vmCharged;
    /** The furthest position at which one of the VM's paths failed in the call in progress; -1 before any. */
    int far;
    /** Where the run of units read by the leading span of the VM's last attempt ends; -1 when it did not run. */
    int leadEnd = -1;
    /** The VM's count of the attempt that found its last match. */
    long attemptWork;
    /** Where the matcher that answered a {@code next()} stopped reading: the stop of the charge. */
    int stop;
    /** The furthest position a matcher has read in the {@code next()} in progress. */
    int reach;
    /** In a {@code next()}: the position up to which the units read are charged; -1 outside one. */
    int chargedTo = -1;
    /** The linear matcher's work not yet counted. */
    long pikeWork;
    /** The units the search for the literal compared at most, for the tests. */
    long compared;
    /** The work the linear matcher was charged, its lists included, for the tests. */
    long pikeCharged;
    /**
     * The {@code matches} calls the linear matcher answered, the matches it located, and those it took groups for, for
     * the tests.
     */
    long pikeMatches;
    long pikeLocates;
    long pikeGroups;

    static final int STACK = 0;
    static final int CAPS = 1;
    static final int SLOTS = 2;
    static final int MARKS = 3;
    static final int PIKE = 4;

    /** The scratch arrays kept between calls, and the ints they hold together. */
    private final int[][] kept = {new int[64], new int[8], new int[8], new int[0], new int[0]};
    private int keptInts = 80;
    /** The generation of the linear matcher's marks. */
    int gen;

    public RegexRun(RegexLimits limits, Meter meter) {
        this.limits = limits;
        Work.Pace pace = new Work.Pace();
        this.work = new Work(meter, true, pace);
        this.free = new Work(meter, false, pace);
    }

    /** Within a {@code next()}: notes that a matcher has read up to {@code f}, charging the units read so far. */
    void reached(int f) {
        if (f > reach) reach = f;
        if (chargedTo >= 0 && reach > chargedTo) {
            work.add(reach - chargedTo);
            chargedTo = reach;
        }
    }

    /**
     * The first position at or after {@code from} that holds the unit {@code u}, below 128, in the chunk of units that
     * starts at {@code from}; -1 when the chunk does not hold it. It counts nothing: the caller counts what it read.
     */
    int unitIn(int u, int from) {
        int stop = (int) Math.min(end, from + Work.CHUNK);
        if (text != null) return text.indexOf(u, from, stop);
        for (int j = from; j < stop; j++) if (bytes[j] == u) return j;
        return -1;
    }

    /**
     * The last position below {@code to} and at or after {@code from} that holds the unit {@code u}, below 128, which the
     * caller knows is there; the units it reads count as free work.
     */
    int lastUnit(int u, int from, int to) {
        for (int i = to; i > from; ) {
            int low = (int) Math.max(from, i - Work.CHUNK);
            int k = i - 1;
            if (text != null) {
                while (k >= low && text.charAt(k) != u) k--;
            } else {
                while (k >= low && bytes[k] != u) k--;
            }
            if (k >= low) {
                free.add(i - k);
                return k;
            }
            free.add(i - low);
            i = low;
        }
        throw new IllegalStateException("no lead unit before the match's end");
    }

    /**
     * The first position at or after {@code from} that holds the unit {@code u}, below 128; -1 when there is none. It
     * notes what it has read and counts it as free work, a chunk at a time.
     */
    int seek(int u, int from) {
        for (int i = from; i < end; ) {
            int stop = (int) Math.min(end, i + Work.CHUNK);
            int k = -1;
            if (text != null) {
                k = text.indexOf(u, i, stop);
            } else {
                for (int j = i; j < stop; j++) {
                    if (bytes[j] == u) {
                        k = j;
                        break;
                    }
                }
            }
            int to = k < 0 ? stop : k;
            reached(to);
            free.add(to - i);
            if (k >= 0) return k;
            i = stop;
        }
        return -1;
    }

    /** Whether the VM's count has passed its allowance. */
    boolean over() {
        return used > (grows ? allow + 16L * (reach - from) : allow);
    }

    /**
     * The units the VM may count before it looks at its allowance again: up to the unit that passes the allowance as it
     * stands, and {@code most} at the most, so the VM stops at the first unit past it.
     */
    int look(int most) {
        long left = (grows ? allow + 16L * (reach - from) : allow) - used;
        if (left >= most) return most;
        return (int) Math.max(1, left + 1);
    }

    void subject(byte[] utf8, int off, int len, boolean isAscii) {
        if (off < 0 || len < 0 || off + len > utf8.length) throw new IndexOutOfBoundsException("subject range");
        bytes = utf8;
        text = null;
        base = off;
        end = off + len;
        ascii = isAscii;
        steps = 0;
    }

    void subject(String s) {
        bytes = null;
        text = s;
        base = 0;
        end = s.length();
        ascii = false;
        steps = 0;
    }

    /** The unit at {@code i}: a byte or a char. */
    int unit(int i) { return text != null ? text.charAt(i) : bytes[i] & 0xFF; }

    /** The code point at {@code i < end}; its units in {@link #n}. A malformed sequence is one U+FFFD per unit. */
    int cp(int i) {
        if (text != null) {
            char c = text.charAt(i);
            if (Character.isSurrogate(c)) {
                if (Character.isHighSurrogate(c) && i + 1 < end) {
                    char d = text.charAt(i + 1);
                    if (Character.isLowSurrogate(d)) {
                        n = 2;
                        return Character.toCodePoint(c, d);
                    }
                }
                n = 1;
                return 0xFFFD;
            }
            n = 1;
            return c;
        }
        int b = bytes[i];
        n = 1;
        if (b >= 0) return b;
        if (ascii) return b & 0x7F;
        return utf8(i, b & 0xFF);
    }

    private int utf8(int i, int b) {
        byte[] u = bytes;
        if (b >= 0xC2 && b < 0xE0) {
            if (i + 1 < end && (u[i + 1] & 0xC0) == 0x80) {
                n = 2;
                return (b & 0x1F) << 6 | u[i + 1] & 0x3F;
            }
        } else if (b >= 0xE0 && b < 0xF0) {
            if (i + 2 < end && (u[i + 1] & 0xC0) == 0x80 && (u[i + 2] & 0xC0) == 0x80) {
                int c = (b & 0x0F) << 12 | (u[i + 1] & 0x3F) << 6 | u[i + 2] & 0x3F;
                if (c >= 0x800 && (c < 0xD800 || c > 0xDFFF)) {
                    n = 3;
                    return c;
                }
            }
        } else if (b >= 0xF0 && b < 0xF5) {
            if (i + 3 < end && (u[i + 1] & 0xC0) == 0x80 && (u[i + 2] & 0xC0) == 0x80 && (u[i + 3] & 0xC0) == 0x80) {
                int c = (b & 0x07) << 18 | (u[i + 1] & 0x3F) << 12 | (u[i + 2] & 0x3F) << 6 | u[i + 3] & 0x3F;
                if (c >= 0x10000 && c <= 0x10FFFF) {
                    n = 4;
                    return c;
                }
            }
        }
        n = 1;
        return 0xFFFD;
    }

    /** The code point that ends at {@code i > base}; its units in {@link #n}. Never reads below {@code base}. */
    int cpBefore(int i) {
        if (text != null) {
            char c = text.charAt(i - 1);
            if (Character.isLowSurrogate(c) && i - 2 >= base && Character.isHighSurrogate(text.charAt(i - 2))) {
                n = 2;
                return Character.toCodePoint(text.charAt(i - 2), c);
            }
            n = 1;
            return Character.isSurrogate(c) ? 0xFFFD : c;
        }
        int b = bytes[i - 1];
        if (b >= 0 || ascii) {
            n = 1;
            return b & 0x7F;
        }
        int j = i - 1;
        int k = 0;
        while (k < 3 && j > base && (bytes[j] & 0xC0) == 0x80) {
            j--;
            k++;
        }
        int c = cp(j);
        if (j + n == i) return c;
        n = 1;
        return 0xFFFD;
    }

    /**
     * Scratch array {@code which} with at least {@code need} ints, for the call in progress: the kept one, grown while
     * the kept arrays stay within 64 KiB, else one allocated for this call alone. It charges nothing, so what a call is
     * charged never depends on what earlier calls left kept. A grown array's contents are not copied.
     */
    int[] scratch(int which, int need) {
        int[] current = kept[which];
        if (need <= current.length) return current;
        long size = Math.max(need, 2L * current.length);
        if (keptInts - current.length + size > KEPT_INTS) size = need;
        if (keptInts - current.length + size <= KEPT_INTS) {
            keptInts += (int) size - current.length;
            if (which == MARKS) gen = 0;
            return kept[which] = new int[(int) size];
        }
        return new int[need];
    }

    /** Starts a new generation of marks in {@code marks}, clearing it when the counter wraps. */
    int nextGen(int[] marks) {
        if (gen == Integer.MAX_VALUE) {
            java.util.Arrays.fill(marks, 0);
            gen = 0;
        }
        return ++gen;
    }
}
