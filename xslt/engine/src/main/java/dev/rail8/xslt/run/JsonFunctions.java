package dev.rail8.xslt.run;

import dev.rail8.xslt.tree.Tree;
import dev.rail8.xslt.xdm.ArrayItem;
import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.BooleanValue;
import dev.rail8.xslt.xdm.DoubleValue;
import dev.rail8.xslt.xdm.FunctionItem;
import dev.rail8.xslt.xdm.Items;
import dev.rail8.xslt.xdm.MapItem;
import dev.rail8.xslt.xdm.NodeItem;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.StringValue;
import dev.rail8.xslt.xml.TreeWriter;
import dev.rail8.xslt.xml.XmlRuntime;
import dev.rail8.xslt.xml.XmlScanner;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static dev.rail8.xslt.run.Functions.map;
import static dev.rail8.xslt.run.Functions.str;

/**
 * {@code fn:parse-json} and {@code fn:json-to-xml} (F&O 3.1 §17.5.1, §17.5.3): their options, and what they build from
 * what {@link JsonReader} reads.
 */
final class JsonFunctions {

    /** The namespace of the XML representation of JSON. */
    static final String NS = "http://www.w3.org/2005/xpath-functions";

    private static final Coerce BOOLEAN = new Coerce(Library.type("xs:boolean"), false);
    private static final Coerce STRING = new Coerce(Library.type("xs:string"), false);
    private static final Coerce FALLBACK = new Coerce(Library.type("function(xs:string) as xs:string"), false);
    private static final JsonReader.Options PARSE_DEFAULTS = new JsonReader.Options(false, JsonReader.Duplicates.USE_FIRST, false, null);
    private static final JsonReader.Options XML_DEFAULTS = new JsonReader.Options(false, JsonReader.Duplicates.RETAIN, false, null);

    private JsonFunctions() { }

    /** {@code fn:parse-json}: maps, arrays, strings, doubles, booleans and empty sequences. */
    static Sequence parseJson(Sequence text, Sequence options, Ctx c, int at) {
        JsonReader.Options o = options == null ? PARSE_DEFAULTS : options(options, false, c, at);
        if (text.isEmpty()) return Items.EMPTY;
        String s = str(text);
        c.run.charge(1 + s.length() / 4);
        ToXdm sink = new ToXdm(c);
        JsonReader.read(s, o, c, at, sink);
        return sink.result();
    }

    /** {@code fn:json-to-xml}: a new document in the XML representation of JSON, whose base URI is the static base URI. */
    static Sequence jsonToXml(Sequence text, Sequence options, Ctx c, int at) {
        JsonReader.Options o = options == null ? XML_DEFAULTS : options(options, true, c, at);
        if (text.isEmpty()) return Items.EMPTY;
        String s = str(text);
        c.run.charge(1 + s.length() / 4);
        XmlRuntime rt = c.env.xml();
        TreeWriter w = TreeWriter.fresh(rt, rt.names().snapshot(), Math.max(16, s.length() / 8), c.run.xmlMeter());
        ToTree sink = new ToTree(w);
        JsonReader.read(s, o, c, at, sink);
        Tree t = w.finish(c.env.staticBaseUri());
        return NodeItem.of(t, 0);
    }

    /**
     * The options of a reading, each converted as the option parameter conventions say: XPTY0004 when one cannot be,
     * FOJS0005 for a value or a combination the function does not take. Keys it does not know are ignored.
     */
    private static JsonReader.Options options(Sequence options, boolean toXml, Ctx c, int at) {
        MapItem m = map(options);
        boolean liberal = flag(m, "liberal", c, at);
        boolean escape = flag(m, "escape", c, at);
        boolean validate = toXml && flag(m, "validate", c, at);
        JsonReader.Duplicates duplicates = toXml ? validate ? JsonReader.Duplicates.REJECT : JsonReader.Duplicates.RETAIN
                : JsonReader.Duplicates.USE_FIRST;
        Sequence d = m.get(StringValue.of("duplicates"));
        if (d != null) {
            String v = ((StringValue) STRING.apply(d, c, "XPTY0004", at).first()).value();
            duplicates = switch (v) {
                case "reject" -> JsonReader.Duplicates.REJECT;
                case "use-first" -> JsonReader.Duplicates.USE_FIRST;
                case "use-last" -> toXml ? null : JsonReader.Duplicates.USE_LAST;
                case "retain" -> toXml ? JsonReader.Duplicates.RETAIN : null;
                default -> null;
            };
            if (duplicates == null) throw Errors.dynamic("FOJS0005", "the duplicates option \"" + v + "\" is not one this function takes", at);
        }
        FunctionItem fallback = null;
        Sequence f = m.get(StringValue.of("fallback"));
        if (f != null) fallback = (FunctionItem) FALLBACK.apply(f, c, "XPTY0004", at).first();
        if (escape && fallback != null) throw Errors.dynamic("FOJS0005", "the options escape and fallback do not go together", at);
        // the typed result validation gives needs the schema of the XML representation, which this processor does not
        // have; it says so before it looks at duplicates=retain, which validation would reject with FOJS0005
        if (validate) throw Errors.dynamic("FOJS0004", "this processor cannot validate the result of json-to-xml", at);
        return new JsonReader.Options(liberal, duplicates, escape, fallback);
    }

