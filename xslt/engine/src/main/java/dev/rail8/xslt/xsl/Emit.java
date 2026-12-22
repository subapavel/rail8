package dev.rail8.xslt.xsl;

import dev.rail8.xslt.run.Ctx;
import dev.rail8.xslt.run.Values;
import dev.rail8.xslt.ser.Serializer;
import dev.rail8.xslt.tree.Tree;
import dev.rail8.xslt.xdm.ArrayItem;
import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.FunctionItem;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.Items;
import dev.rail8.xslt.xdm.NodeItem;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceIterator;
import dev.rail8.xslt.xdm.XdmError;
import dev.rail8.xslt.xml.TreeWriter;
import dev.rail8.xslt.xml.XmlRuntime;
import dev.rail8.xslt.xml.XmlScanner;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Where instructions write what they make: nodes as events, and items. {@link Content} builds the content of a document
 * or an element into a tree; {@link Collect} gathers a sequence of items, each node it is given the events of becoming a
 * tree of its own.
 */
abstract class Emit {

    abstract void startDocument(int at);

    abstract void endDocument(String baseUri);

    abstract void startElement(QName name, int at);

    /**
     * Whether the children of the element just started inherit its in-scope namespaces ({@code inherit-namespaces}); they
     * do unless this says otherwise.
     */
    abstract void inheritNamespaces(boolean inherit);

    abstract void endElement(String baseUri);

    abstract void attribute(QName name, String value, int at);

    abstract void namespace(String prefix, String uri, int at);

    abstract void text(CharSequence text);

    /** Text the serializer writes without escaping, as {@code disable-output-escaping} asks in final output state. */
    abstract void unescaped(CharSequence text);

    abstract void comment(String text);

    abstract void pi(String target, String data);

    /** An item of the sequence being made: an atomic value, a node, or a function item. */
    abstract void item(Item item, int at);

    /** Each item of {@code it}, in order. */
    final void items(SequenceIterator it, int at) {
        for (Item i; (i = it.next()) != null; ) item(i, at);
    }

    /** Writes the text node {@code n} to {@code out}, keeping which of its text is written without escaping. */
    static void textOf(NodeItem n, Emit out) {
        Tree t = n.tree();
        int[] spans = t.unescaped == null ? null : Tree.spans(t.unescaped, t.data[n.handle()], t.data[n.handle()] + t.name[n.handle()]);
        if (spans == null) {
            out.text(n.stringValue());
            return;
        }
        byte[] b = t.text;
        int o = t.data[n.handle()];
        int at = 0;
        for (int i = 0; i < spans.length; i += 2) {
            out.text(new String(b, o + at, spans[i] - at, StandardCharsets.UTF_8));
            out.unescaped(new String(b, o + spans[i], spans[i + 1] - spans[i], StandardCharsets.UTF_8));
            at = spans[i + 1];
        }
        out.text(new String(b, o + at, t.name[n.handle()] - at, StandardCharsets.UTF_8));
    }

    /** Whether a text node written now would be dropped or merged: anything written yet at this level. */
    abstract boolean wroteAny();

    // ------------------------------------------------------------------ content of a tree

