package dev.rail8.xslt.tree;

import java.nio.charset.StandardCharsets;

/**
 * One document's own names: the namespaces, local names and names its parse did not find in the engine-wide table's
 * snapshot, each with a document-local code from {@link Names#LOCAL_BASE} up, and its prefixes, each a slot from 1 up (slot
 * 0 is no prefix). A parse or a writer fills it; a finished tree holds a {@link #frozen} copy, which is only read.
 */
public final class DocNames {

    /** The most distinct names, namespaces or local names of one document, and the most prefixes. */
    public static final int MAX_NAMES = (1 << 24) - (1 << 20);
    public static final int MAX_PREFIXES = (1 << 20) - 1;

    private final Names names;
    private Names.Snapshot at;
    private final ByteKeys uris;
    private final ByteKeys locals;
    private final LongKeys pairs;
    private final ByteKeys prefixes;
    /**
     * The strings of the first {@link #CACHED} document-local names, made as they are first read; null until then. A
     * string is immutable, so threads that read a finished tree may fill and grow it at once: each keeps what it sees.
     */
    private String[] localStrings;

    /** How many document-local names keep their string once read. */
    private static final int CACHED = 4096;

    /** Empty names over {@code names} at {@code at}, sized for about {@code hint} distinct names. */
    public DocNames(Names names, Names.Snapshot at, long k0, long k1, int hint, Budget budget) {
        this(names, at, k0, k1, hint, MAX_NAMES, MAX_PREFIXES, budget);
    }

    /** The same with lowered bounds, for tests. */
    public DocNames(Names names, Names.Snapshot at, long k0, long k1, int hint, int maxNames, int maxPrefixes, Budget budget) {
        this.names = names;
        this.at = at;
        uris = new ByteKeys(k0, k1, Math.max(4, hint / 8), hint * 4, maxNames, budget);
        locals = new ByteKeys(k0, k1, hint, hint * 8, maxNames, budget);
        pairs = new LongKeys(k0, k1, hint, maxNames, budget);
        prefixes = new ByteKeys(k0, k1, Math.max(4, hint / 8), hint, maxPrefixes, budget);
    }

    private DocNames(Names names, Names.Snapshot at, ByteKeys uris, ByteKeys locals, LongKeys pairs, ByteKeys prefixes) {
        this.names = names;
        this.at = at;
        this.uris = uris;
        this.locals = locals;
        this.pairs = pairs;
        this.prefixes = prefixes;
    }

    /** Starts over at a new snapshot, clearing only what was used. */
    public void reset(Names.Snapshot snapshot) {
        at = snapshot;
        localStrings = null;
        uris.reset();
        locals.reset();
        pairs.reset();
        prefixes.reset();
    }

    public void budget(Budget b) {
        uris.budget(b);
        locals.budget(b);
        pairs.budget(b);
        prefixes.budget(b);
    }

    public Names names() { return names; }

    public Names.Snapshot snapshot() { return at; }

    /** The namespace code of these UTF-8 bytes, a document-local one added when the snapshot has none. */
    public int uri(byte[] b, int off, int len) {
        int c = names.findUri(b, off, len, at);
        return c >= 0 ? c : Names.LOCAL_BASE + uris.intern(b, off, len);
    }

    /** The local-name code of these UTF-8 bytes, a document-local one added when the snapshot has none. */
    public int local(byte[] b, int off, int len) {
        int c = names.findLocal(b, off, len, at);
        return c >= 0 ? c : Names.LOCAL_BASE + locals.intern(b, off, len);
    }

    /** The name code of a namespace code and a local code of this document, a document-local one added when needed. */
    public int name(int uriCode, int localCode) {
        if (uriCode < Names.LOCAL_BASE && localCode < Names.LOCAL_BASE) {
            int c = names.find(uriCode, localCode, at);
            if (c >= 0) return c;
        }
        return Names.LOCAL_BASE + pairs.intern((long) uriCode << 32 | localCode);
    }

    /** The prefix slot of these UTF-8 bytes, from 1, added when absent. */
    public int prefix(byte[] b, int off, int len) {
        return 1 + prefixes.intern(b, off, len);
    }

    /** The prefix slot of these bytes, or −1 when the document never declared them. */
    public int findPrefix(byte[] b, int off, int len) {
        int e = prefixes.find(b, off, len);
        return e < 0 ? -1 : e + 1;
    }

    /** The namespace code of these bytes in this document, or −1; adds nothing. */
    public int findUri(byte[] b, int off, int len) {
        int c = names.findUri(b, off, len, at);
        if (c >= 0) return c;
        int e = uris.find(b, off, len);
        return e < 0 ? -1 : Names.LOCAL_BASE + e;
    }

    /** The local code of these bytes in this document, or −1; adds nothing. */
    public int findLocal(byte[] b, int off, int len) {
        int c = names.findLocal(b, off, len, at);
        if (c >= 0) return c;
        int e = locals.find(b, off, len);
        return e < 0 ? -1 : Names.LOCAL_BASE + e;
    }