    private static boolean flag(MapItem m, String key, Ctx c, int at) {
        Sequence v = m.get(StringValue.of(key));
        return v != null && ((BooleanValue) BOOLEAN.apply(v, c, "XPTY0004", at).first()).value();
    }

    /** Builds the values of {@code fn:parse-json} on one stack: a container's members above where it started. */
    private static final class ToXdm implements JsonReader.Sink {

        private final Ctx c;
        private Sequence[] values = new Sequence[64];
        private AtomicValue[] keys = new AtomicValue[64];
        private int top;

        /** For each container open: where its members start, the key of its next entry, and which entry that replaces. */
        private int[] start = new int[16];
        private boolean[] object = new boolean[16];
        private AtomicValue[] key = new AtomicValue[16];
        private int[] replaces = new int[16];
        private int depth;

        private final StringValue[] keyCache = new StringValue[256];

        ToXdm(Ctx c) { this.c = c; }

        Sequence result() { return values[0]; }

        private void open(boolean isObject) {
            if (depth == start.length) {
                int n = depth * 2;
                start = Arrays.copyOf(start, n);
                object = Arrays.copyOf(object, n);
                key = Arrays.copyOf(key, n);
                replaces = Arrays.copyOf(replaces, n);
            }
            start[depth] = top;
            object[depth] = isObject;
            depth++;
        }

        private void push(Sequence v) {
            if (depth > 0 && object[depth - 1]) {
                int d = depth - 1;
                if (replaces[d] >= 0) {
                    values[start[d] + replaces[d]] = v;
                    return;
                }
                if (top == values.length) grow();
                keys[top] = key[d];
            } else if (top == values.length) {
                grow();
            }
            values[top++] = v;
        }

        private void grow() {
            values = Arrays.copyOf(values, top * 2);
            keys = Arrays.copyOf(keys, top * 2);
        }

        @Override
        public void startArray() { open(false); }

        @Override
        public void endArray() {
            int from = start[--depth];
            int n = top - from;
            c.run.chargeBuilt(32 + 8L * n);
            ArrayItem a = ArrayItem.of(values, from, top);
            Arrays.fill(values, from, top, null);
            top = from;
            push(a);
        }

        @Override
        public void startObject() { open(true); }

        @Override
        public void endObject() {
            int from = start[--depth];
            int n = top - from;
            c.run.chargeBuilt(32 + 40L * n);
            MapItem m = MapItem.ofDistinct(keys, values, from, top);
            Arrays.fill(values, from, top, null);
            Arrays.fill(keys, from, top, null);
            top = from;
            push(m);
        }

        @Override
        public void key(String k, char[] a, int off, int len, boolean escaped, int replace) {
            int slot = k.hashCode() & (keyCache.length - 1);
            StringValue v = keyCache[slot];
            if (v == null || !v.value().equals(k)) {
                c.run.chargeBuilt(40 + 2L * len);
                keyCache[slot] = v = StringValue.of(k);
            }
            key[depth - 1] = v;
            replaces[depth - 1] = replace;
        }

        @Override
        public void string(char[] a, int off, int len, boolean escaped) {
            c.run.chargeBuilt(40 + 2L * len);
            push(StringValue.of(new String(a, off, len)));
        }

        @Override
        public void number(char[] a, int off, int len) {
            c.run.chargeBuilt(16);
            push(DoubleValue.of(JsonReader.toDouble(a, off, len)));
        }

        @Override
        public void bool(boolean value) { push(BooleanValue.of(value)); }

        @Override
        public void none() { push(Items.EMPTY); }
    }

    /** Writes the XML representation of JSON: one element for each value, under a document node. */
    private static final class ToTree implements JsonReader.Sink {

        private static final byte[] TRUE = "true".getBytes(StandardCharsets.US_ASCII);
        private static final byte[] FALSE = "false".getBytes(StandardCharsets.US_ASCII);

        private final TreeWriter w;
        private final int map, array, string, number, bool, none, key, escaped, escapedKey, ns;
        private boolean root = true;

        /** The key of the next element, in UTF-8, when there is one. */
        private boolean keyed;
        private byte[] keyBytes = new byte[64];
        private int keyLen;
        private int keyFlags;
        private boolean keyEscaped;