    /**
     * The content of a document or an element, written into one tree as XSLT §5.7.1 builds complex content: atomic values
     * become text, adjacent ones separated by a space; document nodes stand for their children; adjacent text is one node
     * and empty text none; attributes and namespaces come before any child. Namespaces are fixed up as each element starts:
     * its name and its attributes' names get a binding, under a new prefix where theirs is taken. The content of a
     * principal result can instead go to its serializer as it is made, with no tree held.
     */
    static final class Content extends Emit {
        /** Where the tree is written; null when the content goes to {@link #s}. */
        private final TreeWriter w;
        /** The serializer the content goes to as it is made, or null when it is written into a tree. */
        private final Serializer s;
        /** The UTF-8 bytes of each attribute of the start being written to {@link #s}, which reads them as the start ends. */
        private byte[][] values = new byte[0][];
        private final Ctx c;
        private final StringBuilder text = new StringBuilder();
        /** Pairs of offsets into {@link #text} written without escaping. */
        private int[] raw = new int[0];
        private int rawLen;
        /** The namespaces in scope at each open element; [0] is the scope outside the root. */
        private final ArrayList<Map<String, String>> scopes = new ArrayList<>();
        /**
         * The namespaces the children of each open element inherit: its scope, or with {@code inherit-namespaces="no"}
         * what it inherited itself, as its ancestors pass theirs on to all their descendants; [0] for the root.
         */
        private final ArrayList<Map<String, String>> passed = new ArrayList<>();
        private boolean lastAtomic;
        /** The element whose start is not written yet, or null. */
        private Pending pending;
        /** Whether anything was written at the current level since its start. */
        private boolean any;
        private int depth;
        /** The depth where the content of a copied document node starts, or -1. */
        private int documentDepth = -1;
        private final boolean document;

        /**
         * The element whose start is not written yet. One instance serves every element in turn: its maps are made as the
         * first attribute or namespace comes, kept for the next element, and dropped once they have grown large.
         */
        private static final class Pending {
            QName name;
            /** The attributes by name: the prefix as written, the value, and the prefix chosen as the start is written. */
            LinkedHashMap<QName, String[]> attrs;
            /** The namespaces declared, then the declarations the start writes. */
            LinkedHashMap<String, String> ns;
            boolean inheritChildren;

            Pending reset(QName name) {
                this.name = name;
                inheritChildren = true;
                if (attrs != null) {
                    if (attrs.size() > 64) attrs = null;
                    else attrs.clear();
                }
                if (ns != null) {
                    if (ns.size() > 64) ns = null;
                    else ns.clear();
                }
                return this;
            }

            LinkedHashMap<QName, String[]> attrs() {
                if (attrs == null) attrs = new LinkedHashMap<>();
                return attrs;
            }

            LinkedHashMap<String, String> ns() {
                if (ns == null) ns = new LinkedHashMap<>();
                return ns;
            }
        }

        private final Pending slot = new Pending();
        /** The name codes of this tree, by the names written. */
        private final HashMap<QName, Integer> codes = new HashMap<>();
        /** The prefix slots of this tree, by the prefixes written other than the empty one. */
        private final HashMap<String, Integer> prefixes = new HashMap<>();
        /** The UTF-8 bytes of the text or the attribute value being written. */
        private byte[] utf8 = new byte[0];

        /**
         * Whether the tree is the principal result built to be serialized: a function item, attribute or namespace node
         * at its top level is then the serializer's SENR0001, as the raw result's sequence normalization raises it.
         */
        private boolean serialized;

        Content serialized(boolean serialized) {
            this.serialized = serialized;
            return this;
        }

        /** The principal result's item-separator, written between the items at the top level of the tree; null for none. */
        private String separator;
        /** Whether an item was written at the top level, so that the separator comes before the next. */
        private boolean separated;
        /** How deep the item being written nests in {@link #item}: the separator comes only before the outermost. */
        private int within;

        Content separator(String separator) {
            this.separator = separator;
            return this;
        }

        /** Writes the separator before an item at the top level, unless it is the first or part of one already begun. */
        private void separate() {
            if (separator == null || depth != 0 || depthDocs != 0 || within != 0) return;
            if (separated) gather(separator);
            separated = true;
        }

        /** Whether adjacent atomic values here are joined by a space: everywhere but at a separated top level. */
        private boolean spaced() { return separator == null || depth != 0 || depthDocs != 0; }

        /** The error of a function item, attribute or namespace node at the top level: SENR0001 when serialized. */
        private String topLevel(String code) { return serialized && depth == 0 && documentDepth != 0 ? "SENR0001" : code; }

        /** A tree for a document node, or for one parentless element when {@code document} is false. */
        Content(Ctx c, boolean document) {
            this.c = c;
            this.document = document;
            XmlRuntime rt = c.env.xml();
            this.w = TreeWriter.fresh(rt, rt.names().snapshot(), 64, c.run.xmlMeter());
            this.s = null;
            Map<String, String> outer = new HashMap<>();
            scopes.add(outer);
            passed.add(outer);
            if (document) w.document();
        }

