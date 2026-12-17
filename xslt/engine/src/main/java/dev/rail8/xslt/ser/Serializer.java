package dev.rail8.xslt.ser;

import dev.rail8.xslt.run.Run;
import dev.rail8.xslt.tree.Tree;
import dev.rail8.xslt.xdm.ArrayItem;
import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.NodeItem;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceIterator;
import dev.rail8.xslt.xdm.XdmError;

import java.io.OutputStream;
import java.nio.charset.Charset;
import java.nio.charset.IllegalCharsetNameException;
import java.nio.charset.StandardCharsets;
import java.nio.charset.UnsupportedCharsetException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

/**
 * Serializes a sequence (Serialization 3.1) with every output method: xml, xhtml, html and text after sequence
 * normalization; json and adaptive item by item. Output goes to a stream, in the parameters' encoding, or to a string.
 * The run is charged a unit of fuel per node and per 64 bytes of text.
 */
public final class Serializer {

    /** What a serialization to a stream wrote: its bytes and its media type. */
    public record Written(long bytes, String mediaType) { }

    private final Run run;
    private final Params p;
    private final Out out;

    // sequence normalization
    private boolean first = true;
    private boolean prevAtomic;
    private final StringBuilder top = new StringBuilder();
    private int topPeak;
    private Markup markup;

    // names of the current tree
    private Tree namesOf;
    private long[] nameKeys = new long[64];
    private Name[] nameValues = new Name[64];
    private int nameCount;
    private int[] open = new int[32];

    private Serializer(Run run, Params p, Out out) {
        this.run = run;
        this.p = p;
        this.out = out;
    }

    /**
     * Serializes {@code value} to {@code stream}, at most {@code maxBytes} of it, and flushes the stream. Errors are
     * {@link XdmError}; a limit reached, a stalled write and a cancelled run are {@code Limit}; a failed write is
     * {@link OutputFailed}.
     */
    public static Written write(SequenceIterator value, Params p, OutputStream stream, long maxBytes, Run run) {
        Charset cs = charset(p);
        Out out = Out.stream(run, stream, maxBytes, cs);
        String method = new Serializer(run, p, out).serialize(value);
        return new Written(out.finish(), mediaType(p, method));
    }

    /** Serializes {@code value} to a string, as {@code fn:serialize} does. */
    public static String string(Sequence value, Params p, Run run) {
        Out out = Out.string(run, charset(p));
        new Serializer(run, p, out).serialize(value.iterate());
        out.finish();
        return out.text();
    }

    /** The media type of output in {@code method}: the parameter, or the method's own. */
    public static String mediaType(Params p, String method) {
        if (p.mediaType() != null) return p.mediaType();
        return switch (method) {
            case "xhtml" -> "application/xhtml+xml";
            case "html" -> "text/html";
            case "text", "adaptive" -> "text/plain";
            case "json" -> "application/json";
            default -> "application/xml";
        };
    }

    /** The charset the output {@code p} is encoded in: SESU0007 when it is not one the platform knows. */
    public static Charset charset(Params p) {
        String e = p.encoding() == null ? "UTF-8" : p.encoding();
        try {
            return Charset.forName(e);
        } catch (IllegalCharsetNameException | UnsupportedCharsetException x) {
            throw XdmError.of("SESU0007", "the encoding " + e + " is not supported");
        }
    }

    /** Checks the parameters that conflict or are unsupported before any output is written. */
    static void check(Params p, String method) {
        String nf = p.normalizationForm() == null ? "none" : p.normalizationForm();
        if (!Set.of("NFC", "NFD", "NFKC", "NFKD", "none").contains(nf)) {
            throw XdmError.of("SESU0011", "the normalization form " + nf + " is not supported");
        }
        if (method.equals("xml") || method.equals("xhtml")) {
            String v = p.version() == null ? "1.0" : p.version();
            if (!v.equals("1.0") && !v.equals("1.1")) throw XdmError.of("SESU0013", "the XML version " + v + " is not supported");
            boolean omit = p.omitXmlDeclaration() == null || p.omitXmlDeclaration();
            if (p.standalone() != null && omit) {
                throw XdmError.of("SEPM0009", "standalone is given while the XML declaration is omitted");
            }
            if (!v.equals("1.0") && omit && p.doctypeSystem() != null) {
                throw XdmError.of("SEPM0009", "an XML version other than 1.0 needs the XML declaration with doctype-system");
            }
            if (p.undeclarePrefixes() && v.equals("1.0")) {
                throw XdmError.of("SEPM0010", "prefixes cannot be undeclared in XML 1.0");
            }
        }
    }

