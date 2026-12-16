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
 * The functions on JSON (F&O 3.1 §17.5): {@code fn:parse-json}, {@code fn:json-to-xml} and {@code fn:xml-to-json}, their
 * options, their errors, and what they cost a run.
 */
class JsonTest {

    private static final String ERR = "http://www.w3.org/2005/xqt-errors";
    private static final String J = "http://www.w3.org/2005/xpath-functions";

    private final Engine engine = new Engine(Host.sandboxed(), Limits.defaults());

    private static Program compile(Engine engine, String text) {
        return engine.compile(Source.xpath(text, Map.of("j", J), Files.none(), Options.defaults()));
    }

    private List<String> eval(String text) { return eval(text, Input.absent()); }

    private List<String> eval(String text, Input input) {
        return compile(engine, text).run(input, Want.strings(50), Bindings.none());
    }

    private String one(String text) { return one(text, Input.absent()); }

    private String one(String text, Input input) {
        List<String> r = eval(text, input);
        assertThat(r).as(text).hasSize(1);
        return r.getFirst();
    }

    private RunError error(String text) { return error(text, Input.absent()); }

    private RunError error(String text, Input input) {
        RunError e = catchThrowableOfType(RunError.class, () -> eval(text, input));
        assertThat(e).as(text).isNotNull();
        return e;
    }

    private void assertCode(String text, String code) { assertCode(text, Input.absent(), code); }

    private void assertCode(String text, Input input, String code) {
        assertThat(error(text, input).code()).as(text)
                .isEqualTo(new QName(code.startsWith("LIMIT") ? XmlError.ENGINE_CODES : ERR, code));
    }

    private static Input document(String xml) {
        byte[] b = xml.getBytes(StandardCharsets.UTF_8);
        return Input.of(() -> new ByteArrayInputStream(b), b.length, b.length);
    }

    /** The adaptive serialization of an expression's value. */
    private String adaptive(String text) {
        return one("serialize(" + text + ", map{'method':'adaptive'})");
    }

    // ----- parse-json

    @Test
    void parseJsonGivesMapsArraysStringsDoublesBooleansAndEmpty() {
        assertThat(one("parse-json('{\"x\":1, \"y\":[3,4,5]}') instance of map(xs:string, item()?)")).isEqualTo("true");
        assertThat(adaptive("parse-json('{\"x\":1, \"y\":[3,4,5]}')?y")).isEqualTo("[3.0e0,4.0e0,5.0e0]");
        assertThat(adaptive("parse-json('[\"a\", true, false, null, {}, []]')")).isEqualTo("[\"a\",true(),false(),(),map{},[]]");
        assertThat(eval("parse-json('null')")).isEmpty();
        assertThat(eval("parse-json(())")).isEmpty();
        assertThat(one("parse-json(' \"abcd\"\t')")).isEqualTo("abcd");
        assertThat(one("parse-json('12') instance of xs:double")).isEqualTo("true");
    }

    @Test
    void numbersAreCastToDoubles() {
        assertThat(adaptive("parse-json('[0, -0, 1.5, 1E2, -12.5e-1, 0.1, 12345678901234567890, 1e400, -1e400, 4.9e-325]')"))
                .isEqualTo("[0.0e0,-0.0e0,1.5e0,1.0e2,-1.25e0,1.0e-1,1.2345678901234567e19,INF,-INF,0.0e0]");
        assertThat(one("parse-json('123456789012345') eq 123456789012345")).isEqualTo("true");
        assertThat(one("parse-json('0.30000000000000004') eq 0.30000000000000004e0")).isEqualTo("true");
        assertThat(one("parse-json('9007199254740993') eq 9007199254740992e0")).isEqualTo("true");
    }

