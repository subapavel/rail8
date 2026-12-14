package dev.rail8.xslt.xml;

import java.util.ArrayDeque;

/**
 * The scratch sets that tree parses borrow: each a scanner with its window and tables and a writer with its arrays. The pool
 * holds at most {@code maxSets} sets and {@code maxBytes} bytes in all, lent out or not, and keeps a set only while it holds
 * at most {@code keepBytes}. Thread-safe.
 */
public final class ScratchPool {

    /** One set: a scanner and a writer, and the bytes the pool counts for them. */
    static final class Set {
        XmlScanner scanner = new XmlScanner();
        final TreeWriter writer;
        /** The bytes the pool counts for this set. */
        long bytes;
        /** The scanner's bytes when the set was lent. */
        long scannerAtTake;
        final boolean temporary;
        /** For a temporary set: the bytes charged to the parse's meter for it. */
        long charge;

        Set(boolean temporary, TreeWriter writer) {
            this.temporary = temporary;
            this.writer = writer;
        }

        long size() { return scanner.bytes() + writer.capacityBytes(); }
    }

    private final int maxSets;
    private final long maxBytes;
    private final long keepBytes;
    private final ArrayDeque<Set> free = new ArrayDeque<>();
    private int sets;
    private long total;

    /** A pool of at most {@code maxSets} sets and {@code maxBytes} bytes that keeps sets of at most {@code keepBytes}. */
    ScratchPool(int maxSets, long maxBytes, long keepBytes) {
        this.maxSets = maxSets;
        this.maxBytes = maxBytes;
        this.keepBytes = keepBytes;
    }

    /** The engine's pool: {@code min(4 × processors, 64)} sets, 64 MiB, sets of at most 4 MiB. */
    static ScratchPool standard() {
        return new ScratchPool(Math.min(4 * Runtime.getRuntime().availableProcessors(), 64), 64L << 20, 4L << 20);
    }

    /** A free set, a new one while the pool has room, or null when it has none. */
    synchronized Set take() {
        Set s = free.poll();
        if (s == null) {
            if (sets >= maxSets || total + SET_BYTES > maxBytes) return null;
            s = new Set(false, TreeWriter.pooled());
            s.bytes = s.size();
            sets++;
            total += s.bytes;
        }
        s.scannerAtTake = s.scanner.bytes();
        s.writer.mark();
        return s;
    }

    /** The bytes a new set holds, a bound the pool counts before it makes one. */
    static final long SET_BYTES = XmlScanner.BASE_BYTES + (64 << 10) + TreeWriter.POOLED_BYTES;

    /** Whether the pool will own {@code s} as it now is: within the bound of one set and the pool's total. */
    synchronized boolean keep(Set s) {
        long now = s.size();
        if (now > keepBytes || total - s.bytes + now > maxBytes) return false;
        total += now - s.bytes;
        s.bytes = now;
        return true;
    }

    /**
     * Takes back {@code s}, reset. A set the pool did not agree to {@link #keep} goes back with the writer's arrays it was
     * lent with, and with a new scanner if its scanner grew.
     */
    void give(Set s, boolean kept) {
        if (!kept) {
            s.writer.restore();
            if (s.scanner.bytes() > s.scannerAtTake) s.scanner = new XmlScanner();
        }
        s.writer.reset();
        s.scanner.release();
        synchronized (this) {
            long now = s.size();
            total += now - s.bytes;
            s.bytes = now;
            free.push(s);
        }
    }

    /** Forgets {@code s}: after an exception that is not the parse's own, a set is not reused. */
    synchronized void drop(Set s) {
        sets--;
        total -= s.bytes;
    }

    /** Sets made, and the bytes counted for them. */
    synchronized int sets() { return sets; }

    synchronized long total() { return total; }

    synchronized int free() { return free.size(); }
}