    // =====================================================================================================================

    /** Serializes {@code value}; the method used. */
    private String serialize(SequenceIterator it) {
        String method = p.method();
        if (method == null) {
            List<Item> held = new ArrayList<>();
            for (Item i; method == null && (i = it.next()) != null; ) {
                held.add(i);
                method = decide(i);
            }
            if (method == null) method = "xml";
            check(p, method);
            Iterator<Item> h = held.iterator();
            SequenceIterator rest = it;
            serialize(() -> h.hasNext() ? h.next() : rest.next(), method);
            return method;
        }
        check(p, method);
        serialize(it, method);
        return method;
    }

    private void serialize(SequenceIterator it, String method) {
        switch (method) {
            case "json" -> new Json(run, p, out, this::nested).write(it);
            case "adaptive" -> new Adaptive(run, p, out, this::adaptiveNode).write(it);
            default -> {
                int m = switch (method) {
                    case "xml" -> Markup.XML;
                    case "xhtml" -> Markup.XHTML;
                    case "html" -> Markup.HTML;
                    case "text" -> Markup.TEXT;
                    default -> throw XdmError.of("SEPM0016", "the output method " + method + " is not supported");
                };
                markup = new Markup(out, run, m, p);
                for (Item i; (i = it.next()) != null; ) item(i);
                flushTop();
                markup.end();
            }
        }
    }

    /** The method {@code value} is serialized with when none is given. */
    public static String defaultMethod(Sequence value) {
        SequenceIterator it = value.iterate();
        for (Item i; (i = it.next()) != null; ) {
            String m = decide(i);
            if (m != null) return m;
        }
        return "xml";
    }

    /** The method the first decisive item chooses when none is given; null when this item does not decide. */
    private static String decide(Item i) {
        switch (i) {
            case ArrayItem a -> {
                for (Iterator<Sequence> m = a.members(); m.hasNext(); ) {
                    SequenceIterator it = m.next().iterate();
                    for (Item x; (x = it.next()) != null; ) {
                        String d = decide(x);
                        if (d != null) return d;
                    }
                }
                return null;
            }
            case AtomicValue v -> {
                return v.stringValue().isBlank() ? null : "xml";
            }
            case NodeItem n -> {
                Tree t = n.tree();
                int k = n.kind();
                if (k == NodeItem.ELEMENT) return byElement(t, n.handle());
                if (k == NodeItem.TEXT) return n.stringValue().isBlank() ? null : "xml";
                if (k == NodeItem.DOCUMENT) {
                    int d = n.handle();
                    for (int c = d + 1; c < t.end[d]; c = t.end[c]) {
                        int ck = t.kindOf(c);
                        if (ck == Tree.ELEMENT) return byElement(t, c);
                        if (ck == Tree.TEXT && (t.kind[c] & Tree.WS) == 0) return "xml";
                    }
                }
                return null;
            }
            default -> {
                return null;
            }
        }
    }

    private static String byElement(Tree t, int e) {
        int w = t.name[e];
        String local = t.local(w);
        String uri = t.uri(w);
        if (uri.isEmpty() && local.equalsIgnoreCase("html")) return "html";
        if (uri.equals(Markup.XHTML_NS) && local.equals("html")) return "xhtml";
        return "xml";
    }

    // ----- sequence normalization

