package dev.rail8.xslt.xml;

import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.rail8.xslt.tree.Tree;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/** Helpers of the parser's tests: parsing with a counting meter, a text dump of a tree, and the rule corpus. */
final class Docs {

    /** One runtime with a fixed key for the tests that do not need their own. */
    static final XmlRuntime RT = new XmlRuntime(0x0123456789ABCDEFL, 0x0FEDCBA987654321L);

    private Docs() { }

    /** A meter that counts what is held, and fails when a charge would take it over {@code budget}. */
    static final class Counting implements Meter {
        final AtomicLong held = new AtomicLong();
        final AtomicLong peak = new AtomicLong();
        final long budget;

        Counting(long budget) { this.budget = budget; }

        Counting() { this(Long.MAX_VALUE); }

        @Override
        public void charge(long bytes) {
            if (bytes < 0) throw new IllegalArgumentException("a negative charge");
            long h = held.addAndGet(bytes);
            if (h > budget || h < 0) {
                held.addAndGet(-bytes);
                throw new IllegalStateException("over the meter's budget");
            }
            peak.accumulateAndGet(h, Math::max);
        }

        @Override
        public void release(long bytes) {
            if (bytes < 0) throw new IllegalArgumentException("a negative release");
            if (held.addAndGet(-bytes) < 0) throw new IllegalStateException("released more than was charged");
        }
    }

    static ParseEnv env(XmlRuntime rt, InputLimits limits, Meter m) { return new ParseEnv(rt, limits, m, () -> { }); }

    static ParseEnv env() { return env(RT, InputLimits.defaults(1L << 30, 1L << 30), new Counting()); }

    static ByteSource source(byte[] b) { return new ByteSource(() -> new ByteArrayInputStream(b), b.length, "urn:test"); }

    /** A source that hands out at most {@code chunk} bytes per read. */
    static ByteSource chunked(byte[] b, int chunk) {
        return new ByteSource(() -> new InputStream() {
            int at;

            @Override
            public int read() { return at < b.length ? b[at++] & 0xFF : -1; }

            @Override
            public int read(byte[] dst, int off, int len) {
                if (len == 0) return 0;
                if (at >= b.length) return -1;
                int n = Math.min(Math.min(len, chunk), b.length - at);
                System.arraycopy(b, at, dst, off, n);
                at += n;
                return n;
            }
        }, b.length, "urn:test");
    }

    static byte[] utf8(String s) { return s.getBytes(StandardCharsets.UTF_8); }

    static Tree parse(String doc) { return Xml.parse(source(utf8(doc)), Shape.DOCUMENT, env()); }

    static Tree parse(byte[] doc, Shape shape) { return Xml.parse(source(doc), shape, env()); }

    static ParseError error(String doc) { return error(utf8(doc), Shape.DOCUMENT, env()); }

    static ParseError error(byte[] doc, Shape shape, ParseEnv env) {
        return assertThrows(ParseError.class, () -> Xml.parse(source(doc), shape, env));
    }

    /**
     * The tree as text, one line per event: {@code S name {uri}} with {@code N prefix=uri} per namespace declaration,
     * {@code A[flags] name="value"} per attribute (flags d defaulted, i ID, r IDREF or IDREFS), {@code E}, {@code T "text"},
     * {@code C "comment"}, {@code P target "data"}, and {@code U name system public} per unparsed entity. An element in
     * whose scope {@code xml:space="preserve"} holds is marked {@code [preserve]}; a text node of whitespace only {@code [ws]}.
     */
    static String dump(Tree t) {
        return dump(t, t.kindOf(0) == Tree.DOCUMENT ? 1 : 0, t.nodes, null);
    }

    /**
     * The dump of nodes {@code from} to {@code to}; with {@code scope}, the first node's namespace lines are those lines
     * instead of its own declarations. Namespace lines are sorted per element: their order means nothing.
     */
    static String dump(Tree t, int from, int to, List<String> scope) {
        StringBuilder out = new StringBuilder();
        int[] open = new int[t.nodes + 1];
        int top = 0;
        for (int n = from; n < to; n++) {
            while (top > 0 && t.end[open[top - 1]] <= n) {
                out.append("E\n");
                top--;
            }
            switch (t.kindOf(n)) {
                case Tree.ELEMENT -> {
                    out.append("S ").append(qname(t.prefixOf(n), t.local(t.name[n])));
                    String uri = t.uri(t.name[n]);
                    if (!uri.isEmpty()) out.append(" {").append(escape(uri)).append('}');
                    if ((t.kind[n] & Tree.PRESERVE) != 0) out.append(" [preserve]");
                    out.append('\n');
                    List<String> ns = n == from && scope != null ? new ArrayList<>(scope) : declarations(t, n);
                    ns.sort(null);
                    for (String d : ns) out.append("  N ").append(d).append('\n');
                    for (int a = t.data[n]; a >= 0 && a < t.attributes && t.attrOwner[a] == n; a++) {
                        int w = t.attrName[a];
                        int f = t.attrFlags[a];
                        String flags = ((f & Tree.A_DEFAULTED) != 0 ? "d" : "") + ((f & Tree.A_ID) != 0 ? "i" : "")
                                + ((f & Tree.A_IDREFS) != 0 ? "r" : "");
                        out.append("  A").append(flags.isEmpty() ? "" : "[" + flags + "]").append(' ')
                                .append(qname(t.prefixOf(Tree.ATTRIBUTE | a), t.local(w)));
                        String au = t.uri(w);
                        if (!au.isEmpty()) out.append('{').append(escape(au)).append('}');
                        out.append("=\"").append(escape(t.value(Tree.ATTRIBUTE | a))).append("\"\n");
                    }
                    open[top++] = n;
                }
                case Tree.TEXT -> out.append("T ").append((t.kind[n] & Tree.WS) != 0 ? "[ws] " : "")
                        .append('"').append(escape(t.value(n))).append("\"\n");
                case Tree.COMMENT -> out.append("C \"").append(escape(t.value(n))).append("\"\n");
                case Tree.PI -> out.append("P ").append(t.local(t.name[n])).append(" \"").append(escape(t.value(n))).append("\"\n");
                default -> throw new IllegalStateException("a document node inside the tree");
            }
        }
        while (top-- > 0) out.append("E\n");
        if (scope != null) return out.toString();
        for (int u = 0; u < t.unparsedName.length; u++) {
            out.append("U ").append(t.unparsedName[u]).append(' ').append(t.unparsedSystem[u]).append(' ')
                    .append(t.unparsedPublic[u]).append('\n');
        }
        return out.toString();
    }

