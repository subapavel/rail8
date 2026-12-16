package dev.rail8.xslt.oracle;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Cases for the functions on JSON, {@code fn:parse-json}, {@code fn:json-to-xml} and {@code fn:xml-to-json}: their options
 * on JSON and XML that reach every rule, values and errors alike. Each id starts with {@code json }.
 */
final class JsonCases {

    private JsonCases() { }

    private static final String J = "http://www.w3.org/2005/xpath-functions";
    private static final Map<String, String> NS = Map.of("j", J);
    private static final byte[] NONE = "<a/>".getBytes(StandardCharsets.UTF_8);

    /** JSON texts, each read by every function with several sets of options. */
    private static final List<String> TEXTS = List.of(
            "{\"x\":1, \"y\":[3,4,5], \"z\":null, \"t\":true, \"f\":false, \"s\":\"a\\u00e9\"}",
            "[0, -0, 1.5, 1E2, -12.5e-1, 0.1, 12345678901234567890, 1e400, -1e400, 4.9e-325, 0.30000000000000004, -0.23e+02]",
            "\"\\\\\\/\\\"\\b\\f\\n\\r\\t\\u0041\\u00e9\\uD834\\uDD1E\\u0000\\uDEAD\\uFFFF\\u007F\\u009F\"",
            "{\"a\":1,\"b\":2,\"a\":3}",
            "{\"\\n\":1, \"\\u000A\":2}",
            "{\"\":\"\", \"0\":\"0\", \"a b\":[{}, [], [[]], {\"c\":{}}]}",
            " 23 ",
            "\"a/b\\\\c\\t\\u0001\\u007f\\uDEAD\\u0041\\/\"",
            "[\"  \", \"\u00e9\", \"\u007f\u0080\u009f\"]",
            "[1,2,3,]",
            "{\"a\":1,}",
            "[{x:23, x-y:true}]",
            "[01, +23, .3, -.5, 1., 00.00, 1.e2]",
            "\"\\1\\x20\\q\"",
            "", " ", "[1 2]", "{\"a\" 1}", "{1:1}", "[-00]", "[1e]", "[-]", "[1E+]", "['a']", "[\"a]", "[\"\\u12\"]",
            "[\"\\U0041\"]", "[True]", "[nul]", "[1] 2", "{}}", "[", "{\"a\":", "[\"a\tb\"]", "[NaN]", "[Infinity]",
            "\u000C[1]", "[1]\u00A0", "[1,,2]", "{,}", "[,]", "{$y:1}", "{1a:1}", "[FALSE]", "[(5)]", "{\"a\":=13}");

    /** Option maps, written as XPath. */
    private static final List<String> OPTIONS = List.of(
            "map{}",
            "map{'liberal':true()}",
            "map{'escape':true()}",
            "map{'duplicates':'reject'}",
            "map{'duplicates':'use-first'}",
            "map{'duplicates':'use-last'}",
            "map{'duplicates':'retain'}",
            "map{'escape':true(), 'duplicates':'reject'}",
            "map{'fallback':function($s){'[' || $s || ']'}}",
            "map{'fallback':upper-case#1}",
            "map{'escape':true(), 'fallback':function($s){$s}}",
            "map{'liberal':'yes'}",
            "map{'escape':()}",
            "map{'duplicates':1}",
            "map{'fallback':concat#2}",
            "map{'liberal':xs:untypedAtomic('true'), 'unknown':3}",
            "map{'validate':false()}");