    private void item(Item i) {
        if (i instanceof ArrayItem a) {
            for (Iterator<Sequence> m = a.members(); m.hasNext(); ) {
                SequenceIterator it = m.next().iterate();
                for (Item x; (x = it.next()) != null; ) item(x);
            }
            return;
        }
        String sep = p.itemSeparator();
        if (sep != null && !first) {
            top.append(sep);
            held();
        }
        first = false;
        switch (i) {
            case AtomicValue v -> {
                if (sep == null && prevAtomic) top.append(' ');
                top.append(v.stringValue());
                prevAtomic = true;
                held();
            }
            case NodeItem n -> {
                prevAtomic = false;
                Tree t = n.tree();
                switch (n.kind()) {
                    case NodeItem.DOCUMENT -> {
                        int d = n.handle();
                        for (int c = d + 1; c < t.end[d]; c = t.end[c]) node(t, c, d);
                    }
                    case NodeItem.ATTRIBUTE, NodeItem.NAMESPACE ->
                            throw XdmError.of("SENR0001", "an attribute or namespace node cannot be serialized on its own");
                    default -> node(t, n.handle(), -1);
                }
            }
            default -> throw XdmError.of("SENR0001", "a function item cannot be serialized with this method");
        }
    }

    private void node(Tree t, int n, int parent) {
        run.tick();
        switch (t.kindOf(n)) {
            case Tree.TEXT -> {
                if (t.unescaped == null) {
                    top.append(t.value(n));
                    held();
                } else {
                    flushTop();
                    text(t, n, markup);
                }
            }
            case Tree.ELEMENT -> {
                flushTop();
                element(t, n, markup);
            }
            case Tree.COMMENT -> {
                flushTop();
                markup.comment(t.text, t.data[n], t.name[n]);
            }
            case Tree.PI -> {
                flushTop();
                pi(t, n, markup);
            }
            default -> {
                int d = n;
                for (int c = d + 1; c < t.end[d]; c = t.end[c]) node(t, c, d);
            }
        }
    }

    /** Counts the text held between elements, at its largest, against the run's built bytes. */
    private void held() {
        int n = top.length();
        if (n > topPeak) {
            run.chargeBuilt(2L * (n - topPeak));
            topPeak = n;
        }
    }

    private void flushTop() {
        if (top.isEmpty()) return;
        markup.text(top.toString());
        top.setLength(0);
    }

    /** Writes text node {@code i}: the parts its tree marks as unescaped are written without escaping. */
    private static void text(Tree t, int i, Markup m) {
        int o = t.data[i];
        int len = t.name[i];
        boolean ascii = (t.kind[i] & Tree.ASCII) != 0;
        int[] spans = t.unescaped == null ? null : Tree.spans(t.unescaped, o, o + len);
        if (spans == null) {
            m.text(t.text, o, len, ascii);
            return;
        }
        int at = 0;
        for (int k = 0; k < spans.length; k += 2) {
            m.text(t.text, o + at, spans[k] - at, ascii);
            m.unescapedText(t.text, o + spans[k], spans[k + 1] - spans[k], ascii);
            at = spans[k + 1];
        }
        m.text(t.text, o + at, len - at, ascii);
    }

    /** Writes the subtree of element {@code e}: its in-scope namespaces on it, then everything in document order. */
    private void element(Tree t, int e, Markup m) {
        int end = t.end[e];
        if (m.textOnly()) {
            // the text method writes the text nodes alone
            for (int i = e; i < end; i++) {
                run.tick();
                if ((t.kind[i] & 7) == Tree.TEXT) text(t, i, m);
            }
            return;
        }
        int depth = 0;
        int[] o = open;
        for (int i = e; i < end; i++) {
            while (depth > 0 && t.end[o[depth - 1]] <= i) {
                depth--;
                m.endElement();
            }
            run.tick();
            switch (t.kind[i] & 7) {
                case Tree.ELEMENT -> {
                    start(t, i, i == e, m);
                    if (depth == o.length) open = o = java.util.Arrays.copyOf(o, depth * 2);
                    o[depth++] = i;
                }
                case Tree.TEXT -> text(t, i, m);
                case Tree.COMMENT -> m.comment(t.text, t.data[i], t.name[i]);
                case Tree.PI -> pi(t, i, m);
                default -> { }
            }
        }
        while (depth > 0) {
            depth--;
            m.endElement();
        }
    }

