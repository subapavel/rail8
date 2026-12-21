package dev.rail8.xslt.xml;

import dev.rail8.xslt.tree.Budget;
import dev.rail8.xslt.tree.DocNames;
import dev.rail8.xslt.tree.LongKeys;
import dev.rail8.xslt.tree.Names;
import dev.rail8.xslt.tree.Tree;

import java.util.Arrays;

/**
 * The only code that writes a tree's arrays: append-only, in document order, one thread. Names are codes of the writer's own
 * {@link DocNames} under its snapshot; prefixes are slots of its own prefix table. Every array it grows is charged to its
 * meter first; {@link #finish} charges the tree's size and releases what the writing charged.
 */
public final class TreeWriter {

    /** Node arrays of a pooled writer at the start, and its text arena. */
    private static final int POOLED_NODES = 4096, POOLED_ATTRS = 1024, POOLED_NS = 64, POOLED_TEXT = 64 << 10;
    /** The bytes of a pooled writer's arrays at the start. */
    static final long POOLED_BYTES = 21L * POOLED_NODES + 17L * POOLED_ATTRS + 12L * POOLED_NS + POOLED_TEXT + 4L * 64;
    private static final long TREE_OVERHEAD = 512;

    private XmlRuntime rt;
    private Names.Snapshot at;
    private DocNames doc;
    private Meter meter;
    /** Bytes charged to the meter by this writer since it began. */
    long charged;
    private XmlScanner src;
    private long size;
    private boolean module;
    private XmlRuntime.Bounds bounds = XmlRuntime.Bounds.FIXED;

    /** The budget of a finished tree's name tables: they are read-only, so it never charges, and it holds no writer. */
    private static final class Frozen implements Budget {
        @Override
        public void charge(long bytes) { throw new IllegalStateException("a finished tree's name tables do not grow"); }

        @Override
        public RuntimeException full() { return new IllegalStateException("a finished tree's name tables do not grow"); }
    }

    private final Budget budget = new Budget() {
        @Override
        public void charge(long bytes) { TreeWriter.this.charge(bytes); }

        @Override
        public RuntimeException full() { return new ParseError(ParseError.Reason.NAMES, Rule.NONE, offset(), -1, -1, null); }
    };

    byte[] kind;
    int[] name;
    int[] parent;
    int[] end;
    int[] data;
    int[] nodeOffset;
    int nodes;
    int[] attrOwner;
    int[] attrName;
    int[] attrStart;
    int[] attrLength;
    byte[] attrFlags;
    int[] attrOffset;
    int attrs;
    int[] nsOwner;
    int[] nsPrefix;
    int[] nsUri;
    int nss;
    byte[] text;
    int textLen;
    int[] wideNode = new int[0];
    int[] widePrefix = new int[0];
    int wides;
    int[] wideAttr = new int[0];
    int[] wideAttrPrefix = new int[0];
    int wideAttrs;

    private int[] stack = new int[64];
    private int depth;
    private int textNode = -1;
    private int lastElement = -1;
    /** Pairs of offsets into {@link #text} written without escaping, as {@link Tree#unescaped} keeps them. */
    private int[] unescaped = new int[0];
    private int unescapedLen;

    /** The arrays the writer was lent with, restored when a pool does not keep what a parse grew. */
    private Object[] marked;

    /** Re-coding caches for names, namespaces and prefixes of another tree or scanner. */
    private Object cacheSource;
    private LongKeys cacheKeys;
    private int[] cacheValues = new int[0];
    private int[] prefixCache = new int[0];

    private TreeWriter(int nodeCap, int attrCap, int nsCap, int textCap) {
        kind = new byte[nodeCap];
        name = new int[nodeCap];
        parent = new int[nodeCap];
        end = new int[nodeCap];
        data = new int[nodeCap];
        nodeOffset = new int[0];
        attrOwner = new int[attrCap];
        attrName = new int[attrCap];
        attrStart = new int[attrCap];
        attrLength = new int[attrCap];
        attrFlags = new byte[attrCap];
        attrOffset = new int[0];
        nsOwner = new int[nsCap];
        nsPrefix = new int[nsCap];
        nsUri = new int[nsCap];
        text = new byte[textCap];
    }

    /** A writer for a pool's set. */
    static TreeWriter pooled() {
        return new TreeWriter(POOLED_NODES, POOLED_ATTRS, POOLED_NS, POOLED_TEXT);
    }

    /**
     * The node, attribute and text capacities of a temporary set's writer for a body of {@code size} bytes: what a body of
     * that size needs at a typical density, but no more than the first eighth of a large body would. Past that the growth
     * sizes each array from the density the body has shown, so a tree keeps its arrays and is not copied.
     */
    private static int[] sizes(long size) {
        if (size <= 0) return new int[] {POOLED_NODES, POOLED_ATTRS, POOLED_TEXT};
        long nodes = Math.min(1024, size / 10 * 17 / 16 + 16);
        long attrs = Math.min(256, size / 64 + 16);
        long text = Math.min(8192, size * 2 / 5 * 17 / 16 + 64);
        return new int[] {(int) nodes, (int) attrs, (int) text};
    }

