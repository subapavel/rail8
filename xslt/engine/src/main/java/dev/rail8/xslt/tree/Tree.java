package dev.rail8.xslt.tree;

import java.nio.charset.StandardCharsets;

/**
 * A document as one immutable pre-order tree of arrays. Node 0 is the document node. Per node: {@link #kind}, {@link #name},
 * {@link #parent}, {@link #end} (the index after its last descendant) and {@link #data}; per attribute and per namespace
 * declaration a run of their own arrays; every value in one UTF-8 arena, {@link #text}. A tree shares no array with a parse,
 * a pool or another tree. Navigation belongs to the evaluator; this class holds the arrays and the names.
 *
 * <p>A name word holds the name's code in bits 0–23 and its prefix slot in bits 24–31: 0 for no prefix, 1–254 a slot of the
 * tree's prefix table, 255 for a slot found in the wide lists. A handle is a node index, {@code 0x40000000 | i} for
 * attribute {@code i}, or {@code 0x80000000 | i} for entry {@code i} of a per-tree table of namespace nodes.
 */
public final class Tree {

    /** Kinds, bits 0–2 of {@link #kind}. */
    public static final int DOCUMENT = 0, ELEMENT = 1, TEXT = 2, COMMENT = 3, PI = 4;
    /** Bit 3: on an element, it has namespace declarations; on text, whitespace only. */
    public static final int NS = 0x08, WS = 0x08;
    /** Bit 4: on an element, {@code xml:space="preserve"} is in effect; on text and comments, all ASCII. */
    public static final int PRESERVE = 0x10, ASCII = 0x10;
    /** Bit 7, kept for the nilled bit of a typed tree. */
    public static final int NILLED = 0x80;
    /** Attribute flags: all ASCII, declared ID, declared IDREF or IDREFS, defaulted from the DTD. */
    public static final int A_ASCII = 1, A_ID = 2, A_IDREFS = 4, A_DEFAULTED = 8;
    /** Handle tags. */
    public static final int ATTRIBUTE = 0x40000000, NAMESPACE = 0x80000000;
    /** The prefix slot of a name word whose slot is in the wide lists. */
    public static final int WIDE = 255;

    public final byte[] kind;
    public final int[] name;
    public final int[] parent;
    public final int[] end;
    public final int[] data;
    public final int nodes;

    public final int[] attrOwner;
    public final int[] attrName;
    public final int[] attrStart;
    public final int[] attrLength;
    public final byte[] attrFlags;
    public final int attributes;

    public final int[] nsOwner;
    public final int[] nsPrefix;
    public final int[] nsUri;
    public final int namespaces;

    public final byte[] text;

    /** Nodes, and attributes, whose prefix slot is 255 or more: sorted by index, with their slots. */
    public final int[] wideNode;
    public final int[] widePrefix;
    public final int[] wideAttr;
    public final int[] wideAttrPrefix;

    public final Names names;
    public final Names.Snapshot at;
    public final DocNames docNames;
    public final long id;
    public final String systemId;
    public final String baseUri;
    /** The unparsed entities: name, system identifier as written, public identifier or {@code null}. */
    public final String[] unparsedName;
    public final String[] unparsedSystem;
    public final String[] unparsedPublic;

    /** For a module: the offset of each node and attribute in {@link #source}, the UTF-8 form of the input. */
    public final int[] nodeOffset;
    public final int[] attrOffset;
    public final byte[] source;
    /**
     * The text the serializer writes without escaping: pairs of start and end offsets into {@link #text}, ascending, or
     * null for none. Only a final result tree whose stylesheet disables output escaping has any.
     */
    public final int[] unescaped;
    private volatile int[] lineStarts;
    private volatile Ids ids;
    /** The indexes kept for the runs that share this tree, by what they index; guarded by the tree. */
    private java.util.HashMap<Object, Object> kept;

    /** The most indexes a tree keeps for the runs that share it. */
    public static final int MAX_KEPT = 64;

    private final long bytes;