    private void start(Tree t, int e, boolean root, Markup m) {
        m.startElement(name(t, e, t.name[e]));
        if (root) {
            Set<String> seen = new HashSet<>();
            for (int x = e; x >= 0 && t.kindOf(x) == Tree.ELEMENT; x = x == 0 ? -1 : t.parent[x]) {
                int d = t.firstNamespace(x);
                if (d < 0) continue;
                for (; d < t.namespaces && t.nsOwner[d] == x; d++) {
                    String prefix = t.prefixString(t.nsPrefix[d]);
                    if (!seen.add(prefix)) continue;
                    String uri = t.docNames.uri(t.nsUri[d]);
                    if (!uri.isEmpty()) m.namespace(prefix, uri);
                }
            }
        } else if ((t.kind[e] & Tree.NS) != 0) {
            for (int d = t.firstNamespace(e); d >= 0 && d < t.namespaces && t.nsOwner[d] == e; d++) {
                m.namespace(t.prefixString(t.nsPrefix[d]), t.docNames.uri(t.nsUri[d]));
            }
        }
        int a = t.data[e];
        if (a >= 0) {
            for (; a < t.attributes && t.attrOwner[a] == e; a++) {
                run.tick();
                m.attribute(name(t, Tree.ATTRIBUTE | a, t.attrName[a]), t.text, t.attrStart[a], t.attrLength[a],
                        (t.attrFlags[a] & Tree.A_ASCII) != 0);
            }
        }
        m.startContent();
    }

    private Name name(Tree t, int handle, int word) {
        if (t != namesOf) {
            namesOf = t;
            Arrays.fill(nameValues, null);
            nameCount = 0;
        }
        int slot = Tree.slot(word) == Tree.WIDE ? t.prefixSlot(handle) : Tree.slot(word);
        long key = (long) Tree.code(word) << 32 | slot;
        long[] keys = nameKeys;
        int mask = keys.length - 1;
        int i = Long.hashCode(key * 0x9E3779B97F4A7C15L) & mask;
        for (Name n; (n = nameValues[i]) != null; i = i + 1 & mask) {
            if (keys[i] == key) return n;
        }
        Name n = new Name(t.prefixString(slot), t.uri(word), t.local(word));
        keys[i] = key;
        nameValues[i] = n;
        if (++nameCount * 2 > keys.length) growNames();
        return n;
    }

    /** Doubles the table of names, which is kept at most half full. */
    private void growNames() {
        long[] keys = nameKeys;
        Name[] values = nameValues;
        nameKeys = new long[keys.length * 2];
        nameValues = new Name[keys.length * 2];
        int mask = nameKeys.length - 1;
        for (int j = 0; j < keys.length; j++) {
            if (values[j] == null) continue;
            int i = Long.hashCode(keys[j] * 0x9E3779B97F4A7C15L) & mask;
            while (nameValues[i] != null) i = i + 1 & mask;
            nameKeys[i] = keys[j];
            nameValues[i] = values[j];
        }
    }

    private static void pi(Tree t, int n, Markup m) {
        int o = t.data[n];
        byte[] b = t.text;
        int len = b[o] & 0xFF | (b[o + 1] & 0xFF) << 8 | (b[o + 2] & 0xFF) << 16 | (b[o + 3] & 0xFF) << 24;
        m.pi(t.local(t.name[n]), b, o + 4, len);
    }

    // ----- nodes inside json and adaptive output

    /** A node serialized on its own with {@code method}, unindented and without an XML declaration, as a string. */
    private String nested(NodeItem n, String method) {
        Params q = new Params.Builder(Params.DEFAULTS).set("method", method).set("indent", false)
                .set("omit-xml-declaration", true).build();
        return string(n, q, run);
    }

    /** A node of adaptive output, written with the xml method and the adaptive parameters. */
    private void adaptiveNode(NodeItem n) {
        Params q = new Params.Builder(p).set("method", "xml").set("byte-order-mark", false)
                .set("item-separator", null).build();
        Serializer s = new Serializer(run, q, out);
        check(q, "xml");
        s.markup = new Markup(out, run, Markup.XML, q);
        s.item(n);
        s.flushTop();
        s.markup.end();
    }

    static byte[] utf8(String s) { return s.getBytes(StandardCharsets.UTF_8); }
}
