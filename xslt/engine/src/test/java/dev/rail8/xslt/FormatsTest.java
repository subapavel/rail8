package dev.rail8.xslt;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import javax.xml.namespace.QName;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * The functions that write values by a picture ({@code fn:format-integer}, {@code fn:format-number},
 * {@code fn:format-dateTime} and its kin, F&O 3.1 §4.6, §4.7 and §9.8) and the collations the engine has of its own
 * (§5.3): each case one expression and its result.
 */
class FormatsTest {

    private static final String ERR = "http://www.w3.org/2005/xqt-errors";
    private static final String HTML = "'http://www.w3.org/2005/xpath-functions/collation/html-ascii-case-insensitive'";

    private final Engine engine = new Engine(Host.sandboxed(), Limits.defaults());

    private String one(String text) {
        List<String> r = engine.compile(Source.xpath(text, Map.of(), Files.none(), Options.defaults()))
                .run(Input.absent(), Want.strings(2), Bindings.none());
        assertThat(r).hasSize(1);
        return r.getFirst();
    }

    private String code(String text) {
        XmlError e = catchThrowableOfType(XmlError.class, () -> one(text));
        assertThat(e).as(text).isNotNull();
        assertThat(e.code().getNamespaceURI()).isEqualTo(ERR);
        return e.code().getLocalPart();
    }