        /** The content of a document node, the principal result, written to {@code s} as it is made. */
        Content(Ctx c, Serializer s) {
            this.c = c;
            this.document = true;
            this.w = null;
            this.s = s;
            Map<String, String> outer = new HashMap<>();
            scopes.add(outer);
            passed.add(outer);
        }

        /** The finished tree; null when the content went to a serializer, which then has all of it. */
        Tree finish(String baseUri) {
            flushText();
            return w == null ? null : w.finish(baseUri);
        }

        @Override
        void startDocument(int at) {
            // a document node inside content stands for its children
            separate();
            depthDocs++;
        }

        private int depthDocs;

        @Override
        void endDocument(String baseUri) { depthDocs--; }

        @Override
        void startElement(QName name, int at) {
            flushPending();
            separate();
            flushText();
            lastAtomic = false;
            any = true;
            pending = slot.reset(name);
            depth++;
        }

        @Override
        void inheritNamespaces(boolean inherit) { pending.inheritChildren = inherit; }

        @Override
        void endElement(String baseUri) {
            flushPending();
            flushText();
            lastAtomic = false;
            if (s != null) s.endElement();
            else w.endElement();
            scopes.removeLast();
            passed.removeLast();
            depth--;
            any = true;
        }

        /**
         * Starts the content of a document node copied into the element being built: its start tag is closed, and an
         * attribute or namespace node at this depth is an error. Gives what {@link #closeDocument} restores.
         */
        int openDocument() {
            flushPending();
            int saved = documentDepth;
            documentDepth = depth;
            return saved;
        }

        void closeDocument(int saved) { documentDepth = saved; }

        @Override
        void attribute(QName name, String value, int at) {
            if (pending == null) {
                if (depth == 0 || depth == documentDepth) throw XdmError.at(topLevel("XTDE0420"), "an attribute in the content of a document node", at);
                throw XdmError.at("XTDE0410", "an attribute after the children of its element", at);
            }
            if (Names.XMLNS.equals(name.uri()) || (name.uri().isEmpty() && name.local().equals("xmlns"))) {
                throw XdmError.at("XTDE0850", "an attribute named xmlns", at);
            }
            c.run.tick();
            LinkedHashMap<QName, String[]> attrs = pending.attrs();
            attrs.remove(name);
            attrs.put(name, new String[] {name.prefix(), value, null});
        }

        @Override
        void namespace(String prefix, String uri, int at) {
            if (pending == null) {
                if (depth == 0 || depth == documentDepth) throw XdmError.at(topLevel("XTDE0420"), "a namespace node in the content of a document node", at);
                throw XdmError.at("XTDE0420", "a namespace node after the children of its element", at);
            }
            String had = pending.ns == null ? null : pending.ns.get(prefix);
            if (had != null && !had.equals(uri)) {
                throw XdmError.at("XTDE0430", "two namespace nodes bind the prefix \"" + prefix + "\" to different URIs", at);
            }
            if (prefix.isEmpty() && pending.name.uri().isEmpty() && !uri.isEmpty()) {
                throw XdmError.at("XTDE0440", "a default namespace on an element in no namespace", at);
            }
            pending.ns().put(prefix, uri);
        }

        @Override
        void text(CharSequence t) {
            flushPending();
            lastAtomic = false;
            if (t.length() == 0) return;
            any = true;
            separate();
            gather(t);
        }

        @Override
        void unescaped(CharSequence t) {
            flushPending();
            lastAtomic = false;
            if (t.length() == 0) return;
            any = true;
            separate();
            int start = text.length();
            gather(t);
            if (rawLen > 0 && raw[rawLen - 1] == start) {
                raw[rawLen - 1] = text.length();
                return;
            }
            if (rawLen + 2 > raw.length) raw = Arrays.copyOf(raw, Math.max(8, raw.length * 2));
            raw[rawLen++] = start;
            raw[rawLen++] = text.length();
        }