    /** Elements in the XML representation of JSON, valid and not, each given to xml-to-json. */
    private static final List<String> ELEMENTS = List.of(
            "<j:map><j:number key='a'>1</j:number><j:array key='b'><j:null/><j:boolean>true</j:boolean><j:map/><j:array/></j:array>"
                    + "<j:map key='c'><j:string key='d'>x</j:string></j:map></j:map>",
            "<j:number> 007 &#xd;</j:number>", "<j:number> -0e0 </j:number>", "<j:number>1E6</j:number>",
            "<j:number> -1E-6</j:number>", "<j:number>.001</j:number>", "<j:number>23.</j:number>", "<j:number>10.5</j:number>",
            "<j:number>0.0000001</j:number>", "<j:number>999999.5</j:number>", "<j:number>1000000</j:number>",
            "<j:number>12345678901234567890</j:number>", "<j:number>0.1000</j:number>", "<j:number>-0</j:number>",
            "<j:boolean> 0 <!--c--></j:boolean>", "<j:boolean>1<?p?></j:boolean>", "<j:boolean>&#9;true </j:boolean>",
            "<j:null><!--c--></j:null>",
            "<j:string>a/b\\&quot;&#9;&#xA;&#xD;&#x7F;&#x80;&#x9F;&#xA0;&#x1F600;&#x8;&#xC;&#x1;</j:string>",
            "<j:string escaped='true'>\\uD834\\uDD1E\\/\\\\\\\"/\"&#9;&#x7F;</j:string>",
            "<j:string escaped=' 1 '>\\u004a</j:string>", "<j:string escaped='0'>\\\"</j:string>",
            "<j:map><j:string key='\\\"' escaped-key='true'>1</j:string><j:string key='\\\"'>0</j:string>"
                    + "<j:string key='-&#xA;-'>2</j:string></j:map>",
            "<j:string key='kk' escaped-key='maybe' xml:space='preserve' xmlns:o='urn:o' o:x='1'> </j:string>",
            "<j:string>x<!--c-->y</j:string>", "<j:array>  <!--c--> <j:number>1</j:number>\n</j:array>",
            "<j:date>2016-04-23</j:date>", "<j:number>NaN</j:number>", "<j:number>INF</j:number>", "<j:number>1e400</j:number>",
            "<j:number></j:number>", "<j:null>nothing</j:null>", "<j:number zero='yes'>0</j:number>",
            "<j:string>H<sub>2</sub>O</j:string>", "<j:map><j:string key='k'>z</j:string><j:string key='k'>x</j:string></j:map>",
            "<j:array><j:null/>abcd</j:array>", "<j:string escaped='no'>xx</j:string>", "<j:map><j:string>x</j:string></j:map>",
            "<j:map><j:string escaped-key='maybe' key='kk'>x</j:string></j:map>", "<j:boolean>maybe</j:boolean>",
            "<j:boolean/>", "<j:array><j:number key='x'>1</j:number></j:array>", "<j:array j:x='1'/>",
            "<j:map><j:string key='1'>1</j:string><j:string key='\\u0031' escaped-key='true'>1</j:string></j:map>",
            "<j:map><j:string key='\\n' escaped-key='true'>1</j:string><j:string key='\\u000a' escaped-key='true'>2</j:string></j:map>",
            "<j:number escaped='true'>1</j:number>", "<j:null key='x' escaped='true'/>", "<x/>",
            "<j:boolean><j:null/></j:boolean>", "<j:string escaped='true'>\\Q</j:string>",
            "<j:string escaped='true'>\\uDEFG</j:string>", "<j:string escaped='true'>ab\\</j:string>",
            "<j:string escaped='true'>\\U0041</j:string>", "<j:map><j:string key='x\\u0' escaped-key='true'>a</j:string></j:map>",
            "<j:array><j:number escaped='true'>1</j:number></j:array>", "<j:map><j:null key='x' escaped='true'/></j:map>",
            "<j:map escaped='0'><j:string key='\\t'>tab</j:string></j:map>", "<j:boolean escaped='maybe'>1</j:boolean>",
            "<j:string escaped='maybe'>1</j:string>");

    static List<Case> cases() {
        List<Case> cases = new ArrayList<>();
        for (int t = 0; t < TEXTS.size(); t++) {
            String text = "'" + TEXTS.get(t).replace("'", "''") + "'";
            for (int o = 0; o < OPTIONS.size(); o++) {
                String options = OPTIONS.get(o);
                String id = "text " + t + " options " + o;
                if (!options.contains("validate")) {
                    cases.add(Case.xpath("json parse-json " + id, "parse-json(" + text + ", " + options + ")", NS, NONE));
                }
                cases.add(Case.xpath("json json-to-xml " + id, "serialize(json-to-xml(" + text + ", " + options + "))", NS, NONE));
                cases.add(Case.xpath("json round trip " + id, "xml-to-json(json-to-xml(" + text + ", " + options + "), map{'indent':false()})",
                        NS, NONE));
            }
        }
        for (int e = 0; e < ELEMENTS.size(); e++) {
            byte[] doc = ("<a xmlns:j='" + J + "'>" + ELEMENTS.get(e) + "</a>").getBytes(StandardCharsets.UTF_8);
            cases.add(Case.xpath("json xml-to-json element " + e, "xml-to-json(/a/*)", NS, doc));
        }
        for (String xpath : List.of("xml-to-json(parse-xml-fragment('<!--c--><array xmlns=\"" + J + "\"/><?p?>'))",
                "xml-to-json(parse-xml-fragment('<array xmlns=\"" + J + "\"/><array xmlns=\"" + J + "\"/>'))",
                "xml-to-json(parse-xml-fragment(''))", "xml-to-json(/a/@x)", "xml-to-json(/a/text())",
                "xml-to-json(json-to-xml('[1]'), map{'indent':'yes'})", "xml-to-json(json-to-xml('[1]'), map{'indent':()})",
                "count(json-to-xml('[[1]]')//namespace::*)", "json-to-xml('[\"a\"]')/*/* instance of element(j:string, xs:untyped)",
                "json-to-xml('{\"a\":3}', map{'validate':true(), 'duplicates':'retain'})", "json-to-xml('[1]', map{'validate':'yes'})",
                "json-to-xml('{\"a\":3}', map{'duplicates':'use-last'})", "parse-json('[1]', map{'duplicates':'retain'})",
                "parse-json(())", "json-to-xml(())", "xml-to-json(())", "parse-json(codepoints-to-string(65279) || '[1]')",
                "string-length(parse-json('\"\\uFEFFa\"'))", "parse-json('\"\\u0000\"', map{'fallback':function($s){1}})",
                "parse-json('\"\\u0000\"', map{'fallback':function($s){error()}})")) {
            byte[] doc = "<a x='1'>t</a>".getBytes(StandardCharsets.UTF_8);
            cases.add(Case.xpath("json " + xpath, xpath, NS, doc));
        }
        return cases;
    }
}
