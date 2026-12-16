package dev.rail8.xslt.xml;

import static dev.rail8.xslt.xml.ShortTagsTest.inPieces;
import static dev.rail8.xslt.xml.ShortTagsTest.sameEveryWay;
import static dev.rail8.xslt.xml.ShortTagsTest.whole;
import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * Text that ends at a tag within a few dozen bytes, which the scanner reads in one go when it holds nothing but printable
 * ASCII and white space: the tree and every error are those of the same text read another way.
 */
class ShortTextTest {

    @Test
    void short_text_gives_the_tree_of_the_same_text_led_by_a_character_reference() {
        for (int len = 1; len <= XmlScanner.RUN + 2; len++) {
            String t = "a b".repeat(len).substring(0, len);
            // the text alone, then followed by a CDATA section, a reference, a line end, a byte above ASCII
            String doc = "<r><p>%</p><q>%<![CDATA[<z>]]></q><s>%&amp;</s><u>%\r\n%</u><v>%\u00e9</v><w>%</w></r>".replace("%", t);
            // a text that starts with a reference is never read in one go
            String led = doc.replace(">" + t, ">&#97;" + t.substring(1));
            String expected = whole(led);
            assertThat(expected).as("len %d", len).doesNotStartWith("reject").contains("T \"" + t + "<z>\"");
            sameEveryWay(doc, expected, "len " + len);
        }
    }

    @Test
    void a_short_text_with_a_forbidden_byte_is_the_same_error_however_it_is_read() {
        for (String doc : new String[] {"<r><p>ab]]>c</p></r>", "<r><p>ab\u0001c</p></r>", "<r><p>ab\u007fc</p></r>"}) {
            String w = inPieces(doc);
            sameEveryWay(doc, w, doc);
        }
        assertThat(inPieces("<r><p>ab]]>c</p></r>")).startsWith("reject");
        assertThat(inPieces("<r><p>ab\u0001c</p></r>")).startsWith("reject");
    }
}
