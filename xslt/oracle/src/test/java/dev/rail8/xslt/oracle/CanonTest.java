package dev.rail8.xslt.oracle;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Both sides write a value in the same canonical form: atomic values with their types, nodes with where they are, maps
 * sorted. The form tells apart what equal strings would hide.
 */
class CanonTest {

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            1                          | (xs:integer "1")
            1.0                        | (xs:decimal "1")
            xs:int(1)                  | (xs:int "1")
            1e0                        | (xs:double "1")
            (1, 'a', true())           | (xs:integer "1", xs:string "a", xs:boolean "true")
            data((//e)[1]/@n)          | (xs:untypedAtomic "3")
            //f[2]                     | (element f at ./2/4/2)
            /r/@b                      | (attribute b at ./2/@b)
            /r/p:g/@p:c                | (attribute Q{urn:p}c at ./2/6/@Q{urn:p}c)
            /                          | (document at ./)
            //comment()                | (comment at ./1, comment at ./2/6/2)
            //processing-instruction() | (processing-instruction pi at ./2/4/3)
            /r/h/following-sibling::node()[1] | `(text at ./2/9)`
            map{'b': 1, 'a': (2, 3)}   | (map{xs:string "a": (xs:integer "2", xs:integer "3"), xs:string "b": (xs:integer "1")})
            [1, (), 'x']               | ([(xs:integer "1"), (), (xs:string "x")])
            abs#1                      | (function#1)
            ()                         | ()
            """)
    void bothSidesWriteAValueAlike(String expression, String value) {
        String expected = Canon.parts(value, "dummy", "dummy").lines().findFirst().orElseThrow();
        for (Side side : new Side[] {OracleTest.ENGINE, OracleTest.SAXON}) {
            Outcome o = side.xpath(expression, Gen.NAMESPACES, Gen.DOCUMENT);
            assertThat(o).as(side.name()).isInstanceOf(Outcome.Value.class);
            assertThat(((Outcome.Value) o).text().lines().findFirst().orElseThrow()).as(side.name()).isEqualTo(expected);
        }
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            (//e)[1]/@n        | true  | ["3"]
            (1, 2, 3, 4, 5)    | error Q{http://www.w3.org/2005/xqt-errors}FORG0006 | ["1", "2", "3", "4"]
            ()                 | false | []
            [1]                | error Q{http://www.w3.org/2005/xqt-errors}FORG0006 | error Q{http://www.w3.org/2005/xqt-errors}FOTY0014
            """)
    void bothSidesGiveTheEffectiveBooleanValueAndTheFirstStringsAlike(String expression, String truth, String strings) {
        for (Side side : new Side[] {OracleTest.ENGINE, OracleTest.SAXON}) {
            String[] parts = ((Outcome.Value) side.xpath(expression, Gen.NAMESPACES, Gen.DOCUMENT)).text().split("\n");
            assertThat(parts[1]).as(side.name()).isEqualTo("truth " + truth);
            assertThat(parts[2]).as(side.name()).isEqualTo("strings " + strings);
        }
    }

    @ParameterizedTest(name = "{0} and {1}")
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            1               | 1.0
            1               | '1'
            1               | xs:int(1)
            (//f)[1]        | (//f)[2]
            /r/e[1]/@n      | /r/e[1]/@s
            'a b'           | ('a', 'b')
            //e[1]          | //e[1]/text()
            """)
    void valuesWhoseStringsAreEqualOrCloseStillDiffer(String one, String other) {
        for (Side side : new Side[] {OracleTest.ENGINE, OracleTest.SAXON}) {
            assertThat(side.xpath(one, Gen.NAMESPACES, Gen.DOCUMENT)).as(side.name())
                    .isNotEqualTo(side.xpath(other, Gen.NAMESPACES, Gen.DOCUMENT));
        }
    }

    @Test
    void aMapIsWrittenWithItsEntriesInOneOrderWhateverOrderTheyCameIn() {
        StringBuilder one = new StringBuilder();
        StringBuilder other = new StringBuilder();
        Canon.map(one, List.of("xs:string \"b\": ()", "xs:string \"a\": ()"));
        Canon.map(other, List.of("xs:string \"a\": ()", "xs:string \"b\": ()"));
        assertThat(one).hasToString("map{xs:string \"a\": (), xs:string \"b\": ()}").hasToString(other.toString());
    }
}