    /** Built by the tree's writer. */
    public Tree(byte[] kind, int[] name, int[] parent, int[] end, int[] data, int nodes,
                int[] attrOwner, int[] attrName, int[] attrStart, int[] attrLength, byte[] attrFlags, int attributes,
                int[] nsOwner, int[] nsPrefix, int[] nsUri, int namespaces, byte[] text,
                int[] wideNode, int[] widePrefix, int[] wideAttr, int[] wideAttrPrefix,
                Names names, Names.Snapshot at, DocNames docNames, long id, String systemId, String baseUri,
                String[] unparsedName, String[] unparsedSystem, String[] unparsedPublic,
                int[] nodeOffset, int[] attrOffset, byte[] source, int[] unescaped, long bytes) {
        this.kind = kind;
        this.name = name;
        this.parent = parent;
        this.end = end;
        this.data = data;
        this.nodes = nodes;
        this.attrOwner = attrOwner;
        this.attrName = attrName;
        this.attrStart = attrStart;
        this.attrLength = attrLength;
        this.attrFlags = attrFlags;
        this.attributes = attributes;
        this.nsOwner = nsOwner;
        this.nsPrefix = nsPrefix;
        this.nsUri = nsUri;
        this.namespaces = namespaces;
        this.text = text;
        this.wideNode = wideNode;
        this.widePrefix = widePrefix;
        this.wideAttr = wideAttr;
        this.wideAttrPrefix = wideAttrPrefix;
        this.names = names;
        this.at = at;
        this.docNames = docNames;
        this.id = id;
        this.systemId = systemId;
        this.baseUri = baseUri;
        this.unparsedName = unparsedName;
        this.unparsedSystem = unparsedSystem;
        this.unparsedPublic = unparsedPublic;
        this.nodeOffset = nodeOffset;
        this.attrOffset = attrOffset;
        this.source = source;
        this.unescaped = unescaped;
        this.bytes = bytes;
    }

    /** The index of its IDs and ID references, built on the first call; two threads may both build it, to equal ends. */
    public Ids ids() {
        Ids i = ids;
        if (i == null) ids = i = Ids.of(this);
        return i;
    }

    /** The retained size, as charged. */
    public long bytes() { return bytes; }

    /** The number of times {@link #kept(Object)} found an index. */
    private long found;

    /** The index kept under {@code what} for the runs that share this tree, or null. */
    public synchronized Object kept(Object what) {
        Object index = kept == null ? null : kept.get(what);
        if (index != null) found++;
        return index;
    }

    /**
     * Keeps {@code index} under {@code what} for the runs that share this tree, unless one is kept there already or the
     * tree keeps {@link #MAX_KEPT} indexes. The index is complete and no longer written to.
     */
    public synchronized void keep(Object what, Object index) {
        if (kept == null) kept = new java.util.HashMap<>();
        if (kept.size() < MAX_KEPT) kept.putIfAbsent(what, index);
    }

    /** The number of indexes kept. */
    public synchronized int keptCount() { return kept == null ? 0 : kept.size(); }

    /** The number of times a run asked for a kept index and found one. */
    public synchronized long keptFound() { return found; }

