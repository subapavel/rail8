package dev.rail8.xslt.xml;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.rail8.xslt.tree.Tree;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

/** Line and column of errors and of a module's nodes and attributes: lines break at LF, CR LF and CR; columns count characters. */
class PositionsTest {

    /** The line and column of the character at {@code index} of {@code s}, counted independently of the parser. */
    private static int[] at(String s, int index) {
        int line = 1;
        int col = 1;
        for (int i = 0; i < index; ) {
            int c = s.codePointAt(i);
            i += Character.charCount(c);
            if (c == '\n' || c == '\r' && (i >= s.length() || s.charAt(i) != '\n')) {
                line++;
                col = 1;
            } else if (c != '\r') {
                col++;
            }
        }
        return new int[] {line, col};
    }

    private static final String BAD = "<r>\n  é€𝄞<a>\r\n  <b x='1'>\ré &nope;</b></a></r>";

    private static void located(ParseError e, String doc, int index) {
        int[] lc = at(doc, index);
        assertThat(e.reason()).isEqualTo(ParseError.Reason.NOT_WELL_FORMED);
        assertThat(e.offset()).isEqualTo(doc.substring(0, index).getBytes(StandardCharsets.UTF_8).length);
        assertThat(new int[] {e.line(), e.column()}).isEqualTo(lc);
    }

    @Test
    void an_error_has_its_line_and_column_on_every_path() {
        byte[] b = Docs.utf8(BAD);
        int amp = BAD.indexOf("&nope;");
        assertThat(at(BAD, amp)).isEqualTo(new int[] {4, 3});
        // the stream read once more
        located(assertThrows(ParseError.class, () -> Docs.parse(b, Shape.DOCUMENT)), BAD, amp);
        // in pieces
        located(assertThrows(ParseError.class, () -> Xml.parse(Docs.chunked(b, 3), Shape.DOCUMENT, Docs.env())), BAD, amp);
        // the kept source of a module
        located(assertThrows(ParseError.class, () -> Docs.parse(b, Shape.MODULE)), BAD, amp);
        // the caller's bytes
        byte[] framed = new byte[b.length + 7];
        System.arraycopy(b, 0, framed, 3, b.length);
        located(assertThrows(ParseError.class, () -> Xml.parseText(framed, 3, b.length, Shape.DOCUMENT, Docs.env())), BAD, amp);
        // the scanner
        located(assertThrows(ParseError.class, () -> {
            try (XmlScanner s = Xml.scan(Docs.source(b), Shape.DOCUMENT, Docs.env())) {
                while (s.next() != XmlScanner.EOF) { }
            }
        }), BAD, amp);
        // UTF-16: the offset is in the UTF-8 form, line and column in characters
        byte[] u16 = ("﻿" + BAD).getBytes(StandardCharsets.UTF_16BE);
        located(assertThrows(ParseError.class, () -> Docs.parse(u16, Shape.DOCUMENT)), BAD, amp);
        // an error at the very start, and at the end of the input
        ParseError first = assertThrows(ParseError.class, () -> Docs.parse(Docs.utf8("x"), Shape.DOCUMENT));
        assertThat(new int[] {first.line(), first.column()}).isEqualTo(new int[] {1, 1});
        String open = "<r>\r\né";
        ParseError end = assertThrows(ParseError.class, () -> Docs.parse(Docs.utf8(open), Shape.DOCUMENT));
        assertThat(end.offset()).isEqualTo(Docs.utf8(open).length);
        assertThat(new int[] {end.line(), end.column()}).isEqualTo(new int[] {2, 2});
        assertThat(end.getMessage()).contains("line 2, column 2");
    }

    @Test
    void when_the_source_cannot_be_read_again_or_the_count_is_cancelled_line_and_column_are_minus_one() {
        byte[] b = Docs.utf8(BAD);
        AtomicInteger opens = new AtomicInteger();
        ByteSource once = new ByteSource(() -> {
            if (opens.incrementAndGet() > 1) throw new IllegalStateException("gone");
            return new ByteArrayInputStream(b);
        }, b.length, "urn:test");
        ParseError e = assertThrows(ParseError.class, () -> Xml.parse(once, Shape.DOCUMENT, Docs.env()));
        assertThat(e.offset()).isEqualTo(Docs.utf8(BAD.substring(0, BAD.indexOf("&nope;"))).length);
        assertThat(new int[] {e.line(), e.column()}).isEqualTo(new int[] {-1, -1});
        // a checkpoint that cancels once the parse has failed
        AtomicInteger calls = new AtomicInteger();
        boolean[] failed = {false};
        ParseEnv env = new ParseEnv(Docs.RT, InputLimits.defaults(1L << 30, 1L << 30), new Docs.Counting(), () -> {
            calls.incrementAndGet();
            if (failed[0]) throw new IllegalStateException("cancelled");
        });
        AtomicInteger again = new AtomicInteger();
        ByteSource marking = new ByteSource(() -> {
            if (again.incrementAndGet() > 1) failed[0] = true;
            return new ByteArrayInputStream(b);
        }, b.length, "urn:test");
        ParseError c = assertThrows(ParseError.class, () -> Xml.parse(marking, Shape.DOCUMENT, env));
        assertThat(new int[] {c.line(), c.column()}).isEqualTo(new int[] {-1, -1});
        assertThat(calls.get()).isGreaterThan(1);
    }

