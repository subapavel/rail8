package dev.rail8.xslt.xml;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.rail8.xslt.tree.ByteKeys;
import dev.rail8.xslt.tree.DocNames;
import dev.rail8.xslt.tree.Hashing;
import dev.rail8.xslt.tree.LongKeys;
import dev.rail8.xslt.tree.Tree;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Hostile input ends in the bound meant for it, with the work and the memory it took counted: expanding entities, deep
 * nesting on a small stack, names that collide under the runtime's key, long tokens, defaults on many elements, many
 * names and a long stream.
 */
class BoundsTest {

    private static final InputLimits D = InputLimits.defaults(1L << 31, 1L << 31);

    private static Tree tree(byte[] b) { return Xml.parse(Docs.source(b), Shape.DOCUMENT, Docs.env(Docs.RT, D, new Docs.Counting())); }

    /** A checkpoint that counts its calls. */
    private static final class Calls implements Checkpoint {
        final AtomicLong n = new AtomicLong();

        @Override
        public void check() { n.incrementAndGet(); }
    }

    /** A stream that counts the bytes it hands out. */
    private static final class Counted extends InputStream {
        final InputStream in;
        long read;

        Counted(InputStream in) { this.in = in; }

        @Override
        public int read() throws java.io.IOException {
            int c = in.read();
            if (c >= 0) read++;
            return c;
        }

        @Override
        public int read(byte[] b, int off, int len) throws java.io.IOException {
            int n = in.read(b, off, len);
            if (n > 0) read += n;
            return n;
        }
    }

    @Test
    void nested_and_repeated_entities_end_in_entity_after_at_most_entity_bytes() {
        StringBuilder d = new StringBuilder("<!DOCTYPE r [<!ENTITY a0 'xxxxxxxxxx'>");
        for (int i = 1; i <= 9; i++) {
            d.append("<!ENTITY a").append(i).append(" '").append(("&a" + (i - 1) + ";").repeat(10)).append("'>");
        }
        d.append("]><r>&a9;</r>");
        byte[] b = Docs.utf8(d.toString());
        Docs.Counting m = new Docs.Counting();
        Calls cp = new Calls();
        Counted in = new Counted(new java.io.ByteArrayInputStream(b));
        ParseEnv env = new ParseEnv(Docs.RT, D, m, cp);
        try (XmlScanner s = Xml.scan(new ByteSource(() -> in, b.length, "urn:test"), Shape.DOCUMENT, env)) {
            ParseError e = assertThrows(ParseError.class, () -> {
                while (s.next() != XmlScanner.EOF) { }
            });
            assertThat(e.reason()).isEqualTo(ParseError.Reason.ENTITY);
            assertThat(e.offset()).isEqualTo(d.indexOf("&a9;"));
            assertThat(s.entityUsed()).isLessThanOrEqualTo(D.entityBytes() + 10);
        }
        assertThat(in.read).isEqualTo(b.length);
        assertThat(cp.n.get()).isPositive();
        assertThat(m.held.get()).isZero();
        assertThat(m.peak.get()).isLessThan(1L << 20);
        // the same through the tree path, and entities nested deeper than entity depth
        assertThat(assertThrows(ParseError.class, () -> tree(b)).reason()).isEqualTo(ParseError.Reason.ENTITY);
        StringBuilder deep = new StringBuilder("<!DOCTYPE r [<!ENTITY b0 'x'>");
        for (int i = 1; i <= 17; i++) deep.append("<!ENTITY b").append(i).append(" '&b").append(i - 1).append(";'>");
        deep.append("]><r>&b17;</r>");
        assertThat(assertThrows(ParseError.class, () -> tree(Docs.utf8(deep.toString()))).reason())
                .isEqualTo(ParseError.Reason.ENTITY);
        assertThat(tree(Docs.utf8(deep.toString().replace("&b17;", "&b15;"))).nodes).isEqualTo(3);
    }

    /** Runs on a thread with a 128 KiB stack; what it threw, or null. */
    private static Throwable onSmallStack(Runnable r) throws InterruptedException {
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        Thread t = new Thread(null, () -> {
            try {
                r.run();
            } catch (Throwable x) {
                thrown.set(x);
            }
        }, "small-stack", 128 << 10);
        t.start();
        t.join();
        return thrown.get();
    }

