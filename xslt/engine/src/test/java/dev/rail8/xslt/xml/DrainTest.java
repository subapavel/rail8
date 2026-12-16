package dev.rail8.xslt.xml;

import static org.assertj.core.api.Assertions.assertThat;

import dev.rail8.xslt.tree.DocNames;
import dev.rail8.xslt.tree.Names;
import dev.rail8.xslt.tree.Tree;

import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The tree path's loop inside the scanner, {@link XmlScanner#drain}, writes what a loop over {@link XmlScanner#next} writes:
 * the same writer, array by array, the same tree, and the same error with the same place. And every limit the scanner
 * raises ends a document one above it in the same way on the tree path and on a reader's own loop.
 */
class DrainTest {

    private static final int[] CHUNKS = {1, 2, 3, 5, 7, 16, 4096};
    private static final InputLimits L = new InputLimits(1L << 30, 1L << 30, 1_000, 10_000, 64L << 10, 1L << 20, 16, 1L << 30);

    static List<Docs.Case> cases() { return Docs.corpus(); }

    /** What a read ended in: the writer's contents, or the error's fields with its line and column. */
    private record Outcome(TreeWriter writer, Tree tree, String error) { }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void drain_writes_what_the_loop_over_next_writes(Docs.Case c) {
        Shape shape = c.fragment() ? Shape.FRAGMENT : Shape.DOCUMENT;
        for (int chunk : CHUNKS) {
            XmlRuntime small = new XmlRuntime(1L, 2L, 16);
            Outcome a = read(small, Docs.chunked(c.doc(), chunk), c.doc().length, shape, DrainTest::loop);
            Outcome b = read(small, Docs.chunked(c.doc(), chunk), c.doc().length, shape, XmlScanner::drain);
            String parsed = parsed(small, Docs.chunked(c.doc(), chunk), shape, b.tree);
            assertThat(b.error).as("chunks of %d", chunk).isEqualTo(a.error);
            assertThat(parsed).as("chunks of %d, Xml.parse", chunk).isEqualTo(b.error == null ? "equal" : b.error);
            if (a.error == null) assertSameWriter(a.writer, b.writer, "chunks of " + chunk);
        }
    }

    /**
     * The fixed bounds, lowered as the limits' tests lower them: distinct names and prefixes, which the scanner's name
     * tables raise, and nodes, attributes and text, which the writer raises while it writes a token. Each error is placed
     * alike on every path.
     */
    @Test
    void an_error_of_a_fixed_bound_is_placed_alike_on_every_path() {
        int nodes = 5000;
        int attrs = 2000;
        int text = 100_000;
        List<Object[]> docs = List.of(
                new Object[] {lowered(3, 2, 1 << 30, 1 << 30, 1L << 30), "<n1><n2/><n3/><n4/></n1>", ParseError.Reason.NAMES},
                new Object[] {lowered(100, 3, 1 << 30, 1 << 30, 1L << 30), "<a xmlns:p='urn:1' xmlns:q='urn:2' xmlns:r='urn:3'/>",
                    ParseError.Reason.NAMES},
                new Object[] {lowered(DocNames.MAX_NAMES, DocNames.MAX_PREFIXES, nodes, 1 << 30, 1L << 30),
                    "<r>\n" + "<e/>".repeat(nodes - 1) + "\n</r>", ParseError.Reason.TREE},
                new Object[] {lowered(DocNames.MAX_NAMES, DocNames.MAX_PREFIXES, 1 << 30, attrs, 1L << 30),
                    "<r>\n" + "<e x='1'/>".repeat(attrs + 1) + "\n</r>", ParseError.Reason.TREE},
                new Object[] {lowered(DocNames.MAX_NAMES, DocNames.MAX_PREFIXES, 1 << 30, 1 << 30, text),
                    "<r>\n" + "x".repeat(text + 1) + "\n</r>", ParseError.Reason.TREE});
        for (Object[] d : docs) {
            XmlRuntime rt = (XmlRuntime) d[0];
            byte[] doc = Docs.utf8((String) d[1]);
            for (int chunk : new int[] {3, 4096}) {
                Outcome a = read(rt, Docs.chunked(doc, chunk), doc.length, Shape.DOCUMENT, DrainTest::loop);
                Outcome b = read(rt, Docs.chunked(doc, chunk), doc.length, Shape.DOCUMENT, XmlScanner::drain);
                String parsed = parsed(rt, Docs.chunked(doc, chunk), Shape.DOCUMENT, null);
                assertThat(a.error).as("%s, chunks of %d", d[1], chunk).isNotNull().startsWith(d[2] + " ")
                        .doesNotContain(" -1 -1");
                assertThat(b.error).as("%s, chunks of %d", d[1], chunk).isEqualTo(a.error);
                assertThat(parsed).as("%s, chunks of %d, Xml.parse", d[1], chunk).isEqualTo(a.error);
            }
        }
    }

