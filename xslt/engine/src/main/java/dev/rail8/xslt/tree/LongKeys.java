package dev.rail8.xslt.tree;

import java.util.Arrays;

/**
 * A table of distinct {@code long} keys, numbered in the order they are added, with the probing, the keyed hashes, the
 * rebuild under SipHash and the charging of {@link ByteKeys}. One thread.
 */
public final class LongKeys {

    private final long k0;
    private final long k1;
    private final int maxEntries;
    private Budget budget;
    private long[] keys;
    private int[] slotOf;
    private int[] table;
    private int mask;
    private int count;
    private boolean sip;
    private boolean readOnly;
    private long ops;
    private long probes;
    private long cleared;

    public LongKeys(long k0, long k1, int entries, int maxEntries, Budget budget) {
        this.k0 = k0;
        this.k1 = k1;
        this.maxEntries = maxEntries;
        this.budget = budget;
        int cap = Math.max(8, entries);
        keys = new long[cap];
        slotOf = new int[cap];
        int slots = Integer.highestOneBit(Math.max(16, cap * 2 - 1)) << 1;
        table = new int[slots];
        mask = slots - 1;
    }

    public void budget(Budget b) { budget = b; }

    public long bytes() { return 12L * keys.length + 4L * table.length + 48; }

    public int count() { return count; }

    public long key(int i) { return keys[i]; }

    private long h(long k) { return sip ? Hashing.sip(k, k0, k1) : Hashing.fast(k, k0, k1); }

    /** The entry of {@code k}, or −1. */
    public int find(long k) {
        int s = Hashing.slot(h(k), mask);
        int n = 1;
        for (int e; (e = table[s]) != 0; s = (s + 1) & mask, n++) {
            if (keys[e - 1] == k) {
                count(n);
                return e - 1;
            }
        }
        count(n);
        return -1;
    }

    /** The entry of {@code k}, added when absent. */
    public int intern(long k) {
        int s = Hashing.slot(h(k), mask);
        int n = 1;
        for (int e; (e = table[s]) != 0; s = (s + 1) & mask, n++) {
            if (keys[e - 1] == k) {
                count(n);
                return e - 1;
            }
        }
        if (count >= maxEntries) throw budget.full();
        if (count == keys.length) {
            int cap = Math.min(maxEntries, keys.length + (keys.length >> 1) + 8);
            budget.charge(12L * (cap - keys.length));
            keys = Arrays.copyOf(keys, cap);
            slotOf = Arrays.copyOf(slotOf, cap);
        }
        int i = count++;
        keys[i] = k;
        if (count * 2 > mask + 1) {
            rehash(sip, (mask + 1) * 2);
        } else {
            table[s] = i + 1;
            slotOf[i] = s;
        }
        count(n);
        return i;
    }

    private void count(int n) {
        if (readOnly) return;
        ops++;
        probes += n;
        if (probes > 8 * ops + 1024) {
            if (sip) throw budget.full();
            rehash(true, mask + 1);
        }
    }

    private void rehash(boolean toSip, int slots) {
        if (slots > table.length) budget.charge(4L * (slots - table.length));
        sip = toSip;
        int[] t = new int[slots];
        int m = slots - 1;
        for (int i = 0; i < count; i++) {
            int s = Hashing.slot(h(keys[i]), m);
            while (t[s] != 0) s = (s + 1) & m;
            t[s] = i + 1;
            slotOf[i] = s;
        }
        table = t;
        mask = m;
        ops = 0;
        probes = 0;
    }

    /** Empties the table, clearing only the slots its entries use. */
    public void reset() {
        for (int i = 0; i < count; i++) table[slotOf[i]] = 0;
        cleared += count;
        count = 0;
        ops = 0;
        probes = 0;
        sip = false;
    }

    public long cleared() { return cleared; }

    public long probes() { return probes; }

    public long ops() { return ops; }

    public boolean sip() { return sip; }

    /** A copy at exact size, only read after. */
    public LongKeys frozen(Budget owner) {
        LongKeys c = new LongKeys(k0, k1, 0, maxEntries, owner);
        c.keys = Arrays.copyOf(keys, count);
        c.count = count;
        c.sip = sip;
        c.readOnly = true;
        int slots = frozenSlots();
        if (slots == table.length) {
            c.slotOf = Arrays.copyOf(slotOf, count);
            c.table = Arrays.copyOf(table, slots);
        } else {
            // a table grown by earlier documents: the copy is rebuilt at the size its entries need
            int m = slots - 1;
            c.table = new int[slots];
            c.slotOf = new int[count];
            for (int i = 0; i < count; i++) {
                int s = Hashing.slot(h(keys[i]), m);
                while (c.table[s] != 0) s = (s + 1) & m;
                c.table[s] = i + 1;
                c.slotOf[i] = s;
            }
        }
        c.mask = slots - 1;
        return c;
    }

    /** The slots of a {@link #frozen} copy: as many as this table has, or fewer when its entries need fewer. */
    private int frozenSlots() {
        return Math.min(table.length, Integer.highestOneBit(Math.max(16, count * 2 - 1)) << 1);
    }

    public long frozenBytes() { return 12L * count + 4L * frozenSlots() + 48; }
}