    @Test
    void escapesAreExpanded() {
        assertThat(one("string-to-codepoints(parse-json('\"\\\\\\/\\\"\\b\\f\\n\\r\\t\\u0041\\u00e9\\uD834\\uDD1E\"'))"
                + " => string-join(' ')")).isEqualTo("92 47 34 65533 65533 10 13 9 65 233 119070");
        assertThat(one("parse-json('{\"x\":\"\\\\\", \"y\":\"\\u0025\"}')?y")).isEqualTo("%");
    }

    @Test
    void aByteOrderMarkBeforeTheTextIsIgnored() {
        assertThat(one("parse-json(codepoints-to-string(65279) || '[1]')?1")).isEqualTo("1");
        assertThat(one("string-length(parse-json('\"\\uFEFFa\"'))")).isEqualTo("2");
    }

    @Test
    void aCharacterNotOfXmlBecomesTheReplacementCharacterOrWhatTheFallbackGives() {
        assertThat(one("string-to-codepoints(parse-json('\"\\u0000\\uDEAD\\uFFFF\\u007F\\u009F\"')) => string-join(' ')"))
                .isEqualTo("65533 65533 65533 127 159");
        assertThat(one("parse-json('{\"x\":\"\\\\\", \"y\":\"\\u0000\"}', map{'fallback':function($s){'['||$s||']'}})?y"))
                .isEqualTo("[\\u0000]");
        assertThat(one("parse-json('\"a\\uDEADb\\ud834\"', map{'fallback':upper-case#1})")).isEqualTo("a\\UDEADb\\UD834");
        assertThat(one("parse-json('\"\\b\"', map{'fallback':function($s){$s}})")).isEqualTo("\\u0008");
        // a surrogate pair is one character, and the fallback is not called for it
        assertThat(one("parse-json('\"\\uD834\\uDD1E\"', map{'fallback':function($s){'?'}}) => string-to-codepoints()"))
                .isEqualTo("119070");
        assertCode("parse-json('\"\\u0000\"', map{'fallback':function($s){error()}})", "FOER0000");
    }

    @Test
    void escapeKeepsSpecialCharactersEscaped() {
        assertThat(one("parse-json('{\"x\":\"\\\\\", \"y\":\"\\u0025\"}', map{'escape':true()})?x")).isEqualTo("\\\\");
        assertThat(one("parse-json('\"a/b\\\\c\\t\\u0001\\u007f\\uDEAD\\u0041\\/' || codepoints-to-string(127) || '\"', map{'escape':true()})"))
                .isEqualTo("a/b\\\\c\\t\\u0001\\u007F\\uDEADA/\\u007F");
        assertThat(one("parse-json('\"\\b\\f\\n\\r\"', map{'escape':true()})")).isEqualTo("\\b\\f\\n\\r");
        // keys are escaped and compared as escaped
        assertThat(one("map:keys(parse-json('{\"\\n\":1, \"\\u000A\":2}', map{'escape':true()}))")).isEqualTo("\\n");
        assertCode("parse-json('{\"\\n\":1, \"\\u000A\":2}', map{'escape':true(), 'duplicates':'reject'})", "FOJS0003");
    }

    @Test
    void duplicatesAreKeptFirstLastOrRejected() {
        assertThat(one("parse-json('{\"a\":1,\"b\":2,\"a\":3}')?a")).isEqualTo("1");
        assertThat(one("parse-json('{\"a\":1,\"b\":2,\"a\":3}', map{'duplicates':'use-first'})?a")).isEqualTo("1");
        assertThat(one("parse-json('{\"a\":1,\"b\":2,\"a\":3}', map{'duplicates':'use-last'})?a")).isEqualTo("3");
        assertThat(one("map:size(parse-json('{\"a\":1,\"b\":2,\"a\":3}', map{'duplicates':'use-last'}))")).isEqualTo("2");
        // the value of a key kept out is skipped whole, however deep it goes
        assertThat(adaptive("parse-json('{\"a\":1,\"a\":[2,{\"b\":3}],\"c\":4}')")).isEqualTo("map{\"a\":1.0e0,\"c\":4.0e0}");
        assertCode("parse-json('{\"a\":1,\"b\":2,\"a\":3}', map{'duplicates':'reject'})", "FOJS0003");
        assertCode("parse-json('{\"\\n\":1, \"\\u000A\":2}', map{'duplicates':'reject'})", "FOJS0003");
        // more keys than a small object holds are compared through a table
        String many = "'{' || string-join((1 to 40) ! ('\"k' || . || '\":' || .), ',') || ',\"k7\":0}'";
        assertThat(one("parse-json(" + many + ")?k7")).isEqualTo("7");
        assertThat(one("parse-json(" + many + ", map{'duplicates':'use-last'})?k7")).isEqualTo("0");
        assertCode("parse-json(" + many + ", map{'duplicates':'reject'})", "FOJS0003");
    }