    @Test
    void a_document_and_a_content_model_at_depth_parse_on_a_small_stack() throws InterruptedException {
        int depth = D.depth();
        String open = "<e>".repeat(depth);
        String close = "</e>".repeat(depth);
        AtomicReference<Tree> t = new AtomicReference<>();
        assertThat(onSmallStack(() -> t.set(tree(Docs.utf8(open + close))))).isNull();
        assertThat(t.get().nodes).isEqualTo(depth + 1);
        Throwable over = onSmallStack(() -> tree(Docs.utf8("<e>" + open + close + "</e>")));
        assertThat(over).isInstanceOf(ParseError.class);
        assertThat(((ParseError) over).reason()).isEqualTo(ParseError.Reason.DEPTH);
        // a content model whose groups nest to the depth limit
        String model = "(".repeat(depth) + "a" + ")".repeat(depth);
        String doc = "<!DOCTYPE e [<!ELEMENT e " + model + ">]><e/>";
        assertThat(onSmallStack(() -> t.set(tree(Docs.utf8(doc))))).isNull();
        Throwable deeper = onSmallStack(() -> tree(Docs.utf8(doc.replace(model, "(" + model + ")"))));
        assertThat(deeper).isInstanceOf(ParseError.class);
        assertThat(((ParseError) deeper).reason()).isEqualTo(ParseError.Reason.DEPTH);
    }

    /** The table's hash of these bytes before it switches to the keyed one: what the input can aim at. */
    private static int fastHash(byte[] b, XmlRuntime rt) {
        long h = Hashing.fast(b, 0, b.length, rt.k0, rt.k1);
        return (int) (h ^ (h >>> 32));
    }

    /** Every table's probes stay within the bound above which it switches its hash, or fails. */
    private static void probesInBound(ByteKeys t) {
        assertThat(t.probes()).isLessThanOrEqualTo(8 * t.ops() + 1024 + 2L * t.count());
    }

    private static void probesInBound(LongKeys t) {
        assertThat(t.probes()).isLessThanOrEqualTo(8 * t.ops() + 1024 + 2L * t.count());
    }

    @Test
    void ten_thousand_attribute_names_that_collide_under_the_key_parse_in_linear_time() {
        XmlRuntime rt = Docs.RT;
        int n = D.attributes();
        StringBuilder doc = new StringBuilder("<e");
        int target = fastHash(Docs.utf8("a0"), rt) & 0xFFF;
        int found = 0;
        for (long i = 0; found < n; i++) {
            byte[] name = Docs.utf8("a" + i);
            if ((fastHash(name, rt) & 0xFFF) == target) {
                doc.append(' ').append("a").append(i).append("=''");
                found++;
            }
        }
        doc.append("/>");
        byte[] b = Docs.utf8(doc.toString());
        try (XmlScanner s = Xml.scan(Docs.source(b), Shape.DOCUMENT, Docs.env(rt, D, new Docs.Counting()))) {
            assertThat(s.next()).isEqualTo(XmlScanner.START);
            assertThat(s.attrCount).isEqualTo(n);
            ByteKeys qn = s.qnames();
            DocNames doc2 = s.docNames();
            assertThat(qn.sip()).isTrue();
            assertThat(doc2.localTable().sip()).isTrue();
            probesInBound(qn);
            probesInBound(doc2.localTable());
            probesInBound(doc2.nameTable());
            assertThat(qn.probes() + doc2.localTable().probes() + doc2.nameTable().probes()).isLessThan(40L * n + 4096);
        }
        assertThat(tree(b).attributes).isEqualTo(n);
    }

    @Test
    void a_token_one_byte_over_token_bytes_ends_in_token_with_the_window_inside_the_bound() {
        long bound = 100_000;
        InputLimits l = new InputLimits(1L << 30, 1L << 30, 1000, 10_000, 64 << 10, 1 << 20, 16, bound);
        for (String[] form : new String[][] {{"<r><!--", "-->"}, {"<r><?p ", "?>"}, {"<r a='", "'/>"}}) {
            int before = form[0].startsWith("<r a") ? 0 : "<r>".length();
            int fill = (int) bound - form[0].length() + before - form[1].length();
            String fits = form[0] + "x".repeat(fill) + form[1] + (form[0].startsWith("<r a") ? "" : "</r>");
            String over = form[0] + "x".repeat(fill + 1) + form[1] + (form[0].startsWith("<r a") ? "" : "</r>");
            assertThat(scanEnd(fits, l, bound)).as(form[0]).isNull();
            ParseError e = scanEnd(over, l, bound);
            assertThat(e).as(form[0]).isNotNull();
            assertThat(e.reason()).as(form[0]).isEqualTo(ParseError.Reason.TOKEN);
        }
    }