    /**
     * The parts of {@code [from, to)} that {@code unescaped} (pairs of offsets, ascending) covers, as pairs of offsets from
     * {@code from}; null when it covers none.
     */
    public static int[] spans(int[] unescaped, int from, int to) {
        int lo = 0;
        int hi = unescaped.length / 2;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (unescaped[2 * mid + 1] <= from) lo = mid + 1; else hi = mid;
        }
        int n = 0;
        for (int i = lo; i < unescaped.length / 2 && unescaped[2 * i] < to; i++) n++;
        if (n == 0) return null;
        int[] out = new int[2 * n];
        for (int k = 0; k < n; k++) {
            out[2 * k] = Math.max(unescaped[2 * (lo + k)], from) - from;
            out[2 * k + 1] = Math.min(unescaped[2 * (lo + k) + 1], to) - from;
        }
        return out;
    }

    /** The kind of node {@code n}, bits 0–2. */
    public int kindOf(int n) { return kind[n] & 7; }

    // ----- names

    /**
     * The code of a program's name in this tree: the same code when it is below the tree's snapshot, otherwise the tree's
     * own code for the same namespace and local name, or −1 when no node of this tree has that name.
     */
    public int codeOf(int nameCode) {
        if (nameCode < at.names()) return nameCode;
        int u = uriCodeOf(names.uriCode(nameCode));
        int l = localCodeOf(names.localCode(nameCode));
        return docNames.findName(u, l);
    }

    /** {@link #codeOf} for a namespace code. */
    public int uriCodeOf(int uriCode) {
        if (uriCode < at.uris()) return uriCode;
        byte[] b = names.uriBytes(uriCode);
        return docNames.findUri(b, 0, b.length);
    }

    /** {@link #codeOf} for a local-name code. */
    public int localCodeOf(int localCode) {
        if (localCode < at.locals()) return localCode;
        byte[] b = names.localBytes(localCode);
        return docNames.findLocal(b, 0, b.length);
    }

    /** The name code of a name word. */
    public static int code(int word) { return word & 0xFFFFFF; }

    /** The prefix slot of a name word, 255 for a slot in the wide lists. */
    public static int slot(int word) { return word >>> 24; }

    public int uriCode(int word) { return docNames.uriCode(word & 0xFFFFFF); }

    public int localCode(int word) { return docNames.localCode(word & 0xFFFFFF); }

    public String uri(int word) { return docNames.uri(uriCode(word)); }

    public String local(int word) { return docNames.local(localCode(word)); }

    /** The prefix of a name word whose slot is below 255; "" for none. */
    public String prefix(int word) {
        int s = word >>> 24;
        if (s == WIDE) throw new IllegalArgumentException("the prefix of this word is in the wide list: use prefixOf(handle)");
        return docNames.prefix(s);
    }

    /** The full prefix slot of a node or attribute handle. */
    public int prefixSlot(int handle) {
        boolean attr = (handle & ATTRIBUTE) != 0;
        int i = handle & 0x3FFFFFFF;
        int s = (attr ? attrName[i] : name[i]) >>> 24;
        if (s != WIDE) return s;
        int[] keys = attr ? wideAttr : wideNode;
        int k = java.util.Arrays.binarySearch(keys, i);
        return k >= 0 ? (attr ? wideAttrPrefix : widePrefix)[k] : WIDE;
    }

    /** The prefix of a node or attribute handle; "" for none. */
    public String prefixOf(int handle) { return docNames.prefix(prefixSlot(handle)); }

    /** The prefix of a prefix slot of this tree. */
    public String prefixString(int slot) { return docNames.prefix(slot); }

    // ----- values

    /** The value of a text or comment node, of a PI's data, or of an attribute handle, as a string. */
    public String value(int handle) {
        if ((handle & ATTRIBUTE) != 0) {
            int a = handle & 0x3FFFFFFF;
            return new String(text, attrStart[a], attrLength[a], StandardCharsets.UTF_8);
        }
        int k = kind[handle] & 7;
        if (k == PI) {
            int o = data[handle];
            int len = text[o] & 0xFF | (text[o + 1] & 0xFF) << 8 | (text[o + 2] & 0xFF) << 16 | (text[o + 3] & 0xFF) << 24;
            return new String(text, o + 4, len, StandardCharsets.UTF_8);
        }
        if (k == TEXT || k == COMMENT) return new String(text, data[handle], name[handle], StandardCharsets.UTF_8);
        throw new IllegalArgumentException("node " + handle + " has no value of its own");
    }

    /** The namespace declarations of element {@code e}: their indexes from the first, found by binary search; −1 when none. */
    public int firstNamespace(int e) {
        if ((kind[e] & NS) == 0 || (kind[e] & 7) != ELEMENT) return -1;
        int lo = 0;
        int hi = namespaces - 1;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (nsOwner[mid] < e) lo = mid + 1; else hi = mid;
        }
        return lo < namespaces && nsOwner[lo] == e ? lo : -1;
    }

    // ----- positions of a module

    /** The line of a node or attribute of a module, from 1; −1 for a tree that is not a module. */
    public int line(int handle) {
        int o = offset(handle);
        if (o < 0) return -1;
        int[] ls = lines();
        int lo = 0;
        int hi = ls.length - 1;
        while (lo < hi) {
            int mid = (lo + hi + 1) >>> 1;
            if (ls[mid] <= o) lo = mid; else hi = mid - 1;
        }
        return lo + 1;
    }

    /** The column of a node or attribute of a module, from 1, in characters; −1 for a tree that is not a module. */
    public int column(int handle) {
        int o = offset(handle);
        if (o < 0) return -1;
        int[] ls = lines();
        int l = line(handle) - 1;
        int col = 1;
        for (int i = ls[l]; i < o; i++) if ((source[i] & 0xC0) != 0x80) col++;
        return col;
    }

    private int offset(int handle) {
        if (nodeOffset == null) return -1;
        if ((handle & ATTRIBUTE) != 0) return attrOffset[handle & 0x3FFFFFFF];
        return handle == 0 ? 0 : nodeOffset[handle];
    }

    private int[] lines() {
        int[] ls = lineStarts;
        if (ls != null) return ls;
        int n = 1;
        for (int i = 0; i < source.length; i++) {
            if (source[i] == '\n' || source[i] == '\r' && (i + 1 == source.length || source[i + 1] != '\n')) n++;
        }
        ls = new int[n];
        n = 1;
        for (int i = 0; i < source.length; i++) {
            if (source[i] == '\n' || source[i] == '\r' && (i + 1 == source.length || source[i + 1] != '\n')) ls[n++] = i + 1;
        }
        lineStarts = ls;
        return ls;
    }
}
