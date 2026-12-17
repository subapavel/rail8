package dev.rail8.xslt.regex;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.function.IntConsumer;

/**
 * The regexes of one compiled program (its literal patterns) or of one {@code Program} object (the patterns its runs
 * compute). Thread-safe. Literal patterns are compiled and prepared, automata included, when the program is built;
 * computed patterns are served from a bounded cache keyed by dialect, flags and pattern text.
 *
 * <p>The cache's content is one list of patterns in their order of arrival, linked through {@link Regex#newer} from
 * {@link #oldest}; it changes by single stores. Everything else is derived from it: the index of chains that lookups
 * walk with no lock, {@link #newest}, every pattern's count of bytes and their total. A write sets {@link #mark} while
 * it changes them, so a write that is cut short at any point leaves the list whole and the mark set, and the next writer
 * rebuilds what is derived before it writes. A lookup takes no lock and writes nothing; it walks 16 patterns at most.
 * Keys are hashed in full by NH, the universal hash of UMAC, under a random key of the process, so the text of patterns
 * cannot choose the chain it lands in; a chain holds 16 patterns at most.
 */
public final class Regexes {

    /** The bytes counted for one cache entry besides its pattern. */
    private static final long ENTRY_BYTES = 96;
    /** The patterns a chain holds, and a lookup walks, at most. */
    static final int CHAIN = 16;
    /** The longest flags and pattern, in units, whose key is hashed; a longer key is compiled on every call. */
    static final int MAX_FLAGS = 64;
    static final int MAX_PATTERN = 65_536;
    /** The 32-bit words of the process key: one for each word of the longest message. */
    static final int KEY_WORDS = 2 + MAX_FLAGS / 2 + MAX_PATTERN / 2;

    /** The process key: drawn once, as the class is initialized. */
    private static final int[] KEY;
    /** The odd multiplier that takes a hash to its slot. */
    private static final long MULT;

    static {
        SecureRandom random = new SecureRandom();
        int[] k = new int[KEY_WORDS];
        for (int i = 0; i < k.length; i++) k[i] = random.nextInt();
        KEY = k;
        MULT = random.nextLong() | 1;
    }

    /** The bytes of tables the literal patterns may still take. */
    static final class Room {
        private long left;

        Room(long bytes) { left = bytes; }

        /** Takes {@code bytes} if they fit. */
        synchronized boolean take(long bytes) {
            if (bytes > left) return false;
            left -= bytes;
            return true;
        }
    }

    private final RegexLimits limits;
    private final Room room;
    private final int[] key;
    private final long mult;
    /** Applied to every hash: all ones but in the tests. */
    private final long mask;
    /** Called at each numbered point of a write, for the tests; null otherwise. */
    private final IntConsumer hook;
    /** The most slots the index takes: the smallest power of two not below the bound of entries. */
    private final int maxSlots;

    /** The heads of the chains, newest first; absent until the first insert. Read by lookups with no lock. */
    private volatile Regex[] index;
    // the rest is guarded by this object's monitor
    /** The head of the list, which runs through {@link Regex#newer} to the newest pattern; null when it is empty. */
    private Regex oldest;
    private Regex newest;
    /** The next arrival number; never lowered. */
    private long arrivals;
    /** The bytes the cached patterns are counted for. */
    private long total;
    /** Set while a write is under way. */
    private boolean mark;
    /** The bytes of the literal patterns. */
    private long literalBytes;

    public Regexes(RegexLimits limits) { this(limits, KEY, MULT, -1L, null); }

    /** A cache under the process key {@code key} and multiplier {@code mult}, its hashes masked, for the tests. */
    Regexes(RegexLimits limits, int[] key, long mult, long mask, IntConsumer hook) {
        this.limits = limits;
        this.room = new Room(limits.literalDfaBytes());
        this.key = key;
        this.mult = mult;
        this.mask = mask;
        this.hook = hook;
        int slots = 8;
        while (slots < limits.cacheEntries() && slots < 1 << 30) slots <<= 1;
        this.maxSlots = slots;
    }

    /** The bounds its patterns are compiled and, by a run made with them, matched under. */
    public RegexLimits limits() { return limits; }

    /**
     * A pattern written in the stylesheet or the schema. Compiled and prepared now, its automata included; the caller
     * keeps it for the program's life.
     */
    public Regex literal(String pattern, String flags, Dialect dialect, Meter meter) throws RegexError {
        Ctx ctx = new Ctx(meter, limits);
        try {
            Regex r = Regex.compile(pattern, flags, dialect, this, true, ctx);
            r.prepareLiteral(ctx.work, room);
            synchronized (this) {
                literalBytes += r.heldBytes();
            }
            return r;
        } finally {
            ctx.work.settle();
        }
    }

