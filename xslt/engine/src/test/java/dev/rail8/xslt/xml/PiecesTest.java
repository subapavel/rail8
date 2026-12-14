package dev.rail8.xslt.xml;

import static org.assertj.core.api.Assertions.assertThat;

import dev.rail8.xslt.tree.Names;
import dev.rail8.xslt.tree.Tree;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The same document fed in pieces: in chunks of 1 to 4 096 bytes, through a window that starts at 16 bytes, it gives the
 * same tree, or the same error at the same offset, as when read whole; and each element read as a subtree or copied from
 * the full tree equals the element as the full tree holds it.
 */
class PiecesTest {

    private static final int[] CHUNKS = {1, 2, 3, 5, 7, 16, 4096};

    static List<Docs.Case> cases() { return Docs.corpus(); }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void a_document_in_chunks_reads_as_it_does_whole(Docs.Case c) {
        String whole = RulesTest.outcome(c, Docs.source(c.doc()), Docs.env());
        String kinds = kinds(c, Docs.source(c.doc()), Docs.env());
        XmlRuntime small = new XmlRuntime(1L, 2L, 16);
        for (int chunk : CHUNKS) {
            Counted src = new Counted(c.doc(), chunk);
            ParseEnv env = Docs.env(small, InputLimits.defaults(1L << 30, 1L << 30), new Docs.Counting());
            assertThat(RulesTest.outcome(c, src.source(), env)).as("chunks of %d", chunk).isEqualTo(whole);
            if (whole.startsWith("reject")) continue;
            assertThat(src.opens.get()).as("the source is opened once").isEqualTo(1);
            assertThat(src.delivered.get()).as("each byte is delivered once").isEqualTo(c.doc().length);
            assertThat(kinds(c, Docs.chunked(c.doc(), chunk), env)).as("kinds and flags").isEqualTo(kinds);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void entities_are_counted_once_whatever_the_chunks(Docs.Case c) {
        if (!c.expect().equals("events")) return;
        long whole = scanToEnd(c, Docs.source(c.doc()), Docs.env());
        XmlRuntime small = new XmlRuntime(1L, 2L, 16);
        for (int chunk : CHUNKS) {
            ParseEnv env = Docs.env(small, InputLimits.defaults(1L << 30, 1L << 30), new Docs.Counting());
            assertThat(scanToEnd(c, Docs.chunked(c.doc(), chunk), env)).as("chunks of %d", chunk).isEqualTo(whole);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void each_element_read_as_a_subtree_or_copied_equals_the_element_in_the_tree(Docs.Case c) {
        if (!c.expect().equals("events") || c.fragment()) return;
        Tree full = Docs.parse(c.doc(), Shape.DOCUMENT);
        int ordinal = 0;
        for (int e = 1; e < full.nodes; e++) {
            if (full.kindOf(e) != Tree.ELEMENT) continue;
            String expected = Docs.dump(full, e, full.end[e], Docs.inScope(full, e));

            TreeWriter w = TreeWriter.fresh(Docs.RT, Docs.RT.names().snapshot(), 16, new Docs.Counting());
            w.copy(full, e);
            Tree copy = w.finish("urn:copy");
            assertThat(Docs.dump(copy)).as("copy of element %d", e).isEqualTo(expected);
            assertThat(copy.docNames).isNotSameAs(full.docNames);
            assertThat(copy.kind[0] & 0x10).as("the preserve bit").isEqualTo(full.kind[e] & 0x10);

            try (XmlScanner s = Xml.scan(Docs.chunked(c.doc(), 3), Shape.DOCUMENT,
                    Docs.env(new XmlRuntime(1L, 2L, 16), InputLimits.defaults(1L << 30, 1L << 30), new Docs.Counting()))) {
                for (int seen = -1; seen < ordinal; ) {
                    if (s.next() == XmlScanner.START) seen++;
                }
                TreeWriter sw = TreeWriter.fresh(Docs.RT, Docs.RT.names().snapshot(), 16, new Docs.Counting());
                TreeBuilder.subtree(s, sw);
                Tree sub = sw.finish("urn:subtree");
                assertThat(Docs.dump(sub)).as("subtree of element %d", e).isEqualTo(expected);
                assertThat(sub.kind[0] & 0x10).as("the preserve bit").isEqualTo(full.kind[e] & 0x10);
            }
            ordinal++;
        }
    }

    @Test
    void copy_between_trees_of_different_snapshots_keeps_every_name() {
        XmlRuntime rt = new XmlRuntime(3L, 4L);
        ParseEnv env = Docs.env(rt, InputLimits.defaults(1L << 30, 1L << 30), new Docs.Counting());
        byte[] doc = Docs.utf8("<p:a xmlns:p='urn:new' xmlns='urn:d' p:x='1' late='2'><late><p:b/></late></p:a>");
        Tree before = Xml.parse(Docs.source(doc), Shape.DOCUMENT, env);
        rt.names().intern("urn:new", "late");
        rt.names().intern("urn:d", "late");
        Tree after = Xml.parse(Docs.source(doc), Shape.DOCUMENT, env);
        assertThat(after.at.names()).isGreaterThan(before.at.names());
        for (Tree from : List.of(before, after)) {
            for (var at : List.of(before.at, after.at)) {
                TreeWriter w = TreeWriter.fresh(rt, at, 16, new Docs.Counting());
                w.copy(from, 1);
                Tree copied = w.finish("urn:copy");
                assertThat(Docs.dump(copied)).isEqualTo(Docs.dump(before));
                // a name the target's snapshot does not hold has a code of the copy's own
                for (int i = 0; i < copied.nodes; i++) {
                    assertThat(copied.name[i] & 0xFFFFFF).matches(c -> c < at.names() || c >= Names.LOCAL_BASE);
                }
                for (int i = 0; i < copied.attributes; i++) {
                    assertThat(copied.attrName[i] & 0xFFFFFF).matches(c -> c < at.names() || c >= Names.LOCAL_BASE);
                }
            }
        }
    }

    /** The kind byte of every node and the flags of every attribute, which the dump does not show in full. */
    private static String kinds(Docs.Case c, ByteSource src, ParseEnv env) {
        try {
            Tree t = Xml.parse(src, c.fragment() ? Shape.FRAGMENT : Shape.DOCUMENT, env);
            StringBuilder b = new StringBuilder();
            for (int n = 0; n < t.nodes; n++) b.append(t.kind[n]).append(',');
            b.append('|');
            for (int a = 0; a < t.attributes; a++) b.append(t.attrFlags[a]).append(',');
            return b.toString();
        } catch (ParseError e) {
            return "rejected";
        }
    }

    /** Scans to the end; the replacement text the scanner counted. */
    private static long scanToEnd(Docs.Case c, ByteSource src, ParseEnv env) {
        try (XmlScanner s = Xml.scan(src, c.fragment() ? Shape.FRAGMENT : Shape.DOCUMENT, env)) {
            while (s.next() != XmlScanner.EOF) { }
            return s.entityUsed();
        }
    }

    /** A source in chunks that counts its opens and the bytes it delivers. */
    private static final class Counted {
        final byte[] doc;
        final int chunk;
        final AtomicInteger opens = new AtomicInteger();
        final AtomicLong delivered = new AtomicLong();

        Counted(byte[] doc, int chunk) {
            this.doc = doc;
            this.chunk = chunk;
        }

        ByteSource source() {
            return new ByteSource(() -> {
                opens.incrementAndGet();
                InputStream in = Docs.chunked(doc, chunk).open().get();
                return new FilterInputStream(in) {
                    @Override
                    public int read(byte[] b, int off, int len) throws IOException {
                        int n = super.read(b, off, len);
                        if (n > 0) delivered.addAndGet(n);
                        return n;
                    }

                    @Override
                    public int read() throws IOException {
                        int v = super.read();
                        if (v >= 0) delivered.incrementAndGet();
                        return v;
                    }
                };
            }, doc.length, "urn:test");
        }
    }
}