    /** The bytes {@link #sized} allocates, charged before. */
    static long sizedBytes(long size) {
        int[] z = sizes(size);
        return 17L * z[0] + 17L * z[1] + 12L * POOLED_NS + z[2] + 4L * 64;
    }

    /** A writer for a temporary set, sized from the body's size; every array it starts with counts as grown. */
    static TreeWriter sized(long size) {
        int[] z = sizes(size);
        return new TreeWriter(z[0], z[1], POOLED_NS, z[2]);
    }

    /** A writer with its own arrays and its own names, for about {@code nodeHint} nodes; its arrays are charged first. */
    public static TreeWriter fresh(XmlRuntime rt, Names.Snapshot at, int nodeHint, Meter m) {
        int n = Math.max(8, Math.min(nodeHint, 1 << 20));
        long bytes = 21L * n + 17L * Math.max(8, n / 4) + 12L * 8 + 16L * n + 4L * 64;
        m.charge(bytes);
        TreeWriter w = new TreeWriter(n, Math.max(8, n / 4), 8, 16 * n);
        w.charged = bytes;
        w.meter = m;
        w.rt = rt;
        w.at = at;
        w.bounds = rt.bounds;
        w.doc = new DocNames(rt.names(), at, rt.k0, rt.k1, 16, w.budget);
        return w;
    }

    /** Starts a parse's tree over the scanner's names; {@code size} is the body's size, or −1. */
    void begin(XmlRuntime runtime, Names.Snapshot snapshot, XmlScanner s, Meter m, long bodySize, boolean isModule) {
        rt = runtime;
        at = snapshot;
        doc = s.docNames();
        meter = m;
        charged = 0;
        src = s;
        size = bodySize;
        module = isModule;
        bounds = runtime.bounds;
        if (module && nodeOffset.length < kind.length) {
            charge(4L * (kind.length - nodeOffset.length) + 4L * (attrOwner.length - attrOffset.length));
            nodeOffset = new int[kind.length];
            attrOffset = new int[attrOwner.length];
        }
    }

    /** The bytes of the arrays this writer holds, as allocated. */
    long capacityBytes() {
        return 17L * kind.length + 4L * nodeOffset.length + 17L * attrOwner.length + 4L * attrOffset.length + 12L * nsOwner.length
                + text.length + 8L * (wideNode.length + wideAttr.length) + 4L * stack.length;
    }

    /** Records the arrays the writer holds now. */
    void mark() {
        marked = new Object[] {kind, name, parent, end, data, nodeOffset, attrOwner, attrName, attrStart, attrLength, attrFlags,
            attrOffset, nsOwner, nsPrefix, nsUri, text, wideNode, widePrefix, wideAttr, wideAttrPrefix, stack};
    }

    /** Puts back the arrays recorded by {@link #mark}. */
    void restore() {
        Object[] m = marked;
        if (m == null) return;
        kind = (byte[]) m[0];
        name = (int[]) m[1];
        parent = (int[]) m[2];
        end = (int[]) m[3];
        data = (int[]) m[4];
        nodeOffset = (int[]) m[5];
        attrOwner = (int[]) m[6];
        attrName = (int[]) m[7];
        attrStart = (int[]) m[8];
        attrLength = (int[]) m[9];
        attrFlags = (byte[]) m[10];
        attrOffset = (int[]) m[11];
        nsOwner = (int[]) m[12];
        nsPrefix = (int[]) m[13];
        nsUri = (int[]) m[14];
        text = (byte[]) m[15];
        wideNode = (int[]) m[16];
        widePrefix = (int[]) m[17];
        wideAttr = (int[]) m[18];
        wideAttrPrefix = (int[]) m[19];
        stack = (int[]) m[20];
    }

    /** Back to empty: counts to zero. Nothing reads an array at or beyond its count. */
    void reset() {
        nodes = 0;
        attrs = 0;
        nss = 0;
        textLen = 0;
        wides = 0;
        wideAttrs = 0;
        depth = 0;
        textNode = -1;
        lastElement = -1;
        unescapedLen = 0;
        marked = null;
        src = null;
        doc = null;
        meter = null;
        cacheSource = null;
        cacheKeys = null;
        cacheValues = new int[0];
        prefixCache = new int[0];
    }

    private void charge(long n) {
        if (n <= 0) return;
        meter.charge(n);
        charged += n;
    }

    private long offset() { return src == null ? -1 : src.offset(); }

    private ParseError tree() {
        return new ParseError(ParseError.Reason.TREE, Rule.NONE, offset(), -1, -1, null);
    }

    // ------------------------------------------------------------------ growth