    /**
     * A bound the writer raises, on a pooled set that a parse of the same size used before, so the set comes back with its
     * scanner as it was and is reset before {@link Xml#parse} rethrows: the error still has its line and column.
     */
    @Test
    void an_error_of_the_writer_on_a_reused_set_keeps_its_line_and_column() {
        int nodes = 5000;
        XmlRuntime rt = lowered(DocNames.MAX_NAMES, DocNames.MAX_PREFIXES, nodes, 1 << 30, 1L << 30);
        ParseEnv env = Docs.env(rt, L, new Docs.Counting());
        byte[] fits = Docs.utf8("<r>" + "<e/>".repeat(nodes - 2) + "</r>");
        byte[] over = Docs.utf8("<r>\n" + "<e/>".repeat(nodes - 1) + "</r>");
        for (int i = 0; i < 2; i++) {
            assertThat(Xml.parse(Docs.source(fits), Shape.DOCUMENT, env).nodes).isEqualTo(nodes);
            ParseError e = Docs.error(over, Shape.DOCUMENT, env);
            assertThat(e.reason()).isEqualTo(ParseError.Reason.TREE);
            assertThat(new long[] {e.line(), e.column()}).as("offset %d", e.offset())
                    .containsExactly(2, e.offset() - 4 + 1);
        }
    }

    /** Each limit the scanner raises, one above: the same error through {@link Xml#parse} and through {@link Xml#scan}. */
    @Test
    void a_limit_the_scanner_raises_ends_both_paths_alike() {
        String ten = "<!DOCTYPE a [<!ENTITY e '0123456789'>]>";
        String nest = "<!DOCTYPE a [<!ENTITY e1 'x'><!ENTITY e2 '&e1;'><!ENTITY e3 '&e2;'><!ENTITY e4 '&e3;'>]>";
        String doc0 = "<a>0123456789</a>";
        String dtd = "<!DOCTYPE r [<!ATTLIST e a CDATA '1' b CDATA '2' c CDATA '3'>]>";
        Object[][] rows = {
            {"maxBytes", Docs.RT, limits(doc0.length() - 1, 1000, 10, 100, 100, 4), doc0, ParseError.Reason.BYTES},
            {"depth", Docs.RT, limits(1L << 30, 3, 10, 100, 100, 4), "<a><b><c><d/></c></b></a>", ParseError.Reason.DEPTH},
            {"depth of a content model", Docs.RT, limits(1L << 30, 3, 10, 100, 100, 4),
                "<!DOCTYPE a [<!ELEMENT a ((((b))))>]><a/>", ParseError.Reason.DEPTH},
            {"attributes", Docs.RT, limits(1L << 30, 100, 3, 100, 100, 4), "<a x='1' y='2' z='3' w='4'/>",
                ParseError.Reason.ATTRIBUTES},
            {"nameBytes", Docs.RT, limits(1L << 30, 100, 10, 4, 100, 4), "<a abcde='1'/>", ParseError.Reason.NAME},
            {"entityBytes", Docs.RT, limits(1L << 30, 100, 10, 100, 10, 4), ten + "<a>&e;&e;</a>", ParseError.Reason.ENTITY},
            {"entityDepth", Docs.RT, limits(1L << 30, 100, 10, 100, 100, 3), nest + "<a>&e4;</a>", ParseError.Reason.ENTITY},
            {"defaulted attributes", lowered(DocNames.MAX_NAMES, DocNames.MAX_PREFIXES, 1 << 30, 1 << 30, 1L << 30, 5),
                L, dtd + "<r><e/><e/></r>", ParseError.Reason.DEFAULTS},
            {"distinct names", lowered(3, 2, 1 << 30, 1 << 30, 1L << 30), L, "<n1><n2/><n3/><n4/></n1>",
                ParseError.Reason.NAMES},
            {"distinct prefixes", lowered(100, 3, 1 << 30, 1 << 30, 1L << 30), L,
                "<a xmlns:p='urn:1' xmlns:q='urn:2' xmlns:r='urn:3'/>", ParseError.Reason.NAMES},
        };
        for (Object[] r : rows) {
            XmlRuntime rt = (XmlRuntime) r[1];
            InputLimits l = (InputLimits) r[2];
            byte[] doc = Docs.utf8((String) r[3]);
            ParseError parsed = Docs.error(doc, Shape.DOCUMENT, Docs.env(rt, l, new Docs.Counting()));
            ParseError scanned = null;
            try (XmlScanner s = Xml.scan(Docs.source(doc), Shape.DOCUMENT, Docs.env(rt, l, new Docs.Counting()))) {
                while (s.next() != XmlScanner.EOF) { }
            } catch (ParseError e) {
                scanned = e;
            }
            assertThat(parsed.reason()).as((String) r[0]).isEqualTo(r[4]);
            assertThat(scanned).as((String) r[0]).isNotNull();
            assertThat(fields(scanned, false)).as((String) r[0]).isEqualTo(fields(parsed, false));
        }
    }