    /**
     * A pattern computed at a run. Served from the cache, compiled on a miss; charged {@link Regex#compileFuel()} either
     * way: on a hit in one call of the meter, on a miss the compile as it runs and the share of a linear pattern when it
     * returns. A pattern that does not compile is charged the work up to its error, on every call. A key whose flags or
     * pattern are too long to hash is compiled on every call.
     */
    public Regex computed(String pattern, String flags, Dialect dialect, Meter meter) throws RegexError {
        boolean keyed = flags.length() <= MAX_FLAGS && pattern.length() <= MAX_PATTERN;
        long h = keyed ? hash(dialect, flags, pattern) : 0;
        if (keyed) {
            Regex[] ix = index;
            if (ix != null) {
                Regex hit = walk(ix[slot(h, ix.length)], h, dialect, flags, pattern);
                if (hit != null) {
                    meter.charge(hit.compileFuel());
                    return hit;
                }
            }
        }
        Ctx ctx = new Ctx(meter, limits);
        Regex r;
        try {
            r = Regex.compile(pattern, flags, dialect, h, this, false, ctx);
        } finally {
            ctx.work.settle();
        }
        if (r.kind != Regex.NONLINEAR) meter.charge(Regex.SHARE);
        return keyed ? insert(r) : r;
    }

    /**
     * The pattern of the key among the 16 that a walk from {@code r} passes at most, or null. It reads only what lookups
     * may read with no lock.
     */
    static Regex walk(Regex r, long h, Dialect dialect, String flags, String pattern) {
        for (int n = 0; r != null && n < CHAIN; n++, r = r.next) {
            if (r.hash == h && r.dialect == dialect && r.flags.equals(flags) && r.pattern.equals(pattern)) return r;
        }
        return null;
    }

    /**
     * The keyed hash of a key: NH over the words of its message under the process key, then a fixed mixing step. The
     * message is the flags' length plus the dialect's ordinal times 2^16, the pattern's length, the flags' units two to
     * a word and the pattern's units two to a word, the first of two in the low half; each is padded with a zero unit
     * to a whole word, and the whole with a zero word to an even number of words.
     */
    long hash(Dialect dialect, String flags, String pattern) {
        int[] k = key;
        int fl = flags.length();
        int pl = pattern.length();
        long sum = nh(fl + (dialect.ordinal() << 16), pl, k[0], k[1]);
        int at = 2;
        int fw = (fl + 1) >> 1;
        int words = fw + ((pl + 1) >> 1);
        if (fw == 0) {
            // the pattern's words alone, four units a pair
            int i = 0;
            for (; i + 4 <= pl; i += 4, at += 2) {
                int a = pattern.charAt(i) | pattern.charAt(i + 1) << 16;
                int b = pattern.charAt(i + 2) | pattern.charAt(i + 3) << 16;
                sum += nh(a, b, k[at], k[at + 1]);
            }
            if (i < pl) {
                int a = pattern.charAt(i) | (i + 1 < pl ? pattern.charAt(i + 1) << 16 : 0);
                int b = i + 2 < pl ? pattern.charAt(i + 2) | (i + 3 < pl ? pattern.charAt(i + 3) << 16 : 0) : 0;
                sum += nh(a, b, k[at], k[at + 1]);
            }
        } else {
            for (int w = 0; w < words; w += 2, at += 2) {
                sum += nh(word(flags, fl, pattern, pl, fw, w), w + 1 < words ? word(flags, fl, pattern, pl, fw, w + 1) : 0,
                        k[at], k[at + 1]);
            }
        }
        long h = sum;
        h ^= h >>> 33;
        h *= 0xff51afd7ed558ccdL;
        h ^= h >>> 33;
        h *= 0xc4ceb9fe1a85ec53L;
        h ^= h >>> 33;
        return h & mask;
    }

    private static long nh(int a, int b, int ka, int kb) {
        return ((a + ka) & 0xFFFF_FFFFL) * ((b + kb) & 0xFFFF_FFFFL);
    }

    /** The word {@code w} of the flags' and the pattern's units, the flags' {@code fw} words first. */
    private static int word(String flags, int fl, String pattern, int pl, int fw, int w) {
        String s = w < fw ? flags : pattern;
        int len = w < fw ? fl : pl;
        int i = 2 * (w < fw ? w : w - fw);
        return s.charAt(i) | (i + 1 < len ? s.charAt(i + 1) << 16 : 0);
    }