    /**
     * The margins, as shifts, over the density a body has shown that its node and attribute arrays and its text grow
     * with. Text gets twice the margin: the text a body holds per byte tends to rise through it, as numbers and ids
     * lengthen, and a text array that falls short late is copied while the whole tree is held. Its margin costs little,
     * for a body holds far fewer bytes of text than bytes of node arrays.
     */
    private static final int NODE_MARGIN = 4, TEXT_MARGIN = 3;

    /**
     * The next capacity of arrays holding {@code count} entries that must hold {@code need}: estimated from the density so
     * far, plus one part in {@code 2^margin}, when the body's size is known, else half again; never above {@code max}.
     */
    private long capacity(long count, long need, long cur, long max, int margin) {
        long consumed = src == null ? 0 : src.consumed();
        long est;
        if (size > 0 && consumed > 0 && consumed < size) {
            est = (long) (count * ((double) size / consumed));
            est += (est >> margin) + 16;
        } else {
            est = cur + (cur >> 1) + 16;
        }
        est = Math.max(est, cur + (cur >> 4) + 16);
        est = Math.max(est, need);
        if (need > max) throw tree();
        return Math.min(est, max);
    }

    private void growNodes(int need) {
        int cap = (int) capacity(nodes, need, kind.length, bounds.nodes(), NODE_MARGIN);
        charge((17L + (module ? 4 : 0)) * (cap - kind.length));
        kind = Arrays.copyOf(kind, cap);
        name = Arrays.copyOf(name, cap);
        parent = Arrays.copyOf(parent, cap);
        end = Arrays.copyOf(end, cap);
        data = Arrays.copyOf(data, cap);
        if (module) nodeOffset = Arrays.copyOf(nodeOffset, cap);
    }

    private void growAttrs(int need) {
        int cap = (int) capacity(attrs, need, attrOwner.length, bounds.attributes(), NODE_MARGIN);
        charge((17L + (module ? 4 : 0)) * (cap - attrOwner.length));
        attrOwner = Arrays.copyOf(attrOwner, cap);
        attrName = Arrays.copyOf(attrName, cap);
        attrStart = Arrays.copyOf(attrStart, cap);
        attrLength = Arrays.copyOf(attrLength, cap);
        attrFlags = Arrays.copyOf(attrFlags, cap);
        if (module) attrOffset = Arrays.copyOf(attrOffset, cap);
    }

    private void growNs() {
        int cap = (int) Math.min(Integer.MAX_VALUE - 64L, nsOwner.length + (nsOwner.length >> 1) + 16L);
        if (nss + 1 > cap) throw tree();
        charge(12L * (cap - nsOwner.length));
        nsOwner = Arrays.copyOf(nsOwner, cap);
        nsPrefix = Arrays.copyOf(nsPrefix, cap);
        nsUri = Arrays.copyOf(nsUri, cap);
    }

    private void growText(long need) {
        long cap = capacity(textLen, need, text.length, bounds.text(), TEXT_MARGIN);
        charge(cap - text.length);
        text = Arrays.copyOf(text, (int) cap);
    }

    private int node(int k, int nameWord, int datum) {
        int n = nodes;
        if (n == kind.length) growNodes(n + 1);
        kind[n] = (byte) k;
        name[n] = nameWord;
        parent[n] = depth == 0 ? -1 : stack[depth - 1];
        end[n] = n + 1;
        data[n] = datum;
        if (module) nodeOffset[n] = (int) Math.min(Integer.MAX_VALUE, src == null ? 0 : src.offset());
        nodes = n + 1;
        return n;
    }

    private int putText(byte[] b, int off, int len) {
        int at0 = textLen;
        if (textLen + (long) len > text.length) growText(textLen + (long) len);
        System.arraycopy(b, off, text, textLen, len);
        textLen += len;
        return at0;
    }

    private int word(int nameCode, int prefixSlot) {
        return nameCode | Math.min(prefixSlot, Tree.WIDE) << 24;
    }

    private void wide(int n, int slot) {
        if (wides == wideNode.length) {
            int cap = wideNode.length + (wideNode.length >> 1) + 16;
            charge(8L * (cap - wideNode.length));
            wideNode = Arrays.copyOf(wideNode, cap);
            widePrefix = Arrays.copyOf(widePrefix, cap);
        }
        wideNode[wides] = n;
        widePrefix[wides++] = slot;
    }

    private void wideAttr(int a, int slot) {
        if (wideAttrs == wideAttr.length) {
            int cap = wideAttr.length + (wideAttr.length >> 1) + 16;
            charge(8L * (cap - wideAttr.length));
            wideAttr = Arrays.copyOf(wideAttr, cap);
            wideAttrPrefix = Arrays.copyOf(wideAttrPrefix, cap);
        }
        wideAttr[wideAttrs] = a;
        wideAttrPrefix[wideAttrs++] = slot;
    }

    // ------------------------------------------------------------------ names