        @Override
        void comment(String t) {
            flushPending();
            separate();
            flushText();
            lastAtomic = false;
            any = true;
            byte[] b = t.getBytes(StandardCharsets.UTF_8);
            if (s != null) s.comment(b, 0, b.length);
            else w.comment(b, 0, b.length, ascii(t) ? XmlScanner.F_ASCII : 0);
        }

        @Override
        void pi(String target, String data) {
            flushPending();
            separate();
            flushText();
            lastAtomic = false;
            any = true;
            byte[] n = target.getBytes(StandardCharsets.UTF_8);
            byte[] b = data.getBytes(StandardCharsets.UTF_8);
            if (s != null) {
                s.pi(target, b, 0, b.length);
                return;
            }
            w.pi(w.name(new byte[0], 0, 0, n, 0, n.length), b, 0, b.length);
        }

        @Override
        boolean wroteAny() { return any; }

        @Override
        void item(Item item, int at) {
            switch (item) {
                case AtomicValue a -> {
                    flushPending();
                    separate();
                    if (lastAtomic && spaced()) gather(" ");
                    gather(Values.string(a, at));
                    any = true;
                    lastAtomic = true;
                }
                case NodeItem n -> {
                    separate();
                    within++;
                    try {
                        node(n, at);
                    } finally {
                        within--;
                    }
                }
                case ArrayItem a -> {
                    for (var m = a.members(); m.hasNext(); ) items(m.next().iterate(), at);
                }
                case FunctionItem f -> throw XdmError.at(topLevel("XTDE0450"), "a function item in the content of a node", at);
                default -> throw new IllegalStateException(item.getClass().getName());
            }
        }

        private void node(NodeItem n, int at) {
            switch (n.kind()) {
                case NodeItem.DOCUMENT -> {
                    lastAtomic = false;
                    Tree t = n.tree();
                    for (int k = 1; k < t.nodes; k = t.end[k]) node(NodeItem.of(t, k), at);
                }
                case NodeItem.ATTRIBUTE -> {
                    lastAtomic = false;
                    attribute(n.name(), n.stringValue(), at);
                }
                case NodeItem.NAMESPACE -> {
                    lastAtomic = false;
                    namespace(n.namespacePrefix(), n.namespaceBinding(), at);
                }
                case NodeItem.TEXT -> textOf(n, this);
                case NodeItem.ELEMENT -> {
                    flushPending();
                    if (passed.getLast() != scopes.getLast()) {
                        // a copy where the parent's namespaces are not inherited: its root is built here, undeclaring them
                        startElement(n.name(), at);
                        for (Map.Entry<String, String> b : Trees.inScope(n).entrySet()) namespace(b.getKey(), b.getValue(), at);
                        Tree t = n.tree();
                        int h = n.handle();
                        for (int a = t.data[h]; a >= 0 && a < t.attributes && t.attrOwner[a] == h; a++) {
                            NodeItem attr = NodeItem.of(t, Tree.ATTRIBUTE | a);
                            attribute(attr.name(), attr.stringValue(), at);
                        }
                        for (int k = h + 1; k < t.end[h]; k = t.end[k]) node(NodeItem.of(t, k), at);
                        endElement(null);
                        return;
                    }
                    copy(n);
                }
                default -> copy(n);
            }
        }

        /** Appends a copy of the subtree at {@code n}: an element, text, comment or PI. */
        private void copy(NodeItem n) {
            flushPending();
            flushText();
            lastAtomic = false;
            any = true;
            c.run.tick();
            boolean inDefault = !scopes.getLast().getOrDefault("", "").isEmpty();
            if (s != null) s.copy(n.tree(), n.handle(), inDefault);
            else w.copy(n.tree(), n.handle(), inDefault);
        }

        /** Adds {@code t} to the text not yet written, charging the run for the two bytes each char takes there. */
        private void gather(CharSequence t) {
            c.run.chargeBuilt(2L * t.length());
            text.append(t);
        }

