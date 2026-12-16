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

    /**
     * The document through a window of sixteen bytes that each refill fills: tags of nine to sixteen bytes fall short of the
     * window's end, before which no read may go.
     */
    private static String inSmallWindow(String doc, int chunk) { return outcome(doc, new XmlRuntime(1L, 2L, 16), chunk); }

    /** The outcome of every way of reading the document: all must equal {@code expected}. */
    private static void sameEveryWay(String doc, String expected, String what) {
        assertThat(whole(doc)).as(what).isEqualTo(expected);
        assertThat(inPieces(doc)).as(what + " in pieces").isEqualTo(expected);
        for (int chunk : new int[] {0, 5, 16}) {
            assertThat(inSmallWindow(doc, chunk)).as(what + " in a small window, chunks of " + chunk).isEqualTo(expected);
        }
    }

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
            sameEveryWay(doc, expected, "len " + len);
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
                String w = inPieces(doc);
                assertThat(w).as("len %d, %s", len, wrong).startsWith("reject");
                sameEveryWay(doc, w, "len " + len + ", " + wrong);
            }
        }
    }

    @Test
    void a_start_tag_read_in_one_go_must_have_its_prefix_declared() {
        // the second p:a makes p:a the guess after p:a, and the end tag of q is read in one go, which leaves the guess
        // alone: the last p:a is read in one go, outside the declaration of p
        String doc = "<r><q xmlns:p='urn:p'><p:a>x</p:a><p:a>y</p:a></q><p:a>z</p:a></r>";
        String expected = inPieces(doc);
        assertThat(expected).startsWith("reject").contains("PREFIX_DECLARED");
        sameEveryWay(doc, expected, "undeclared");
        String declared = doc.replace("<r>", "<r xmlns:p='urn:p'>");
        sameEveryWay(declared, whole(declared.replaceAll("<(/?[a-z:]+)>", "<$1 >")), "declared");
    }

    @Test
    void a_tag_longer_than_sixteen_bytes_is_never_read_in_one_go() {
        // a name repeated is guessed whatever its length; its tags of seventeen bytes or more must still be read in full,
        // so a tag that only begins with the name is the longer name it is, or an error
        for (int len = 15; len <= 40; len++) {
            String n = "n".repeat(len);
            String doc = "<r><N>1</N><N>2</N><N>3</N><Nz>4</Nz><N>5</N><N>6</N></r>".replace("N", n);
            sameEveryWay(doc, whole(doc.replaceAll("<(/?[a-z]+)>", "<$1 >")), "len " + len);
            String wrong = "<r><N>1</N><N>2</N><N>3</Nz></r>".replace("N", n);
            String error = inPieces(wrong);
            assertThat(error).as("len %d", len).startsWith("reject");
            sameEveryWay(wrong, error, "len " + len + ", wrong end tag");
        }
    }

    @Test
    void a_start_tag_read_in_one_go_gets_the_attribute_defaults_of_the_dtd() {
        // the third of each run of names is read in one go
        String doc = "<!DOCTYPE r [<!ATTLIST a d CDATA 'x' t (u|v) 'v'>]><r><a>1</a><a>2</a><a>3</a><a>4</a></r>";
        String expected = whole(doc.replaceAll("<(/?[a-z]+)>", "<$1 >"));
        assertThat(expected).contains("  A[d] d=\"x\"\n  A[d] t=\"v\"\n");
        sameEveryWay(doc, expected, "defaults");
    }

    @Test
    void a_start_tag_read_in_one_go_takes_xml_space_from_its_parent_and_from_the_dtd() {
        // p defaults to preserve and q to default; i has no default and takes its parent's
        String doc = "<!DOCTYPE r [<!ATTLIST p xml:space (default|preserve) 'preserve'>"
                + "<!ATTLIST q xml:space (default|preserve) 'default'>]>"
                + "<r><p>1</p><p>2</p><p><q> </q><q> </q><q> </q><i> </i><i> </i><i> </i></p>"
                + "<s xml:space='preserve'><i> </i><i> </i><i> </i><q> </q><q> </q><q> </q></s><i> </i></r>";
        String expected = whole(doc.replaceAll("<(/?[a-z]+)>", "<$1 >"));
        assertThat(expected).contains("S p [preserve]", "S q\n", "S i [preserve]", "S i\n");
        sameEveryWay(doc, expected, "xml:space");
    }

    @Test
    void an_end_tag_inside_an_entity_does_not_end_an_element_opened_outside_it() {
        String doc = "<!DOCTYPE r [<!ENTITY e \"</a><a>xxxx\">]><r><a>&e;</a></r>";
        String expected = inPieces(doc);
        assertThat(expected).contains("PARSED_ENTITY_CONTENT");
        sameEveryWay(doc, expected, "entity");
    }
}