    @Test
    void a_modules_nodes_and_attributes_have_their_line_and_column() {
        String doc = "<?xml version='1.0'?>\r\n<r>\r\né<a x='1'\n   y=\"€\">t€xt𝄞</a>\r"
                + "<!--c--><?p d?>\néé<b\r\n z='3'/></r>";
        Tree t = Docs.parse(Docs.utf8(doc), Shape.MODULE);
        // the start of each node in document order, and of each attribute's name
        List<Integer> nodes = new ArrayList<>();
        int from = doc.indexOf("<r>");
        nodes.add(from);                               // r
        nodes.add(doc.indexOf("\r\né<a"));        // text: line end, é
        nodes.add(doc.indexOf("<a"));                  // a
        nodes.add(doc.indexOf("t€xt"));           // text
        nodes.add(doc.indexOf("\r<!--"));              // text: CR
        nodes.add(doc.indexOf("<!--"));                // comment
        nodes.add(doc.indexOf("<?p"));                 // PI
        nodes.add(doc.indexOf("\néé<b"));    // text
        nodes.add(doc.indexOf("<b"));                  // b
        assertThat(t.nodes).isEqualTo(nodes.size() + 1);
        assertThat(t.line(0)).isEqualTo(1);
        assertThat(t.column(0)).isEqualTo(1);
        for (int n = 1; n < t.nodes; n++) {
            int[] lc = at(doc, nodes.get(n - 1));
            assertThat(new int[] {t.line(n), t.column(n)}).as("node " + n).isEqualTo(lc);
        }
        int[] attrs = {doc.indexOf("x='1'"), doc.indexOf("y=\""), doc.indexOf("z='3'")};
        assertThat(t.attributes).isEqualTo(attrs.length);
        for (int i = 0; i < attrs.length; i++) {
            int[] lc = at(doc, attrs[i]);
            assertThat(new int[] {t.line(Tree.ATTRIBUTE | i), t.column(Tree.ATTRIBUTE | i)}).as("attribute " + i).isEqualTo(lc);
        }
        // spot checks of the reference itself
        assertThat(at(doc, doc.indexOf("<a"))).isEqualTo(new int[] {3, 2});
        assertThat(at(doc, doc.indexOf("y=\""))).isEqualTo(new int[] {4, 4});
        assertThat(at(doc, doc.indexOf("<!--"))).isEqualTo(new int[] {5, 1});
        assertThat(at(doc, doc.indexOf("z='3'"))).isEqualTo(new int[] {7, 2});
        // a tree that is not a module has none
        Tree plain = Docs.parse(Docs.utf8(doc), Shape.DOCUMENT);
        assertThat(plain.line(1)).isEqualTo(-1);
        assertThat(plain.column(Tree.ATTRIBUTE)).isEqualTo(-1);
    }

    @Test
    void a_module_read_from_utf16_and_in_pieces_has_the_same_positions() {
        String doc = "<r>\r\né<a x='1'\r   y='𝄞'>t</a></r>";
        Tree whole = Docs.parse(Docs.utf8(doc), Shape.MODULE);
        Tree u16 = Docs.parse(("﻿" + doc).getBytes(StandardCharsets.UTF_16LE), Shape.MODULE);
        Tree pieces = Xml.parse(Docs.chunked(Docs.utf8(doc), 1), Shape.MODULE, Docs.env());
        for (Tree t : new Tree[] {u16, pieces}) {
            for (int n = 0; n < whole.nodes; n++) {
                assertThat(new int[] {t.line(n), t.column(n)}).isEqualTo(new int[] {whole.line(n), whole.column(n)});
            }
            for (int i = 0; i < whole.attributes; i++) {
                int h = Tree.ATTRIBUTE | i;
                assertThat(new int[] {t.line(h), t.column(h)}).isEqualTo(new int[] {whole.line(h), whole.column(h)});
            }
        }
        assertThat(new int[] {whole.line(Tree.ATTRIBUTE | 1), whole.column(Tree.ATTRIBUTE | 1)}).isEqualTo(new int[] {3, 4});
    }
}
