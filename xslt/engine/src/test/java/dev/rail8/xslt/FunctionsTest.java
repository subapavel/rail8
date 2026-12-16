package dev.rail8.xslt;

import org.junit.jupiter.api.Test;

import javax.xml.namespace.QName;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * The functions on strings, URIs, numbers, nodes and sequences (F&O 3.1 §4–§6, §13, §14): the cases of their QT3 sets
 * the engine first failed, each as one expression and its result.
 */
class FunctionsTest {

    private static final String ERR = "http://www.w3.org/2005/xqt-errors";

    private final Engine engine = new Engine(Host.sandboxed(), Limits.defaults());

    private static Program compile(Engine engine, String text) {
        return engine.compile(Source.xpath(text, Map.of(), Files.none(), Options.defaults()));
    }

    private List<String> eval(String text) { return eval(text, Input.absent()); }

    private List<String> eval(String text, Input input) {
        return compile(engine, text).run(input, Want.strings(20), Bindings.none());
    }

    private String one(String text) { return one(text, Input.absent()); }

    private String one(String text, Input input) {
        List<String> r = eval(text, input);
        assertThat(r).hasSize(1);
        return r.getFirst();
    }

    private RunError error(String text) { return error(text, Input.absent()); }

    private RunError error(String text, Input input) {
        return catchThrowableOfType(RunError.class, () -> eval(text, input));
    }

    private static void assertCode(RunError e, String code) {
        assertThat(e).isNotNull();
        assertThat(e.code()).isEqualTo(new QName(code.startsWith("LIMIT") ? XmlError.ENGINE_CODES : ERR, code));
    }

    private static Input document(String xml) {
        byte[] b = xml.getBytes(StandardCharsets.UTF_8);
        return Input.of(() -> new ByteArrayInputStream(b), b.length, b.length);
    }

    /** An engine that has fuel for a few thousand operations only, so that what it finishes cannot have read billions. */
    private static Engine starved() { return new Engine(Host.sandboxed(), Limits.defaults().fuel(10_000)); }

    // ----- ranges and subsequences

    @Test
    void aRangeIsCountedWithoutReadingIt() {
        Engine e = starved();
        assertThat(compile(e, "count(1 to 3000000000)").run(Input.absent(), Want.strings(1), Bindings.none()))
                .containsExactly("3000000000");
        assertThat(compile(e, "let $r := 1 to 3000000000 return count($r)").run(Input.absent(), Want.strings(1), Bindings.none()))
                .containsExactly("3000000000");
    }

    @Test
    void aSubsequenceOfARangeSkipsWithoutReading() {
        Engine e = starved();
        assertThat(compile(e, "count(subsequence(1 to 3000000000, -2147483649))").run(Input.absent(), Want.strings(1), Bindings.none()))
                .containsExactly("3000000000");
        assertThat(compile(e, "count(subsequence(1 to 3000000000, 2147483647))").run(Input.absent(), Want.strings(1), Bindings.none()))
                .containsExactly("852516354");
        assertThat(compile(e, "subsequence(1 to 3000000000, 2147483647, 5)").run(Input.absent(), Want.strings(10), Bindings.none()))
                .containsExactly("2147483647", "2147483648", "2147483649", "2147483650", "2147483651");
        assertThat(eval("count(subsequence(1 to 10, xs:double('-INF')))")).containsExactly("10");
        assertThat(eval("count(subsequence(1 to 10, xs:double('NaN')))")).containsExactly("0");
        assertThat(eval("subsequence(1 to 10, 2.5, 2.5)")).containsExactly("3", "4", "5");
    }