    /** A name code of this tree for a namespace and a local name in UTF-8, resolved as a parse resolves it. */
    public int name(byte[] uri, int uo, int ul, byte[] local, int lo, int ll) {
        int u = ul == 0 ? Names.NO_NAMESPACE : doc.uri(uri, uo, ul);
        return doc.name(u, doc.local(local, lo, ll));
    }

    /** A prefix slot of this tree; 0 for no prefix. */
    public int prefix(byte[] b, int off, int len) {
        return len == 0 ? 0 : doc.prefix(b, off, len);
    }

    /** A namespace code of this tree. */
    public int uri(byte[] b, int off, int len) {
        return len == 0 ? Names.NO_NAMESPACE : doc.uri(b, off, len);
    }

    /** The same name in this tree as name word {@code nameWord} of {@code source}. */
    public int nameFrom(Tree source, int nameWord) {
        return recode(source, source.docNames, source.at, nameWord & 0xFFFFFF, false);
    }

    public int nameFrom(XmlScanner source, int nameWord) {
        return recode(source, source.names(), source.names().snapshot(), nameWord & 0xFFFFFF, false);
    }

    public int uriFrom(Tree source, int uriCode) {
        return recode(source, source.docNames, source.at, uriCode, true);
    }

    public int uriFrom(XmlScanner source, int uriCode) {
        return recode(source, source.names(), source.names().snapshot(), uriCode, true);
    }

    private int recode(Object source, DocNames from, Names.Snapshot fromAt, int code, boolean uri) {
        if (code < Names.LOCAL_BASE && code < (uri ? fromAt.uris() : fromAt.names()) && code < (uri ? at.uris() : at.names())) {
            return code;
        }
        if (source != cacheSource) {
            cacheSource = source;
            cacheKeys = new LongKeys(rt.k0, rt.k1, 16, Integer.MAX_VALUE, budget);
            charge(cacheKeys.bytes());
            cacheValues = new int[0];
            prefixCache = new int[0];
        }
        long key = (uri ? 1L << 32 : 0) | code;
        int before = cacheKeys.count();
        int i = cacheKeys.intern(key);
        if (i < before) return cacheValues[i];
        int[] o = new int[2];
        int r;
        if (uri) {
            byte[] b = from.uriBytes(code, o);
            r = uri(b, o[0], o[1]);
        } else {
            int[] o2 = new int[2];
            byte[] ub = from.uriBytes(from.uriCode(code), o);
            byte[] lb = from.localBytes(from.localCode(code), o2);
            r = name(ub, o[0], o[1], lb, o2[0], o2[1]);
        }
        if (i >= cacheValues.length) {
            int cap = Math.max(16, cacheValues.length * 2);
            charge(4L * (cap - cacheValues.length));
            cacheValues = Arrays.copyOf(cacheValues, cap);
        }
        cacheValues[i] = r;
        return r;
    }

    /** The slot in this tree of prefix slot {@code slot} of {@code from}. */
    private int prefixFrom(Object source, DocNames from, int slot) {
        if (slot == 0) return 0;
        if (source != cacheSource) {
            cacheSource = source;
            cacheKeys = new LongKeys(rt.k0, rt.k1, 16, Integer.MAX_VALUE, budget);
            charge(cacheKeys.bytes());
            cacheValues = new int[0];
            prefixCache = new int[0];
        }
        if (slot >= prefixCache.length) {
            int cap = Math.max(slot + 1, prefixCache.length * 2);
            charge(4L * (cap - prefixCache.length));
            prefixCache = Arrays.copyOf(prefixCache, cap);
        }
        int p = prefixCache[slot];
        if (p != 0) return p;
        int[] o = new int[2];
        byte[] b = from.prefixBytes(slot, o);
        p = prefix(b, o[0], o[1]);
        prefixCache[slot] = p;
        return p;
    }

    // ------------------------------------------------------------------ writing

    /** The document node: the first node of a parse's tree. */
    public void document() {
        node(Tree.DOCUMENT, 0, 0);
        stack[depth++] = 0;
    }

    /** Opens an element; {@code flags} may hold {@link XmlScanner#F_PRESERVE}. Its index. */
    public int startElement(int nameCode, int prefixSlot, int flags) {
        textNode = -1;
        int n = node(Tree.ELEMENT | ((flags & XmlScanner.F_PRESERVE) != 0 ? Tree.PRESERVE : 0), word(nameCode, prefixSlot), -1);
        if (prefixSlot >= Tree.WIDE) wide(n, prefixSlot);
        if (depth == stack.length) {
            int cap = stack.length * 2;
            charge(4L * stack.length);
            stack = Arrays.copyOf(stack, cap);
        }
        stack[depth++] = n;
        lastElement = n;
        return n;
    }