    /** The name code of a namespace and a local code in this document, or −1; adds nothing. */
    public int findName(int uriCode, int localCode) {
        if (uriCode < 0 || localCode < 0) return -1;
        if (uriCode < Names.LOCAL_BASE && localCode < Names.LOCAL_BASE) {
            int c = names.find(uriCode, localCode, at);
            if (c >= 0) return c;
        }
        int e = pairs.find((long) uriCode << 32 | localCode);
        return e < 0 ? -1 : Names.LOCAL_BASE + e;
    }

    public int uriCode(int nameCode) {
        return nameCode < Names.LOCAL_BASE ? names.uriCode(nameCode) : (int) (pairs.key(nameCode - Names.LOCAL_BASE) >>> 32);
    }

    public int localCode(int nameCode) {
        return nameCode < Names.LOCAL_BASE ? names.localCode(nameCode) : (int) pairs.key(nameCode - Names.LOCAL_BASE);
    }

    public String uri(int uriCode) {
        if (uriCode < Names.LOCAL_BASE) return names.uri(uriCode);
        int e = uriCode - Names.LOCAL_BASE;
        return new String(uris.store(), uris.off(e), uris.len(e), StandardCharsets.UTF_8);
    }

    public String local(int localCode) {
        if (localCode < Names.LOCAL_BASE) return names.local(localCode);
        int e = localCode - Names.LOCAL_BASE;
        if (e >= CACHED) return new String(locals.store(), locals.off(e), locals.len(e), StandardCharsets.UTF_8);
        String[] cache = localStrings;
        if (cache == null || e >= cache.length) {
            String[] grown = new String[Math.min(CACHED, Math.max(16, 2 * (e + 1)))];
            if (cache != null) System.arraycopy(cache, 0, grown, 0, cache.length);
            localStrings = cache = grown;
        }
        String known = cache[e];
        if (known == null) cache[e] = known = new String(locals.store(), locals.off(e), locals.len(e), StandardCharsets.UTF_8);
        return known;
    }

    /** The prefix of slot {@code slot}, "" for slot 0. */
    public String prefix(int slot) {
        if (slot == 0) return "";
        int e = slot - 1;
        return new String(prefixes.store(), prefixes.off(e), prefixes.len(e), StandardCharsets.UTF_8);
    }

    /** Whether namespace {@code uriCode} has the bytes given; for the comparisons of names across trees. */
    public boolean uriEquals(int uriCode, byte[] b, int off, int len) {
        if (uriCode < Names.LOCAL_BASE) {
            byte[] u = names.uriBytes(uriCode);
            return java.util.Arrays.equals(u, 0, u.length, b, off, off + len);
        }
        return uris.same(uriCode - Names.LOCAL_BASE, b, off, len);
    }

    /** Appends namespace {@code uriCode}'s bytes as {start, length} into {@code out}, with its array. */
    public byte[] uriBytes(int uriCode, int[] out) {
        if (uriCode < Names.LOCAL_BASE) {
            byte[] u = names.uriBytes(uriCode);
            out[0] = 0;
            out[1] = u.length;
            return u;
        }
        int e = uriCode - Names.LOCAL_BASE;
        out[0] = uris.off(e);
        out[1] = uris.len(e);
        return uris.store();
    }

    public byte[] localBytes(int localCode, int[] out) {
        if (localCode < Names.LOCAL_BASE) {
            byte[] u = names.localBytes(localCode);
            out[0] = 0;
            out[1] = u.length;
            return u;
        }
        int e = localCode - Names.LOCAL_BASE;
        out[0] = locals.off(e);
        out[1] = locals.len(e);
        return locals.store();
    }

    public byte[] prefixBytes(int slot, int[] out) {
        int e = slot - 1;
        out[0] = prefixes.off(e);
        out[1] = prefixes.len(e);
        return prefixes.store();
    }

    /** The number of prefix slots, slot 0 included. */
    public int prefixSlots() { return 1 + prefixes.count(); }

    public int localNames() { return pairs.count(); }

    public int localUris() { return uris.count(); }

    public int localLocals() { return locals.count(); }

    /** The bytes these names hold, as allocated. */
    public long bytes() { return uris.bytes() + locals.bytes() + pairs.bytes() + prefixes.bytes(); }

    /** The bytes a {@link #frozen} copy holds. */
    public long frozenBytes() {
        return uris.frozenBytes() + locals.frozenBytes() + pairs.frozenBytes() + prefixes.frozenBytes() + 64 + stringBytes();
    }

    /**
     * The most the strings of the local names {@link #local} keeps may hold: its array at full size, and for each name a
     * string of two bytes per UTF-8 byte, which no decoding exceeds.
     */
    private long stringBytes() {
        int n = Math.min(CACHED, locals.count());
        if (n == 0) return 0;
        long bytes = 16 + 8L * n;
        for (int e = 0; e < n; e++) bytes += 40 + 2L * locals.len(e);
        return bytes;
    }

    /** A copy at exact size that shares no array with this one; it is only read after. */
    public DocNames frozen(Budget owner) {
        return new DocNames(names, at, uris.frozen(owner), locals.frozen(owner), pairs.frozen(owner), prefixes.frozen(owner));
    }

    /** The tables, for the probe counts of tests: namespaces, local names, names, prefixes. */
    public ByteKeys uriTable() { return uris; }

    public ByteKeys localTable() { return locals; }

    public LongKeys nameTable() { return pairs; }

    public ByteKeys prefixTable() { return prefixes; }
}