    /** Scans to the end, asserting the window never grows above {@code bound}; the error, or null. */
    private static ParseError scanEnd(String doc, InputLimits l, long bound) {
        byte[] b = Docs.utf8(doc);
        try (XmlScanner s = Xml.scan(Docs.chunked(b, 4096), Shape.DOCUMENT, Docs.env(Docs.RT, l, new Docs.Counting()))) {
            try {
                while (s.next() != XmlScanner.EOF) assertThat((long) s.windowLength()).isLessThanOrEqualTo(bound);
                return null;
            } catch (ParseError e) {
                assertThat((long) s.windowLength()).isLessThanOrEqualTo(bound);
                return e;
            }
        }
    }

    @Test
    void defaults_on_many_elements_end_in_defaults_at_the_bound_through_parse_and_scan() {
        int k = 40;
        StringBuilder d = new StringBuilder("<!DOCTYPE r [<!ATTLIST e");
        for (int i = 0; i < k; i++) d.append(" a").append(i).append(" CDATA 'v'");
        d.append(">]><r>");
        int prolog = d.length();
        d.append("<e/>".repeat(20_000)).append("</r>");
        byte[] b = Docs.utf8(d.toString());
        long handed = 0;
        long lastEnd = 0;
        ParseError e;
        try (XmlScanner s = Xml.scan(Docs.source(b), Shape.DOCUMENT, Docs.env(Docs.RT, D, new Docs.Counting()))) {
            e = assertThrows(ParseError.class, () -> {
                while (s.next() != XmlScanner.EOF) { }
            });
        }
        assertThat(e.reason()).isEqualTo(ParseError.Reason.DEFAULTS);
        // the failing tag is the first whose defaults would take the count over 65 536 + 4 × the end of that tag
        long tag = (e.offset() - prolog) / 4;
        assertThat(e.offset()).isEqualTo(prolog + 4 * tag);
        lastEnd = e.offset() + 4;
        handed = tag * k;
        assertThat(handed).isLessThanOrEqualTo(65_536 + 4 * (lastEnd - 4));
        assertThat(handed + k).isGreaterThan(65_536 + 4 * lastEnd);
        // the scan path handed out exactly the attributes of the tags before it
        long seen = 0;
        try (XmlScanner s = Xml.scan(Docs.source(b), Shape.DOCUMENT, Docs.env(Docs.RT, D, new Docs.Counting()))) {
            try {
                for (int t; (t = s.next()) != XmlScanner.EOF; ) if (t == XmlScanner.START) seen += s.attrCount;
            } catch (ParseError x) {
                assertThat(x.reason()).isEqualTo(ParseError.Reason.DEFAULTS);
            }
        }
        assertThat(seen).isEqualTo(handed);
        ParseError p = assertThrows(ParseError.class, () -> tree(b));
        assertThat(p.reason()).isEqualTo(ParseError.Reason.DEFAULTS);
        assertThat(p.offset()).isEqualTo(e.offset());
    }

    @Test
    void a_document_with_two_to_the_twentieth_distinct_names_parses_with_every_table_in_bound() {
        int n = 1 << 20;
        ByteArrayOutputStream out = new ByteArrayOutputStream(16 << 20);
        out.writeBytes(Docs.utf8("<r>"));
        for (int i = 0; i < n; i++) out.writeBytes(("<n" + Integer.toString(i, 36) + "/>").getBytes(StandardCharsets.US_ASCII));
        out.writeBytes(Docs.utf8("</r>"));
        byte[] b = out.toByteArray();
        try (XmlScanner s = Xml.scan(Docs.source(b), Shape.DOCUMENT, Docs.env(Docs.RT, D, new Docs.Counting()))) {
            int starts = 0;
            for (int t; (t = s.next()) != XmlScanner.EOF; ) if (t == XmlScanner.START) starts++;
            assertThat(starts).isEqualTo(n + 1);
            probesInBound(s.qnames());
            probesInBound(s.docNames().localTable());
            probesInBound(s.docNames().nameTable());
            assertThat(s.docNames().localTable().count()).isEqualTo(n + 1);
        }
        Tree t = tree(b);
        assertThat(t.nodes).isEqualTo(n + 2);
    }