    /** An attribute of the element just opened. */
    public void attribute(int nameCode, int prefixSlot, byte[] b, int off, int len, int flags) {
        int e = lastElement;
        if (e < 0 || e != nodes - 1) throw new IllegalStateException("an attribute only right after its element's start");
        int a = attrs;
        if (a == attrOwner.length) growAttrs(a + 1);
        if (data[e] < 0) data[e] = a;
        attrOwner[a] = e;
        attrName[a] = word(nameCode, prefixSlot);
        attrStart[a] = putText(b, off, len);
        attrLength[a] = len;
        attrFlags[a] = (byte) flags;
        if (prefixSlot >= Tree.WIDE) wideAttr(a, prefixSlot);
        attrs = a + 1;
    }

    /** The one attribute of a tree that has no node: a parentless attribute node, handle {@code ATTRIBUTE | 0}. */
    public void loneAttribute(int nameCode, int prefixSlot, byte[] b, int off, int len, int flags) {
        if (nodes != 0 || attrs != 0) throw new IllegalStateException("a parentless attribute is a tree's only node");
        growAttrs(1);
        attrOwner[0] = -1;
        attrName[0] = word(nameCode, prefixSlot);
        attrStart[0] = putText(b, off, len);
        attrLength[0] = len;
        attrFlags[0] = (byte) flags;
        if (prefixSlot >= Tree.WIDE) wideAttr(0, prefixSlot);
        attrs = 1;
    }

    /** The one declaration of a tree that has no node: a parentless namespace node, declaration 0. */
    public void loneNamespace(int prefixSlot, int uriCode) {
        if (nodes != 0 || nss != 0) throw new IllegalStateException("a parentless namespace node is a tree's only node");
        growNs();
        nsOwner[0] = -1;
        nsPrefix[0] = prefixSlot;
        nsUri[0] = uriCode;
        nss = 1;
    }

    /** A namespace declaration of the element just opened. */
    public void namespace(int prefixSlot, int uriCode) {
        int e = lastElement;
        if (e < 0 || e != nodes - 1) throw new IllegalStateException("a namespace only right after its element's start");
        if (nss == nsOwner.length) growNs();
        nsOwner[nss] = e;
        nsPrefix[nss] = prefixSlot;
        nsUri[nss++] = uriCode;
        kind[e] |= Tree.NS;
    }

    public void endElement() {
        textNode = -1;
        int e = stack[--depth];
        end[e] = nodes;
        lastElement = -1;
    }

    /** A text node of no characters: one that stands on its own, as an instruction may create; trees never hold one. */
    public void emptyText() {
        lastElement = -1;
        node(Tree.TEXT | Tree.WS | Tree.ASCII, 0, putText(new byte[0], 0, 0));
    }

    /** A piece of text; pieces up to and including the first without {@code more} make one node. */
    public void text(byte[] b, int off, int len, int flags, boolean more) {
        int t = textNode;
        if (t < 0 && !more) {
            // the whole node in one piece, as most text is
            if (len == 0) return;
            lastElement = -1;
            int at0 = putText(b, off, len);
            node(Tree.TEXT | ((flags & XmlScanner.F_WS) != 0 ? Tree.WS : 0) | ((flags & XmlScanner.F_ASCII) != 0 ? Tree.ASCII : 0),
                    len, at0);
            return;
        }
        if (t < 0) {
            if (len == 0 && !more) return;
            lastElement = -1;
            t = node(Tree.TEXT | Tree.WS | Tree.ASCII, 0, textLen);
            textNode = t;
        }
        if (len > 0) {
            putText(b, off, len);
            name[t] += len;
        }
        int k = kind[t];
        if ((flags & XmlScanner.F_WS) == 0) k &= ~Tree.WS;
        if ((flags & XmlScanner.F_ASCII) == 0) k &= ~Tree.ASCII;
        kind[t] = (byte) k;
        if (!more) textNode = -1;
    }

    /**
     * A whole text node of which some bytes are written without escaping when the tree is serialized: {@code spans} holds
     * pairs of start and end offsets from {@code off}, ascending.
     */
    public void text(byte[] b, int off, int len, int flags, int[] spans) {
        int base = textLen - off;
        text(b, off, len, flags, false);
        if (len == 0 || spans.length == 0) return;
        if (unescapedLen + spans.length > unescaped.length) {
            charge(4L * spans.length);
            unescaped = Arrays.copyOf(unescaped, Math.max(16, (unescapedLen + spans.length) * 2));
        }
        for (int s : spans) unescaped[unescapedLen++] = base + s;
    }

    public void comment(byte[] b, int off, int len, int flags) {
        textNode = -1;
        lastElement = -1;
        int at0 = putText(b, off, len);
        int n = node(Tree.COMMENT | ((flags & XmlScanner.F_ASCII) != 0 ? Tree.ASCII : 0), len, at0);
        end[n] = n + 1;
    }

    public void pi(int nameCode, byte[] b, int off, int len) {
        textNode = -1;
        lastElement = -1;
        byte[] l = {(byte) len, (byte) (len >>> 8), (byte) (len >>> 16), (byte) (len >>> 24)};
        int at0 = putText(l, 0, 4);
        putText(b, off, len);
        node(Tree.PI, nameCode, at0);
    }