    @Test
    void optionsFollowTheOptionParameterConventions() {
        assertThat(eval("parse-json('[1]', map{'unknown':3, 'liberal':false()})?*")).containsExactly("1");
        assertCode("parse-json('[1]', map{'liberal':'yes'})", "XPTY0004");
        assertCode("parse-json('[1]', map{'liberal':()})", "XPTY0004");
        assertCode("parse-json('[1]', map{'escape':(true(), false())})", "XPTY0004");
        assertCode("parse-json('[1]', map{'duplicates':'retain'})", "FOJS0005");
        assertCode("parse-json('[1]', map{'duplicates':1})", "XPTY0004");
        assertCode("parse-json('[1]', map{'fallback':'x'})", "XPTY0004");
        assertCode("parse-json('[1]', map{'fallback':concat#2})", "XPTY0004");
        assertCode("parse-json('[1]', map{'escape':true(), 'fallback':function($s){$s}})", "FOJS0005");
        // an untyped value is cast, as the function conversion rules say
        assertThat(eval("parse-json('[1]', map{'liberal':xs:untypedAtomic('true')})?*")).containsExactly("1");
        // the fallback's result is checked against its declared type
        assertCode("parse-json('\"\\u0000\"', map{'fallback':function($s){1}})", "XPTY0004");
    }

    @Test
    void textOffTheGrammarIsFojs0001() {
        for (String bad : List.of("", " ", "[1,]", "[1 2]", "{\"a\" 1}", "{\"a\":1,}", "{a:1}", "{1:1}", "[01]", "[-00]",
                "[+1]", "[.1]", "[1.]", "[1.e2]", "[1e]", "[-]", "[1E+]", "['a']", "[\"a]", "[\"\\x\"]", "[\"\\u12\"]",
                "[\"\\U0041\"]", "[True]", "[nul]", "[1] 2", "{}}", "[", "{\"a\":", "[\"a\t\"]", "[\"a\n\"]",
                "[NaN]", "[Infinity]", "\u000C[1]", "[1]\u00A0", "[1,,2]", "{,}")) {
            assertCode("parse-json('" + bad.replace("'", "''") + "')", "FOJS0001");
        }
    }

    @Test
    void liberalAcceptsWhatSaxonAccepts() {
        assertThat(adaptive("parse-json('[1,2,3,]', map{'liberal':true()})")).isEqualTo("[1.0e0,2.0e0,3.0e0]");
        assertThat(adaptive("parse-json('{\"a\":1,}', map{'liberal':true()})")).isEqualTo("map{\"a\":1.0e0}");
        assertThat(adaptive("parse-json('[{x:23, x-y:true}]', map{'liberal':true()})?1?(\"x\", \"x-y\")"))
                .isEqualTo("2.3e1\ntrue()");
        assertThat(adaptive("parse-json('[01, +23, .3, -.5, 1., 00.00]', map{'liberal':true()})"))
                .isEqualTo("[1.0e0,2.3e1,3.0e-1,-5.0e-1,1.0e0,0.0e0]");
        assertThat(one("parse-json('\"\\1\\x20\\q\"', map{'liberal':true()})")).isEqualTo("1x20q");
        for (String bad : List.of("[FALSE]", "['wrong']", "[NaN]", "[(5)]", "{\"a\":=13}", "{\"a\":13,,\"b\":15}",
                "{\"a\":{\"b\":12}}}", "[\"\\\"]", "[\"\\u2\"]", "[\"a\tb\"]", "", "[1,,2]", "[,]", "[,1]", "{,}",
                "{$y:1}", "{1a:1}", "{:1}", "{a:b:1}")) {
            assertCode("parse-json('" + bad.replace("'", "''") + "', map{'liberal':true()})", "FOJS0001");
        }
    }

