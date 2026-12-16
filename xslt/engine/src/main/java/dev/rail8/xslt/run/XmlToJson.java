package dev.rail8.xslt.run;

import dev.rail8.xslt.tree.Names;
import dev.rail8.xslt.tree.Tree;
import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.BooleanValue;
import dev.rail8.xslt.xdm.BuiltInType;
import dev.rail8.xslt.xdm.DoubleValue;
import dev.rail8.xslt.xdm.Items;
import dev.rail8.xslt.xdm.NodeItem;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.StringValue;
import dev.rail8.xslt.xdm.XdmError;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;

/**
 * {@code fn:xml-to-json} (F&O 3.1 §17.5.4): the JSON text of a node in the XML representation of JSON. It walks the tree's
 * nodes in document order with its own stack, so nesting as deep as the tree goes needs no Java stack, and writes UTF-8
 * as it goes. FOJS0006 when the node is not valid against the schema of the representation, FOJS0007 for a string or key
 * marked escaped that holds a backslash of no JSON escape.
 */
final class XmlToJson {

    private static final Coerce BOOLEAN = new Coerce(Library.type("xs:boolean"), false);
    private static final byte[] NS = JsonFunctions.NS.getBytes(StandardCharsets.US_ASCII);
    private static final byte[] HEX = "0123456789ABCDEF".getBytes(StandardCharsets.US_ASCII);
    private static final int MAP = 1, ARRAY = 2, STRING = 3, NUMBER = 4, BOOLEAN_KIND = 5, NULL = 6;
    private static final int SMALL_MAP = 8;

    private final Tree t;
    private final Run run;
    private final boolean indent;
    private final int at;
    private final int map, array, string, number, bool, none, key, escaped, escapedKey, ns;

    private byte[] out = new byte[256];
    private int n;

    /** The containers open, innermost last: the element, whether a map, and its members so far. */
    private int[] element = new int[16];
    private boolean[] isMap = new boolean[16];
    private int[] members = new int[16];
    private int depth;

    /** The keys of the maps open, unescaped, in UTF-8: each key a range of {@code keyBytes}; a map's keys start at {@code keyFrom}. */
    private byte[] keyBytes = new byte[256];
    private int keyBytesTop;
    private int[] keyOff = new int[16];
    private int[] keyLen = new int[16];
    private int keyTop;
    private int[] keyFrom = new int[16];
    private final ArrayList<HashSet<String>> keySets = new ArrayList<>();

    /** The text of a value split over more than one text node, joined. */
    private byte[] joined = new byte[64];

    private XmlToJson(Tree t, Run run, boolean indent, int at) {
        this.t = t;
        this.run = run;
        this.indent = indent;
        this.at = at;
        int u = t.docNames.findUri(NS, 0, NS.length);
        map = name(u, "map");
        array = name(u, "array");
        string = name(u, "string");
        number = name(u, "number");
        bool = name(u, "boolean");
        none = name(u, "null");
        key = name(Names.NO_NAMESPACE, "key");
        escaped = name(Names.NO_NAMESPACE, "escaped");
        escapedKey = name(Names.NO_NAMESPACE, "escaped-key");
        ns = u;
    }

    private int name(int uri, String local) {
        byte[] l = local.getBytes(StandardCharsets.US_ASCII);
        return t.docNames.findName(uri, t.docNames.findLocal(l, 0, l.length));
    }

    /** {@code fn:xml-to-json} of {@code node}, with the options {@code options} or none. */
    static Sequence apply(Sequence node, Sequence options, Ctx c, int at) {
        boolean indent = false;
        if (options != null) {
            Sequence v = Functions.map(options).get(StringValue.of("indent"));
            if (v != null) indent = ((BooleanValue) BOOLEAN.apply(v, c, "XPTY0004", at).first()).value();
        }
        if (node.isEmpty()) return Items.EMPTY;
        NodeItem item = (NodeItem) node.first();
        Tree t = item.tree();
        int k = item.kind();
        int e;
        if (k == NodeItem.DOCUMENT) {
            e = -1;
            int h = item.handle();
            for (int i = h + 1, to = t.end[h]; i < to; i = next(t, i)) {
                int kind = t.kindOf(i);
                if (kind == Tree.ELEMENT) {
                    if (e >= 0) throw invalid("a document node holds more than one element", at);
                    e = i;
                } else if (kind == Tree.TEXT) {
                    throw invalid("a document node holds text", at);
                }
            }
            if (e < 0) throw invalid("a document node holds no element", at);
        } else if (k == NodeItem.ELEMENT) {
            e = item.handle();
        } else {
            throw invalid("only a document or an element node has a JSON form", at);
        }
        c.run.charge(1 + t.end[e] - e);
        XmlToJson w = new XmlToJson(t, c.run, indent, at);
        w.write(e);
        c.run.chargeBuilt(40 + 2L * w.n);
        return StringValue.of(new String(w.out, 0, w.n, StandardCharsets.UTF_8));
    }

