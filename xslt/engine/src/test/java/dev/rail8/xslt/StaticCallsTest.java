package dev.rail8.xslt;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.InstantSource;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Calls of built-in functions of one and two parameters, whose arguments are converted as for any other call, and the
 * aggregates {@code fn:sum}, {@code fn:max}, {@code fn:min} and {@code fn:distinct-values}, which read their argument
 * as they go.
 */
class StaticCallsTest {

    /** The context document of each expression. */
    private static final byte[] DOCUMENT = "<r><a>1</a><a>2</a><c>65</c><c>7.5</c></r>".getBytes(StandardCharsets.UTF_8);

    private static String eval(String xpath) {
        Engine engine = new Engine(new Host(InstantSource.fixed(Instant.EPOCH), ZoneOffset.UTC, Diagnostics.discard()), Limits.defaults());
        try {
            Program p = engine.compile(Source.xpath(xpath, Map.of(), Files.none(), Options.defaults()));
            Input document = Input.of(() -> new ByteArrayInputStream(DOCUMENT), DOCUMENT.length, DOCUMENT.length);
            return String.join(" ", p.run(document, Want.strings(1000), Bindings.none()));
        } catch (XmlError e) {
            return e.code().getLocalPart();
        }
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
            string-length(/r/c[1])                                              | 2
            string-length(())                                                   | 0
            string-length(1)                                                    | XPTY0004
            string(())                                                          |
            string(/r/a[2])                                                     | 2
            string((1, 2))                                                      | XPTY0004
            year-from-dateTime(xs:untypedAtomic('2000-01-01T00:00:00'))         | 2000
            year-from-dateTime(())                                              |
            year-from-dateTime('2000-01-01T00:00:00')                           | XPTY0004
            string-length#1('abc')                                              | 3
            string-length(?)('abcd')                                            | 4
            """)
    void aCallOfOneArgumentConvertsItAsAnyCallDoes(String xpath, String expected) {
        assertThat(eval(xpath)).isEqualTo(expected == null ? "" : expected);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
            sum((9223372036854775807, 1))                                       | 9223372036854775808
            sum((-9223372036854775807, -2))                                     | -9223372036854775809
            sum((9223372036854775807, 1, -1))                                   | 9223372036854775807
            sum((1, 2, 0.5))                                                    | 3.5
            sum((1, 2, xs:double(0.5)))                                         | 3.5
            sum((1, 2)) instance of xs:integer                                  | true
            sum(xs:byte(1)) instance of xs:byte                                 | true
            sum((xs:byte(1), xs:byte(2))) instance of xs:byte                   | false
            sum((1, 2, 'a'))                                                    | FORG0006
            sum(//a)                                                            | 3
            sum((1 to 1000) ! (. * 2))                                          | 1001000
            """)
    void sumAddsIntegersExactlyBeyondTheRangeOfALong(String xpath, String expected) {
        assertThat(eval(xpath)).isEqualTo(expected);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
            max(//c)                                                            | 65
            min(//c)                                                            | 7.5
            max(())                                                             |
            max((1, 'a'))                                                       | FORG0006
            max((3, 1, 2), 'http://www.w3.org/2005/xpath-functions/collation/codepoint') | 3
            string-join(distinct-values(//a), ' ')                              | 1 2
            max([1, 5, 3])                                                      | 5
            max(map { 1: 2 })                                                   | FOTY0013
            max((xs:anyURI('b'), 'a')) instance of xs:string                    | true
            max((xs:anyURI('b'), xs:token('a'))) instance of xs:string          | true
            min((xs:anyURI('b'), xs:anyURI('a'))) instance of xs:anyURI         | true
            """)
    void anAggregateAtomizesItsArgumentAsItReadsIt(String xpath, String expected) {
        assertThat(eval(xpath)).isEqualTo(expected == null ? "" : expected);
    }
}
