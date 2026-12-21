package dev.rail8.xslt.xml;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.rail8.xslt.tree.DocNames;
import dev.rail8.xslt.tree.Names;
import dev.rail8.xslt.tree.Tree;

import java.io.ByteArrayInputStream;
import java.util.List;

import org.junit.jupiter.api.Test;

/** Each limit of {@link InputLimits} at its value passes and one above fails with its reason; so does each fixed bound. */
class LimitsTest {

    private static final InputLimits D = InputLimits.defaults(1L << 30, 1L << 30);

    private static InputLimits with(long maxBytes, long treeBytes, int depth, int attributes, long nameBytes,
                                    long entityBytes, int entityDepth, long tokenBytes) {
        return new InputLimits(maxBytes, treeBytes, depth, attributes, nameBytes, entityBytes, entityDepth, tokenBytes);
    }

    private static Tree parse(String doc, InputLimits l) {
        return Xml.parse(Docs.source(Docs.utf8(doc)), Shape.DOCUMENT, Docs.env(Docs.RT, l, new Docs.Counting()));
    }

    private static ParseError.Reason reason(String doc, InputLimits l) {
        return assertThrows(ParseError.class, () -> parse(doc, l)).reason();
    }

    /** Scans to the end; the error's reason, or null. */
    private static ParseError.Reason scanned(String doc, InputLimits l) {
        byte[] b = Docs.utf8(doc);
        try (XmlScanner s = Xml.scan(Docs.source(b), Shape.DOCUMENT, Docs.env(Docs.RT, l, new Docs.Counting()))) {
            while (s.next() != XmlScanner.EOF) { }
            return null;
        } catch (ParseError e) {
            return e.reason();
        }
    }

    @Test
    void the_body_ends_at_max_bytes_whether_its_size_is_known_or_not() {
        String doc = "<a>0123456789</a>";
        int n = doc.length();
        InputLimits at = with(n, 1L << 30, 1000, 10, 100, 100, 4, 1L << 20);
        InputLimits below = with(n - 1, 1L << 30, 1000, 10, 100, 100, 4, 1L << 20);
        assertThat(parse(doc, at).nodes).isEqualTo(3);
        assertThat(reason(doc, below)).isEqualTo(ParseError.Reason.BYTES);
        byte[] b = Docs.utf8(doc);
        ByteSource unknown = new ByteSource(() -> new ByteArrayInputStream(b), -1, "urn:test");
        assertThat(Xml.parse(unknown, Shape.DOCUMENT, Docs.env(Docs.RT, at, new Docs.Counting())).nodes).isEqualTo(3);
        assertThatThrownBy(() -> Xml.parse(unknown, Shape.DOCUMENT, Docs.env(Docs.RT, below, new Docs.Counting())))
                .isInstanceOfSatisfying(ParseError.class, e -> assertThat(e.reason()).isEqualTo(ParseError.Reason.BYTES));
        assertThat(scanned(doc, at)).isNull();
        assertThat(scanned(doc, below)).isEqualTo(ParseError.Reason.BYTES);
        // a body longer than the bytes read to detect its encoding: counted as the feed reads on
        byte[] longer = Docs.utf8("<a>" + "0123456789".repeat(500) + "</a>");
        InputLimits atLonger = with(longer.length, 1L << 30, 1000, 10, 100, 100, 4, 1L << 20);
        InputLimits belowLonger = with(longer.length - 1, 1L << 30, 1000, 10, 100, 100, 4, 1L << 20);
        for (ByteSource src : List.of(Docs.source(longer), Docs.chunked(longer, 7))) {
            assertThat(Xml.parse(src, Shape.DOCUMENT, Docs.env(Docs.RT, atLonger, new Docs.Counting())).nodes).isEqualTo(3);
            assertThatThrownBy(() -> Xml.parse(src, Shape.DOCUMENT, Docs.env(Docs.RT, belowLonger, new Docs.Counting())))
                    .isInstanceOfSatisfying(ParseError.class, e -> assertThat(e.reason()).isEqualTo(ParseError.Reason.BYTES));
        }
    }