    @Test
    void deepNestingNeedsNoStack() {
        String depth = "100000";
        assertThat(one("let $a := parse-json(string-join((1 to " + depth + ") ! '[') || '1' || string-join((1 to " + depth
                + ") ! ']')) return $a instance of array(array(*))")).isEqualTo("true");
        assertThat(one("count(json-to-xml(string-join((1 to " + depth + ") ! '{\"a\":') || '1' || string-join((1 to " + depth
                + ") ! '}'))//j:number/ancestor::*)")).isEqualTo(depth);
    }

    /** About 1 MB of JSON text, a thousand strings of a thousand characters, made with little fuel and few bytes built. */
    private static final String MEGABYTE = "let $k := string-join((1 to 1000) ! 'a'),"
            + " $t := '[' || string-join((1 to 1000) ! ('\"' || $k || '\"'), ',') || ']' return ";

    /** The limit's code when {@code text} runs under {@code limits}, or null when it ends. */
    private static String limit(Limits limits, String text) {
        RunError e = catchThrowableOfType(RunError.class,
                () -> compile(new Engine(Host.sandboxed(), limits), text).run(Input.absent(), Want.strings(1), Bindings.none()));
        return e == null ? null : e.code().getLocalPart();
    }

    @Test
    void aParseIsChargedAsItReadsAndBuilds() {
        // the text is charged a unit of fuel for each four characters read
        Limits fuel = Limits.defaults().fuel(250_000);
        assertThat(limit(fuel, MEGABYTE + "string-length($t)")).isNull();
        assertThat(limit(fuel, MEGABYTE + "array:size(parse-json($t))")).isEqualTo("LIMIT-FUEL");
        // each string is charged as it is made
        Limits built = Limits.defaults().builtBytes(7 << 20);
        assertThat(limit(built, MEGABYTE + "string-length($t)")).isNull();
        assertThat(limit(built, MEGABYTE + "array:size(parse-json($t))")).isEqualTo("LIMIT-BUILT");
        // what the fallback gives can be far longer than the text read, and is charged as it comes
        assertThat(limit(Limits.defaults(), "let $big := string-join((1 to 1000000) ! 'x') return string-length(parse-json('\"'"
                + " || string-join((1 to 100000) ! '\\u0000') || '\"', map{'fallback':function($s){$big}}))")).isEqualTo("LIMIT-BUILT");
    }

    @Test
    void xmlToJsonIsChargedAsItReadsAndBuilds() {
        Limits fuel = Limits.defaults().fuel(480_000);
        assertThat(limit(fuel, MEGABYTE + "count(json-to-xml($t)//*)")).isNull();
        assertThat(limit(fuel, MEGABYTE + "string-length(xml-to-json(json-to-xml($t)))")).isEqualTo("LIMIT-FUEL");
        Limits built = Limits.defaults().builtBytes(13_300_000);
        assertThat(limit(built, MEGABYTE + "count(json-to-xml($t)//*)")).isNull();
        assertThat(limit(built, MEGABYTE + "string-length(xml-to-json(json-to-xml($t)))")).isEqualTo("LIMIT-BUILT");
        // indentation grows with the square of the depth, and is charged as the text grows
        assertThat(limit(Limits.defaults(), "string-length(xml-to-json(json-to-xml(string-join((1 to 100000) ! '[')"
                + " || string-join((1 to 100000) ! ']')), map{'indent':true()}))")).isEqualTo("LIMIT-BUILT");
    }

