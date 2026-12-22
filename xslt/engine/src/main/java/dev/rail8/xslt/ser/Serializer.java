package dev.rail8.xslt.ser;

import dev.rail8.xslt.run.Run;
import dev.rail8.xslt.tree.Tree;
import dev.rail8.xslt.xdm.ArrayItem;
import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.NodeItem;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceIterator;
import dev.rail8.xslt.xdm.XdmError;
import dev.rail8.xslt.xml.XmlRuntime;

import java.io.OutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

/**
 * Serializes a sequence (Serialization 3.1) with every output method: xml, xhtml, html and text after sequence
 * normalization; json and adaptive item by item. Output goes to a stream, in the parameters' encoding, or to a string.
 * A result being made can also be serialized as its events come ({@link #open}), with no tree of it held. The run is
 * charged a unit of fuel per node and per 64 bytes of text.
 */
public final class Serializer {

    /** What a serialization to a stream wrote: its bytes and its media type. */
    public record Written(long bytes, String mediaType) { }

    private final Run run;
    private Params p;
    private Out out;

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
        Charset c = XmlRuntime.named(e);
        if (c == null) throw XdmError.of("SESU0007", "the encoding " + e + " is not supported");
        return c;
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
                markup = new Markup(out, run, markupMethod(method), p);
                for (Item i; (i = it.next()) != null; ) item(i);
                flushTop();
                markup.end();
            }
        }
    }

    /** The {@link Markup} method of output {@code method}: SEPM0016 when it is not one the serializer has. */
    private static int markupMethod(String method) {
        return switch (method) {
            case "xml" -> Markup.XML;
            case "xhtml" -> Markup.XHTML;
            case "html" -> Markup.HTML;
            case "text" -> Markup.TEXT;
            default -> throw XdmError.of("SEPM0016", "the output method " + method + " is not supported");
        };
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
        return byName(t.uri(w), t.local(w));
    }

    /** The method an element named {@code uri} and {@code local} chooses when it is the first thing serialized. */
    private static String byName(String uri, String local) {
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
        text(t.text, o, len, (t.kind[i] & Tree.ASCII) != 0, t.unescaped == null ? null : Tree.spans(t.unescaped, o, o + len), m);
    }

    /**
     * Writes the text of {@code len} UTF-8 bytes at {@code o} of {@code b}: the spans, pairs of start and end offsets from
     * {@code o}, are written without escaping; null for none.
     */
    private static void text(byte[] b, int o, int len, boolean ascii, int[] spans, Markup m) {
        if (spans == null) {
            m.text(b, o, len, ascii);
            return;
        }
        int at = 0;
        for (int k = 0; k < spans.length; k += 2) {
            m.text(b, o + at, spans[k] - at, ascii);
            m.unescapedText(b, o + spans[k], spans[k + 1] - spans[k], ascii);
            at = spans[k + 1];
        }
        m.text(b, o + at, len - at, ascii);
    }

    /** Writes the subtree of element {@code e}: its in-scope namespaces on it, then everything in document order. */
    private void element(Tree t, int e, Markup m) { element(t, e, ROOT, m); }

    /** How the start of the first element of a subtree declares the namespaces in scope: as a serialization's root does. */
    private static final int ROOT = -1;
    /** As the root of a copy does, where no default namespace is in scope; {@link #COPY_IN_DEFAULT} where one is. */
    private static final int COPY = 0, COPY_IN_DEFAULT = 1;
    /** As an element below the first of a subtree does: only the declarations it holds itself. */
    private static final int OWN = -2;

    /**
     * Writes the subtree of element {@code e}, its first start declaring the namespaces in scope as {@code scope} says:
     * {@link #ROOT}, {@link #COPY} or {@link #COPY_IN_DEFAULT}.
     */
    private void element(Tree t, int e, int scope, Markup m) {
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
                    start(t, i, i == e ? scope : OWN, m);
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

    /** Writes the start of element {@code e}, its namespaces declared as {@code scope} says ({@link #OWN} or as in {@link #element}). */
    private void start(Tree t, int e, int scope, Markup m) {
        m.startElement(name(t, e, t.name[e]));
        if (scope >= COPY) {
            copyScope(t, e, scope == COPY_IN_DEFAULT, m);
        } else if (scope == ROOT) {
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

    /**
     * Declares on {@code e}, the root of a copy, every binding in scope there, innermost declaration first and an
     * undeclaration not repeated, as a copy into a tree declares them; with {@code inDefault}, where a default namespace is
     * in scope, it is undeclared when {@code e} has none of its own and is in no namespace or undeclares it itself.
     */
    private static void copyScope(Tree t, int e, boolean inDefault, Markup m) {
        boolean[] seen = new boolean[t.docNames.prefixSlots()];
        int own = -1;
        for (int n = e; n >= 0; n = t.parent[n]) {
            if ((t.kind[n] & 7) != Tree.ELEMENT || (t.kind[n] & Tree.NS) == 0) continue;
            int first = t.firstNamespace(n);
            int last = first;
            while (last + 1 < t.namespaces && t.nsOwner[last + 1] == n) last++;
            for (int i = last; i >= first; i--) {
                int slot = t.nsPrefix[i];
                if (seen[slot]) continue;
                seen[slot] = true;
                int u = t.nsUri[i];
                if (slot == 0) own = u;
                if (u != 0) m.namespace(t.prefixString(slot), t.docNames.uri(u));
            }
        }
        if (inDefault && own <= 0 && (own == 0 || t.uri(t.name[e]).isEmpty())) m.namespace("", "");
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

    // ----- a result serialized as it is made

    /** For a result serialized as it is made: the parameters for the method its content chooses. */
    private Function<String, Params> output;
    private OutputStream stream;
    private long maxBytes;
    /** The method the parameters give whatever the content, or null when the content chooses. */
    private String given;
    /** The method, once decided. */
    private String method;
    /** What comes before the method is decided, to be written once it is: top-level whitespace, comments and PIs. */
    private List<Runnable> before;
    /** The number of elements open. */
    private int depth;
    /** The names of elements and attributes, each with the prefix it was last written with. */
    private HashMap<QName, Name> names;

    /**
     * A serialization of a result to {@code stream} as the result is made, at most {@code maxBytes} of it: events from
     * {@link #startElement} to {@link #close}, in document order, of the content of a document node built as XSLT builds
     * one, its namespaces fixed up. {@code output} gives the parameters a result is serialized with when its content
     * chooses the method its argument names, or null when it has not chosen: the first element or non-whitespace text
     * at the top level chooses, as {@link #defaultMethod} does for a finished result. Nothing is written before the
     * method is decided, and so no parameter is checked; the method is xml, xhtml, html or text. Errors are as
     * {@link #write} gives them.
     */
    public static Serializer open(Function<String, Params> output, OutputStream stream, long maxBytes, Run run) {
        Serializer s = new Serializer(run, null, null);
        s.output = output;
        s.stream = stream;
        s.maxBytes = maxBytes;
        s.given = output.apply(null).method();
        s.before = new ArrayList<>();
        s.names = new HashMap<>();
        return s;
    }

    /** Decides the method as the content chooses {@code chosen}: the output begins with what came before. */
    private void decide(String chosen) {
        Params q = output.apply(chosen);
        String m = q.method() != null ? q.method() : chosen;
        Charset cs = charset(q);
        check(q, m);
        p = q;
        method = m;
        out = Out.stream(run, stream, maxBytes, cs);
        markup = new Markup(out, run, markupMethod(m), q);
        List<Runnable> b = before;
        before = null;
        for (Runnable r : b) r.run();
    }

    /** Whether the content is still to choose the method; when the parameters give it, it is decided now. */
    private boolean undecided() {
        if (markup != null) return false;
        if (given == null) return true;
        decide(given);
        return false;
    }

    /** Starts an element named {@code name} with {@code prefix}; its namespaces and attributes follow. */
    public void startElement(QName name, String prefix) {
        run.tick();
        if (depth++ == 0 && undecided()) decide(byName(name.uri(), name.local()));
        flushTop();
        if (!markup.textOnly()) markup.startElement(name(name, prefix));
    }

    /** A namespace the element just started declares; an empty {@code uri} undeclares {@code prefix}. */
    public void namespace(String prefix, String uri) {
        if (!markup.textOnly()) markup.namespace(prefix, uri);
    }

    /**
     * An attribute of the element just started, its value {@code len} UTF-8 bytes of {@code b} from {@code off}, all ASCII
     * when {@code ascii}. The bytes are read when the start ends, at {@link #startContent}, and must not change before.
     */
    public void attribute(QName name, String prefix, byte[] b, int off, int len, boolean ascii) {
        run.tick();
        if (!markup.textOnly()) markup.attribute(name(name, prefix), b, off, len, ascii);
    }

    /** The start of the element just started is complete. */
    public void startContent() {
        if (!markup.textOnly()) markup.startContent();
    }

    public void endElement() {
        depth--;
        if (!markup.textOnly()) markup.endElement();
    }

    /**
     * A text node of {@code len} UTF-8 bytes of {@code b} from {@code off}, all ASCII when {@code ascii}: the spans, pairs
     * of start and end offsets from {@code off}, are written without escaping; null for none.
     */
    public void text(byte[] b, int off, int len, boolean ascii, int[] spans) {
        run.tick();
        if (depth > 0) {
            text(b, off, len, ascii, spans, markup);
            return;
        }
        if (undecided()) {
            if (Markup.isWhite(b, off, len)) {
                byte[] c = Arrays.copyOfRange(b, off, off + len);
                before.add(() -> topText(c, 0, c.length, ascii, spans));
                return;
            }
            decide("xml");
        }
        topText(b, off, len, ascii, spans);
    }

    /** Text at the top level: held to be joined with the text next to it, unless it has unescaped spans. */
    private void topText(byte[] b, int off, int len, boolean ascii, int[] spans) {
        if (spans == null) {
            top.append(new String(b, off, len, StandardCharsets.UTF_8));
            held();
            return;
        }
        flushTop();
        text(b, off, len, ascii, spans, markup);
    }

    /** A comment of {@code len} UTF-8 bytes of {@code b} from {@code off}. */
    public void comment(byte[] b, int off, int len) {
        run.tick();
        if (undecided()) {
            byte[] c = Arrays.copyOfRange(b, off, off + len);
            before.add(() -> {
                flushTop();
                markup.comment(c, 0, c.length);
            });
            return;
        }
        flushTop();
        markup.comment(b, off, len);
    }

    /** A processing instruction, its data {@code len} UTF-8 bytes of {@code b} from {@code off}. */
    public void pi(String target, byte[] b, int off, int len) {
        run.tick();
        if (undecided()) {
            byte[] c = Arrays.copyOfRange(b, off, off + len);
            before.add(() -> {
                flushTop();
                markup.pi(target, c, 0, c.length);
            });
            return;
        }
        flushTop();
        markup.pi(target, b, off, len);
    }

    /**
     * A copy of node {@code n} of {@code t}, an element, text, comment or PI, as a copy into a tree makes it: with
     * {@code inDefault} where a default namespace is in scope.
     */
    public void copy(Tree t, int n, boolean inDefault) {
        switch (t.kindOf(n)) {
            case Tree.ELEMENT -> {
                if (depth == 0 && undecided()) decide(byElement(t, n));
                flushTop();
                element(t, n, inDefault ? COPY_IN_DEFAULT : COPY, markup);
            }
            case Tree.TEXT -> {
                int o = t.data[n];
                int len = t.name[n];
                text(t.text, o, len, (t.kind[n] & Tree.ASCII) != 0, t.unescaped == null ? null : Tree.spans(t.unescaped, o, o + len));
            }
            case Tree.COMMENT -> comment(t.text, t.data[n], t.name[n]);
            case Tree.PI -> {
                int o = t.data[n];
                byte[] b = t.text;
                int len = b[o] & 0xFF | (b[o + 1] & 0xFF) << 8 | (b[o + 2] & 0xFF) << 16 | (b[o + 3] & 0xFF) << 24;
                pi(t.local(t.name[n]), b, o + 4, len);
            }
            default -> throw new IllegalArgumentException("a copy takes an element, text, comment or PI");
        }
    }

    /** Ends the output once the result is complete, flushes the stream, and gives what was written. */
    public Written close() {
        if (markup == null) decide(given != null ? given : "xml");
        flushTop();
        markup.end();
        return new Written(out.finish(), mediaType(p, method));
    }

    /** The name {@code name} written with {@code prefix}. */
    private Name name(QName name, String prefix) {
        Name n = names.get(name);
        if (n != null && n.prefix.equals(prefix)) return n;
        n = new Name(prefix, name.uri(), name.local());
        names.put(name, n);
        return n;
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
