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
 * Expressions that give at most one item for each item they are given: the last step of a simple map or a path, an
 * arithmetic operand, a cast, a call of a function whose result is at most one item; and the conversion of a
 * function's arguments, which keeps a sequence of values that need none and converts the ones that do.
 */
class OneItemStepsTest {

    /** The context document of each expression. */
    private static final byte[] DOCUMENT = "<r><a>1</a><a>2</a><c>65</c><c>66</c></r>".getBytes(StandardCharsets.UTF_8);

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
            (1 to 4) ! (.[. ne 2] * 10)                                     | 10 30 40
            count((1 to 5) ! (. + ()))                                      | 0
            (1, 2, 3) ! 5                                                   | 5 5 5
            (1, 2) ! (3, 4)                                                 | 3 4 3 4
            ('a b', 'c d') ! tokenize(.)                                    | a b c d
            (1, 2) ! (-.)                                                   | -1 -2
            count((1, 2) ! ())                                              | 0
            ('a b', 'c') ! xs:NMTOKENS(.)                                   | a b c
            //a ! xs:integer(.)                                             | 1 2
            //a ! (. + 1)                                                   | 2 3
            /r/a/string-length(.)                                           | 1 1
            ('ab', '', 'c') ! string-length(.)                              | 2 0 1
            ('1', 'x', '3') ! (if (. castable as xs:integer) then . else ()) ! xs:integer(.) | 1 3
            [3] ! (. + 1)                                                   | 4
            [3, 4] ! (. + 1)                                                | XPTY0004
            [3, 4] ! xs:integer(.)                                          | XPTY0004
            (1, 2) + 1                                                      | XPTY0004
            () + 1                                                          |
            -(1, 2)                                                         | XPTY0004
            [5] + 1                                                         | 6
            """)
    void aStepThatGivesAtMostOneItemGivesWhatItGivesForEachItem(String xpath, String expected) {
        assertThat(eval(xpath)).isEqualTo(expected == null ? "" : expected);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
            codepoints-to-string(//c ! data(.))                                             | AB
            function($x as xs:double*) { $x ! (. instance of xs:double) }((1, 2) ! (. + 0))  | true true
            function($x as xs:string*) { $x ! (. instance of xs:string) }(('a', xs:anyURI('b')) ! .) | true true
            function($x as xs:integer*) { count($x) }((1, 2, 3) ! (. * 2))                  | 3
            function($x as xs:integer+) { count($x) }(() ! 1)                               | XPTY0004
            function($x as xs:integer*) { $x }((1, 'a') ! .)                                 | XPTY0004
            """)
    void aFunctionsArgumentsAreConvertedWhenTheyNeedItAndKeptWhenTheyDoNot(String xpath, String expected) {
        assertThat(eval(xpath)).isEqualTo(expected);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
            count(distinct-values((1 to 40, 30 to 80, 1.0, 1e0, xs:float('NaN'), xs:double('NaN'), 'a', xs:untypedAtomic('a'))))  | 82
            string-join(distinct-values((3, 1, 3, 2, 1, 2.0, 'x', 'x')), ' ')                                                    | 3 1 2 x
            count(distinct-values((xs:dateTime('2000-01-01T12:00:00Z'), xs:dateTime('2000-01-01T07:00:00-05:00'))))           | 1
            count(distinct-values((xs:dateTime('2000-01-01T12:00:00'), xs:dateTime('2000-01-01T12:00:00Z'))))                  | 1
            count(distinct-values((1 to 1000) ! (. mod 300)))                                                                   | 300
            string-join(distinct-values((1 to 1000) ! (. mod 300))[position() = (1, 300)], ' ')                                 | 1 0
            count(distinct-values(()))                                                                                           | 0
            """)
    void distinctValuesKeepsTheFirstOfEachSetOfEqualValuesInOrder(String xpath, String expected) {
        assertThat(eval(xpath)).isEqualTo(expected);
    }
}