        private byte[] utf8 = new byte[256];
        private int utf8Len;
        private int utf8Flags;

        ToTree(TreeWriter w) {
            this.w = w;
            byte[] u = NS.getBytes(StandardCharsets.US_ASCII);
            map = name(u, "map");
            array = name(u, "array");
            string = name(u, "string");
            number = name(u, "number");
            bool = name(u, "boolean");
            none = name(u, "null");
            byte[] noNs = new byte[0];
            key = name(noNs, "key");
            escaped = name(noNs, "escaped");
            escapedKey = name(noNs, "escaped-key");
            ns = w.uri(u, 0, u.length);
            w.document();
        }

        private int name(byte[] uri, String local) {
            byte[] l = local.getBytes(StandardCharsets.US_ASCII);
            return w.name(uri, 0, uri.length, l, 0, l.length);
        }

        private void start(int name) {
            w.startElement(name, 0, 0);
            if (root) {
                w.namespace(0, ns);
                root = false;
            }
            if (keyed) {
                if (keyEscaped) w.attribute(escapedKey, 0, TRUE, 0, TRUE.length, XmlScanner.A_ASCII);
                w.attribute(key, 0, keyBytes, 0, keyLen, keyFlags);
                keyed = false;
            }
        }

        /** {@code a[off, off + len)} in UTF-8 in {@code utf8}, with the scanner's flags for whitespace and ASCII. */
        private void encode(char[] a, int off, int len) {
            if (utf8.length < 3 * len) utf8 = new byte[Math.max(3 * len, 2 * utf8.length)];
            byte[] b = utf8;
            int n = 0;
            boolean ascii = true;
            boolean ws = true;
            for (int i = off, to = off + len; i < to; i++) {
                char ch = a[i];
                if (ch < 0x80) {
                    b[n++] = (byte) ch;
                    if (ws && ch != ' ' && ch != '\n' && ch != '\r' && ch != '\t') ws = false;
                    continue;
                }
                ascii = false;
                ws = false;
                if (ch < 0x800) {
                    b[n++] = (byte) (0xC0 | ch >> 6);
                    b[n++] = (byte) (0x80 | ch & 0x3F);
                } else if (Character.isHighSurrogate(ch) && i + 1 < to && Character.isLowSurrogate(a[i + 1])) {
                    int cp = Character.toCodePoint(ch, a[++i]);
                    b[n++] = (byte) (0xF0 | cp >> 18);
                    b[n++] = (byte) (0x80 | cp >> 12 & 0x3F);
                    b[n++] = (byte) (0x80 | cp >> 6 & 0x3F);
                    b[n++] = (byte) (0x80 | cp & 0x3F);
                } else {
                    char x = Character.isSurrogate(ch) ? '\uFFFD' : ch;
                    b[n++] = (byte) (0xE0 | x >> 12);
                    b[n++] = (byte) (0x80 | x >> 6 & 0x3F);
                    b[n++] = (byte) (0x80 | x & 0x3F);
                }
            }
            utf8Len = n;
            utf8Flags = (ws ? XmlScanner.F_WS : 0) | (ascii ? XmlScanner.F_ASCII : 0);
        }

        @Override
        public void startArray() { start(array); }

        @Override
        public void endArray() { w.endElement(); }

        @Override
        public void startObject() { start(map); }

        @Override
        public void endObject() { w.endElement(); }

        @Override
        public void key(String k, char[] a, int off, int len, boolean isEscaped, int replaces) {
            encode(a, off, len);
            if (keyBytes.length < utf8Len) keyBytes = new byte[Math.max(utf8Len, 2 * keyBytes.length)];
            System.arraycopy(utf8, 0, keyBytes, 0, utf8Len);
            keyLen = utf8Len;
            keyFlags = (utf8Flags & XmlScanner.F_ASCII) != 0 ? XmlScanner.A_ASCII : 0;
            keyEscaped = isEscaped;
            keyed = true;
        }

        @Override
        public void string(char[] a, int off, int len, boolean isEscaped) {
            start(string);
            if (isEscaped) w.attribute(escaped, 0, TRUE, 0, TRUE.length, XmlScanner.A_ASCII);
            encode(a, off, len);
            w.text(utf8, 0, utf8Len, utf8Flags, false);
            w.endElement();
        }

        @Override
        public void number(char[] a, int off, int len) {
            start(number);
            encode(a, off, len);
            w.text(utf8, 0, utf8Len, utf8Flags, false);
            w.endElement();
        }

        @Override
        public void bool(boolean value) {
            start(bool);
            byte[] b = value ? TRUE : FALSE;
            w.text(b, 0, b.length, XmlScanner.F_ASCII, false);
            w.endElement();
        }

        @Override
        public void none() {
            start(none);
            w.endElement();
        }
    }
}