    /** The node of the scanner's START: the element, its attributes and its declarations, names as the scanner has them. */
    void startFrom(XmlScanner s) {
        int pf = s.prefix;
        textNode = -1;
        int n = node(Tree.ELEMENT | ((s.flags & XmlScanner.F_PRESERVE) != 0 ? Tree.PRESERVE : 0), s.name, -1);
        if (pf >= Tree.WIDE) wide(n, pf);
        if (depth == stack.length) {
            charge(4L * stack.length);
            stack = Arrays.copyOf(stack, stack.length * 2);
        }
        stack[depth++] = n;
        if ((s.attrCount | s.nsCount) != 0) attributesFrom(s, n);
    }

    /** The attributes and namespace declarations of the scanner's START, on element {@code n}. */
    private void attributesFrom(XmlScanner s, int n) {
        int ac = s.attrCount;
        if (ac > 0) {
            if (attrs + ac > attrOwner.length) growAttrs(attrs + ac);
            data[n] = attrs;
            for (int i = 0; i < ac; i++) {
                int a = attrs++;
                attrOwner[a] = n;
                attrName[a] = s.attrName[i];
                int len = s.attrLength[i];
                attrStart[a] = putText(s.attrArray(i), s.attrStart[i], len);
                attrLength[a] = len;
                attrFlags[a] = s.attrFlags[i];
                if (module) attrOffset[a] = s.attrOffset(i);
                int p = s.attrPrefix[i];
                if (p >= Tree.WIDE) wideAttr(a, p);
            }
        }
        int nc = s.nsCount;
        if (nc > 0) {
            kind[n] |= Tree.NS;
            for (int i = 0; i < nc; i++) {
                if (nss == nsOwner.length) growNs();
                nsOwner[nss] = n;
                nsPrefix[nss] = s.nsPrefix[i];
                nsUri[nss++] = s.nsUri[i];
            }
        }
    }

    /** The element at the scanner's START, re-coded into this writer's names, with every binding in scope declared. */
    void startCopy(XmlScanner s, boolean root) {
        DocNames from = s.names();
        int pf = prefixFrom(s, from, s.prefix);
        startElement(nameFrom(s, s.name), pf, s.flags);
        for (int i = 0; i < s.attrCount; i++) {
            int w = s.attrName[i];
            attribute(nameFrom(s, w), prefixFrom(s, from, s.attrPrefix[i]), s.attrArray(i), s.attrStart[i], s.attrLength[i],
                    s.attrFlags[i]);
        }
        if (root) {
            int n = s.scopeCount();
            int slots = s.prefixSlots();
            charge(slots);
            boolean[] seen = new boolean[slots];
            for (int i = n - 1; i >= 0; i--) {
                int slot = s.scopeSlot(i);
                if (seen[slot]) continue;
                seen[slot] = true;
                int u = s.bound(slot);
                if (u < 0 || slot == 0 && u == 0) continue;
                namespace(prefixFrom(s, from, slot), uriFrom(s, u));
            }
        } else {
            for (int i = 0; i < s.nsCount; i++) {
                namespace(prefixFrom(s, from, s.nsPrefix[i]), s.nsUri[i] == 0 ? 0 : uriFrom(s, s.nsUri[i]));
            }
        }
    }

    /**
     * Appends the subtree at {@code node} of {@code source}: an element, text, comment or PI. A copied element also declares
     * the bindings in scope at it that its ancestors declared, and keeps its preserve bit.
     */
    public void copy(Tree source, int node) { copy(source, node, false); }

