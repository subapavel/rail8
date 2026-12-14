package dev.rail8.xslt.xml;

import dev.rail8.xslt.tree.Budget;
import dev.rail8.xslt.tree.ByteKeys;
import dev.rail8.xslt.tree.LongKeys;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * What a document's internal subset declares, as the scanner uses it: general and parameter entities with their
 * replacement text, attribute-list declarations with their normalized defaults, and whether an element is declared with
 * element content. The first declaration of each wins. Every array is charged to the scanner's budget before it grows.
 */
public final class Dtd {

    /** Entity kinds. */
    static final int INTERNAL = 0, EXTERNAL = 1, UNPARSED = 2;
    /** Attribute types. */
    static final int T_CDATA = 0, T_ID = 1, T_IDREF = 2, T_IDREFS = 3, T_ENTITY = 4, T_ENTITIES = 5, T_NMTOKEN = 6,
            T_NMTOKENS = 7, T_NOTATION = 8, T_ENUM = 9;

    private final Budget budget;
    final ByteKeys general;
    final ByteKeys parameter;
    int[] gKind = new int[8];
    int[] gOff = new int[8];
    int[] gLen = new int[8];
    /** For an unparsed entity: its system literal and public literal (−1 when none) in {@link #store}. */
    int[] gSysOff = new int[8];
    int[] gSysLen = new int[8];
    int[] gPubOff = new int[8];
    int[] gPubLen = new int[8];
    int[] pKind = new int[8];
    int[] pOff = new int[8];
    int[] pLen = new int[8];

    /** Replacement texts, defaults and literals. */
    byte[] store = new byte[256];
    int used;

    /** Attribute declarations: by (element entry, attribute entry) of the scanner's name cache. */
    final LongKeys pairs;
    int[] dAttr = new int[8];
    int[] dType = new int[8];
    int[] dDefOff = new int[8];
    int[] dDefLen = new int[8];
    int[] dNext = new int[8];
    int[] dAscii = new int[8];
    /** Per attribute list (one per element entry that has one): its first declaration with a default, −1 when none. */
    int[] alFirst = new int[8];
    int[] alLast = new int[8];
    int lists;

    Dtd(long k0, long k1, Budget budget) {
        this.budget = budget;
        general = new ByteKeys(k0, k1, 8, 64, Integer.MAX_VALUE, budget);
        parameter = new ByteKeys(k0, k1, 8, 64, Integer.MAX_VALUE, budget);
        pairs = new LongKeys(k0, k1, 8, Integer.MAX_VALUE, budget);
    }

    long bytes() {
        return general.bytes() + parameter.bytes() + pairs.bytes() + store.length + 4L * (gKind.length * 7 + pKind.length * 3
                + dAttr.length * 6 + alFirst.length * 2);
    }

    void reset() {
        general.reset();
        parameter.reset();
        pairs.reset();
        used = 0;
        lists = 0;
    }

    /** Appends {@code len} bytes of {@code b} to the store; their offset. */
    int put(byte[] b, int off, int len) {
        if (used + (long) len > store.length) {
            long want = Math.max((long) used + len, store.length * 2L);
            if (want > Integer.MAX_VALUE - 64) throw budget.full();
            budget.charge(want - store.length);
            store = Arrays.copyOf(store, (int) want);
        }
        System.arraycopy(b, off, store, used, len);
        int at = used;
        used += len;
        return at;
    }

    private int[] grow(int[] a, int need) {
        if (need < a.length) return a;
        int cap = Math.max(need + 1, a.length * 2);
        budget.charge(4L * (cap - a.length));
        return Arrays.copyOf(a, cap);
    }

    /** Declares a general entity unless one of that name exists; its index, or −1 when it existed. */
    int general(byte[] b, int off, int len, int kind) {
        if (general.find(b, off, len) >= 0) return -1;
        int i = general.add(b, off, len);
        gKind = grow(gKind, i);
        gOff = grow(gOff, i);
        gLen = grow(gLen, i);
        gSysOff = grow(gSysOff, i);
        gSysLen = grow(gSysLen, i);
        gPubOff = grow(gPubOff, i);
        gPubLen = grow(gPubLen, i);
        gKind[i] = kind;
        gPubOff[i] = -1;
        return i;
    }

    int parameter(byte[] b, int off, int len, int kind) {
        if (parameter.find(b, off, len) >= 0) return -1;
        int i = parameter.add(b, off, len);
        pKind = grow(pKind, i);
        pOff = grow(pOff, i);
        pLen = grow(pLen, i);
        pKind[i] = kind;
        return i;
    }

    /** A new attribute list; its index. */
    int list() {
        int l = lists++;
        alFirst = grow(alFirst, l);
        alLast = grow(alLast, l);
        alFirst[l] = -1;
        alLast[l] = -1;
        return l;
    }

    /** Declares attribute {@code attr} of element {@code elem} unless declared; its index, or −1. */
    int attribute(int list, int elem, int attr, int type) {
        long key = (long) elem << 32 | attr;
        int before = pairs.count();
        int d = pairs.intern(key);
        if (d < before) return -1;
        dAttr = grow(dAttr, d);
        dType = grow(dType, d);
        dDefOff = grow(dDefOff, d);
        dDefLen = grow(dDefLen, d);
        dNext = grow(dNext, d);
        dAscii = grow(dAscii, d);
        dAttr[d] = attr;
        dType[d] = type;
        dDefOff[d] = -1;
        dNext[d] = -1;
        return d;
    }

    /** Gives declaration {@code d} of {@code list} its default. */
    void defaultOf(int list, int d, int off, int len, boolean ascii) {
        dDefOff[d] = off;
        dDefLen[d] = len;
        dAscii[d] = ascii ? 1 : 0;
        if (alLast[list] < 0) alFirst[list] = d; else dNext[alLast[list]] = d;
        alLast[list] = d;
    }

    /** The declaration of attribute {@code attr} of element {@code elem}, or −1. */
    int declared(int elem, int attr) {
        return pairs.find((long) elem << 32 | attr);
    }

    // ----- read by the tree and by tests

    /** The number of general entities declared. */
    public int generalEntities() { return general.count(); }

    /** Whether general entity {@code name} is declared, and of which kind: −1 none, 0 internal, 1 external, 2 unparsed. */
    public int kindOf(String name) {
        byte[] b = name.getBytes(StandardCharsets.UTF_8);
        int i = general.find(b, 0, b.length);
        return i < 0 ? -1 : gKind[i];
    }

    /** The replacement text of internal general entity {@code name}, or null. */
    public String replacement(String name) {
        byte[] b = name.getBytes(StandardCharsets.UTF_8);
        int i = general.find(b, 0, b.length);
        return i < 0 || gKind[i] != INTERNAL ? null : new String(store, gOff[i], gLen[i], StandardCharsets.UTF_8);
    }

    String name(int i) { return new String(general.store(), general.off(i), general.len(i), StandardCharsets.UTF_8); }

    String text(int off, int len) { return off < 0 ? null : new String(store, off, len, StandardCharsets.UTF_8); }
}