        private void flushText() {
            if (text.isEmpty()) return;
            if (s != null) {
                streamText();
                return;
            }
            if (rawLen == 0) {
                // in pieces of UTF-8 as long as the scratch buffer, which the writer joins into one node
                int n = text.length();
                for (int i = 0; i < n; ) {
                    int from = i;
                    int len = 0;
                    byte[] b = room(Math.max(16, Math.min(8192, 3L * (n - i) + 4)));
                    while (i < n && len + 4 <= b.length) {
                        char ch = text.charAt(i++);
                        if (ch < 0x80) {
                            b[len++] = (byte) ch;
                        } else if (ch < 0x800) {
                            b[len++] = (byte) (0xC0 | ch >> 6);
                            b[len++] = (byte) (0x80 | ch & 0x3F);
                        } else if (Character.isHighSurrogate(ch) && i < n && Character.isLowSurrogate(text.charAt(i))) {
                            int cp = Character.toCodePoint(ch, text.charAt(i++));
                            b[len++] = (byte) (0xF0 | cp >> 18);
                            b[len++] = (byte) (0x80 | cp >> 12 & 0x3F);
                            b[len++] = (byte) (0x80 | cp >> 6 & 0x3F);
                            b[len++] = (byte) (0x80 | cp & 0x3F);
                        } else if (Character.isSurrogate(ch)) {
                            b[len++] = '?';
                        } else {
                            b[len++] = (byte) (0xE0 | ch >> 12);
                            b[len++] = (byte) (0x80 | ch >> 6 & 0x3F);
                            b[len++] = (byte) (0x80 | ch & 0x3F);
                        }
                    }
                    int flags = (len == i - from ? XmlScanner.F_ASCII : 0) | (whitespace(text, from, i) ? XmlScanner.F_WS : 0);
                    w.text(b, 0, len, flags, i < n);
                }
                text.setLength(0);
                return;
            }
            String s = text.toString();
            text.setLength(0);
            byte[] b = s.getBytes(StandardCharsets.UTF_8);
            boolean ascii = b.length == s.length();
            int flags = (ascii ? XmlScanner.F_ASCII : 0) | (whitespace(s) ? XmlScanner.F_WS : 0);
            int[] spans = new int[rawLen];
            for (int i = 0; i < rawLen; i++) spans[i] = ascii ? raw[i] : utf8Length(s, raw[i]);
            rawLen = 0;
            w.text(b, 0, b.length, flags, spans);
        }

        /** Writes the text gathered to the serializer as one text node, in one piece as it reads a node. */
        private void streamText() {
            int n = text.length();
            byte[] b = room(3L * n);
            int len = 0;
            for (int i = 0; i < n; ) {
                char ch = text.charAt(i++);
                if (ch < 0x80) {
                    b[len++] = (byte) ch;
                } else if (ch < 0x800) {
                    b[len++] = (byte) (0xC0 | ch >> 6);
                    b[len++] = (byte) (0x80 | ch & 0x3F);
                } else if (Character.isHighSurrogate(ch) && i < n && Character.isLowSurrogate(text.charAt(i))) {
                    int cp = Character.toCodePoint(ch, text.charAt(i++));
                    b[len++] = (byte) (0xF0 | cp >> 18);
                    b[len++] = (byte) (0x80 | cp >> 12 & 0x3F);
                    b[len++] = (byte) (0x80 | cp >> 6 & 0x3F);
                    b[len++] = (byte) (0x80 | cp & 0x3F);
                } else if (Character.isSurrogate(ch)) {
                    b[len++] = '?';
                } else {
                    b[len++] = (byte) (0xE0 | ch >> 12);
                    b[len++] = (byte) (0x80 | ch >> 6 & 0x3F);
                    b[len++] = (byte) (0x80 | ch & 0x3F);
                }
            }
            boolean ascii = len == n;
            int[] spans = null;
            if (rawLen > 0) {
                String all = ascii ? null : text.toString();
                spans = new int[rawLen];
                for (int i = 0; i < rawLen; i++) spans[i] = ascii ? raw[i] : utf8Length(all, raw[i]);
                rawLen = 0;
            }
            text.setLength(0);
            s.text(b, 0, len, ascii, spans);
        }