    @Test
    void the_tree_path_ends_at_tree_bytes_and_scan_does_not_apply_it() {
        String doc = "<a>" + "x".repeat(100) + "</a>";
        int n = doc.length();
        assertThat(parse(doc, with(1L << 30, n, 1000, 10, 100, 100, 4, 1L << 20)).nodes).isEqualTo(3);
        assertThat(reason(doc, with(1L << 30, n - 1, 1000, 10, 100, 100, 4, 1L << 20))).isEqualTo(ParseError.Reason.TREE);
        assertThat(scanned(doc, with(1L << 30, n - 1, 1000, 10, 100, 100, 4, 1L << 20))).isNull();
        // a body longer than the bytes read to detect its encoding: counted as the feed reads on
        byte[] longer = Docs.utf8("<a>" + "x".repeat(5000) + "</a>");
        InputLimits atLonger = with(1L << 30, longer.length, 1000, 10, 100, 100, 4, 1L << 20);
        InputLimits belowLonger = with(1L << 30, longer.length - 1, 1000, 10, 100, 100, 4, 1L << 20);
        for (ByteSource src : List.of(Docs.source(longer), Docs.chunked(longer, 7))) {
            assertThat(Xml.parse(src, Shape.DOCUMENT, Docs.env(Docs.RT, atLonger, new Docs.Counting())).nodes).isEqualTo(3);
            assertThatThrownBy(() -> Xml.parse(src, Shape.DOCUMENT, Docs.env(Docs.RT, belowLonger, new Docs.Counting())))
                    .isInstanceOfSatisfying(ParseError.class, e -> assertThat(e.reason()).isEqualTo(ParseError.Reason.TREE));
        }
    }

    @Test
    void a_finished_tree_is_charged_the_strings_its_local_names_may_keep() {
        StringBuilder doc = new StringBuilder("<root-of-this-document-only>");
        for (int i = 0; i < 300; i++) doc.append("<local-name-of-this-document-only-").append(i).append("/>");
        Tree t = parse(doc.append("</root-of-this-document-only>").toString(), D);
        DocNames n = t.docNames;
        long tables = n.uriTable().frozenBytes() + n.localTable().frozenBytes() + n.nameTable().frozenBytes()
                + n.prefixTable().frozenBytes() + 64;
        // the array of 301 references, and per name a string of two bytes per UTF-8 byte
        long strings = 16 + 8L * 301;
        for (int e = 0; e < 301; e++) strings += 40 + 2L * n.localTable().len(e);
        assertThat(n.localTable().count()).isEqualTo(301);
        assertThat(n.frozenBytes()).isEqualTo(tables + strings);
        assertThat(t.bytes()).isGreaterThan(tables + strings);
    }

    @Test
    void depth_counts_open_elements_and_the_groups_of_a_content_model() {
        InputLimits l = with(1L << 30, 1L << 30, 3, 10, 100, 100, 4, 1L << 20);
        assertThat(parse("<a><b><c/></b></a>", l).nodes).isEqualTo(4);
        assertThat(reason("<a><b><c><d/></c></b></a>", l)).isEqualTo(ParseError.Reason.DEPTH);
        assertThat(parse("<!DOCTYPE a [<!ELEMENT a (((b)))>]><a/>", l).nodes).isEqualTo(2);
        assertThat(reason("<!DOCTYPE a [<!ELEMENT a ((((b))))>]><a/>", l)).isEqualTo(ParseError.Reason.DEPTH);
        assertThat(scanned("<a><b><c><d/></c></b></a>", l)).isEqualTo(ParseError.Reason.DEPTH);
    }

    @Test
    void attributes_count_written_defaulted_and_namespace_declarations_together() {
        InputLimits l = with(1L << 30, 1L << 30, 100, 3, 100, 100, 4, 1L << 20);
        assertThat(parse("<a x='1' y='2' z='3'/>", l).attributes).isEqualTo(3);
        assertThat(reason("<a x='1' y='2' z='3' w='4'/>", l)).isEqualTo(ParseError.Reason.ATTRIBUTES);
        assertThat(parse("<!DOCTYPE a [<!ATTLIST a d CDATA 'v'>]><a xmlns='urn:d' x='1'/>", l).attributes).isEqualTo(2);
        assertThat(reason("<!DOCTYPE a [<!ATTLIST a d CDATA 'v'>]><a xmlns='urn:d' x='1' y='2'/>", l))
                .isEqualTo(ParseError.Reason.ATTRIBUTES);
        assertThat(scanned("<a x='1' y='2' z='3' w='4'/>", l)).isEqualTo(ParseError.Reason.ATTRIBUTES);
    }