    /** The slot of hash {@code h} in an index of {@code slots} slots, a power of two: the top bits of h × the multiplier. */
    int slot(long h, int slots) {
        return (int) ((h * mult) >>> (64 - Integer.numberOfTrailingZeros(slots)));
    }

    /** Calls the tests' hook at the numbered point of a write or a build. */
    void at(int point) {
        if (hook != null) hook.accept(point);
    }

    /** The cached patterns, from the arrival numbers of the list's two ends. */
    private long count() { return oldest == null ? 0 : newest.arrival - oldest.arrival + 1; }

    /** Whether {@code r} is on the list. */
    private boolean cached(Regex r) {
        return r.arrival >= 0 && oldest != null && r.arrival >= oldest.arrival;
    }

    /** The bytes the cache counts for {@code r}: its entry, its key, its compile and the parts it has published. */
    private static long counted(Regex r) {
        return ENTRY_BYTES + 2L * (r.pattern.length() + r.flags.length()) + r.heldBytes();
    }

    /** Caches {@code r} unless its key is cached already or its chain is full; the pattern to serve. */
    synchronized Regex insert(Regex r) {
        if (mark) repair();
        Regex[] ix = index;
        if (ix != null) {
            int n = 0;
            for (Regex c = ix[slot(r.hash, ix.length)]; c != null && n < CHAIN; c = c.next, n++) {
                if (c.hash == r.hash && c.dialect == r.dialect && c.flags.equals(r.flags) && c.pattern.equals(r.pattern)) {
                    return c;
                }
            }
            if (n == CHAIN) return r;
        }
        if (ix == null) {
            ix = new Regex[8];
            index = ix;
        } else if (ix.length <= count() && ix.length < maxSlots) {
            Regex[] larger = new Regex[ix.length * 2];
            mark = true;
            at(1);
            for (Regex p = oldest; p != null; p = p.newer) {
                int s = slot(p.hash, larger.length);
                p.next = larger[s];
                larger[s] = p;
                at(2);
            }
            index = larger;
            ix = larger;
            at(3);
        }
        mark = true;
        at(4);
        int s = slot(r.hash, ix.length);
        r.arrival = arrivals;
        r.counted = counted(r);
        r.next = ix[s];
        at(5);
        if (newest == null) oldest = r;
        else newest.newer = r;
        at(6);
        newest = r;
        arrivals = r.arrival + 1;
        total += r.counted;
        at(7);
        ix[s] = r;
        index = ix;
        at(8);
        dropWhileOver();
        mark = false;
        return r;
    }

    /**
     * Publishes {@code part}, which {@code r} built, as its part {@code which}: the part already published when there
     * is one, else this one, stored and, when {@code r} is cached, counted with its {@code bytes} in the same write.
     */
    synchronized Object publish(Regex r, int which, Object part, long bytes) {
        if (mark) repair();
        Object had = r.part(which);
        if (had != null) return had;
        if (cached(r)) {
            mark = true;
            at(20);
            r.store(which, part);
            at(21);
            r.counted += bytes;
            total += bytes;
            at(22);
            dropWhileOver();
            mark = false;
        } else {
            r.store(which, part);
        }
        return part;
    }

    /** Drops the oldest patterns while a bound is passed; inside a write whose mark is set. */
    private void dropWhileOver() {
        while (oldest != null && (count() > limits.cacheEntries() || total > limits.cacheBytes())) {
            Regex old = oldest;
            Regex[] ix = index;
            int s = slot(old.hash, ix.length);
            Regex c = ix[s];
            if (c == old) {
                ix[s] = old.next;
                index = ix;
            } else {
                for (; c != null; c = c.next) {
                    if (c.next == old) {
                        c.next = old.next;
                        break;
                    }
                }
            }
            at(30);
            oldest = old.newer;
            at(31);
            old.newer = null;
            total -= old.counted;
            if (oldest == null) newest = null;
            at(32);
        }
    }