        /** The number of UTF-8 bytes of the first {@code chars} chars of {@code s}. */
        private static int utf8Length(String s, int chars) {
            int n = 0;
            for (int i = 0; i < chars; i++) {
                char ch = s.charAt(i);
                n += ch < 0x80 ? 1 : ch < 0x800 ? 2 : Character.isSurrogate(ch) ? 2 : 3;
            }
            return n;
        }

        private void flushPending() {
            Pending p = pending;
            if (p == null) return;
            pending = null;
            Map<String, String> parent = scopes.getLast();
            Map<String, String> outer = passed.getLast();
            // the namespaces declared become the declarations the start writes
            LinkedHashMap<String, String> decl = p.ns;
            String uri = p.name.uri();
            String prefix = uri.isEmpty() ? "" : p.name.prefix();
            if (uri.isEmpty()) {
                boolean declared = decl != null && decl.containsKey("");
                String d = declared ? decl.get("") : outer.getOrDefault("", "");
                if (!d.isEmpty()) {
                    if (declared) throw XdmError.at("XTDE0440", "a default namespace on an element in no namespace", -1);
                    decl = p.ns();
                    decl.put("", "");
                }
            } else {
                boolean declared = decl != null && decl.containsKey(prefix);
                String bound = declared ? decl.get(prefix) : outer.get(prefix);
                if (!uri.equals(bound)) {
                    if (declared) prefix = fresh(uri, decl, outer, prefix);
                    decl = p.ns();
                    decl.put(prefix, uri);
                }
            }
            LinkedHashMap<QName, String[]> attrs = p.attrs != null && !p.attrs.isEmpty() ? p.attrs : null;
            if (attrs != null) {
                for (Map.Entry<QName, String[]> a : attrs.entrySet()) {
                    QName n = a.getKey();
                    String[] v = a.getValue();
                    String ap = "";
                    if (!n.uri().isEmpty()) {
                        ap = v[0];
                        boolean declared = decl != null && decl.containsKey(ap);
                        String bound = ap.isEmpty() ? null : declared ? decl.get(ap) : outer.get(ap);
                        if (!n.uri().equals(bound)) {
                            if (ap.isEmpty() || bound != null && !bound.isEmpty() || declared) ap = existing(n.uri(), decl, outer);
                            if (ap == null) ap = fresh(n.uri(), decl, outer, v[0].isEmpty() ? "ns" : v[0]);
                            decl = p.ns();
                            decl.put(ap, n.uri());
                        }
                    }
                    v[2] = ap;
                }
            }
            if (s != null) {
                s.startElement(p.name, prefix);
                if (attrs != null) {
                    if (values.length < attrs.size()) values = Arrays.copyOf(values, Math.max(attrs.size(), 2 * values.length));
                    int i = 0;
                    for (Map.Entry<QName, String[]> a : attrs.entrySet()) {
                        String[] v = a.getValue();
                        int len = encode(v[1]);
                        byte[] b = values[i];
                        if (b == null || b.length < len) values[i] = b = new byte[Math.max(len, 16)];
                        System.arraycopy(utf8, 0, b, 0, len);
                        s.attribute(a.getKey(), v[2], b, 0, len, len == v[1].length());
                        i++;
                    }
                }
            } else {
                w.startElement(code(p.name), prefixSlot(prefix), 0);
                if (attrs != null) {
                    for (Map.Entry<QName, String[]> a : attrs.entrySet()) {
                        String[] v = a.getValue();
                        int len = encode(v[1]);
                        w.attribute(code(a.getKey()), prefixSlot(v[2]), utf8, 0, len, len == v[1].length() ? Tree.A_ASCII : 0);
                    }
                }
            }
            boolean declares = decl != null && !decl.isEmpty();
            Map<String, String> scope = outer;
            if (declares || outer != parent) {
                scope = new HashMap<>(outer);
                if (declares) {
                    for (Map.Entry<String, String> d : decl.entrySet()) {
                        if (d.getValue().isEmpty()) scope.remove(d.getKey());
                        else scope.put(d.getKey(), d.getValue());
                    }
                }
            }
            // the tree gives the element its parent's scope: it declares where its own differs
            if (declares) for (String dp : decl.keySet()) declare(dp, scope.get(dp), parent);
            if (outer != parent) {
                java.util.TreeSet<String> rest = new java.util.TreeSet<>(parent.keySet());
                rest.addAll(outer.keySet());
                if (declares) rest.removeAll(decl.keySet());
                for (String dp : rest) declare(dp, scope.get(dp), parent);
            }
            if (s != null) s.startContent();
            scopes.add(scope);
            passed.add(p.inheritChildren ? scope : outer);
            any = false;
        }