    @Test
    void name_bytes_bound_every_kind_of_name() {
        InputLimits l = with(1L << 30, 1L << 30, 100, 10, 4, 100, 4, 1L << 20);
        String four = "abcd";
        String five = "abcde";
        String[] forms = {
            "<%s/>",
            "<a %s='1'/>",
            "<a><?%s d?></a>",
            "<!DOCTYPE a [<!ENTITY %s 'x'>]><a/>",
            "<!DOCTYPE a [<!NOTATION %s SYSTEM 'n'>]><a/>",
            "<!DOCTYPE a [<!ATTLIST a x (%s|b) #IMPLIED>]><a/>",
            "<!DOCTYPE %s><a/>",
        };
        for (String f : forms) {
            assertThat(parse(f.formatted(four), l)).as(f).isNotNull();
            assertThat(reason(f.formatted(five), l)).as(f).isEqualTo(ParseError.Reason.NAME);
        }
        // a prefixed name counts all its bytes, and so does a namespace declaration's
        InputLimits seven = with(1L << 30, 1L << 30, 100, 10, 7, 100, 4, 1L << 20);
        assertThat(parse("<p:cdefg xmlns:p='urn:p'/>", seven)).isNotNull();
        assertThat(reason("<p:cdefgh xmlns:p='urn:p'/>", seven)).isEqualTo(ParseError.Reason.NAME);
        assertThat(reason("<a xmlns:pq='urn:p'/>", seven)).isEqualTo(ParseError.Reason.NAME);
    }

    @Test
    void entity_bytes_count_every_reference_and_entity_depth_the_references_in_progress() {
        String ten = "<!DOCTYPE a [<!ENTITY e '0123456789'>]>";
        InputLimits l = with(1L << 30, 1L << 30, 100, 10, 100, 10, 4, 1L << 20);
        assertThat(parse(ten + "<a>&e;</a>", l).nodes).isEqualTo(3);
        assertThat(reason(ten + "<a>&e;&e;</a>", l)).isEqualTo(ParseError.Reason.ENTITY);
        assertThat(reason(ten + "<a x='&e;'>&e;</a>", l)).isEqualTo(ParseError.Reason.ENTITY);
        assertThat(reason("<!DOCTYPE a [<!ENTITY e '0123456789'><!ATTLIST a x CDATA '&e;&e;'>]><a/>", l))
                .isEqualTo(ParseError.Reason.ENTITY);
        assertThat(reason("<!DOCTYPE a [<!ENTITY % p '<!ENTITY e \"x\">'>%p;%p;]><a/>",
                with(1L << 30, 1L << 30, 100, 10, 100, 20, 4, 1L << 20))).isEqualTo(ParseError.Reason.ENTITY);
        assertThat(scanned(ten + "<a>&e;&e;</a>", l)).isEqualTo(ParseError.Reason.ENTITY);
        // one byte over, in content and in an attribute value
        String tenAndOne = "<!DOCTYPE a [<!ENTITY e '0123456789'><!ENTITY o 'x'>]>";
        assertThat(parse(tenAndOne + "<a x='&e;'/>", l).attributes).isEqualTo(1);
        assertThat(reason(tenAndOne + "<a>&e;&o;</a>", l)).isEqualTo(ParseError.Reason.ENTITY);
        assertThat(reason(tenAndOne + "<a x='&e;&o;'/>", l)).isEqualTo(ParseError.Reason.ENTITY);

        String nest = "<!DOCTYPE a [<!ENTITY e1 'x'><!ENTITY e2 '&e1;'><!ENTITY e3 '&e2;'><!ENTITY e4 '&e3;'>]>";
        InputLimits three = with(1L << 30, 1L << 30, 100, 10, 100, 100, 3, 1L << 20);
        assertThat(parse(nest + "<a>&e3;</a>", three).nodes).isEqualTo(3);
        assertThat(reason(nest + "<a>&e4;</a>", three)).isEqualTo(ParseError.Reason.ENTITY);
        assertThat(reason(nest + "<a x='&e4;'/>", three)).isEqualTo(ParseError.Reason.ENTITY);
        assertThat(parse(nest + "<a x='&e3;'/>", three).nodes).isEqualTo(2);
    }

