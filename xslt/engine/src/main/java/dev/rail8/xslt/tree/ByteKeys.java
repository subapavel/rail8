package dev.rail8.xslt.tree;

import java.util.Arrays;

/**
 * A table of distinct byte strings, numbered 0, 1, 2 ... in the order they are added: open addressing with linear probing
 * at a load of at most one half, under the fast keyed hash. It counts its probes: when they pass {@code 8 × operations +
 * 1 024} it is rebuilt once under SipHash-2-4 with the same key, and a SipHash table that passes the same sum fails
 * through its {@link Budget}. Every array it grows is charged to its budget first. One thread.
 */
public final class ByteKeys {

    private final long k0;
    private final long k1;
    private final int maxEntries;
    private Budget budget;

    private byte[] store;
    private int used;
    private int[] off;
    private int[] len;
    private int[] hash;
    private int[] slotOf;
    private int[] table;
    private int mask;
    private int count;
    private boolean sip;
    private boolean readOnly;
    private long ops;
    private long probes;
    private long cleared;

    /** An empty table for about {@code entries} keys of {@code bytes} bytes in all, of at most {@code maxEntries} keys. */
    public ByteKeys(long k0, long k1, int entries, int bytes, int maxEntries, Budget budget) {
        this.k0 = k0;
        this.k1 = k1;
        this.maxEntries = maxEntries;
        this.budget = budget;
        int cap = Math.max(8, entries);
        store = new byte[Math.max(16, bytes)];
        off = new int[cap];
        len = new int[cap];
        hash = new int[cap];
        slotOf = new int[cap];
        int slots = Integer.highestOneBit(Math.max(16, cap * 2 - 1)) << 1;
        table = new int[slots];
        mask = slots - 1;
    }

    /** The bytes this table holds now, as allocated. */
    public long bytes() {
        return store.length + 16L * off.length + 4L * table.length + 64;
    }

    public void budget(Budget b) { budget = b; }

    public int count() { return count; }

    public byte[] store() { return store; }

    /** The bytes of {@link #store} in use: those after are left from earlier documents and never read. */
    public int used() { return used; }

    public int off(int i) { return off[i]; }

    public int len(int i) { return len[i]; }

    /** Whether entry {@code i} holds the same bytes as {@code len} bytes of {@code b} from {@code o}. */
    public boolean same(int i, byte[] b, int o, int l) {
        return len[i] == l && Hashing.same(store, off[i], used, b, o, o + l, l);
    }

    private int h(byte[] b, int o, int l) {
        long hh = sip ? Hashing.sip(b, o, l, k0, k1) : Hashing.fast(b, o, l, k0, k1);
        return (int) (hh ^ (hh >>> 32));
    }

    /** The entry of these bytes, or −1. */
    public int find(byte[] b, int o, int l) {
        int hi = h(b, o, l);
        int s = hi & mask;
        int n = 1;
        int[] t = table;
        for (int e; (e = t[s]) != 0; s = (s + 1) & mask, n++) {
            int i = e - 1;
            if (hash[i] == hi && len[i] == l && Hashing.same(store, off[i], used, b, o, o + l, l)) {
                count(n);
                return i;
            }
        }
        count(n);
        return -1;
    }

    /** The entry of these bytes, added when absent. */
    public int intern(byte[] b, int o, int l) {
        int hi = h(b, o, l);
        int s = hi & mask;
        int n = 1;
        int[] t = table;
        for (int e; (e = t[s]) != 0; s = (s + 1) & mask, n++) {
            int i = e - 1;
            if (hash[i] == hi && len[i] == l && Hashing.same(store, off[i], used, b, o, o + l, l)) {
                count(n);
                return i;
            }
        }
        return add(b, o, l, hi, s, n);
    }

    /** Adds bytes known to be absent; their entry. */
    public int add(byte[] b, int o, int l) {
        int hi = h(b, o, l);
        int s = hi & mask;
        int n = 1;
        while (table[s] != 0) {
            s = (s + 1) & mask;
            n++;
        }
        return add(b, o, l, hi, s, n);
    }

    private int add(byte[] b, int o, int l, int hi, int s, int n) {
        if (count >= maxEntries) throw budget.full();
        if (count == off.length) growEntries();
        if (used + l > store.length || used + l < 0) growStore(l);
        System.arraycopy(b, o, store, used, l);
        int i = count++;
        off[i] = used;
        len[i] = l;
        hash[i] = hi;
        used += l;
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

    private void growEntries() {
        int cap = off.length + (off.length >> 1) + 8;
        if (cap > maxEntries) cap = Math.max(maxEntries, count + 1);
        budget.charge(16L * (cap - off.length));
        off = Arrays.copyOf(off, cap);
        len = Arrays.copyOf(len, cap);
        hash = Arrays.copyOf(hash, cap);
        slotOf = Arrays.copyOf(slotOf, cap);
    }

    private void growStore(int l) {
        long want = Math.max((long) used + l, store.length + (store.length >> 1) + 16L);
        if (want > Integer.MAX_VALUE - 64) throw budget.full();
        budget.charge(want - store.length);
        store = Arrays.copyOf(store, (int) want);
    }

    private void rehash(boolean toSip, int slots) {
        if (slots > table.length) budget.charge(4L * (slots - table.length));
        int[] t = new int[slots];
        int m = slots - 1;
        if (toSip != sip) {
            sip = toSip;
            for (int i = 0; i < count; i++) hash[i] = h(store, off[i], len[i]);
        }
        for (int i = 0; i < count; i++) {
            int s = hash[i] & m;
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
        used = 0;
        ops = 0;
        probes = 0;
        sip = false;
    }

    /** The slots {@link #reset()} has cleared so far. */
    public long cleared() { return cleared; }

    /** Probes and operations counted since the last rebuild, and whether the table runs under SipHash. */
    public long probes() { return probes; }

    public long ops() { return ops; }

    public boolean sip() { return sip; }

    /** A copy of the entries alone, at their exact size, for a finished tree: it is only read, through {@link #find}. */
    public ByteKeys frozen(Budget owner) {
        ByteKeys c = new ByteKeys(k0, k1, 0, 0, maxEntries, owner);
        c.store = Arrays.copyOf(store, used);
        c.used = used;
        c.off = Arrays.copyOf(off, count);
        c.len = Arrays.copyOf(len, count);
        c.hash = Arrays.copyOf(hash, count);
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
                int s = hash[i] & m;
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

    /** The bytes a {@link #frozen} copy of this table holds. */
    public long frozenBytes() {
        return used + 16L * count + 4L * frozenSlots() + 64;
    }
}