        /** The name code of {@code name} in this tree. */
        private int code(QName name) {
            Integer known = codes.get(name);
            if (known != null) return known;
            byte[] u = name.uri().getBytes(StandardCharsets.UTF_8);
            byte[] l = name.local().getBytes(StandardCharsets.UTF_8);
            int code = w.name(u, 0, u.length, l, 0, l.length);
            codes.put(name, code);
            return code;
        }

        /** The slot of {@code prefix} in this tree; 0 for none. */
        private int prefixSlot(String prefix) {
            if (prefix.isEmpty()) return 0;
            Integer known = prefixes.get(prefix);
            if (known != null) return known;
            byte[] b = prefix.getBytes(StandardCharsets.UTF_8);
            int slot = w.prefix(b, 0, b.length);
            prefixes.put(prefix, slot);
            return slot;
        }

        /** {@link #utf8}, holding at least {@code bytes}. */
        private byte[] room(long bytes) {
            if (utf8.length < bytes) utf8 = new byte[(int) Math.max(bytes, Math.min(2L * utf8.length, Integer.MAX_VALUE - 8))];
            return utf8;
        }

        /** Writes {@code s} into {@link #utf8} as String#getBytes does in UTF-8; the number of bytes. */
        private int encode(String s) {
            int n = s.length();
            byte[] b = room(3L * n);
            int len = 0;
            for (int i = 0; i < n; i++) {
                char ch = s.charAt(i);
                if (ch >= 0x80) {
                    byte[] all = s.getBytes(StandardCharsets.UTF_8);
                    b = room(all.length);
                    System.arraycopy(all, 0, b, 0, all.length);
                    return all.length;
                }
                b[len++] = (byte) ch;
            }
            return len;
        }

        /** Declares {@code prefix} bound to {@code uri}, or undeclares it for null, unless {@code parent} binds it so. */
        private void declare(String prefix, String uri, Map<String, String> parent) {
            if (java.util.Objects.equals(uri, parent.get(prefix))) return;
            if (s != null) {
                s.namespace(prefix, uri == null ? "" : uri);
                return;
            }
            byte[] db = prefix.getBytes(StandardCharsets.UTF_8);
            if (uri == null) {
                w.namespace(w.prefix(db, 0, db.length), 0);
                return;
            }
            byte[] ub = uri.getBytes(StandardCharsets.UTF_8);
            w.namespace(w.prefix(db, 0, db.length), w.uri(ub, 0, ub.length));
        }

        /** A prefix other than the empty one that {@code decl}, or else {@code outer}, binds to {@code uri}; null for none. */
        private static String existing(String uri, Map<String, String> decl, Map<String, String> outer) {
            if (decl != null) {
                for (Map.Entry<String, String> d : decl.entrySet()) if (!d.getKey().isEmpty() && d.getValue().equals(uri)) return d.getKey();
            }
            for (Map.Entry<String, String> d : outer.entrySet()) {
                if (!d.getKey().isEmpty() && d.getValue().equals(uri) && (decl == null || !decl.containsKey(d.getKey()))) return d.getKey();
            }
            return null;
        }