    /**
     * As {@link #copy(Tree, int)}, into an element whose default namespace is in scope when {@code inDefault}: then a copied
     * element in no namespace that the default would otherwise reach undeclares it.
     */
    public void copy(Tree source, int node, boolean inDefault) {
        int k = source.kind[node] & 7;
        if (k == Tree.DOCUMENT) throw new IllegalArgumentException("copy takes an element, text, comment or PI");
        DocNames from = source.docNames;
        int last = source.end[node];
        int base = depth;
        charge(64);
        int[] open = new int[16];
        // whether a default namespace is in scope in the copy at each open element
        boolean[] defaults = new boolean[16];
        int top = 0;
        for (int n = node; n < last; n++) {
            while (top > 0 && source.end[open[top - 1]] <= n) {
                endElement();
                top--;
            }
            int kk = source.kind[n];
            switch (kk & 7) {
                case Tree.ELEMENT -> {
                    int w = source.name[n];
                    startElement(nameFrom(source, w), prefixFrom(source, from, source.prefixSlot(n)),
                            (kk & Tree.PRESERVE) != 0 ? XmlScanner.F_PRESERVE : 0);
                    for (int a = source.data[n]; a >= 0 && a < source.attributes && source.attrOwner[a] == n; a++) {
                        attribute(nameFrom(source, source.attrName[a]),
                                prefixFrom(source, from, source.prefixSlot(Tree.ATTRIBUTE | a)), source.text,
                                source.attrStart[a], source.attrLength[a], source.attrFlags[a]);
                    }
                    boolean inherited = top == 0 ? inDefault : defaults[top - 1];
                    int own = -1;
                    if (n == node) {
                        copyScope(source, from, n);
                        own = scopeDefault(source, n);
                    } else if ((kk & Tree.NS) != 0) {
                        for (int i = source.firstNamespace(n); i >= 0 && i < source.namespaces && source.nsOwner[i] == n; i++) {
                            int u = source.nsUri[i];
                            if (source.nsPrefix[i] == 0) own = u;
                            namespace(prefixFrom(source, from, source.nsPrefix[i]), u == 0 ? 0 : uriFrom(source, u));
                        }
                    }
                    boolean bound;
                    if (own > 0) {
                        bound = true;
                    } else if (inherited && (own == 0 || source.uri(w).isEmpty())) {
                        if (n == node || own != 0) namespace(0, 0);
                        bound = false;
                    } else {
                        bound = inherited && own < 0;
                    }
                    if (top == open.length) {
                        charge(5L * open.length);
                        open = Arrays.copyOf(open, open.length * 2);
                        defaults = Arrays.copyOf(defaults, open.length);
                    }
                    defaults[top] = bound;
                    open[top++] = n;
                }
                case Tree.TEXT -> {
                    int flags = ((kk & Tree.WS) != 0 ? XmlScanner.F_WS : 0) | ((kk & Tree.ASCII) != 0 ? XmlScanner.F_ASCII : 0);
                    int o = source.data[n];
                    int[] spans = source.unescaped == null ? null : Tree.spans(source.unescaped, o, o + source.name[n]);
                    if (spans == null) text(source.text, o, source.name[n], flags, false);
                    else text(source.text, o, source.name[n], flags, spans);
                }
                case Tree.COMMENT -> comment(source.text, source.data[n], source.name[n],
                        (kk & Tree.ASCII) != 0 ? XmlScanner.F_ASCII : 0);
                case Tree.PI -> {
                    int o = source.data[n];
                    byte[] t = source.text;
                    int len = t[o] & 0xFF | (t[o + 1] & 0xFF) << 8 | (t[o + 2] & 0xFF) << 16 | (t[o + 3] & 0xFF) << 24;
                    pi(nameFrom(source, source.name[n]), t, o + 4, len);
                }
                default -> throw new IllegalArgumentException("a document node inside a subtree");
            }
        }
        while (top > 0) {
            endElement();
            top--;
        }
        if (depth != base) throw new IllegalStateException("copy left elements open");
    }

    /**
     * Declares on the copied root every binding in scope at {@code e} of {@code source}, innermost declaration first, as
     * {@code subtree} does: an undeclaration is not repeated, the root of a copy has no outer scope to undo.
     */
    private void copyScope(Tree source, DocNames from, int e) {
        int slots = from.prefixSlots();
        charge(slots);
        boolean[] seen = new boolean[slots];
        for (int n = e; n >= 0; n = source.parent[n]) {
            if ((source.kind[n] & 7) != Tree.ELEMENT || (source.kind[n] & Tree.NS) == 0) continue;
            int first = source.firstNamespace(n);
            int last = first;
            while (last + 1 < source.namespaces && source.nsOwner[last + 1] == n) last++;
            for (int i = last; i >= first; i--) {
                int slot = source.nsPrefix[i];
                if (seen[slot]) continue;
                seen[slot] = true;
                int u = source.nsUri[i];
                if (u != 0) namespace(prefixFrom(source, from, slot), uriFrom(source, u));
            }
        }
    }

    /**
     * The default namespace in scope at {@code e} of {@code source}: the URI code of its nearest declaration, 0 when that
     * undeclares it, or -1 when none is in scope.
     */
    private static int scopeDefault(Tree source, int e) {
        for (int n = e; n >= 0; n = source.parent[n]) {
            if ((source.kind[n] & 7) != Tree.ELEMENT || (source.kind[n] & Tree.NS) == 0) continue;
            for (int i = source.firstNamespace(n); i >= 0 && i < source.namespaces && source.nsOwner[i] == n; i++) {
                if (source.nsPrefix[i] == 0) return source.nsUri[i];
            }
        }
        return -1;
    }

    // ------------------------------------------------------------------ finishing

    /** The finished tree of a writer from {@link #fresh}; the writer is not used again. */
    public Tree finish(String baseUri) {
        return finish(null, baseUri, false, null, false);
    }

