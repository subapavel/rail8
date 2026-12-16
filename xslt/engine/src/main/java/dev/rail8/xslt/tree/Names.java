package dev.rail8.xslt.tree;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * The engine-wide table of the names compiled programs use: three append-only code spaces, namespaces, local names and
 * names (a namespace code with a local code), each numbered from 0 and below {@link #LOCAL_BASE}. Only {@link #intern}
 * adds, under one lock; it returns −1 when the table is full, and the compiler then compares that name by string. A parse
 * never adds: it takes a {@link Snapshot} and looks every name up against it, so an entry added later does not exist for
 * that parse. Lookups write nothing shared; probes are counted, and a table rebuilt under SipHash, in {@code intern} only.
 * Thread-safe.
 */
public final class Names {

    /** Namespace codes: no namespace, the {@code xml} namespace, the {@code xmlns} namespace. */
    public static final int NO_NAMESPACE = 0, XML = 1, XMLNS = 2;
    /** Name codes of {@code xml:space}, {@code xml:base}, {@code xml:id}, {@code xml:lang}. */
    public static final int XML_SPACE = 0, XML_BASE = 1, XML_ID = 2, XML_LANG = 3;
    /** The first code of a document's own names, in each code space. */
    public static final int LOCAL_BASE = 1 << 20;
    /** The most names the table holds, and the most bytes of namespaces and local names. */
    public static final int MAX_NAMES = 1 << 20;
    public static final long MAX_BYTES = 64L << 20;

    public static final String XML_URI = "http://www.w3.org/XML/1998/namespace";
    public static final String XMLNS_URI = "http://www.w3.org/2000/xmlns/";

    /** How many entries of each space existed when it was taken. */
    public record Snapshot(int names, int uris, int locals) { }

    /** One space of strings; its arrays are appended to in place until a new {@link State} replaces them. */
    private static final class Space {
        final byte[][] bytes;
        final String[] strings;
        final int[] hash;
        final int[] table;
        final int mask;
        final boolean sip;

        Space(int cap, int slots, boolean sip) {
            bytes = new byte[cap][];
            strings = new String[cap];
            hash = new int[cap];
            table = new int[slots];
            mask = slots - 1;
            this.sip = sip;
        }
    }

    private static final class State {
        final Space uris;
        final Space locals;
        final int[] nameUri;
        final int[] nameLocal;
        final int[] nameTable;
        final int nameMask;
        final boolean nameSip;

        State(Space uris, Space locals, int[] nameUri, int[] nameLocal, int[] nameTable, boolean nameSip) {
            this.uris = uris;
            this.locals = locals;
            this.nameUri = nameUri;
            this.nameLocal = nameLocal;
            this.nameTable = nameTable;
            this.nameMask = nameTable.length - 1;
            this.nameSip = nameSip;
        }
    }

    private final long k0;
    private final long k1;
    private final int maxNames;
    private final long maxBytes;
    private final Object lock = new Object();
    private volatile State state;
    private volatile int nNames;
    private volatile int nUris;
    private volatile int nLocals;
    private long bytes;
    private final long[] ops = new long[3];
    private final long[] probes = new long[3];

    /** A table with the engine's bounds, hashing under the key ({@code k0}, {@code k1}). */
    public Names(long k0, long k1) {
        this(k0, k1, MAX_NAMES, MAX_BYTES);
    }

    /** A table with lowered bounds, for tests. */
    public Names(long k0, long k1, int maxNames, long maxBytes) {
        this.k0 = k0;
        this.k1 = k1;
        this.maxNames = maxNames;
        this.maxBytes = maxBytes;
        state = new State(new Space(16, 32, false), new Space(16, 32, false), new int[16], new int[16], new int[32], false);
        synchronized (lock) {
            add(0, "");
            add(0, XML_URI);
            add(0, XMLNS_URI);
            for (String l : new String[] {"space", "base", "id", "lang"}) intern(XML_URI, l);
        }
    }

    /** The counts now: names first, then namespaces, then local names. */
    public Snapshot snapshot() {
        int n = nNames;
        int u = nUris;
        int l = nLocals;
        return new Snapshot(n, u, l);
    }

    /** The name's code, added when absent; −1 when the table is full. */
    public int intern(String uri, String local) {
        byte[] ub = uri.getBytes(StandardCharsets.UTF_8);
        byte[] lb = local.getBytes(StandardCharsets.UTF_8);
        synchronized (lock) {
            State st = state;
            int u = probe(st.uris, ub, 0, ub.length, nUris, 0);
            int l = probe(st.locals, lb, 0, lb.length, nLocals, 1);
            if (u == -2 || l == -2) return -1;
            if (u >= 0 && l >= 0) {
                int n = probeName(st, u, l, nNames);
                if (n == -2) return -1;
                if (n >= 0) return n;
            }
            long more = (u < 0 ? ub.length : 0) + (l < 0 ? lb.length : 0);
            if (nNames >= maxNames || u < 0 && nUris >= maxNames || l < 0 && nLocals >= maxNames || bytes + more > maxBytes) {
                return -1;
            }
            if (u < 0) u = add(0, uri);
            if (l < 0) l = add(1, local);
            return addName(u, l);
        }
    }

    /** Probes space {@code which} for the bytes under the lock, counting; the code, −1 when absent, −2 when under attack. */
    private int probe(Space s, byte[] b, int o, int len, int below, int which) {
        int hi = hash(s.sip, b, o, len);
        int n = 1;
        int found = -1;
        for (int slot = hi & s.mask, e; (e = s.table[slot]) != 0; slot = (slot + 1) & s.mask, n++) {
            int c = e - 1;
            if (c < below && s.hash[c] == hi && s.bytes[c].length == len && Hashing.same(s.bytes[c], 0, b, o, len)) {
                found = c;
                break;
            }
        }
        return counted(which, n) ? found : -2;
    }

    private int probeName(State st, int u, int l, int below) {
        long key = (long) u << 32 | l;
        int n = 1;
        int found = -1;
        for (int slot = nameSlot(st.nameSip, key) & st.nameMask, e; (e = st.nameTable[slot]) != 0;
                slot = (slot + 1) & st.nameMask, n++) {
            int c = e - 1;
            if (c < below && st.nameUri[c] == u && st.nameLocal[c] == l) {
                found = c;
                break;
            }
        }
        return counted(2, n) ? found : -2;
    }

    /** Counts {@code n} probes of an operation on space {@code which}; false when that space is beyond rebuilding. */
    private boolean counted(int which, int n) {
        ops[which]++;
        probes[which] += n;
        if (probes[which] <= 8 * ops[which] + 1024) return true;
        State st = state;
        boolean sip = which == 2 ? st.nameSip : which == 0 ? st.uris.sip : st.locals.sip;
        if (sip) return false;
        rebuild(which, true);
        return true;
    }

    private int hash(boolean sip, byte[] b, int o, int len) {
        long h = sip ? Hashing.sip(b, o, len, k0, k1) : Hashing.fast(b, o, len, k0, k1);
        return (int) (h ^ (h >>> 32));
    }

    private int nameSlot(boolean sip, long key) {
        long h = sip ? Hashing.sip(key, k0, k1) : Hashing.fast(key, k0, k1);
        return (int) (h ^ (h >>> 32));
    }

    /** Adds a string to space {@code which} (0 namespaces, 1 local names) under the lock; its code. */
    /*
     * add and addName make every call they make before their first write that a reader or a later add can see, so a
     * stack that runs out within them leaves the table as it was.
     */
    private int add(int which, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        int code = which == 0 ? nUris : nLocals;
        State st = state;
        Space sp = which == 0 ? st.uris : st.locals;
        if (code == sp.bytes.length || (code + 1) * 2 > sp.table.length) {
            rebuild(which, sp.sip);
            st = state;
            sp = which == 0 ? st.uris : st.locals;
        }
        int hi = hash(sp.sip, b, 0, b.length);
        sp.bytes[code] = b;
        sp.strings[code] = s;
        sp.hash[code] = hi;
        int slot = hi & sp.mask;
        while (sp.table[slot] != 0) slot = (slot + 1) & sp.mask;
        sp.table[slot] = code + 1;
        bytes += b.length;
        if (which == 0) nUris = code + 1; else nLocals = code + 1;
        return code;
    }

    private int addName(int u, int l) {
        int code = nNames;
        State st = state;
        if (code == st.nameUri.length || (code + 1) * 2 > st.nameTable.length) {
            rebuild(2, st.nameSip);
            st = state;
        }
        st.nameUri[code] = u;
        st.nameLocal[code] = l;
        int slot = nameSlot(st.nameSip, (long) u << 32 | l) & st.nameMask;
        while (st.nameTable[slot] != 0) slot = (slot + 1) & st.nameMask;
        st.nameTable[slot] = code + 1;
        nNames = code + 1;
        return code;
    }

    /** Publishes a new state whose space {@code which} has room for more and hashes under SipHash when {@code sip}. */
    private void rebuild(int which, boolean sip) {
        State st = state;
        ops[which] = 0;
        probes[which] = 0;
        if (which == 2) {
            int count = nNames;
            int cap = Math.max(16, count * 2);
            int[] nu = Arrays.copyOf(st.nameUri, cap);
            int[] nl = Arrays.copyOf(st.nameLocal, cap);
            int[] t = new int[Integer.highestOneBit(cap) * 4];
            int m = t.length - 1;
            for (int c = 0; c < count; c++) {
                int slot = nameSlot(sip, (long) nu[c] << 32 | nl[c]) & m;
                while (t[slot] != 0) slot = (slot + 1) & m;
                t[slot] = c + 1;
            }
            state = new State(st.uris, st.locals, nu, nl, t, sip);
            return;
        }
        Space old = which == 0 ? st.uris : st.locals;
        int count = which == 0 ? nUris : nLocals;
        int cap = Math.max(16, count * 2);
        Space s = new Space(cap, Integer.highestOneBit(cap) * 4, sip);
        for (int c = 0; c < count; c++) {
            s.bytes[c] = old.bytes[c];
            s.strings[c] = old.strings[c];
            s.hash[c] = hash(sip, old.bytes[c], 0, old.bytes[c].length);
            int slot = s.hash[c] & s.mask;
            while (s.table[slot] != 0) slot = (slot + 1) & s.mask;
            s.table[slot] = c + 1;
        }
        state = which == 0
                ? new State(s, st.locals, st.nameUri, st.nameLocal, st.nameTable, st.nameSip)
                : new State(st.uris, s, st.nameUri, st.nameLocal, st.nameTable, st.nameSip);
    }

    /** The name code of ({@code uriCode}, {@code localCode}) below {@code at.names()}, or −1. */
    public int find(int uriCode, int localCode, Snapshot at) {
        if (uriCode < 0 || localCode < 0 || uriCode >= at.uris() || localCode >= at.locals()) return -1;
        State st = state;
        long key = (long) uriCode << 32 | localCode;
        int below = at.names();
        for (int slot = nameSlot(st.nameSip, key) & st.nameMask, e; (e = st.nameTable[slot]) != 0;
                slot = (slot + 1) & st.nameMask) {
            int c = e - 1;
            if (c < below && st.nameUri[c] == uriCode && st.nameLocal[c] == localCode) return c;
        }
        return -1;
    }

    /** The namespace code of these UTF-8 bytes below {@code at.uris()}, or −1. */
    public int findUri(byte[] b, int off, int len, Snapshot at) {
        return find(state.uris, b, off, len, at.uris());
    }

    /** The local-name code of these UTF-8 bytes below {@code at.locals()}, or −1. */
    public int findLocal(byte[] b, int off, int len, Snapshot at) {
        return find(state.locals, b, off, len, at.locals());
    }

    private int find(Space s, byte[] b, int off, int len, int below) {
        int hi = hash(s.sip, b, off, len);
        for (int slot = hi & s.mask, e; (e = s.table[slot]) != 0; slot = (slot + 1) & s.mask) {
            int c = e - 1;
            if (c < below && s.hash[c] == hi && s.bytes[c].length == len && Hashing.same(s.bytes[c], 0, b, off, len)) return c;
        }
        return -1;
    }

    public int uriCode(int nameCode) { return state.nameUri[nameCode]; }

    public int localCode(int nameCode) { return state.nameLocal[nameCode]; }

    public String uri(int uriCode) { return state.uris.strings[uriCode]; }

    public String local(int localCode) { return state.locals.strings[localCode]; }

    /** The UTF-8 bytes of a namespace or a local name; not to be modified. */
    public byte[] uriBytes(int uriCode) { return state.uris.bytes[uriCode]; }

    public byte[] localBytes(int localCode) { return state.locals.bytes[localCode]; }

    /** Whether a space has been rebuilt under SipHash: 0 namespaces, 1 local names, 2 names. For tests. */
    public boolean sip(int which) {
        State st = state;
        return which == 2 ? st.nameSip : which == 0 ? st.uris.sip : st.locals.sip;
    }
}