    @Test
    void aSubsequenceComparesPositionsAsDoubles() {
        Engine e = starved();
        // 9007199254740995 is 2^53 + 3, which as a double rounds to 2^53 + 4 and so is not below a start of 2^53 + 4
        for (String[] c : new String[][] {
                {"subsequence(1 to 9007199254741000, 9007199254740996)[1]", "9007199254740995"},
                {"count(subsequence(1 to 9007199254741000, 9007199254740996))", "6"},
                {"count(subsequence(1 to 9007199254741000, 1, 9007199254740996))", "9007199254740994"},
                {"count(subsequence(1 to 9007199254741000, 4503599627370497))", "4503599627370504"},
                {"subsequence(1 to 10, 0.49999999999999994, 2)", "1"},
        }) {
            assertThat(compile(e, c[0]).run(Input.absent(), Want.strings(10), Bindings.none())).as(c[0]).containsExactly(c[1]);
        }
    }

    @Test
    void aRangeMayLieBeyondTheLongs() {
        assertThat(eval("1000000000000000000000 to 1000000000000000000002"))
                .containsExactly("1000000000000000000000", "1000000000000000000001", "1000000000000000000002");
        assertThat(eval("count(-1000000000000000000003 to -1000000000000000000000)")).containsExactly("4");
        assertThat(eval("18446744073709551616 to 18446744073709551617")).containsExactly("18446744073709551616", "18446744073709551617");
        assertThat(eval("((28446744073709551616 to 28446744073709551620)!last())[1]")).containsExactly("5");
        assertThat(eval("9223372036854775806 to 9223372036854775808"))
                .containsExactly("9223372036854775806", "9223372036854775807", "9223372036854775808");
    }

    @Test
    void aGeneralComparisonWithARangeReadsOnlyItsEnds() {
        Engine e = starved();
        for (String[] c : new String[][] {
                {"1000000000000000020001 = 1000000000000000000000 to 1000000000000010000003", "true"},
                {"1000000000000000020001 < 1000000000000000000000 to 1000000000000500000003", "true"},
                {"(1 to 3000000000) = 2999999999", "true"},
                {"(1 to 3000000000) = 2999999999.5", "false"},
                {"(1 to 3000000000) = 0", "false"},
                {"(1 to 3000000000) > 2999999999", "true"},
                {"(1 to 3000000000) > 3000000000", "false"},
                {"(1 to 3000000000) != 7", "true"},
                {"(5 to 5) != 5", "false"},
                {"(1 to 3000000000) = xs:untypedAtomic('17')", "true"},
                {"(1 to 3000000000) = xs:double('NaN')", "false"},
                {"0 >= (1 to 3000000000)", "false"},
                {"1 >= (1 to 3000000000)", "true"},
        }) {
            assertThat(compile(e, c[0]).run(Input.absent(), Want.strings(1), Bindings.none())).as(c[0]).containsExactly(c[1]);
        }
        assertCode(catchThrowableOfType(RunError.class,
                () -> compile(e, "(1 to 3000000000) = 'a'").run(Input.absent(), Want.strings(1), Bindings.none())), "XPTY0004");
    }

    @Test
    void aFunctionThatReadsARangeThroughPaysForEachItem() {
        Engine e = starved();
        for (String x : List.of("reverse(1 to 300000000)[1]", "reverse(1 to 3000000000)[1]",
                "let $r := 1 to 300000000 return reverse($r)[1]", "insert-before(1 to 300000000, 1, 0)[1]",
                "insert-before(1 to 3000000000, 1, 0)[1]", "let $r := 1 to 300000000 return insert-before($r, 1, 0)[1]")) {
            assertCode(catchThrowableOfType(RunError.class,
                    () -> compile(e, x).run(Input.absent(), Want.strings(1), Bindings.none())), "LIMIT-FUEL");
        }
    }

    @Test
    void codepointsToStringFailsAtTheFirstBadCodepointItReads() {
        assertCode(error("let $y := 65536*65536 return codepoints-to-string(65 to $y)"), "FOCH0001");
        assertThat(eval("codepoints-to-string((72, 105))")).containsExactly("Hi");
        assertCode(error("codepoints-to-string((65, 'a'))"), "XPTY0004");
    }