    // ----- format-integer

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "format-integer(123, '0000')                    | 0123",
        "format-integer(1234567, '#,##0')               | 1,234,567",
        "format-integer(-5, '00')                       | -05",
        "format-integer(1984, 'I')                      | MCMLXXXIV",
        "format-integer(28, 'a')                        | ab",
        "format-integer(23, '1;o')                      | 23rd",
        "format-integer(14, 'Ww')                       | Fourteen",
        "format-integer(2001, 'w')                      | two thousand and one",
        "format-integer(105, 'w')                       | one hundred and five",
        "format-integer(1990, 'w;o')                    | one thousand nine hundred and ninetieth",
        "format-integer(21, 'w;o(-e)', 'de')            | einundzwanzigste",
        "format-integer(80000, 'w', 'fr')               | quatre-vingt mille",
        "format-integer(3000000000000, 'w', 'de')       | drei Billionen",
        "format-integer(3000000000, 'w', 'it')          | tre miliardi",
        "format-integer(3, '\u2460')                    | \u2462",
        "format-integer((), '1')                        | ''",
    })
    void anIntegerIsWrittenByItsPicture(String text, String expected) {
        assertThat(one(text)).isEqualTo(expected);
    }

    @Test
    void aPictureThatIsNotOneIsFodf1310() {
        assertThat(code("format-integer(1, '')")).isEqualTo("FODF1310");
        assertThat(code("format-integer(1, '#,,0')")).isEqualTo("FODF1310");
        assertThat(code("format-integer(1, '1;x')")).isEqualTo("FODF1310");
    }

    // ----- format-number

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "format-number(1234.5, '#,##0.00')              | 1,234.50",
        "format-number(0.25, '00%')                     | 25%",
        "format-number(-3, '#;(#)')                     | (3)",
        "format-number(1e6, '0.0e0')                    | 1.0e6",
        "format-number(0.99999999, '0.0e0')             | 10.0e-1",
        "format-number(0.99999999, '#.#e0')             | 1e0",
        "format-number(xs:double('NaN'), '#')           | NaN",
        "format-number(-xs:double('INF'), '#')          | -Infinity",
        "format-number(12345.6789, '#,###.##')          | 12,345.68",
        "format-number(2.5, '0')                        | 2",
        "format-number(1.5e300, '0.##e0')               | 1.5e300",
    })
    void aNumberIsWrittenByItsPicture(String text, String expected) {
        assertThat(one(text)).isEqualTo(expected);
    }

    @Test
    void aBadPictureIsFodf1310AndAnUnknownFormatFodf1280() {
        assertThat(code("format-number(1, '#.#.#')")).isEqualTo("FODF1310");
        assertThat(code("format-number(1, '#0#')")).isEqualTo("FODF1310");
        assertThat(code("format-number(1, '#', 'nope')")).isEqualTo("FODF1280");
    }

    // ----- format-dateTime, format-date and format-time

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "format-date(xs:date('2002-12-31'), '[D1o] [MNn], [Y]', 'en', (), ())       | 31st December, 2002",
        "format-date(xs:date('2002-12-31'), '[D01] [MN,*-3] [Y0001]')               | 31 DEC 2002",
        "format-date(xs:date('2006-01-30'), '[w]')                                  | 5",
        "format-date(xs:date('2006-02-02'), '[w]')                                  | 1",
        "format-date(xs:date('2006-01-01'), '[w]')                                  | 5",
        "format-date(xs:date('2005-01-01'), '[W]')                                  | 53",
        "format-date(xs:date('2002-12-31'), '[Y]', 'xx', (), ())                    | [Language: en]2002",
        "format-time(xs:time('09:15:06.456'), '[H01]:[m01]:[s01].[f001]')           | 09:15:06.456",
        "format-time(xs:time('14:00:00'), '[h]:[m01] [PN]')                         | 2:00 PM",
        "format-dateTime(xs:dateTime('2002-12-31T07:15:00-14:00'), '[h01][m01][z,2-2]') | 0715GMT-14",
        "format-dateTime(xs:dateTime('2002-12-31T07:15:00-13:30'), '[h01][m01][z,2-6]') | 0715GMT-13:30",
        "format-time(xs:time('12:00:00Z'), '[Z0:01t]')                              | Z",
        "format-time(xs:time('12:00:00+05:30'), '[ZZ]')                             | +05:30",
        "format-dateTime(xs:dateTime('999999999-12-31T23:00:00Z'), '[Y] [H]', (), (), 'Asia/Tokyo') | 999999999 23",
        "count(format-date((), '[Y]'))                                              | 0",
    })
    void aDateOrTimeIsWrittenByItsPicture(String text, String expected) {
        assertThat(one(text)).isEqualTo(expected);
    }

    @Test
    void aBadPictureIsFofd1340AndAComponentTheTypeHasNotFofd1350() {
        assertThat(code("format-date(xs:date('2002-12-31'), '[Y')")).isEqualTo("FOFD1340");
        assertThat(code("format-date(xs:date('2002-12-31'), '[Q]')")).isEqualTo("FOFD1340");
        assertThat(code("format-date(xs:date('2002-12-31'), '[H]')")).isEqualTo("FOFD1350");
    }

    @Test
    void theWidthsOfADatePictureCountAgainstTheBuiltLimitBeforeItsStringIsBuilt() {
        // the widths ask for more characters than a string can hold
        String picture = "[Y,999999]".repeat(2200);
        RunError e = catchThrowableOfType(RunError.class, () -> one("format-date(xs:date('2002-12-31'), '" + picture + "')"));
        assertThat(e).isNotNull();
        assertThat(e.code()).isEqualTo(new QName(XmlError.ENGINE_CODES, "LIMIT-BUILT"));
    }

    // ----- collations

    @Test
    void theHtmlAsciiCollationIgnoresTheCaseOfAsciiLettersOnly() {
        assertThat(one("compare('ABC', 'abc', " + HTML + ")")).isEqualTo("0");
        assertThat(one("compare('\u00c9', '\u00e9', " + HTML + ")")).isEqualTo("-1");
        assertThat(one("contains('xABCx', 'bc', " + HTML + ")")).isEqualTo("true");
        assertThat(one("starts-with('ABC', 'ab', " + HTML + ")")).isEqualTo("true");
        assertThat(one("ends-with('ABC', 'bc', " + HTML + ")")).isEqualTo("true");
        assertThat(one("substring-after('xAbC', 'b', " + HTML + ")")).isEqualTo("C");
        assertThat(one("substring-before('xAbC', 'B', " + HTML + ")")).isEqualTo("xA");
        assertThat(one("count(distinct-values(('a', 'A', 'b'), " + HTML + "))")).isEqualTo("2");
        assertThat(one("string-join(index-of(('a', 'B', 'b'), 'b', " + HTML + "), ' ')")).isEqualTo("2 3");
        assertThat(one("deep-equal(('A', 'b'), ('a', 'B'), " + HTML + ")")).isEqualTo("true");
        assertThat(one("max(('a', 'B'), " + HTML + ")")).isEqualTo("B");
        assertThat(one("string-join(sort(('b', 'C', 'a'), " + HTML + "), '')")).isEqualTo("abC");
        assertThat(one("collation-key('ABC', " + HTML + ") eq collation-key('abc', " + HTML + ")")).isEqualTo("true");
        assertThat(one("contains-token('a B c', 'b', " + HTML + ")")).isEqualTo("true");
    }

    @Test
    void theCodepointCollationIsTheDefaultAndAnUnknownOneIsFoch0002() {
        assertThat(one("default-collation()")).isEqualTo("http://www.w3.org/2005/xpath-functions/collation/codepoint");
        assertThat(one("compare('a', 'A', 'http://www.w3.org/2005/xpath-functions/collation/codepoint')")).isEqualTo("1");
        assertThat(code("compare('a', 'A', 'http://example.com/no-such-collation')")).isEqualTo("FOCH0002");
        assertThat(code("compare('a', 'A', 'http://www.w3.org/2013/collation/UCA?strength=primary')")).isEqualTo("FOCH0002");
        assertThat(code("distinct-values(('a', 'A'), 'http://www.w3.org/2013/collation/UCA')")).isEqualTo("FOCH0002");
    }

    @Test
    void theKeyOfACollationOrdersAsItsStrings() {
        assertThat(one("collation-key('a') lt collation-key('b')")).isEqualTo("true");
        assertThat(one("collation-key('\uffff') lt collation-key('\ud800\udc00')")).isEqualTo("true");
    }
}