    // ----- the two ways of reading one scanner

    /** The loop that the tree path ran before {@link XmlScanner#drain}: its dispatch only, over {@link XmlScanner#next}. */
    private static void loop(XmlScanner s) {
        TreeWriter w = s.writer;
        for (;;) {
            switch (s.next()) {
                case XmlScanner.START -> w.startFrom(s);
                case XmlScanner.END -> w.endElement();
                case XmlScanner.TEXT -> w.text(s.value, s.valueStart, s.valueLength, s.flags, (s.flags & XmlScanner.F_MORE) != 0);
                case XmlScanner.COMMENT -> w.comment(s.value, s.valueStart, s.valueLength, s.flags);
                case XmlScanner.PI -> w.pi(s.name, s.value, s.valueStart, s.valueLength);
                default -> {
                    return;
                }
            }
        }
    }

    /**
     * Reads {@code src} from a scanner that {@link Xml#scan} opened, into a writer begun as {@link Xml#parse} begins its own,
     * by {@code how}. An error is placed by the scanner as {@link Xml#parse} places it.
     */
    private static Outcome read(XmlRuntime rt, ByteSource src, long size, Shape shape, Consumer<XmlScanner> how) {
        ParseEnv env = Docs.env(rt, L, new Docs.Counting());
        try (XmlScanner s = Xml.scan(src, shape, env)) {
            TreeWriter w = TreeWriter.sized(size);
            w.begin(rt, s.docNames().snapshot(), s, env.meter(), size, shape == Shape.MODULE);
            s.writer = w;
            w.document();
            try {
                how.accept(s);
            } catch (ParseError e) {
                return new Outcome(null, null, fields(s.located(e), true));
            }
            assertThat(s.next()).as("EOF repeats").isEqualTo(XmlScanner.EOF);
            TreeWriter copy = snapshot(w);
            return new Outcome(copy, w.finish(s.systemId(), s.systemId(), false, s, false), null);
        }
    }

    /** The outcome of {@link Xml#parse}: its error's fields, or "equal" when its tree equals {@code expected}. */
    private static String parsed(XmlRuntime rt, ByteSource src, Shape shape, Tree expected) {
        Tree t;
        try {
            t = Xml.parse(src, shape, Docs.env(rt, L, new Docs.Counting()));
        } catch (ParseError e) {
            return fields(e, true);
        }
        assertThat(expected).as("Xml.parse accepts what drain rejected").isNotNull();
        assertThat(Docs.dump(t)).isEqualTo(Docs.dump(expected));
        assertThat(kinds(t)).isEqualTo(kinds(expected));
        return "equal";
    }

    private static String fields(ParseError e, boolean placed) {
        String f = e.reason() + " " + e.rule() + " " + e.offset();
        return placed ? f + " " + e.line() + " " + e.column() : f;
    }

    /** The kind byte of every node and the flags of every attribute, which the dump does not show in full. */
    private static String kinds(Tree t) {
        return Arrays.toString(Arrays.copyOf(t.kind, t.nodes)) + Arrays.toString(Arrays.copyOf(t.attrFlags, t.attributes));
    }