    // ----- json-to-xml

    @Test
    void jsonToXmlBuildsTheXmlRepresentation() {
        assertThat(one("serialize(json-to-xml('{\"a\":[1, \"x\", true, null, {}], \"b\":-0.23e+02}'))")).isEqualTo(
                "<map xmlns=\"" + J + "\"><array key=\"a\"><number>1</number><string>x</string><boolean>true</boolean>"
                        + "<null/><map/></array><number key=\"b\">-0.23e+02</number></map>");
        assertThat(one("json-to-xml('[\"a\"]') instance of document-node(element(j:array))")).isEqualTo("true");
        assertThat(one("json-to-xml('[\"a\"]')/*/* instance of element(j:string, xs:untyped)")).isEqualTo("true");
        assertThat(one("serialize(json-to-xml(' 23 '))")).isEqualTo("<number xmlns=\"" + J + "\">23</number>");
        assertThat(one("serialize(json-to-xml('{\"\":\"\", \"0\":\"0\"}'))"))
                .isEqualTo("<map xmlns=\"" + J + "\"><string key=\"\"/><string key=\"0\">0</string></map>");
        assertThat(eval("json-to-xml(())")).isEmpty();
        assertThat(one("count(json-to-xml('[\"a\", \"\"]')//text())")).isEqualTo("1");
        assertThat(one("json-to-xml(codepoints-to-string(65279) || '[1]')/j:array/j:number")).isEqualTo("1");
    }

    @Test
    void jsonToXmlKeepsDuplicatesUnlessTold() {
        assertThat(one("serialize(json-to-xml('{\"a\":3, \"b\":4, \"a\":5}'))")).isEqualTo("<map xmlns=\"" + J
                + "\"><number key=\"a\">3</number><number key=\"b\">4</number><number key=\"a\">5</number></map>");
        assertThat(one("serialize(json-to-xml('{\"a\":3, \"b\":4, \"a\":5, \"c\":5}', map{'duplicates':'use-first'}))"))
                .isEqualTo("<map xmlns=\"" + J + "\"><number key=\"a\">3</number><number key=\"b\">4</number>"
                        + "<number key=\"c\">5</number></map>");
        assertThat(one("count(json-to-xml('{\"a\":3, \"a\":5}', map{'duplicates':'retain'})//j:number)")).isEqualTo("2");
        assertCode("json-to-xml('{\"a\":3, \"a\":5}', map{'duplicates':'reject'})", "FOJS0003");
        assertCode("json-to-xml('{\"a\":3}', map{'duplicates':'use-last'})", "FOJS0005");
        assertCode("json-to-xml('{\"\\n\":1, \"\\u000A\":2}', map{'escape':true(), 'duplicates':'reject'})", "FOJS0003");
    }

    @Test
    void jsonToXmlMarksEscapedStringsAndKeys() {
        assertThat(one("serialize(json-to-xml('{\"a\":\"\\u000C\", \"\\u0007\":\"bell\", \"c\\\\\":\"\\/\"}', map{'escape':true()}))"))
                .isEqualTo("<map xmlns=\"" + J + "\"><string key=\"a\" escaped=\"true\">\\f</string>"
                        + "<string escaped-key=\"true\" key=\"\\u0007\">bell</string>"
                        + "<string escaped-key=\"true\" key=\"c\\\\\">/</string></map>");
        assertThat(one("serialize(json-to-xml('{\"a\":\"\\u000C\", \"\\u0007\":\"bell\"}'))"))
                .isEqualTo("<map xmlns=\"" + J + "\"><string key=\"a\">\uFFFD</string><string key=\"\uFFFD\">bell</string></map>");
        assertThat(one("serialize(json-to-xml('{\"a\":\"\\uDA00\", \"\\uDD00\":\"bell\"}', map{'fallback':"
                + "function($s){'??' || translate($s, 'abcdef', 'ABCDEF') || '??'}}))"))
                .isEqualTo("<map xmlns=\"" + J + "\"><string key=\"a\">??\\uDA00??</string><string key=\"??\\uDD00??\">bell</string></map>");
        assertThat(one("serialize(json-to-xml('\"\\\\\\/\\\"\\r\\t\\u0020\"', map{'escape':true()}))"))
                .isEqualTo("<string xmlns=\"" + J + "\" escaped=\"true\">\\\\/\"\\r\\t </string>");
        assertCode("json-to-xml('[1]', map{'escape':true(), 'fallback':function($s){$s}})", "FOJS0005");
    }