    @Test
    void token_bytes_bound_one_token_on_the_scan_path_and_tree_bytes_on_the_tree_path() {
        String comment = "<!--" + "c".repeat(100) + "-->";
        String doc = "<a>" + comment + "</a>";
        int t = comment.length();
        assertThat(scanned(doc, with(1L << 30, 1L << 30, 100, 10, 100, 100, 4, t))).isNull();
        assertThat(scanned(doc, with(1L << 30, 1L << 30, 100, 10, 100, 100, 4, t - 1))).isEqualTo(ParseError.Reason.TOKEN);
        // text is exempt: it arrives in pieces
        String text = "<a>" + "x".repeat(1000) + "</a>";
        assertThat(scanned(text, with(1L << 30, 1L << 30, 100, 10, 100, 100, 4, 64))).isNull();
        // on the tree path the token bound is treeBytes
        assertThat(parse(doc, with(1L << 30, 1L << 30, 100, 10, 100, 100, 4, 16)).nodes).isEqualTo(3);
        // the largest window, whatever the limits say
        assertThat(InputLimits.MAX_TOKEN).isEqualTo((1L << 31) - 64);
    }

    @Test
    void the_meters_own_error_ends_the_parse_and_leaves_it_at_zero() {
        Docs.Counting m = new Docs.Counting(100);
        assertThatThrownBy(() -> Xml.parse(Docs.source(Docs.utf8("<a/>")), Shape.DOCUMENT, Docs.env(Docs.RT, D, m)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("budget");
        assertThat(m.held.get()).isZero();
    }

    // ----- the fixed bounds, lowered through the runtime's test constructor

    private static XmlRuntime lowered(int names, int prefixes, int nodes, int attributes, long text, long defaultsBase,
                                      int perByte) {
        return new XmlRuntime(5L, 6L, new Names(5L, 6L), ScratchPool.standard(),
                new XmlRuntime.Bounds(names, prefixes, nodes, attributes, text, defaultsBase, perByte, 64 << 10));
    }

    private static ParseError.Reason reason(XmlRuntime rt, String doc) {
        return assertThrows(ParseError.class,
                () -> Xml.parse(Docs.source(Docs.utf8(doc)), Shape.DOCUMENT, Docs.env(rt, D, new Docs.Counting()))).reason();
    }

    private static Tree parse(XmlRuntime rt, String doc) {
        return Xml.parse(Docs.source(Docs.utf8(doc)), Shape.DOCUMENT, Docs.env(rt, D, new Docs.Counting()));
    }

    @Test
    void the_bounds_on_distinct_names_and_prefixes_end_in_names() {
        XmlRuntime rt = lowered(3, 2, 1 << 30, 1 << 30, 1L << 30, 65_536, 4);
        assertThat(parse(rt, "<n1><n2/><n3/><n1/></n1>").nodes).isEqualTo(5);
        assertThat(reason(rt, "<n1><n2/><n3/><n4/></n1>")).isEqualTo(ParseError.Reason.NAMES);
        // the prefix xml holds one slot of every document
        XmlRuntime two = lowered(100, 3, 1 << 30, 1 << 30, 1L << 30, 65_536, 4);
        assertThat(parse(two, "<a xmlns:p='urn:1' xmlns:q='urn:2'/>").namespaces).isEqualTo(2);
        assertThat(reason(two, "<a xmlns:p='urn:1' xmlns:q='urn:2' xmlns:r='urn:3'/>")).isEqualTo(ParseError.Reason.NAMES);
        // the engine's own bounds, which the lowered ones stand in for
        assertThat(XmlRuntime.Bounds.FIXED.docNames()).isEqualTo((1 << 24) - (1 << 20));
        assertThat(XmlRuntime.Bounds.FIXED.prefixes()).isEqualTo((1 << 20) - 1);
    }

    /** The tree bounds are checked as the arrays grow past their pooled sizes, so the lowered ones lie above those. */
    @Test
    void the_bounds_on_nodes_attributes_and_text_end_in_tree() {
        int nodes = 5000;
        XmlRuntime n = lowered(DocNames.MAX_NAMES, DocNames.MAX_PREFIXES, nodes, 1 << 30, 1L << 30, 65_536, 4);
        assertThat(parse(n, "<r>" + "<e/>".repeat(nodes - 2) + "</r>").nodes).isEqualTo(nodes);
        assertThat(reason(n, "<r>" + "<e/>".repeat(nodes - 1) + "</r>")).isEqualTo(ParseError.Reason.TREE);
        int attrs = 2000;
        XmlRuntime a = lowered(DocNames.MAX_NAMES, DocNames.MAX_PREFIXES, 1 << 30, attrs, 1L << 30, 65_536, 4);
        assertThat(parse(a, "<r>" + "<e x='1'/>".repeat(attrs) + "</r>").attributes).isEqualTo(attrs);
        assertThat(reason(a, "<r>" + "<e x='1'/>".repeat(attrs + 1) + "</r>")).isEqualTo(ParseError.Reason.TREE);
        int text = 100_000;
        XmlRuntime t = lowered(DocNames.MAX_NAMES, DocNames.MAX_PREFIXES, 1 << 30, 1 << 30, text, 65_536, 4);
        assertThat(parse(t, "<r>" + "x".repeat(text) + "</r>").nodes).isEqualTo(3);
        assertThat(reason(t, "<r>" + "x".repeat(text + 1) + "</r>")).isEqualTo(ParseError.Reason.TREE);
        // the engine's own bounds, which the lowered ones stand in for
        assertThat(XmlRuntime.Bounds.FIXED.nodes()).isEqualTo(1 << 30);
        assertThat(XmlRuntime.Bounds.FIXED.attributes()).isEqualTo(1 << 30);
        assertThat(XmlRuntime.Bounds.FIXED.text()).isEqualTo((1L << 31) - 64);
    }

    @Test
    void the_bound_on_defaults_ends_in_defaults() {
        String dtd = "<!DOCTYPE r [<!ATTLIST e a CDATA '1' b CDATA '2' c CDATA '3'>]>";
        String doc = dtd + "<r><e/><e/></r>";
        XmlRuntime six = lowered(DocNames.MAX_NAMES, DocNames.MAX_PREFIXES, 1 << 30, 1 << 30, 1L << 30, 6, 0);
        assertThat(parse(six, doc).attributes).isEqualTo(6);
        XmlRuntime five = lowered(DocNames.MAX_NAMES, DocNames.MAX_PREFIXES, 1 << 30, 1 << 30, 1L << 30, 5, 0);
        assertThat(reason(five, doc)).isEqualTo(ParseError.Reason.DEFAULTS);
        // eight defaults on every four bytes of input: within four per byte, beyond one per byte
        StringBuilder many = new StringBuilder("<!DOCTYPE r [<!ATTLIST e");
        for (int i = 0; i < 8; i++) many.append(" a").append(i).append(" CDATA ''");
        many.append(">]><r>").append("<e/>".repeat(1000)).append("</r>");
        assertThat(parse(lowered(DocNames.MAX_NAMES, DocNames.MAX_PREFIXES, 1 << 30, 1 << 30, 1L << 30, 0, 4), many.toString())
                .attributes).isEqualTo(8000);
        assertThat(reason(lowered(DocNames.MAX_NAMES, DocNames.MAX_PREFIXES, 1 << 30, 1 << 30, 1L << 30, 0, 1), many.toString()))
                .isEqualTo(ParseError.Reason.DEFAULTS);
        // the engine's own bound, which the lowered ones stand in for
        assertThat(XmlRuntime.Bounds.FIXED.defaultsBase()).isEqualTo(65_536);
        assertThat(XmlRuntime.Bounds.FIXED.defaultsPerByte()).isEqualTo(4);
    }
}