    /** The node after {@code i} and all it holds. */
    private static int next(Tree t, int i) { return t.kindOf(i) == Tree.ELEMENT ? t.end[i] : i + 1; }

    private void write(int top) {
        value(top, true);
        int i = depth > 0 ? top + 1 : next(t, top);
        while (depth > 0) {
            int d = depth - 1;
            if (i >= t.end[element[d]]) {
                close();
                continue;
            }
            int kind = t.kindOf(i);
            if (kind == Tree.ELEMENT) {
                int open = depth;
                value(i, false);
                // a map or an array goes on with its members
                if (depth > open) {
                    i++;
                    continue;
                }
            } else if (kind == Tree.TEXT && (t.kind[i] & Tree.WS) == 0) {
                throw invalid("a " + (isMap[d] ? "map" : "array") + " holds text other than whitespace", at);
            }
            i = next(t, i);
        }
    }

    /** Writes the element {@code e}: a whole scalar, or the start of a map or array whose members come next. */
    private void value(int e, boolean top) {
        int code = Tree.code(t.name[e]);
        int kind = code == map ? MAP : code == array ? ARRAY : code == string ? STRING : code == number ? NUMBER
                : code == bool ? BOOLEAN_KIND : code == none ? NULL : 0;
        if (kind == 0 || code < 0) throw invalid("the element " + t.local(t.name[e]) + " is not one of the representation", at);
        boolean inMap = !top && isMap[depth - 1];
        int keyAttr = -1;
        int escapedKeyAttr = -1;
        int escapedAttr = -1;
        int a = t.data[e];
        if (a >= 0) {
            for (; a < t.attributes && t.attrOwner[a] == e; a++) {
                int an = Tree.code(t.attrName[a]);
                if (an == key && an >= 0) {
                    keyAttr = a;
                } else if (an == escapedKey && an >= 0) {
                    escapedKeyAttr = a;
                } else if (an == escaped && an >= 0) {
                    escapedAttr = a;
                } else {
                    int u = t.uriCode(t.attrName[a]);
                    if (u == Names.NO_NAMESPACE || u == ns) {
                        throw invalid("the attribute " + t.local(t.attrName[a]) + " is not one of the representation", at);
                    }
                }
            }
        }
        if (!top) {
            if (inMap) {
                if (keyAttr < 0) throw invalid("a member of a map has no key", at);
            } else if (keyAttr >= 0 || escapedKeyAttr >= 0) {
                throw invalid("a member of an array has a key", at);
            }
        }
        // escaped counts only on a string: on another kind of element it is ignored when that element is the one given,
        // and an error inside a map or an array
        if (escapedAttr >= 0 && kind != STRING && !top) throw invalid("only a string may be escaped", at);
        boolean esc = escapedAttr >= 0 && kind == STRING && flag(escapedAttr);
        if (!top) {
            int d = depth - 1;
            if (members[d]++ > 0) put(',');
            newline(depth);
            if (inMap) {
                boolean escKey = escapedKeyAttr >= 0 && flag(escapedKeyAttr);
                int off = t.attrStart[keyAttr];
                int len = t.attrLength[keyAttr];
                addKey(off, len, escKey);
                string(t.text, off, len, escKey);
                put(':');
                if (indent) put(' ');
            }
        }
        switch (kind) {
            case MAP, ARRAY -> open(e, kind == MAP);
            case NULL -> {
                for (int i = e + 1; i < t.end[e]; i = next(t, i)) {
                    int k = t.kindOf(i);
                    if (k == Tree.ELEMENT || k == Tree.TEXT) throw invalid("null holds content", at);
                }
                put("null");
            }
            default -> {
                int len = text(e);
                byte[] b = joinedFrom;
                int off = joinedOff;
                if (kind == STRING) {
                    string(b, off, len, esc);
                } else if (kind == NUMBER) {
                    number(b, off, len);
                } else {
                    put((Boolean) cast(b, off, len, BuiltInType.BOOLEAN) ? "true" : "false");
                }
            }
        }
    }

