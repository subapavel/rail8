package dev.rail8.xslt.xml;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.rail8.xslt.tree.Tree;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;

import org.junit.jupiter.api.Test;

/** How the input's encoding is found, which names are known, and how bytes that do not decode are reported. */
class EncodingsTest {

    private static final String ELEMENT = "<r a='é€'>xé𝄞</r>";
    private static final String EXPECTED = Docs.dump(Docs.parse(ELEMENT));

    private static byte[] cat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) out.writeBytes(p);
        return out.toByteArray();
    }

    private static byte[] hex(String h) { return HexFormat.of().parseHex(h.replace(" ", "")); }

    private static Tree parse(byte[] b) { return Docs.parse(b, Shape.DOCUMENT); }

    private static ParseError error(byte[] b) { return assertThrows(ParseError.class, () -> parse(b)); }

    /** The same document through every chunk size and through the scanner: one outcome. */
    private static String outcome(byte[] b) {
        String whole;
        try {
            whole = Docs.dump(parse(b));
        } catch (ParseError e) {
            whole = e.reason() + " " + e.offset();
        }
        for (int chunk : new int[] {1, 2, 3, 5}) {
            String c;
            try {
                c = Docs.dump(Xml.parse(Docs.chunked(b, chunk), Shape.DOCUMENT, Docs.env()));
            } catch (ParseError e) {
                c = e.reason() + " " + e.offset();
            }
            assertThat(c).as("in chunks of " + chunk).isEqualTo(whole);
        }
        return whole;
    }

    @Test
    void a_byte_order_mark_decides_utf8_utf16_and_utf32() {
        assertThat(outcome(cat(hex("EFBBBF"), Docs.utf8(ELEMENT)))).isEqualTo(EXPECTED);
        assertThat(outcome(cat(hex("FEFF"), ELEMENT.getBytes(StandardCharsets.UTF_16BE)))).isEqualTo(EXPECTED);
        assertThat(outcome(cat(hex("FFFE"), ELEMENT.getBytes(StandardCharsets.UTF_16LE)))).isEqualTo(EXPECTED);
        assertThat(outcome(cat(hex("0000FEFF"), ELEMENT.getBytes(Charset.forName("UTF-32BE"))))).isEqualTo(EXPECTED);
        assertThat(outcome(cat(hex("FFFE0000"), ELEMENT.getBytes(Charset.forName("UTF-32LE"))))).isEqualTo(EXPECTED);
        // a mark with a declaration that agrees
        String decl = "<?xml version='1.0' encoding='UTF-16'?>";
        assertThat(outcome(cat(hex("FEFF"), (decl + ELEMENT).getBytes(StandardCharsets.UTF_16BE)))).isEqualTo(EXPECTED);
        assertThat(outcome(cat(hex("FFFE"), (decl + ELEMENT).getBytes(StandardCharsets.UTF_16LE)))).isEqualTo(EXPECTED);
        assertThat(outcome(cat(hex("EFBBBF"), Docs.utf8("<?xml version='1.0' encoding='utf-8'?>" + ELEMENT))))
                .isEqualTo(EXPECTED);
    }

    @Test
    void without_a_mark_the_pattern_of_the_declaration_decides() {
        String decl16 = "<?xml version='1.0' encoding='UTF-16BE'?>";
        assertThat(outcome((decl16 + ELEMENT).getBytes(StandardCharsets.UTF_16BE))).isEqualTo(EXPECTED);
        String decl16le = "<?xml version='1.0' encoding='UTF-16LE'?>";
        assertThat(outcome((decl16le + ELEMENT).getBytes(StandardCharsets.UTF_16LE))).isEqualTo(EXPECTED);
        String decl32 = "<?xml version='1.0' encoding='UTF-32BE'?>";
        assertThat(outcome((decl32 + ELEMENT).getBytes(Charset.forName("UTF-32BE")))).isEqualTo(EXPECTED);
        String decl32le = "<?xml version='1.0' encoding='UTF-32LE'?>";
        assertThat(outcome((decl32le + ELEMENT).getBytes(Charset.forName("UTF-32LE")))).isEqualTo(EXPECTED);
        // an ASCII-compatible encoding that the declaration names
        String latin = "<?xml version='1.0' encoding='ISO-8859-1'?><r a='é'>xé</r>";
        assertThat(outcome(latin.getBytes(StandardCharsets.ISO_8859_1)))
                .isEqualTo(Docs.dump(Docs.parse("<r a='é'>xé</r>")));
        String cp1252 = "<?xml version='1.0' encoding='windows-1252'?><r a='€'>€</r>";
        assertThat(outcome(cp1252.getBytes(Charset.forName("windows-1252"))))
                .isEqualTo(Docs.dump(Docs.parse("<r a='€'>€</r>")));
        // EBCDIC: the declaration is read as IBM037, then in the encoding it names
        String ebcdic = "<?xml version='1.0' encoding='IBM037'?><r a='é'>xé</r>";
        assertThat(outcome(ebcdic.getBytes(Charset.forName("IBM037"))))
                .isEqualTo(Docs.dump(Docs.parse("<r a='é'>xé</r>")));
        // no declaration and no mark: UTF-8
        assertThat(outcome(Docs.utf8(ELEMENT))).isEqualTo(EXPECTED);
        // a declaration without an encoding: UTF-8
        assertThat(outcome(Docs.utf8("<?xml version='1.0'?>" + ELEMENT))).isEqualTo(EXPECTED);
    }

    @Test
    void the_octet_orders_of_ucs4_that_are_not_supported_and_ebcdic_without_a_declaration_are_errors() {
        assertThat(error(hex("00003C00 00003F00")).reason()).isEqualTo(ParseError.Reason.ENCODING);
        assertThat(error(hex("003C0000 003F0000")).reason()).isEqualTo(ParseError.Reason.ENCODING);
        assertThat(error(hex("0000FFFE 00003C00")).reason()).isEqualTo(ParseError.Reason.ENCODING);
        assertThat(error(hex("FEFF0000 003C0000")).reason()).isEqualTo(ParseError.Reason.ENCODING);
        assertThat(error("<?xml version='1.0'?><r/>".getBytes(Charset.forName("IBM037"))).reason())
                .isEqualTo(ParseError.Reason.ENCODING);
    }

    @Test
    void a_name_that_is_not_in_the_table_is_an_error_and_names_compare_without_case() {
        ParseError e = error(Docs.utf8("<?xml version='1.0' encoding='x-no-such-encoding'?><r/>"));
        assertThat(e.reason()).isEqualTo(ParseError.Reason.ENCODING);
        assertThat(e.getMessage()).doesNotContain("x-no-such-encoding");
        assertThat(outcome(Docs.utf8("<?xml version='1.0' encoding='Utf-8'?>" + ELEMENT))).isEqualTo(EXPECTED);
        assertThat(outcome(Docs.utf8("<?xml version='1.0' encoding='UTF8'?>" + ELEMENT))).isEqualTo(EXPECTED);
        String latin = "<?xml version='1.0' encoding='latin1'?><r>é</r>";
        assertThat(outcome(latin.getBytes(StandardCharsets.ISO_8859_1))).isEqualTo(Docs.dump(Docs.parse("<r>é</r>")));
        // a name the JDK would resolve by a provider is still only looked up in the table
        assertThat(error(Docs.utf8("<?xml version='1.0' encoding='../../etc'?><r/>")).reason())
                .isEqualTo(ParseError.Reason.ENCODING);
    }

    @Test
    void a_declaration_that_contradicts_the_detection_is_an_error() {
        // UTF-16 with its mark, declared as a single-byte encoding
        byte[] le = cat(hex("FFFE"), "<?xml version='1.0' encoding='ISO-8859-1'?><r/>".getBytes(StandardCharsets.UTF_16LE));
        assertThat(error(le).reason()).isEqualTo(ParseError.Reason.ENCODING);
        // UTF-8 with its mark, declared as UTF-16
        byte[] u8 = cat(hex("EFBBBF"), Docs.utf8("<?xml version='1.0' encoding='UTF-16'?><r/>"));
        assertThat(error(u8).reason()).isEqualTo(ParseError.Reason.ENCODING);
        // UTF-16 without its mark or the pattern: read as UTF-8, where the declaration says otherwise
        assertThat(error(Docs.utf8("<?xml version='1.0' encoding='UTF-16'?><r/>")).reason())
                .isEqualTo(ParseError.Reason.ENCODING);
        // UTF-32 pattern declared as UTF-16
        byte[] u32 = "<?xml version='1.0' encoding='UTF-16'?><r/>".getBytes(Charset.forName("UTF-32BE"));
        assertThat(error(u32).reason()).isEqualTo(ParseError.Reason.ENCODING);
        // an ASCII-compatible pattern declared as EBCDIC
        assertThat(error(Docs.utf8("<?xml version='1.0' encoding='IBM037'?><r/>")).reason())
                .isEqualTo(ParseError.Reason.ENCODING);
    }

    @Test
    void malformed_utf8_of_each_kind_is_an_encoding_error_at_its_first_byte() {
        String[][] cases = {
            {"C0AF", "an overlong two-byte form"},
            {"C1BF", "an overlong two-byte form"},
            {"E080AF", "an overlong three-byte form"},
            {"F08080AF", "an overlong four-byte form"},
            {"EDA080", "a surrogate"},
            {"EDBFBF", "a surrogate"},
            {"F4908080", "above U+10FFFF"},
            {"F5808080", "a lead byte above F4"},
            {"FF", "a byte that never occurs"},
            {"80", "a continuation byte alone"},
            {"E282", "a sequence cut short by the markup"},
            {"E241", "a sequence cut short by an ASCII byte"},
        };
        for (String[] c : cases) {
            byte[] text = cat(Docs.utf8("<r>ab"), hex(c[0]), Docs.utf8("</r>"));
            ParseError e = error(text);
            assertThat(e.reason()).as(c[1]).isEqualTo(ParseError.Reason.ENCODING);
            assertThat(e.offset()).as(c[1]).isEqualTo(5);
            assertThat(outcome(text)).as(c[1]).isEqualTo("ENCODING 5");
            byte[] attr = cat(Docs.utf8("<r a='"), hex(c[0]), Docs.utf8("'/>"));
            assertThat(error(attr).reason()).as(c[1] + " in an attribute").isEqualTo(ParseError.Reason.ENCODING);
            byte[] name = cat(Docs.utf8("<r"), hex(c[0]), Docs.utf8("/>"));
            assertThat(error(name).reason()).as(c[1] + " in a name").isEqualTo(ParseError.Reason.ENCODING);
            byte[] comment = cat(Docs.utf8("<r><!--"), hex(c[0]), Docs.utf8("--></r>"));
            assertThat(error(comment).reason()).as(c[1] + " in a comment").isEqualTo(ParseError.Reason.ENCODING);
        }
        // a sequence cut short by the end of the input
        assertThat(outcome(cat(Docs.utf8("<r>ab"), hex("E282")))).isEqualTo("ENCODING 5");
    }

    @Test
    void malformed_utf16_of_each_kind_is_an_encoding_error() {
        for (boolean big : new boolean[] {true, false}) {
            String mark = big ? "FEFF" : "FFFE";
            java.util.function.Function<String, byte[]> units = s -> {
                byte[] b = hex(s);
                if (!big) for (int i = 0; i + 1 < b.length; i += 2) {
                    byte t = b[i];
                    b[i] = b[i + 1];
                    b[i + 1] = t;
                }
                return b;
            };
            byte[] open = units.apply("003C 0072 003E");
            byte[] close = units.apply("003C 002F 0072 003E");
            String[][] cases = {
                {"D834 0041", "a high surrogate before a character"},
                {"DD1E", "a low surrogate alone"},
                {"D834 D834 DD1E", "two high surrogates"},
            };
            for (String[] c : cases) {
                byte[] b = cat(hex(mark), open, units.apply(c[0]), close);
                assertThat(error(b).reason()).as(c[1]).isEqualTo(ParseError.Reason.ENCODING);
                assertThat(outcome(b)).as(c[1]).startsWith("ENCODING");
            }
            // a high surrogate at the end of the input, and an odd number of bytes
            assertThat(error(cat(hex(mark), units.apply("003C 0072 002F 003E D834"))).reason())
                    .isEqualTo(ParseError.Reason.ENCODING);
            assertThat(error(cat(hex(mark), units.apply("003C 0072 002F 003E"), hex("00"))).reason())
                    .isEqualTo(ParseError.Reason.ENCODING);
            // a pair is one character
            assertThat(outcome(cat(hex(mark), open, units.apply("D834 DD1E"), close)))
                    .isEqualTo(Docs.dump(Docs.parse("<r>𝄞</r>")));
        }
    }

    @Test
    void bytes_the_declared_encoding_cannot_decode_are_an_error() {
        byte[] sjis = cat(Docs.utf8("<?xml version='1.0' encoding='Shift_JIS'?><r>"), hex("82"), Docs.utf8("</r>"));
        assertThat(error(sjis).reason()).isEqualTo(ParseError.Reason.ENCODING);
        byte[] ascii = cat(Docs.utf8("<?xml version='1.0' encoding='US-ASCII'?><r>"), hex("E9"), Docs.utf8("</r>"));
        assertThat(error(ascii).reason()).isEqualTo(ParseError.Reason.ENCODING);
    }

    @Test
    void the_bytes_read_to_find_a_long_declaration_are_charged_and_released_in_every_encoding() {
        String decl = "<?xml version='1.0' encoding='%s'" + " ".repeat(1 << 20) + "?><r>é</r>";
        for (Charset cs : List.of(StandardCharsets.UTF_8, StandardCharsets.UTF_16BE, StandardCharsets.UTF_16LE,
                StandardCharsets.ISO_8859_1)) {
            String doc = String.format(decl, cs.name());
            byte[] b = doc.getBytes(cs);
            Docs.Counting m = new Docs.Counting();
            try (XmlScanner s = Xml.scan(Docs.chunked(b, 4096), Shape.DOCUMENT,
                    Docs.env(Docs.RT, InputLimits.defaults(1L << 30, 1L << 30), m))) {
                while (s.next() != XmlScanner.EOF) { }
            }
            // the head's buffer, which holds the whole declaration, and the declaration decoded, two bytes a unit
            long declaration = b.length - 32;
            assertThat(m.peak.get()).as(cs.name()).isGreaterThanOrEqualTo(declaration - 512 + 2 * declaration);
            assertThat(m.held.get()).as(cs.name()).isZero();
        }
    }

    @Test
    void parse_text_checks_the_declaration_and_ignores_its_encoding() {
        for (String name : new String[] {"ISO-8859-1", "UTF-16", "x-no-such-encoding"}) {
            byte[] b = Docs.utf8("<?xml version='1.0' encoding='" + name + "'?>" + ELEMENT);
            assertThat(Docs.dump(Xml.parseText(b, 0, b.length, Shape.DOCUMENT, Docs.env()))).as(name).isEqualTo(EXPECTED);
        }
        byte[] bad = Docs.utf8("<?xml version='1.0' encoding='1bad'?><r/>");
        assertThat(assertThrows(ParseError.class, () -> Xml.parseText(bad, 0, bad.length, Shape.DOCUMENT, Docs.env()))
                .reason()).isEqualTo(ParseError.Reason.NOT_WELL_FORMED);
    }
}
