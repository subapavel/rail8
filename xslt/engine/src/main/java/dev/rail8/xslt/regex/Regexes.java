package dev.rail8.xslt.regex;

import java.util.ArrayDeque;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The regexes of one compiled program (its literal patterns) or of one {@code Program} object (the patterns its runs
 * compute). Thread-safe. Literal patterns are compiled and prepared, automata included, when the
 * program is built; computed patterns are served from a bounded cache keyed by dialect, flags and pattern text.
 */
public final class Regexes {

    /** The bytes counted for one cache entry besides its pattern. */
    private static final long ENTRY_BYTES = 96;

    /** The key of a computed pattern; comparable, so a bucket of colliding keys is kept as a tree. */
    record Key(Dialect dialect, String flags, String pattern) implements Comparable<Key> {
        @Override
        public int compareTo(Key o) {
            int c = dialect.compareTo(o.dialect);
            if (c == 0) c = flags.compareTo(o.flags);
            return c != 0 ? c : pattern.compareTo(o.pattern);
        }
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
    final ConcurrentHashMap<Key, Regex> cache = new ConcurrentHashMap<>();
    /** The cached patterns, oldest first; guarded by this. */
    final ArrayDeque<Regex> order = new ArrayDeque<>();
    /** The bytes of the cached patterns; guarded by this. */
    private long cachedBytes;
    /** The bytes of the literal patterns; guarded by this. */
    private long literalBytes;

    public Regexes(RegexLimits limits) {
        this.limits = limits;
        this.room = new Room(limits.literalDfaBytes());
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
                literalBytes += r.bytes();
            }
            return r;
        } finally {
            ctx.work.settle();
        }
    }

    /**
     * A pattern computed at a run. Served from the cache, compiled on a miss; charged {@link Regex#compileFuel()} either
     * way: on a hit in one call of the meter, on a miss the compile as it runs and the share of a linear pattern when it
     * returns. A pattern that does not compile is charged the work up to its error, on every call.
     */
    public Regex computed(String pattern, String flags, Dialect dialect, Meter meter) throws RegexError {
        Key key = new Key(dialect, flags, pattern);
        Regex hit = cache.get(key);
        if (hit != null) {
            meter.charge(hit.compileFuel());
            return hit;
        }
        Ctx ctx = new Ctx(meter, limits);
        Regex r;
        try {
            r = Regex.compile(pattern, flags, dialect, this, false, ctx);
        } finally {
            ctx.work.settle();
        }
        if (r.kind != Regex.NONLINEAR) meter.charge(Regex.SHARE);
        headroom();
        synchronized (this) {
            Regex prev = cache.putIfAbsent(key, r);
            if (prev != null) return prev;
            r.key = key;
            r.counted = entryBytes(r);
            cachedBytes += r.counted;
            order.addLast(r);
            evict();
        }
        return r;
    }

    /** The frames {@link #headroom()} descends. */
    private static final int HEADROOM = 256;

    /**
     * Throws {@link StackOverflowError} here, before shared state is written, when the stack lacks room for the calls
     * that write it: the cache's bookkeeping, and a pattern's publication of what it built. So a run that meets the end
     * of its stack leaves the cache and its patterns as they were.
     */
    static void headroom() {
        if (descend(HEADROOM) != HEADROOM) throw new IllegalStateException();
    }

    private static int descend(int n) { return n == 0 ? 0 : 1 + descend(n - 1); }

    /**
     * Everything this object retains, for the bound of whoever holds it. Grows while a program runs, up to its bounds.
     */
    public synchronized long bytes() {
        return 128 + literalBytes + cachedBytes;
    }

    /** The patterns in the cache, for the tests. */
    synchronized int cached() { return order.size(); }

    /**
     * Counts what a pattern built after its compile, its automata, its expanded program or its required literal, once: always for a literal
     * pattern, and for a computed one unless the cache has dropped it.
     */
    synchronized void grew(Regex r, long bytes) {
        if (r.literal) {
            literalBytes += bytes;
            return;
        }
        if (r.key == null || r.dropped) return;
        r.counted += bytes;
        cachedBytes += bytes;
        evict();
    }

    private static long entryBytes(Regex r) {
        Key k = r.key;
        return ENTRY_BYTES + 2L * (k.pattern().length() + k.flags().length()) + r.bytes();
    }

    /** Drops the oldest entries until both bounds of the cache hold. */
    private void evict() {
        while (!order.isEmpty() && (order.size() > limits.cacheEntries() || cachedBytes > limits.cacheBytes())) {
            Regex old = order.removeFirst();
            cache.remove(old.key, old);
            old.dropped = true;
            cachedBytes -= old.counted;
        }
    }
}