    /** Where the last {@link #text} is: a range of the tree's text or of {@link #joined}. */
    private byte[] joinedFrom;
    private int joinedOff;

    /** The text of a scalar element: FOJS0006 when it holds an element. Its length; its bytes at {@link #joinedFrom}. */
    private int text(int e) {
        int first = -1;
        int count = 0;
        int len = 0;
        for (int i = e + 1, to = t.end[e]; i < to; i = next(t, i)) {
            int k = t.kindOf(i);
            if (k == Tree.ELEMENT) throw invalid("a " + t.local(t.name[e]) + " holds an element", at);
            if (k != Tree.TEXT) continue;
            if (count++ == 0) first = i;
            len += t.name[i];
        }
        if (count <= 1) {
            joinedFrom = t.text;
            joinedOff = count == 0 ? 0 : t.data[first];
            return len;
        }
        if (joined.length < len) joined = new byte[Math.max(len, 2 * joined.length)];
        int p = 0;
        for (int i = first, to = t.end[e]; i < to; i = next(t, i)) {
            if (t.kindOf(i) != Tree.TEXT) continue;
            System.arraycopy(t.text, t.data[i], joined, p, t.name[i]);
            p += t.name[i];
        }
        joinedFrom = joined;
        joinedOff = 0;
        return len;
    }

    private boolean flag(int attr) {
        return (Boolean) cast(t.text, t.attrStart[attr], t.attrLength[attr], BuiltInType.BOOLEAN);
    }

    /** The value of these bytes cast to {@code type}: a Boolean or a Double; FOJS0006 when it cannot be cast. */
    private Object cast(byte[] b, int off, int len, BuiltInType type) {
        AtomicValue v;
        try {
            v = Casts.cast(StringValue.of(new String(b, off, len, StandardCharsets.UTF_8)), type, null, at);
        } catch (XdmError ex) {
            throw invalid("\"" + new String(b, off, len, StandardCharsets.UTF_8) + "\" is not an " + type, at);
        }
        return v instanceof BooleanValue bv ? (Object) bv.value() : (Object) ((DoubleValue) v).value();
    }

    private void open(int e, boolean isMap) {
        if (depth == element.length) {
            int cap = depth * 2;
            element = Arrays.copyOf(element, cap);
            this.isMap = Arrays.copyOf(this.isMap, cap);
            members = Arrays.copyOf(members, cap);
            keyFrom = Arrays.copyOf(keyFrom, cap);
        }
        element[depth] = e;
        this.isMap[depth] = isMap;
        members[depth] = 0;
        keyFrom[depth] = keyTop;
        depth++;
        put(isMap ? '{' : '[');
    }

    private void close() {
        int d = --depth;
        if (members[d] > 0) newline(d);
        put(isMap[d] ? '}' : ']');
        if (isMap[d]) {
            keyTop = keyFrom[d];
            keyBytesTop = keyTop == 0 ? 0 : keyOff[keyTop - 1] + keyLen[keyTop - 1];
            if (d < keySets.size()) keySets.set(d, null);
        }
    }

    private void newline(int level) {
        if (!indent) return;
        put('\n');
        for (int k = 0; k < level; k++) {
            put(' ');
            put(' ');
        }
    }

    // ----- keys

    /** Adds the key at {@code text[off, off + len)} to the innermost map: FOJS0006 when the map has it already. */
    private void addKey(int off, int len, boolean esc) {
        int start = keyBytesTop;
        if (esc) {
            unescape(t.text, off, len);
        } else {
            room(len);
            System.arraycopy(t.text, off, keyBytes, keyBytesTop, len);
            keyBytesTop += len;
        }
        int klen = keyBytesTop - start;
        int from = keyFrom[depth - 1];
        int count = keyTop - from;
        if (count < SMALL_MAP) {
            for (int k = from; k < keyTop; k++) {
                if (keyLen[k] == klen && Arrays.equals(keyBytes, keyOff[k], keyOff[k] + klen, keyBytes, start, start + klen)) {
                    throw duplicate(start, klen);
                }
            }
        } else {
            HashSet<String> set = keySet();
            if (set.isEmpty()) {
                for (int k = from; k < keyTop; k++) set.add(new String(keyBytes, keyOff[k], keyLen[k], StandardCharsets.ISO_8859_1));
            }
            if (!set.add(new String(keyBytes, start, klen, StandardCharsets.ISO_8859_1))) throw duplicate(start, klen);
        }
        if (keyTop == keyOff.length) {
            keyOff = Arrays.copyOf(keyOff, keyTop * 2);
            keyLen = Arrays.copyOf(keyLen, keyTop * 2);
        }
        keyOff[keyTop] = start;
        keyLen[keyTop++] = klen;
    }