    /** A writer holding copies of {@code w}'s arrays up to their counts, taken before {@code finish} hands them out. */
    private static TreeWriter snapshot(TreeWriter w) {
        TreeWriter c = TreeWriter.sized(0);
        c.kind = Arrays.copyOf(w.kind, w.nodes);
        c.name = Arrays.copyOf(w.name, w.nodes);
        c.parent = Arrays.copyOf(w.parent, w.nodes);
        c.end = Arrays.copyOf(w.end, w.nodes);
        c.data = Arrays.copyOf(w.data, w.nodes);
        c.nodes = w.nodes;
        c.attrOwner = Arrays.copyOf(w.attrOwner, w.attrs);
        c.attrName = Arrays.copyOf(w.attrName, w.attrs);
        c.attrStart = Arrays.copyOf(w.attrStart, w.attrs);
        c.attrLength = Arrays.copyOf(w.attrLength, w.attrs);
        c.attrFlags = Arrays.copyOf(w.attrFlags, w.attrs);
        c.attrs = w.attrs;
        c.nsOwner = Arrays.copyOf(w.nsOwner, w.nss);
        c.nsPrefix = Arrays.copyOf(w.nsPrefix, w.nss);
        c.nsUri = Arrays.copyOf(w.nsUri, w.nss);
        c.nss = w.nss;
        c.text = Arrays.copyOf(w.text, w.textLen);
        c.textLen = w.textLen;
        c.wideNode = Arrays.copyOf(w.wideNode, w.wides);
        c.widePrefix = Arrays.copyOf(w.widePrefix, w.wides);
        c.wides = w.wides;
        c.wideAttr = Arrays.copyOf(w.wideAttr, w.wideAttrs);
        c.wideAttrPrefix = Arrays.copyOf(w.wideAttrPrefix, w.wideAttrs);
        c.wideAttrs = w.wideAttrs;
        return c;
    }

    private static void assertSameWriter(TreeWriter a, TreeWriter b, String as) {
        Object[][] pairs = {
            {"kind", a.kind, b.kind}, {"name", a.name, b.name}, {"parent", a.parent, b.parent}, {"end", a.end, b.end},
            {"data", a.data, b.data}, {"attrOwner", a.attrOwner, b.attrOwner}, {"attrName", a.attrName, b.attrName},
            {"attrStart", a.attrStart, b.attrStart}, {"attrLength", a.attrLength, b.attrLength},
            {"attrFlags", a.attrFlags, b.attrFlags}, {"nsOwner", a.nsOwner, b.nsOwner}, {"nsPrefix", a.nsPrefix, b.nsPrefix},
            {"nsUri", a.nsUri, b.nsUri}, {"text", a.text, b.text}, {"wideNode", a.wideNode, b.wideNode},
            {"widePrefix", a.widePrefix, b.widePrefix}, {"wideAttr", a.wideAttr, b.wideAttr},
            {"wideAttrPrefix", a.wideAttrPrefix, b.wideAttrPrefix},
        };
        for (Object[] p : pairs) assertThat(p[2]).as("%s: %s", as, p[0]).isEqualTo(p[1]);
        assertThat(new int[] {b.nodes, b.attrs, b.nss, b.textLen, b.wides, b.wideAttrs}).as("%s: counts", as)
                .isEqualTo(new int[] {a.nodes, a.attrs, a.nss, a.textLen, a.wides, a.wideAttrs});
    }

    // ----- limits

    private static InputLimits limits(long maxBytes, int depth, int attributes, long nameBytes, long entityBytes,
                                      int entityDepth) {
        return new InputLimits(maxBytes, 1L << 30, depth, attributes, nameBytes, entityBytes, entityDepth, 1L << 30);
    }

    private static XmlRuntime lowered(int names, int prefixes, int nodes, int attributes, long text) {
        return lowered(names, prefixes, nodes, attributes, text, 65_536);
    }

    private static XmlRuntime lowered(int names, int prefixes, int nodes, int attributes, long text, long defaultsBase) {
        return new XmlRuntime(5L, 6L, new Names(5L, 6L), ScratchPool.standard(),
                new XmlRuntime.Bounds(names, prefixes, nodes, attributes, text, defaultsBase, defaultsBase == 65_536 ? 4 : 0,
                        64 << 10));
    }
}