    @Test
    void jsonToXmlOptionsAreChecked() {
        assertCode("json-to-xml('[]', map{'liberal':()})", "XPTY0004");
        assertCode("json-to-xml('[]', map{'validate':'yes'})", "XPTY0004");
        assertCode("json-to-xml('[]', map{'escape':(true(),true())})", "XPTY0004");
        assertCode("json-to-xml('\"\\uFFFF\"', map{'fallback':concat#2})", "XPTY0004");
        // a processor that is not schema-aware cannot give the typed result validation asks for, whatever else it is asked
        assertCode("json-to-xml('{\"a\":3}', map{'validate':true()})", "FOJS0004");
        assertCode("json-to-xml('{\"a\":3}', map{'validate':true(), 'duplicates':'retain'})", "FOJS0004");
        assertThat(one("serialize(json-to-xml('[]', map{'validate':false()}))")).isEqualTo("<array xmlns=\"" + J + "\"/>");
        assertCode("json-to-xml('{\"a\":3, \"b\":4, \"a\":5}')?x", "XPTY0004");
        assertCode("json-to-xml('[+1]')", "FOJS0001");
    }

    @Test
    void jsonToXmlTextIsAsNodesExpectIt() {
        // whitespace-only text and text beyond ASCII read back as they were written
        assertThat(one("json-to-xml('[\"  \", \"é\"]')/j:array/j:string[1] = '  '")).isEqualTo("true");
        assertThat(one("json-to-xml('[\"  \", \"é\"]')/j:array/j:string[2]")).isEqualTo("é");
        assertThat(one("json-to-xml('{\"a b\":1}')//@key")).isEqualTo("a b");
        assertThat(one("json-to-xml('[1]') is json-to-xml('[1]')")).isEqualTo("false");
        assertThat(one("namespace-uri(json-to-xml('[1]')/*)")).isEqualTo(J);
        assertThat(one("count(json-to-xml('[[1]]')//namespace::*)")).isEqualTo("6");
    }

    // ----- xml-to-json

    @Test
    void xmlToJsonWritesTheXmlRepresentation() {
        assertThat(one("xml-to-json(json-to-xml('{\"A\":[1,2], \"B\":[true,false], \"C\":[\"Paris\",\"London\"],"
                + " \"D\":[1, true, \"on\"], \"E\":[null, null], \"F\":{}}'))"))
                .isEqualTo("{\"A\":[1,2],\"B\":[true,false],\"C\":[\"Paris\",\"London\"],\"D\":[1,true,\"on\"],"
                        + "\"E\":[null,null],\"F\":{}}");
        assertThat(one("xml-to-json(json-to-xml('\"\\\\\\/\\\"\\r\\t\\n\\u0020\"'))")).isEqualTo("\"\\\\\\/\\\"\\r\\t\\n \"");
        assertThat(one("let $x := json-to-xml('[{ \"givenNames\": [\"Michael\", \"Howard\"], \"surname\": \"Kay\"}]')"
                + " return xml-to-json($x//*[@key='givenNames'])")).isEqualTo("[\"Michael\",\"Howard\"]");
        assertThat(eval("xml-to-json(())")).isEmpty();
    }