    private XdmError duplicate(int start, int len) {
        return invalid("the key \"" + new String(keyBytes, start, len, StandardCharsets.UTF_8) + "\" is in a map twice", at);
    }

    private HashSet<String> keySet() {
        int d = depth - 1;
        while (keySets.size() <= d) keySets.add(null);
        HashSet<String> s = keySets.get(d);
        if (s == null) keySets.set(d, s = new HashSet<>());
        return s;
    }

    private void room(int len) {
        if (keyBytesTop + len > keyBytes.length) keyBytes = Arrays.copyOf(keyBytes, Math.max(keyBytesTop + len, 2 * keyBytes.length));
    }

    /** The key {@code b[off, off + len)}, its escapes expanded, appended to {@code keyBytes} as code units of UTF-8. */
    private void unescape(byte[] b, int off, int len) {
        int to = off + len;
        for (int i = off; i < to; i++) {
            byte x = b[i];
            if (x != '\\') {
                room(1);
                keyBytes[keyBytesTop++] = x;
                continue;
            }
            int unit = escape(b, i, to);
            i += b[i + 1] == 'u' ? 5 : 1;
            room(3);
            if (unit < 0x80) {
                keyBytes[keyBytesTop++] = (byte) unit;
            } else if (unit < 0x800) {
                keyBytes[keyBytesTop++] = (byte) (0xC0 | unit >> 6);
                keyBytes[keyBytesTop++] = (byte) (0x80 | unit & 0x3F);
            } else if (Character.isHighSurrogate((char) unit) && i + 6 < to && b[i + 1] == '\\' && b[i + 2] == 'u'
                    && Character.isLowSurrogate((char) escape(b, i + 1, to))) {
                int cp = Character.toCodePoint((char) unit, (char) escape(b, i + 1, to));
                i += 6;
                room(4);
                keyBytes[keyBytesTop++] = (byte) (0xF0 | cp >> 18);
                keyBytes[keyBytesTop++] = (byte) (0x80 | cp >> 12 & 0x3F);
                keyBytes[keyBytesTop++] = (byte) (0x80 | cp >> 6 & 0x3F);
                keyBytes[keyBytesTop++] = (byte) (0x80 | cp & 0x3F);
            } else {
                keyBytes[keyBytesTop++] = (byte) (0xE0 | unit >> 12);
                keyBytes[keyBytesTop++] = (byte) (0x80 | unit >> 6 & 0x3F);
                keyBytes[keyBytesTop++] = (byte) (0x80 | unit & 0x3F);
            }
        }
        // a raw supplementary character and the same written as an escaped pair compare equal: both are UTF-8 here
    }

    /** The code unit of the JSON escape at {@code b[i]}, a backslash: FOJS0007 when it is not one. */
    private int escape(byte[] b, int i, int to) {
        if (i + 1 >= to) throw unescapable();
        switch (b[i + 1]) {
            case '"': return '"';
            case '\\': return '\\';
            case '/': return '/';
            case 'b': return '\b';
            case 'f': return '\f';
            case 'n': return '\n';
            case 'r': return '\r';
            case 't': return '\t';
            case 'u': {
                if (i + 6 > to) throw unescapable();
                int v = 0;
                for (int k = i + 2; k < i + 6; k++) {
                    int d = hex(b[k]);
                    if (d < 0) throw unescapable();
                    v = v << 4 | d;
                }
                return v;
            }
            default: throw unescapable();
        }
    }

    private static int hex(byte x) {
        if (x >= '0' && x <= '9') return x - '0';
        if (x >= 'a' && x <= 'f') return x - 'a' + 10;
        if (x >= 'A' && x <= 'F') return x - 'A' + 10;
        return -1;
    }

    private XdmError unescapable() {
        return Errors.dynamic("FOJS0007", "a string marked escaped holds a backslash of no JSON escape", at);
    }

    // ----- values