    /** {@code <r>}, then a repeated element until {@code size} bytes are out, then {@code </r>}: generated as it is read. */
    private static InputStream generated(long size) {
        byte[] head = Docs.utf8("<r>");
        byte[] unit = Docs.utf8("<e a='1' b=\"two\"><!--c--><?p d?>some text &amp; more</e>\n");
        byte[] tail = Docs.utf8("</r>");
        long units = (size - head.length - tail.length) / unit.length;
        return new InputStream() {
            long at;
            final long total = head.length + units * unit.length + tail.length;

            @Override
            public int read() {
                byte[] one = new byte[1];
                return read(one, 0, 1) < 0 ? -1 : one[0] & 0xFF;
            }

            @Override
            public int read(byte[] b, int off, int len) {
                if (at >= total) return -1;
                int n = 0;
                while (n < len && at < total) {
                    long body = at - head.length;
                    byte c;
                    if (at < head.length) c = head[(int) at];
                    else if (body < units * unit.length) c = unit[(int) (body % unit.length)];
                    else c = tail[(int) (body - units * unit.length)];
                    b[off + n++] = c;
                    at++;
                }
                return n;
            }
        };
    }

    @Test
    void a_one_gibibyte_stream_through_scan_charges_a_fixed_number_of_bytes() {
        long size = 1L << 30;
        Docs.Counting m = new Docs.Counting();
        Calls cp = new Calls();
        InputLimits l = InputLimits.defaults(size, size);
        long elements = 0;
        Counted in = new Counted(generated(size));
        try (XmlScanner s = Xml.scan(new ByteSource(() -> in, -1, "urn:test"), Shape.DOCUMENT,
                new ParseEnv(Docs.RT, l, m, cp))) {
            for (int t; (t = s.next()) != XmlScanner.EOF; ) if (t == XmlScanner.START) elements++;
            // everything the scanner holds is charged but its window, which the token bound limits
            assertThat(s.bytes() - s.windowLength()).isLessThanOrEqualTo(m.peak.get());
            assertThat((long) s.windowLength()).isLessThanOrEqualTo(l.tokenBytes());
        }
        assertThat(in.read).isGreaterThan(size - 128);
        assertThat(elements).isGreaterThan(size / 64);
        assertThat(cp.n.get()).isGreaterThanOrEqualTo((size >> 16) - 1);
        assertThat(m.held.get()).isZero();
        assertThat(m.peak.get()).isLessThanOrEqualTo(256L << 10);
    }

    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void a_stream_that_never_delivers_calls_the_checkpoint_and_can_be_cancelled() {
        byte[] head = Docs.utf8("<r>");
        for (boolean tree : new boolean[] {true, false}) {
            Calls cp = new Calls();
            ByteSource src = new ByteSource(() -> new InputStream() {
                int at;

                @Override
                public int read() { return at < head.length ? head[at++] : 0; }

                @Override
                public int read(byte[] b, int off, int len) {
                    if (at < head.length) {
                        b[off] = head[at++];
                        return 1;
                    }
                    return 0;
                }
            }, -1, "urn:test");
            ParseEnv env = new ParseEnv(Docs.RT, D, new Docs.Counting(), () -> {
                if (cp.n.incrementAndGet() > 1000) throw new IllegalStateException("cancelled");
            });
            IllegalStateException e = assertThrows(IllegalStateException.class, () -> {
                if (tree) {
                    Xml.parse(src, Shape.DOCUMENT, env);
                } else {
                    try (XmlScanner s = Xml.scan(src, Shape.DOCUMENT, env)) {
                        while (s.next() != XmlScanner.EOF) { }
                    }
                }
            });
            assertThat(e).hasMessage("cancelled");
        }
    }
}
