package dev.rail8.xslt.xml;

import static org.assertj.core.api.Assertions.assertThat;

import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import dev.rail8.xslt.tree.Tree;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Long runs of text, CDATA and attribute values, which the scanner reads eight bytes at a time after a run without a byte
 * to handle. Every byte that must stop such a run is placed after runs of every length from 0 to 160, so at every
 * position before, at and after the change-over and inside and at the edge of each block: the value or the error must be
 * that of the run of length 0, shifted by the run.
 */
class LongRunsTest {

    private static final String TAIL = "b".repeat(40);

    /** What can follow a run of plain bytes in text, each a case. */
    private static final List<String> IN_TEXT = List.of("&amp;", "&#x41;", "\r\n", "\r", "\t", "\n", " ", "é", "€", "]",
            "]]", "]]>", "<x/>", "<!--c-->", "<?p?>", "\u0001", "\u007f", "\u0085", "&");

    private static final List<String> IN_CDATA = List.of("]", "]]", "]]>", "<", "&", "\r\n", "\r", "\t", "é", "\u0001",
            "\u007f");

    private static final List<String> IN_ATTRIBUTE = List.of("&amp;", "&#9;", "\t", "\n", "\r\n", "\r", " ", "é", "'", "\"",
            "<", "&", "\u0001", "\u007f", ">", "]");

    @Test
    void a_byte_that_stops_a_run_of_text_is_handled_wherever_it_falls() {
        for (String x : IN_TEXT) {
            for (String version : List.of("1.0", "1.1")) {
                String head = "<?xml version='" + version + "'?><r>";
                check(k -> head + "a".repeat(k) + x + TAIL + "</r>", head.length(), 1, "text " + version + " " + show(x));
            }
        }
    }

    @Test
    void a_byte_that_stops_a_run_of_cdata_is_handled_wherever_it_falls() {
        for (String x : IN_CDATA) {
            for (String version : List.of("1.0", "1.1")) {
                String head = "<?xml version='" + version + "'?><r><![CDATA[";
                check(k -> head + "a".repeat(k) + x + TAIL + "]]></r>", head.length(), 1, "cdata " + version + " " + show(x));
            }
        }
    }

    @Test
    void a_byte_that_stops_a_run_of_an_attribute_value_is_handled_wherever_it_falls() {
        for (String x : IN_ATTRIBUTE) {
            for (String version : List.of("1.0", "1.1")) {
                for (char q : new char[] {'"', '\''}) {
                    String head = "<?xml version='" + version + "'?><r v=" + q;
                    check(k -> head + "a".repeat(k) + x + TAIL + q + "/>", head.length(), -1,
                            "attribute " + version + " " + q + " " + show(x));
                }
            }
        }
    }

    @Test
    void a_run_that_reaches_the_end_of_the_window_goes_on_after_a_refill() {
        String text = "a".repeat(5000) + "&amp;" + "b".repeat(70_000) + "é" + "c".repeat(100);
        String doc = "<r v='" + text + "'>" + text + "<![CDATA[" + text + "]]></r>";
        String expected = text.replace("&amp;", "&");
        for (int chunk : new int[] {1, 7, 4096, 1 << 20}) {
            Tree t = Xml.parse(Docs.chunked(Docs.utf8(doc), chunk), Shape.DOCUMENT, Docs.env());
            assertThat(t.value(Tree.ATTRIBUTE)).as("attribute, chunk " + chunk).isEqualTo(expected);
            assertThat(t.value(2)).as("text, chunk " + chunk).isEqualTo(expected + text);
        }
    }

    @Test
    void a_character_reference_with_many_leading_zeros_names_its_character_in_text_attributes_and_entity_values() {
        String ref = "&#" + "0".repeat(40) + "65;&#x" + "0".repeat(40) + "42;";
        String doc = "<!DOCTYPE r [<!ENTITY e '" + ref + "'>]><r v='" + ref + "'>" + ref + "&e;</r>";
        for (int chunk : new int[] {1, 7, 1 << 20}) {
            Tree t = Xml.parse(Docs.chunked(Docs.utf8(doc), chunk), Shape.DOCUMENT, Docs.env());
            assertThat(t.value(Tree.ATTRIBUTE)).as("attribute, chunk " + chunk).isEqualTo("AB");
            assertThat(t.value(2)).as("text and entity, chunk " + chunk).isEqualTo("ABAB");
        }
    }

    @Test
    void a_reference_read_a_few_bytes_at_a_time_is_read_once_whatever_its_length() {
        // a mebibyte of digits in reads of seven bytes: read once, it takes milliseconds; read again after each read, hours
        String doc = "<r>&#" + "0".repeat(1 << 20) + "65;</r>";
        Tree t = assertTimeoutPreemptively(Duration.ofSeconds(60),
                () -> Xml.parse(Docs.chunked(Docs.utf8(doc), 7), Shape.DOCUMENT, Docs.env()));
        assertThat(t.value(2)).isEqualTo("A");
    }

    private interface Doc {
        String of(int run);
    }

    /**
     * Parses the document with runs of 0 to 160 bytes before the case: each must give the string value of node {@code node}
     * (the first attribute when −1) of the run of 0 with the run in front, or that run's error moved by the run.
     */
    private static void check(Doc doc, int head, int node, String what) {
        String base = outcome(doc.of(0), node);
        for (int k = 1; k <= 160; k++) {
            String got = outcome(doc.of(k), node);
            String want = base.startsWith("error ") ? shifted(base, k) : "value " + "a".repeat(k) + base.substring(6);
            assertThat(got).as(what + ", run " + k + " after " + head + " bytes").isEqualTo(want);
        }
    }

    private static String outcome(String doc, int node) {
        try {
            Tree t = Docs.parse(doc);
            if (node < 0) return "value " + t.value(Tree.ATTRIBUTE);
            StringBuilder v = new StringBuilder();
            for (int n = node + 1; n < t.end[node]; n++) if (t.kindOf(n) == Tree.TEXT) v.append(t.value(n));
            return "value " + v;
        } catch (ParseError e) {
            return "error " + e.reason() + " " + e.rule() + " " + e.offset();
        }
    }

    private static String shifted(String error, int k) {
        int sp = error.lastIndexOf(' ');
        return error.substring(0, sp + 1) + (Long.parseLong(error.substring(sp + 1)) + k);
    }

    private static String show(String x) {
        StringBuilder b = new StringBuilder();
        for (char c : x.toCharArray()) b.append(c < 0x20 || c >= 0x7F ? String.format("\\u%04x", (int) c) : String.valueOf(c));
        return b.toString();
    }
}