    /**
     * A JSON string of the UTF-8 {@code b[off, off + len)}: quotes, backslashes, solidi and control characters escaped;
     * when {@code esc}, the JSON escapes it holds kept as they are, after a check of each.
     */
    private void string(byte[] b, int off, int len, boolean esc) {
        put('"');
        room0(6L * len + 1);
        byte[] o = out;
        int p = n;
        int to = off + len;
        for (int i = off; i < to; i++) {
            int x = b[i];
            if (x < 0) {
                // UTF-8 of U+0080 to U+009F is C2 80 to C2 9F
                int next = i + 1 < to ? b[i + 1] & 0xFF : 0;
                if (x == (byte) 0xC2 && next >= 0x80 && next <= 0x9F) {
                    p = unicode(o, p, next);
                    i++;
                } else {
                    o[p++] = (byte) x;
                }
                continue;
            }
            if (x >= 0x20 && x != '"' && x != '\\' && x != '/' && x != 0x7F) {
                o[p++] = (byte) x;
                continue;
            }
            switch (x) {
                case '"' -> { o[p++] = '\\'; o[p++] = '"'; }
                case '/' -> { o[p++] = '\\'; o[p++] = '/'; }
                case '\\' -> {
                    if (esc) {
                        escape(b, i, to);
                        int width = b[i + 1] == 'u' ? 6 : 2;
                        System.arraycopy(b, i, o, p, width);
                        p += width;
                        i += width - 1;
                    } else {
                        o[p++] = '\\';
                        o[p++] = '\\';
                    }
                }
                case '\b' -> { o[p++] = '\\'; o[p++] = 'b'; }
                case '\f' -> { o[p++] = '\\'; o[p++] = 'f'; }
                case '\n' -> { o[p++] = '\\'; o[p++] = 'n'; }
                case '\r' -> { o[p++] = '\\'; o[p++] = 'r'; }
                case '\t' -> { o[p++] = '\\'; o[p++] = 't'; }
                default -> p = unicode(o, p, x);
            }
        }
        n = p;
        put('"');
    }

    private static int unicode(byte[] o, int p, int ch) {
        o[p++] = '\\';
        o[p++] = 'u';
        o[p++] = '0';
        o[p++] = '0';
        o[p++] = HEX[ch >> 4];
        o[p++] = HEX[ch & 15];
        return p;
    }

    /**
     * A number: the canonical {@code xs:string} of its {@code xs:double}. A decimal of at most 15 digits, in the range the
     * canonical form writes without an exponent, is that form already and is copied.
     */
    private void number(byte[] b, int off, int len) {
        if (canonical(b, off, len)) {
            room0(len);
            System.arraycopy(b, off, out, n, len);
            n += len;
            return;
        }
        double d = (Double) cast(b, off, len, BuiltInType.DOUBLE);
        if (Double.isNaN(d) || Double.isInfinite(d)) throw invalid("a number is not finite", at);
        put(DoubleValue.of(d).stringValue());
    }

    /**
     * Whether these bytes are the canonical form of the double they write: {@code -?(0|[1-9][0-9]{0,5})(\.[0-9]*[1-9])?}
     * of at most 15 significant digits, at least 0.000001 apart from zero.
     */
    static boolean canonical(byte[] b, int off, int len) {
        int i = off;
        int to = off + len;
        if (i < to && b[i] == '-') i++;
        int intStart = i;
        while (i < to && b[i] >= '0' && b[i] <= '9') i++;
        int intDigits = i - intStart;
        if (intDigits == 0 || intDigits > 6 || intDigits > 1 && b[intStart] == '0') return false;
        if (i == to) return true;
        if (b[i] != '.' || i + 1 == to) return false;
        int fracStart = ++i;
        while (i < to && b[i] >= '0' && b[i] <= '9') i++;
        if (i != to || b[to - 1] == '0') return false;
        boolean zero = intDigits == 1 && b[intStart] == '0';
        int significant = zero ? 0 : intDigits;
        int leading = 0;
        if (zero) {
            while (fracStart + leading < to && b[fracStart + leading] == '0') leading++;
            if (leading > 5) return false;
        }
        significant += to - fracStart - leading;
        return significant <= 15;
    }

    /** Room for {@code len} more bytes of output; a growth is charged as bytes built and as fuel before it is made. */
    private void room0(long len) {
        if (out.length - n < len) {
            long size = Math.max(n + len, 2L * out.length);
            run.chargeBuilt(size - out.length);
            run.charge((size - out.length) / 4);
            out = Arrays.copyOf(out, (int) size);
        }
    }

    private void put(char ch) {
        if (n == out.length) room0(1);
        out[n++] = (byte) ch;
    }

    private void put(String ascii) {
        room0(ascii.length());
        for (int k = 0; k < ascii.length(); k++) out[n++] = (byte) ascii.charAt(k);
    }

    private static XdmError invalid(String why, int at) {
        return Errors.dynamic("FOJS0006", "the node is not in the XML representation of JSON: " + why, at);
    }
}