        /** The first of {@code base_0}, {@code base_1}, ... that neither {@code decl} nor {@code outer} binds. */
        private static String fresh(String uri, Map<String, String> decl, Map<String, String> outer, String base) {
            String stem = base.isEmpty() ? "ns" : base;
            for (int i = 0; ; i++) {
                String p = stem + "_" + i;
                if ((decl == null || !decl.containsKey(p)) && !outer.containsKey(p)) return p;
            }
        }
    }

    static boolean ascii(String s) {
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) >= 0x80) return false;
        return true;
    }

    static boolean whitespace(CharSequence s) { return whitespace(s, 0, s.length()); }

    /** Whether the chars of {@code s} from {@code from} up to {@code to} are all XML whitespace. */
    static boolean whitespace(CharSequence s, int from, int to) {
        for (int i = from; i < to; i++) {
            char ch = s.charAt(i);
            if (ch != ' ' && ch != '\t' && ch != '\n' && ch != '\r') return false;
        }
        return true;
    }

    // ------------------------------------------------------------------ a sequence of items

    /**
     * A sequence of items: atomic values and function items as they come, and each node made of events a tree of its own,
     * a parentless element, text, comment or PI node, or a document node.
     */
    static final class Collect extends Emit {
        private final Ctx c;
        private final List<Item> items = new ArrayList<>();
        private Content inner;
        private int depth;

        Collect(Ctx c) { this.c = c; }

        Sequence result() {
            if (items.isEmpty()) return Items.EMPTY;
            if (items.size() == 1) return items.getFirst();
            return c.hold(Items.of(items).iterate());
        }

        @Override
        void startDocument(int at) {
            if (depth++ == 0) inner = new Content(c, true);
            else inner.startDocument(at);
        }

        @Override
        void endDocument(String baseUri) {
            if (--depth == 0) {
                add(NodeItem.of(inner.finish(baseUri), 0));
                inner = null;
            } else inner.endDocument(baseUri);
        }

        @Override
        void startElement(QName name, int at) {
            if (depth++ == 0) inner = new Content(c, false);
            inner.startElement(name, at);
        }

        @Override
        void inheritNamespaces(boolean inherit) { inner.inheritNamespaces(inherit); }

        @Override
        void endElement(String baseUri) {
            inner.endElement(baseUri);
            if (--depth == 0) {
                add(NodeItem.of(inner.finish(baseUri), 0));
                inner = null;
            }
        }

        @Override
        void attribute(QName name, String value, int at) {
            if (depth > 0) {
                inner.attribute(name, value, at);
                return;
            }
            if (Names.XMLNS.equals(name.uri()) || (name.uri().isEmpty() && name.local().equals("xmlns"))) {
                throw XdmError.at("XTDE0850", "an attribute named xmlns", at);
            }
            add(Lone.attribute(c, name, value));
        }

        @Override
        void namespace(String prefix, String uri, int at) {
            if (depth > 0) {
                inner.namespace(prefix, uri, at);
                return;
            }
            add(Lone.namespace(c, prefix, uri));
        }

        @Override
        void text(CharSequence t) {
            if (depth > 0) {
                inner.text(t);
                return;
            }
            add(Lone.text(c, t.toString()));
        }

        @Override
        void unescaped(CharSequence t) {
            if (depth > 0) {
                inner.unescaped(t);
                return;
            }
            add(Lone.unescaped(c, t.toString()));
        }

        @Override
        void comment(String t) {
            if (depth > 0) inner.comment(t);
            else add(Lone.comment(c, t));
        }

        @Override
        void pi(String target, String data) {
            if (depth > 0) inner.pi(target, data);
            else add(Lone.pi(c, target, data));
        }

        @Override
        void item(Item item, int at) {
            if (depth > 0) inner.item(item, at);
            else add(item);
        }

        @Override
        boolean wroteAny() { return depth > 0 ? inner.wroteAny() : !items.isEmpty(); }

        private void add(Item i) {
            c.run.tick();
            items.add(i);
        }
    }
}