    @Test
    void codepointsToStringMakesOnlyXml10Characters() {
        for (String cps : List.of("(1, 65)", "8", "11", "12", "31", "65534", "55296", "1114112")) {
            assertCode(error("codepoints-to-string(" + cps + ")"), "FOCH0001");
        }
        assertThat(eval("string-to-codepoints(codepoints-to-string((9, 10, 13, 32, 55295, 57344, 65533, 65536, 1114111)))"))
                .containsExactly("9", "10", "13", "32", "55295", "57344", "65533", "65536", "1114111");
    }

    // ----- numbers

    @Test
    void decimalDivisionRoundsItsLastDigit() {
        assertThat(eval("round-half-to-even(xs:decimal('617375191608514839') div xs:decimal('-999999999999999999'), 18)"))
                .containsExactly("-0.61737519160851484");
        assertThat(eval("round-half-to-even(xs:integer('830993497117024304') div xs:integer('-999999999999999999'), 18)"))
                .containsExactly("-0.830993497117024305");
    }

    @Test
    void aFloatIsRoundedAtItsExactValue() {
        assertThat(eval("round-half-to-even(xs:float('0.05'), 1) eq xs:float(0.1)")).containsExactly("true");
        assertThat(eval("round-half-to-even(xs:float('-0.05'), 1) eq xs:float(-0.1)")).containsExactly("true");
    }

    @Test
    void aRandomNumberGeneratorIsAFunctionOfItsSeed() {
        assertThat(eval("let $g := random-number-generator(42) return $g?number = random-number-generator(42)?number"))
                .containsExactly("true");
        assertThat(eval("let $g := random-number-generator(42) return $g?number = random-number-generator(43)?number"))
                .containsExactly("false");
        assertThat(eval("every $n in fold-left(1 to 100, random-number-generator(), function($a, $i) {"
                + " ($a, head(reverse($a))?next()) })?number satisfies $n ge 0 and $n lt 1")).containsExactly("true");
        assertThat(eval("let $p := random-number-generator('x')?permute(1 to 20) return"
                + " count($p) = 20 and deep-equal(sort($p), 1 to 20)")).containsExactly("true");
        assertThat(eval("random-number-generator(())?permute(()) => empty()")).containsExactly("true");
        assertThat(eval("random-number-generator()?number = random-number-generator()?number")).containsExactly("true");
        assertThat(eval("random-number-generator(1)?next instance of function() as map(xs:string, item())"))
                .containsExactly("true");
    }

    // ----- strings and URIs

    @Test
    void theDefaultLanguageIsALanguage() {
        assertThat(eval("default-language() instance of xs:language")).containsExactly("true");
    }

    @Test
    void aBaseWithAFragmentCannotResolve() {
        assertCode(error("resolve-uri('b.html', 'http://www.example.com/a.html#fragment')"), "FORG0002");
        assertThat(eval("resolve-uri('b.html', 'http://www.example.com/a.html')")).containsExactly("http://www.example.com/b.html");
    }

    // ----- sequences

    @Test
    void distinctValuesComparesNumbersOfEveryType() {
        assertThat(eval("distinct-values((xs:decimal('1.2'), xs:float('1.2')))")).containsExactly("1.2");
        assertThat(eval("distinct-values((xs:float('1.2'), xs:decimal('1.2')))")).containsExactly("1.2");
        assertThat(eval("count(distinct-values((1, 1.0, 1e0, xs:float(1), xs:untypedAtomic('1'))))")).containsExactly("2");
        assertThat(eval("count(distinct-values((xs:double('NaN'), xs:float('NaN'))))")).containsExactly("1");
        assertThat(eval("count(distinct-values((0e0, -0e0, 0)))")).containsExactly("1");
        assertThat(eval("count(distinct-values((0.1, 0.1e0)))")).containsExactly("1");
        assertThat(eval("count(distinct-values((1.2, 1.3, 2, xs:float('1.2'))))")).containsExactly("3");
    }