    /** The namespace declarations of element {@code e}, as {@code prefix=uri}. */
    static List<String> declarations(Tree t, int e) {
        List<String> out = new ArrayList<>();
        for (int k = t.firstNamespace(e); k >= 0 && k < t.namespaces && t.nsOwner[k] == e; k++) {
            out.add(t.prefixString(t.nsPrefix[k]) + "=" + escape(t.docNames.uri(t.nsUri[k])));
        }
        return out;
    }

    /** The bindings in scope at element {@code e}, innermost first, without undeclared prefixes, as {@code prefix=uri}. */
    static List<String> inScope(Tree t, int e) {
        List<String> seen = new ArrayList<>();
        List<String> out = new ArrayList<>();
        for (int n = e; n > 0; n = t.parent[n]) {
            for (String d : declarations(t, n)) {
                String prefix = d.substring(0, d.indexOf('='));
                if (seen.contains(prefix)) continue;
                seen.add(prefix);
                if (d.length() > prefix.length() + 1) out.add(d);
            }
        }
        return out;
    }

    private static String qname(String prefix, String local) { return prefix.isEmpty() ? local : prefix + ":" + local; }

    /** Characters below U+0020, U+007F to U+009F, U+2028, backslash and quote as {@code \}{@code u{hex}}. */
    static String escape(String s) {
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c >= 0x7F && c <= 0x9F || c == 0x2028 || c == '\\' || c == '"') {
                b.append("\\u{").append(Integer.toHexString(c)).append('}');
            } else {
                b.append(c);
            }
        }
        return b.toString();
    }

    /** One case of the rule corpus. */
    record Case(String title, boolean fragment, String jdkDiffers, byte[] doc, String expect, String events) {

        @Override
        public String toString() { return title; }
    }

    /** The corpus {@code rules.txt} next to this class. */
    static List<Case> corpus() {
        try (InputStream in = Docs.class.getResourceAsStream("rules.txt")) {
            if (in == null) throw new IllegalStateException("rules.txt is missing");
            return corpus(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static List<Case> corpus(Path file) throws IOException { return corpus(Files.readString(file)); }

    /**
     * Cases separated by lines {@code === title}; a title may start with {@code [fragment]} and {@code [jdk-differs: why]}.
     * The document's lines follow, with the escapes {@code \r}, {@code \n}, {@code \t}, {@code \}{@code u{hex}} and a doubled
     * backslash; then one line {@code --- accept}, {@code --- reject REASON RULE OFFSET} or {@code --- events} followed by
     * the {@link #dump} of its tree.
     */
    static List<Case> corpus(String text) {
        List<Case> out = new ArrayList<>();
        String[] lines = text.split("\n", -1);
        int i = 0;
        while (i < lines.length && !lines[i].startsWith("=== ")) i++;
        while (i < lines.length) {
            String title = lines[i++].substring(4);
            boolean fragment = false;
            String differs = null;
            while (title.startsWith("[")) {
                int close = title.indexOf(']');
                String tag = title.substring(1, close);
                if (tag.equals("fragment")) fragment = true;
                else if (tag.startsWith("jdk-differs: ")) differs = tag.substring(13);
                else throw new IllegalArgumentException("unknown tag " + tag);
                title = title.substring(close + 1).trim();
            }
            List<String> doc = new ArrayList<>();
            while (!lines[i].startsWith("--- ")) doc.add(lines[i++]);
            String expect = lines[i++].substring(4);
            StringBuilder events = new StringBuilder();
            for (; i < lines.length && !lines[i].startsWith("=== "); i++) {
                if (!lines[i].isEmpty()) events.append(lines[i]).append('\n');
            }
            out.add(new Case(title, fragment, differs, utf8(unescape(String.join("\n", doc))), expect, events.toString()));
        }
        return out;
    }

    static String unescape(String s) {
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\' || i + 1 == s.length()) {
                b.append(c);
                continue;
            }
            char n = s.charAt(++i);
            switch (n) {
                case 'r' -> b.append('\r');
                case 'n' -> b.append('\n');
                case 't' -> b.append('\t');
                case '\\' -> b.append('\\');
                case 'u' -> {
                    int close = s.indexOf('}', i);
                    b.appendCodePoint(Integer.parseInt(s.substring(i + 2, close), 16));
                    i = close;
                }
                default -> throw new IllegalArgumentException("unknown escape \\" + n);
            }
        }
        return b.toString();
    }
}