    /**
     * The finished tree. When the pool keeps the set ({@code poolKeeps}) the tree gets exact copies of every array; otherwise
     * it keeps each array this writer grew whose slack is at most twice the margin it grows with, and an exact copy of every
     * other. Charges the tree's size, then releases what the writing charged.
     */
    Tree finish(String systemId, String baseUri, boolean poolKeeps, XmlScanner s, boolean withSource) {
        if (depth > (nodes > 0 && kind[0] == Tree.DOCUMENT ? 1 : 0)) throw new IllegalStateException("elements left open");
        if (depth == 1 && kind[0] == Tree.DOCUMENT) {
            end[0] = nodes;
            depth = 0;
        }
        Object[] m = marked;
        boolean takeK = take(kind.length, nodes, m == null ? null : m[0], kind, poolKeeps, NODE_MARGIN);
        boolean takeA = take(attrOwner.length, attrs, m == null ? null : m[6], attrOwner, poolKeeps, NODE_MARGIN);
        boolean takeN = take(nsOwner.length, nss, m == null ? null : m[12], nsOwner, poolKeeps, NODE_MARGIN);
        boolean takeT = take(text.length, textLen, m == null ? null : m[15], text, poolKeeps, TEXT_MARGIN);
        DocNames frozen = null;
        long nameBytes = doc.frozenBytes();
        long unparsedBytes = s == null ? 0 : s.unparsedBytes();
        long sourceBytes = withSource ? s.sourceLength() : 0;
        long bytes = TREE_OVERHEAD + (takeK ? 17L * kind.length : 17L * nodes) + (takeA ? 17L * attrOwner.length : 17L * attrs)
                + (takeN ? 12L * nsOwner.length : 12L * nss) + (takeT ? text.length : textLen) + 8L * (wides + wideAttrs)
                + nameBytes + unparsedBytes
                + (module ? 4L * (takeK ? kind.length : nodes) + 4L * (takeA ? attrOwner.length : attrs)
                + sourceBytes : 0);
        meter.charge(bytes);
        try {
            frozen = doc.frozen(new Frozen());
            String[][] unparsed = s == null ? new String[3][0] : s.unparsed();
            byte[] source = withSource ? s.source() : null;
            byte[] k = takeK ? kind : Arrays.copyOf(kind, nodes);
            int[] nm = takeK ? name : Arrays.copyOf(name, nodes);
            int[] pa = takeK ? parent : Arrays.copyOf(parent, nodes);
            int[] en = takeK ? end : Arrays.copyOf(end, nodes);
            int[] da = takeK ? data : Arrays.copyOf(data, nodes);
            int[] no = module ? takeK ? nodeOffset : Arrays.copyOf(nodeOffset, nodes) : null;
            int[] ao = takeA ? attrOwner : Arrays.copyOf(attrOwner, attrs);
            int[] an = takeA ? attrName : Arrays.copyOf(attrName, attrs);
            int[] as = takeA ? attrStart : Arrays.copyOf(attrStart, attrs);
            int[] al = takeA ? attrLength : Arrays.copyOf(attrLength, attrs);
            byte[] af = takeA ? attrFlags : Arrays.copyOf(attrFlags, attrs);
            int[] aOff = module ? takeA ? attrOffset : Arrays.copyOf(attrOffset, attrs) : null;
            int[] no2 = takeN ? nsOwner : Arrays.copyOf(nsOwner, nss);
            int[] np = takeN ? nsPrefix : Arrays.copyOf(nsPrefix, nss);
            int[] nu = takeN ? nsUri : Arrays.copyOf(nsUri, nss);
            byte[] tx = takeT ? text : Arrays.copyOf(text, textLen);
            Tree t = new Tree(k, nm, pa, en, da, nodes, ao, an, as, al, af, attrs, no2, np, nu, nss, tx,
                    Arrays.copyOf(wideNode, wides), Arrays.copyOf(widePrefix, wides), Arrays.copyOf(wideAttr, wideAttrs),
                    Arrays.copyOf(wideAttrPrefix, wideAttrs), rt.names(), at, frozen, rt.nextTreeId(), systemId, baseUri,
                    unparsed[0], unparsed[1], unparsed[2], no, aOff, module ? source : null,
                    unescapedLen == 0 ? null : Arrays.copyOf(unescaped, unescapedLen), bytes);
            // a taken array belongs to the tree from now on
            if (takeK) {
                kind = new byte[0];
                name = parent = end = data = new int[0];
                nodeOffset = new int[0];
            }
            if (takeA) {
                attrOwner = attrName = attrStart = attrLength = new int[0];
                attrFlags = new byte[0];
                attrOffset = new int[0];
            }
            if (takeN) nsOwner = nsPrefix = nsUri = new int[0];
            if (takeT) text = new byte[0];
            return t;
        } catch (RuntimeException | Error e) {
            meter.release(bytes);
            throw e;
        } finally {
            if (charged > 0) meter.release(charged);
            charged = 0;
        }
    }

    /**
     * Whether the tree takes an array: one this writer grew, not kept by a pool, with slack of at most twice the margin it
     * grows with.
     */
    private static boolean take(int length, int count, Object lent, Object now, boolean poolKeeps, int margin) {
        if (poolKeeps || now == lent) return false;
        return (long) length - count <= count >> (margin - 1);
    }

    // ------------------------------------------------------------------ for tests

    int nodes() { return nodes; }

    long chargedNow() { return charged; }
}