    @Test
    void distinctValuesKeepsCloseLargeIntegersApart() {
        Engine e = new Engine(Host.sandboxed(), Limits.defaults().fuel(1_000_000));
        assertThat(compile(e, "count(distinct-values(1000000000000000000 to 1000000000000060000))")
                .run(Input.absent(), Want.strings(1), Bindings.none())).containsExactly("60001");
    }

    @Test
    void indexOfFindsNoNaN() {
        assertThat(eval("empty(index-of(xs:double('NaN'), xs:float('NaN')))")).containsExactly("true");
        assertThat(eval("index-of((xs:float('NaN')), xs:float('NaN'))")).isEmpty();
        assertThat(eval("index-of((1, 2.0, 3e0, 2), 2)")).containsExactly("2", "4");
    }

    @Test
    void maxAndMinOfUrisAreUris() {
        assertThat(eval("max((xs:anyURI('http://a.com'), xs:anyURI('http://b.com'))) instance of xs:anyURI")).containsExactly("true");
        assertThat(eval("min((xs:anyURI('http://a.com'), xs:anyURI('http://b.com'))) instance of xs:anyURI")).containsExactly("true");
        assertThat(eval("max((xs:anyURI('http://a.com'), 'http://b.com')) instance of xs:string")).containsExactly("true");
        assertThat(eval("max(('http://c.com', xs:anyURI('http://b.com'))) instance of xs:string")).containsExactly("true");
    }

    // ----- nodes

    private static final String IDS = """
            <!DOCTYPE doc [
              <!ATTLIST e id ID #IMPLIED ref IDREF #IMPLIED refs IDREFS #IMPLIED>
            ]>
            <doc><e id="a" refs="b c"/><e id="b" ref="a"/><f xml:id="c"/><e id="d" refs="a  a"/><e ref="c"/><g id="x"/><e id="a"/></doc>""";

    @Test
    void idFindsTheElementsWhoseIdIsListed() {
        Input in = document(IDS);
        assertThat(eval("id('a b')/@id/string()", in)).containsExactly("a", "b");
        assertThat(eval("id('a')/@refs/string()", in)).as("the first element with an ID").containsExactly("b c");
        assertThat(eval("id(('c', 'a', 'a', 'zz', '1'))!name()", in)).containsExactly("e", "f");
        assertThat(eval("id(' d ')/@id/string()", in)).containsExactly("d");
        assertThat(eval("count(id('x'))", in)).containsExactly("0");
        assertThat(eval("element-with-id('b c')!name()", in)).containsExactly("e", "f");
        assertThat(eval("id('a', /doc/e[2])/@id/string()", in)).containsExactly("a");
        assertThat(eval("count(id(()))", in)).containsExactly("0");
    }

    @Test
    void idrefFindsTheReferencesToAnId() {
        Input in = document(IDS);
        assertThat(eval("idref('a')!(name() || '@' || ../@id)", in)).containsExactly("ref@b", "refs@d");
        assertThat(eval("idref(('c', 'b'))/name()", in)).containsExactly("refs", "ref");
        assertThat(eval("count(idref('a b'))", in)).containsExactly("0");
        assertThat(eval("count(idref(' a '))", in)).containsExactly("2");
    }

    @Test
    void idNeedsANodeOrTheFocus() {
        Input in = document(IDS);
        assertCode(error("id('a', 1)", in), "XPTY0004");
        assertCode(error("id('a')"), "XPDY0002");
    }

    @Test
    void generateIdIsAnAlphanumericNameThatTheRunFixes() {
        Input in = document("<a x='1'><b/></a>");
        List<String> first = eval("(/, /a, /a/@x, /a/b, /a/namespace::xml)!generate-id()", in);
        assertThat(first).hasSize(5).doesNotHaveDuplicates().allMatch(s -> s.matches("[A-Za-z][A-Za-z0-9]*"));
        assertThat(eval("(/, /a, /a/@x, /a/b, /a/namespace::xml)!generate-id()", document("<a x='1'><b/></a>"))).isEqualTo(first);
        assertThat(eval("generate-id(parse-xml('<a/>')) = generate-id(/)", in)).containsExactly("false");
        assertThat(eval("generate-id(())")).containsExactly("");
    }