    @Test
    void xmlToJsonCastsNumbersAndBooleans() {
        Input in = document("<a xmlns:j='" + J + "'><j:number> 007 &#xd;</j:number><j:number> -0e0 </j:number>"
                + "<j:number>1E6</j:number><j:number> -1E-6</j:number><j:number>.001</j:number><j:number>23.</j:number>"
                + "<j:number>12345678901234567890</j:number><j:boolean> 0 <!--c--></j:boolean><j:boolean>1<?p?></j:boolean>"
                + "<j:boolean>&#9;true </j:boolean><j:null><!--c--></j:null></a>");
        assertThat(eval("/a/* ! xml-to-json(.)", in))
                .containsExactly("7", "-0", "1.0E6", "-0.000001", "0.001", "23", "1.2345678901234567E19", "false", "true", "true",
                        "null");
    }

    @Test
    void xmlToJsonEscapesStrings() {
        Input in = document("<a xmlns:j='" + J + "'>"
                + "<j:string>a/b\\&quot;&#9;&#xA;&#xD;&#x7F;&#x80;&#x9F;&#xA0;&#x1F600;</j:string>"
                + "<j:string escaped='true'>\\uD834\\uDD1E\\/\\\\\\\"/\"&#9;&#x7F;</j:string>"
                + "<j:string escaped=' 1 '>\\u004a</j:string>"
                + "<j:string escaped='0'>\\\"</j:string>"
                + "<j:map><j:string key='\\\"' escaped-key='true'>1</j:string><j:string key='\\\"'>0</j:string>"
                + "<j:string key='-&#xA;-'>2</j:string></j:map>"
                + "<j:string key='kk' escaped-key='maybe' xml:space='preserve' xmlns:o='urn:o' o:x='1'> </j:string>"
                + "</a>");
        assertThat(eval("/a/* ! xml-to-json(.)", in)).containsExactly(
                "\"a\\/b\\\\\\\"\\t\\n\\r\\u007F\\u0080\\u009F\u00A0\uD83D\uDE00\"",
                "\"\\uD834\\uDD1E\\/\\\\\\\"\\/\\\"\\t\\u007F\"",
                "\"\\u004a\"",
                "\"\\\\\\\"\"",
                "{\"\\\"\":\"1\",\"\\\\\\\"\":\"0\",\"-\\n-\":\"2\"}",
                "\" \"");
    }