    /**
     * Rebuilds what is derived from the list after a write that did not finish: the counts, {@link #newest}, the total
     * and the arrival number, then the index, in a loop that calls nothing; then drops while a bound is passed.
     */
    private void repair() {
        long sum = 0;
        Regex last = null;
        for (Regex p = oldest; p != null; p = p.newer) {
            p.counted = counted(p);
            sum += p.counted;
            last = p;
        }
        newest = last;
        total = sum;
        if (last != null && arrivals <= last.arrival) arrivals = last.arrival + 1;
        at(40);
        Regex[] ix = index;
        if (ix != null) {
            long m = mult;
            int shift = 64 - Integer.numberOfTrailingZeros(ix.length);
            for (int i = 0; i < ix.length; i++) ix[i] = null;
            for (Regex p = oldest; p != null; p = p.newer) {
                int s = (int) ((p.hash * m) >>> shift);
                p.next = ix[s];
                ix[s] = p;
            }
            index = ix;
        }
        at(41);
        dropWhileOver();
        mark = false;
    }

    /**
     * Everything this object retains, for the bound of whoever holds it. Grows while a program runs, up to its bounds.
     */
    public synchronized long bytes() {
        if (mark) repair();
        return 128 + literalBytes + total;
    }

    /** The patterns in the cache, for the tests. */
    synchronized int cached() {
        if (mark) repair();
        return (int) count();
    }

    /** Whether {@code r} is in the cache, for the tests. */
    synchronized boolean holds(Regex r) {
        if (mark) repair();
        return cached(r);
    }

    /** The head of the chain of hash {@code h} as a lookup reads it, for the tests; null when there is no index. */
    Regex head(long h) {
        Regex[] ix = index;
        return ix == null ? null : ix[slot(h, ix.length)];
    }

    /** The slots of the index, 0 when there is none, for the tests. */
    int slots() {
        Regex[] ix = index;
        return ix == null ? 0 : ix.length;
    }

    /** The pattern served for the key with no lock, as a lookup finds it, for the tests. */
    Regex lookup(String pattern, String flags, Dialect dialect) {
        long h = hash(dialect, flags, pattern);
        Regex[] ix = index;
        return ix == null ? null : walk(ix[slot(h, ix.length)], h, dialect, flags, pattern);
    }

    /** The cached patterns, oldest first, for the tests. */
    synchronized List<Regex> list() {
        if (mark) repair();
        List<Regex> out = new ArrayList<>();
        for (Regex p = oldest; p != null; p = p.newer) out.add(p);
        return out;
    }

    /**
     * Whether everything the index reaches is on the list, read as it stands, also while the mark is set, for the
     * tests. Null when it is, else what fails.
     */
    synchronized String offList() {
        Set<Regex> onList = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Regex p = oldest; p != null; p = p.newer) onList.add(p);
        Regex[] ix = index;
        if (ix == null) return null;
        for (Regex head : ix) {
            for (Regex p = head; p != null; p = p.next) {
                if (!onList.contains(p)) return "the index reaches " + p.pattern + ", which is off the list";
            }
        }
        return null;
    }

    /**
     * The audit, for the tests: the list ascends by arrival with no gap; the index reaches exactly its patterns, each
     * once, in its own chain, newest first; {@link #newest}, the arrival number, every count and the total fit the list;
     * both bounds hold; the mark is clear. Null when it passes, else what fails.
     */
    synchronized String audit() {
        if (mark) return "the mark is set";
        Set<Regex> onList = Collections.newSetFromMap(new IdentityHashMap<>());
        long sum = 0;
        Regex last = null;
        for (Regex p = oldest; p != null; p = p.newer) {
            if (last != null && p.arrival != last.arrival + 1) return "a gap in the list at " + p.arrival;
            if (p.counted != counted(p)) return "the count of " + p.pattern;
            sum += p.counted;
            onList.add(p);
            last = p;
        }
        if (newest != last) return "newest";
        if (last != null && arrivals <= last.arrival) return "arrivals";
        if (sum != total) return "total";
        if (count() > limits.cacheEntries() || total > limits.cacheBytes()) return "a bound";
        Regex[] ix = index;
        Set<Regex> reached = Collections.newSetFromMap(new IdentityHashMap<>());
        if (ix != null) {
            for (int i = 0; i < ix.length; i++) {
                long before = Long.MAX_VALUE;
                for (Regex p = ix[i]; p != null; p = p.next) {
                    if (!onList.contains(p)) return "the index reaches a pattern off the list";
                    if (slot(p.hash, ix.length) != i) return "a pattern in another chain";
                    if (p.arrival >= before) return "a chain not newest first";
                    if (!reached.add(p)) return "a pattern reached twice";
                    before = p.arrival;
                }
            }
        }
        if (reached.size() != onList.size()) return "the index misses a pattern of the list";
        return null;
    }
}