    @Test
    void parseXmlReadsADocument() {
        assertThat(eval("parse-xml('<a x=\"1\">t<b/></a>')/a/(@x || string())")).containsExactly("1t");
        assertThat(eval("parse-xml('<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?><a/>') instance of document-node(element(a))"))
                .containsExactly("true");
        assertThat(eval("parse-xml(())")).isEmpty();
        assertCode(error("parse-xml('<a>')"), "FODC0006");
        assertCode(error("parse-xml('text')"), "FODC0006");
        assertCode(error("parse-xml('<!DOCTYPE a SYSTEM \"a.dtd\"><a>&e;</a>')"), "FODC0006");
        assertThat(eval("let $d := parse-xml('<a/>') return $d is parse-xml('<a/>')")).containsExactly("false");
        assertThat(eval("parse-xml('<a/>')/a ! (. is root()/a)")).containsExactly("true");
    }

    @Test
    void parseXmlFragmentReadsContent() {
        assertThat(eval("parse-xml-fragment('t<a/>u<b/>')/node()!name()")).containsExactly("", "a", "", "b");
        assertThat(eval("parse-xml-fragment('')/node() => count()")).containsExactly("0");
        assertThat(eval("parse-xml-fragment('<?xml version=\"1.0\" encoding=\"UTF-8\"?><a/>')/a => count()")).containsExactly("1");
        assertThat(eval("parse-xml-fragment(' ') => string()")).containsExactly(" ");
        assertCode(error("parse-xml-fragment('<a>')"), "FODC0006");
        assertCode(error("parse-xml-fragment('<!DOCTYPE a><a/>')"), "FODC0006");
        assertCode(error("parse-xml-fragment('<?xml version=\"1.0\" standalone=\"yes\"?><a/>')"), "FODC0006");
    }

    // ----- functions as values

    @Test
    void aFunctionLookedUpReadsTheFocusOfTheLookup() {
        assertThat(eval("(2, 4, 6)!function-lookup(fn:QName('http://www.w3.org/2005/xpath-functions', 'last'), 0)()"))
                .containsExactly("3", "3", "3");
        assertThat(eval("(2, 4, 6)!function-lookup(fn:QName('http://www.w3.org/2005/xpath-functions', 'position'), 0)()"))
                .containsExactly("1", "2", "3");
    }

    @Test
    void aQNameConstructorLookedUpResolvesItsPrefixStatically() {
        assertThat(eval("function-lookup(fn:QName('http://www.w3.org/2001/XMLSchema', 'QName'), 1)('fn:QName')"))
                .containsExactly("fn:QName");
        for (String x : List.of("function-lookup#2(xs:QName('xs:QName'), 1)('fn:QName')",
                "xs:QName('xs:QName') => function-lookup(1) => (function($f) { $f('fn:QName') })()",
                "function-lookup(xs:QName('fn:function-lookup'), 2)(xs:QName('xs:QName'), 1)('fn:QName')")) {
            assertThat(eval(x)).as(x).containsExactly("fn:QName");
        }
    }

    @Test
    void loadXqueryModuleIsFoqm0006() {
        assertCode(error("function-lookup(fn:QName('http://www.w3.org/2005/xpath-functions', 'load-xquery-module'), 1)(0)"), "FOQM0006");
        assertCode(error("load-xquery-module('urn:m')"), "FOQM0006");
    }

    @Test
    void theErrorConstructorIsAFunctionOfTheErrorType() {
        assertThat(eval("xs:error#1 instance of function(xs:anyAtomicType?) as xs:error?")).containsExactly("true");
        assertThat(eval("xs:error#1 instance of function(xs:anyAtomicType?) as empty-sequence()")).containsExactly("true");
    }
}
