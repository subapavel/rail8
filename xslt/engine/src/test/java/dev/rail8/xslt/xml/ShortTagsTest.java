package dev.rail8.xslt.xml;

import static org.assertj.core.api.Assertions.assertThat;

import dev.rail8.xslt.tree.Tree;

import org.junit.jupiter.api.Test;

/**
 * Tags of up to sixteen bytes, which the scanner recognizes in one or two reads when it has seen their name before: for
 * names of every length around eight and sixteen bytes, the tree and every error are those of the same document read
 * another way.
 */
class ShortTagsTest {

    private static final String LETTERS = "abcdefghijklmnopq";

    private static String outcome(String doc, XmlRuntime rt, int chunk) {
        byte[] b = Docs.utf8(doc);
        ByteSource src = chunk == 0 ? Docs.source(b) : Docs.chunked(b, chunk);
        try {
            Tree t = Xml.parse(src, Shape.DOCUMENT, Docs.env(rt, InputLimits.defaults(1L << 30, 1L << 30), new Docs.Counting()));
            return Docs.dump(t);
        } catch (ParseError e) {
            return "reject " + e.reason() + " " + e.rule() + " " + e.offset();
        }
    }

    /** The document read whole, through a large window. */
    private static String whole(String doc) { return outcome(doc, Docs.RT, 0); }

    /** The document read a byte at a time through a window of sixteen bytes. */
    private static String inPieces(String doc) { return outcome(doc, new XmlRuntime(1L, 2L, 16), 1); }

    @Test
    void a_name_seen_before_gives_the_tree_of_tags_with_a_space_before_their_end() {
        for (int len = 1; len <= 16; len++) {
            String n = LETTERS.substring(0, len);
            String longer = n + "z";
            String other = n.substring(0, len - 1) + "z";
            // a start tag is read in one go once the same name came next before: repeats come before each near miss (a
            // longer name, one differing in its last byte, an attribute, an empty tag) and after it
            String doc = ("<r><N>1</N><N>2</N><N>3</N><L>4</L><N>5</N><N>6</N><O>7</O><N>8</N><N a='1'>9</N><N>10</N>"
                    + "<N/><N>11</N><N></N><N>12</N></r>")
                    .replace("N", n).replace("L", longer).replace("O", other);
            String spaced = doc.replaceAll("<(/?[a-z]+)>", "<$1 >");
            String expected = whole(spaced);
            assertThat(expected).as("len %d", len).doesNotStartWith("reject");
            assertThat(whole(doc)).as("len %d", len).isEqualTo(expected);
            assertThat(inPieces(doc)).as("len %d in pieces", len).isEqualTo(expected);
        }
    }

    @Test
    void an_end_tag_that_differs_from_its_start_tag_is_the_same_error_however_it_is_read() {
        for (int len = 1; len <= 16; len++) {
            String n = LETTERS.substring(0, len);
            String last = n.substring(0, len - 1) + "z";
            String first = "z" + n.substring(1);
            for (String wrong : new String[] {last, first, n + "z", n.substring(0, len - 1)}) {
                if (wrong.isEmpty()) continue;
                String doc = "<r><N>x</N><N>y</W></r>".replace("N", n).replace("W", wrong);
                String w = whole(doc);
                assertThat(w).as("len %d, %s", len, wrong).startsWith("reject");
                assertThat(inPieces(doc)).as("len %d, %s in pieces", len, wrong).isEqualTo(w);
            }
        }
    }

    @Test
    void a_start_tag_of_a_name_seen_before_is_checked_as_a_qname_and_its_prefix_must_be_declared() {
        String doc = "<r xmlns:p='urn:p'><p:a>x</p:a><p:a>y</p:a></r>";
        assertThat(whole(doc)).isEqualTo(whole(doc.replaceAll("<(/?[a-z:]+)>", "<$1 >")));
        // the prefix is declared on the first element only: the second start tag, read in one go, must fail as the first did
        String undeclared = "<r><p:a xmlns:p='urn:p'>x</p:a><p:a>y</p:a></r>";
        assertThat(whole(undeclared)).startsWith("reject").isEqualTo(inPieces(undeclared));
    }
}