    @Test
    void xmlToJsonRejectsWhatTheSchemaRejects() {
        String[] bad = {
            "<j:date>2016-04-23</j:date>", "<j:number>NaN</j:number>", "<j:number>INF</j:number>", "<j:number>1e400</j:number>",
            "<j:number>-INF</j:number>", "<j:number></j:number>", "<j:null>nothing</j:null>", "<j:number zero='yes'>0</j:number>",
            "<j:string>H<sub>2</sub>O</j:string>", "<j:map><j:string key='k'>z</j:string><j:string key='k'>x</j:string></j:map>",
            "<j:array><j:null/>abcd</j:array>", "<j:string escaped='no'>xx</j:string>", "<j:map><j:string>x</j:string></j:map>",
            "<j:map><j:string escaped-key='maybe' key='kk'>x</j:string></j:map>", "<j:boolean>maybe</j:boolean>",
            "<j:boolean/>", "<j:array><j:number key='x'>1</j:number></j:array>", "<j:array j:x='1'/>",
            "<j:map><j:string key='1'>1</j:string><j:string key='\\u0031' escaped-key='true'>1</j:string></j:map>",
            "<j:map><j:string key='\\n' escaped-key='true'>1</j:string><j:string key='\\u000a' escaped-key='true'>2</j:string></j:map>",
            "<j:array><j:number escaped='true'>1</j:number></j:array>", "<j:map><j:null key='x' escaped='true'/></j:map>", "<x/>",
            "<j:boolean><j:null/></j:boolean>", "<j:map><j:map key='a'><j:null escaped-key='true'/></j:map></j:map>",
        };
        for (String b : bad) {
            assertCode("xml-to-json(/a/*)", document("<a xmlns:j='" + J + "'>" + b + "</a>"), "FOJS0006");
        }
        for (String b : new String[] {"<j:string escaped='true'>\\Q</j:string>", "<j:string escaped='true'>\\uDEFG</j:string>",
            "<j:string escaped='true'>ab\\</j:string>", "<j:string escaped='true'>\\U0041</j:string>",
            "<j:map><j:string key='x\\u0' escaped-key='true'>a</j:string></j:map>"}) {
            assertCode("xml-to-json(/a/*)", document("<a xmlns:j='" + J + "'>" + b + "</a>"), "FOJS0007");
        }
        // the element given may carry key, escaped-key and escaped, which count only where they mean something
        assertThat(eval("/a/* ! xml-to-json(.)", document("<a xmlns:j='" + J + "'><j:number escaped='true'>1</j:number>"
                + "<j:null key='x' escaped='true'/><j:map escaped='0'><j:string key='\\t'>tab</j:string></j:map>"
                + "<j:boolean escaped='maybe' escaped-key='maybe'>1</j:boolean><j:string escaped='1'>\\t</j:string></a>")))
                .containsExactly("1", "null", "{\"\\\\t\":\"tab\"}", "true", "\"\\t\"");
        assertCode("xml-to-json(/a/*)", document("<a xmlns:j='" + J + "'><j:string escaped='maybe'>1</j:string></a>"), "FOJS0006");
        // a document node holds exactly one element and no text
        assertThat(one("xml-to-json(parse-xml-fragment('<!--c--><array xmlns=\"" + J + "\"/><?p?>'))")).isEqualTo("[]");
        assertCode("xml-to-json(parse-xml-fragment('x<array xmlns=\"" + J + "\"/>'))", "FOJS0006");
        assertCode("xml-to-json(parse-xml-fragment('<array xmlns=\"" + J + "\"/><array xmlns=\"" + J + "\"/>'))", "FOJS0006");
        assertCode("xml-to-json(parse-xml-fragment(''))", "FOJS0006");
        assertCode("xml-to-json(/a/@x)", document("<a x='1'/>"), "FOJS0006");
        assertCode("xml-to-json(/a/text())", document("<a>x</a>"), "FOJS0006");
        assertCode("xml-to-json(/a/*)", document("<a><b/><c/></a>"), "XPTY0004");
    }

    @Test
    void xmlToJsonIndents() {
        assertThat(one("xml-to-json(json-to-xml('{\"a\":1,\"b\":[null,true,{},[]],\"c\":{\"d\":\"x\"}}'), map{'indent':true()})"))
                .isEqualTo("{\n  \"a\": 1,\n  \"b\": [\n    null,\n    true,\n    {},\n    []\n  ],\n  \"c\": {\n    \"d\": \"x\"\n  }\n}");
        assertThat(one("xml-to-json(json-to-xml('[1]'), map{'indent':false()})")).isEqualTo("[1]");
        assertCode("xml-to-json(json-to-xml('[1]'), map{'indent':'yes'})", "XPTY0004");
        assertCode("xml-to-json(json-to-xml('[1]'), map{'indent':()})", "XPTY0004");
    }

    @Test
    void parseJsonAndXmlToJsonRoundTrip() {
        String json = "{\"id\":\"4711\",\"lines\":[{\"sku\":\"SKU-1\",\"qty\":2,\"price\":1.5,\"ok\":true,\"note\":null}]}";
        assertThat(one("xml-to-json(json-to-xml('" + json + "'))")).isEqualTo(json);
        assertThat(one("serialize(parse-json('" + json + "')?lines?1?price, map{'method':'json'})")).isEqualTo("1.5");
    }
}
