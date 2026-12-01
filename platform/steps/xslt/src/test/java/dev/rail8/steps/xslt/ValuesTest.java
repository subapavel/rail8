package dev.rail8.steps.xslt;

import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.Stage;
import io.vertx.core.buffer.Buffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A value that selects an encoding, an output method, a serialization parameter, a collation or a type is checked
 * against its list where it is interpreted: written in the code, the build fails; computed, the message fails. The
 * JVM's search for providers of charsets and the processor's loader of classes are asked nothing, and the ordinary
 * path passes.
 */
class ValuesTest {

    static final String ENCODING = "an encoding that is not on the list was refused";
    static final String METHOD = "an output method that is not on the list was refused";
    static final String PARAMETER = "a serialization parameter that is not on the list was refused";
    static final String COLLATION = "a collation that is not on the list was refused";
    static final String JAVA_TYPE = "a type name of Java types was refused";
    static final String UCA = "http://www.w3.org/2013/collation/UCA";
    static final String JAVA = "http://saxon.sf.net/java-type";

    @TempDir Path tmp;
    Flow flow;

    @BeforeEach
    void flow() {
        flow = new Flow(tmp);
        RecordingCharsets.ASKED.clear();
    }

    @AfterEach
    void close() throws IOException { flow.close(); }

    /** The encodings off the list: one the JDK does not have, so only a provider could answer it, and one it has. */
    static final List<String> ENCODINGS = List.of("x-rail8-probe", "IBM037");

    /** The collation URIs off the list. */
    static final List<String> COLLATIONS = List.of("http://saxon.sf.net/collation?class=dev.rail8.steps.xslt.ValuesTest",
            UCA + "?lang=en;rail8=yes;fallback=yes", UCA + "?lang=en%3Brail8%3Dyes", "http://saxon.sf.net/collation?lang=en", "relative-collation",
            "UCA?lang=en", "not a uri");

    Envelope message(String value) {
        return flow.rt.ingress("f", Headers.empty(), Buffer.buffer("<V><Value>" + value.replace("&", "&amp;") + "</Value></V>"));
    }

    /** Records in {@code wrong} unless the build of {@code body} fails with Rail8's error naming {@code sentence}. */
    void buildFails(String what, String stylesheet, String sentence, String value, List<String> wrong) {
        String m;
        try {
            m = flow.buildError("v.xsl", stylesheet);
        } catch (AssertionError built) {
            wrong.add(what + " -> " + built.getMessage());
            return;
        }
        if (!m.contains(Flow.step("v.xsl").toString()) || !m.contains("rail8:///v.xsl") || !m.contains(sentence)) {
            wrong.add(what + " -> not Rail8's error: " + m);
        } else if (value != null && m.contains(value)) {
            wrong.add(what + " -> names the value: " + m);
        }
    }

    /** Records in {@code wrong} unless the message carrying {@code value} through {@code stage} fails naming {@code sentence}. */
    void messageFails(String what, Stage stage, String value, String sentence, List<String> wrong) {
        try {
            wrong.add(what + " -> a result was delivered: " + stage.apply(message(value), e -> e).body().whole());
        } catch (XmlException failed) {
            if (!failed.getMessage().contains(sentence) || failed.getMessage().contains(value)) wrong.add(what + " -> " + failed.getMessage());
        } catch (IllegalArgumentException | IllegalStateException other) {
            wrong.add(what + " -> " + other);
        }
    }

    void expressionFails(String what, String expression, String value, String sentence, List<String> wrong) {
        try {
            Optional<String> v = flow.xpath.value(expression, flow.resources()).apply(message(value));
            wrong.add(what + " -> a value: " + v);
        } catch (XmlException failed) {
            if (!failed.getMessage().contains(sentence) || failed.getMessage().contains(value)) wrong.add(what + " -> " + failed.getMessage());
        } catch (IllegalArgumentException built) {
            wrong.add(what + " -> refused at the build, though the value is computed: " + built.getMessage());
        }
    }

    Stage template(String path, String body) {
        flow.module(path, FunctionsNotThereTest.stylesheet("3.0", "<xsl:output method='text'/><xsl:template match='/'>" + body + "</xsl:template>"));
        return flow.build(path);
    }

    void askedNothing() {
        assertEquals(List.of(), RecordingCharsets.ASKED, "the JVM's search for providers of charsets was asked");
        assertEquals(List.of(), flow.loads, "the processor's loader was asked");
    }

    @Test
    void anEncodingOffTheListFailsTheBuildWhenWrittenAndTheMessageWhenComputed() {
        List<String> wrong = new ArrayList<>();
        for (String encoding : ENCODINGS) {
            buildFails("xsl:output " + encoding, FunctionsNotThereTest.stylesheet("3.0", "<xsl:output method='xml' encoding='" + encoding + "'/>"
                    + "<xsl:template match='/'><b/></xsl:template>"), ENCODING, encoding, wrong);
            for (String output : List.of("name='fmt' encoding='" + encoding + "'", "name='fmt' _encoding=\"{'" + encoding + "'}\"",
                    "_encoding=\"{'" + encoding + "'}\"")) {
                buildFails("xsl:output " + output, FunctionsNotThereTest.stylesheet("3.0", "<xsl:output method='xml' " + output + "/>"
                        + "<xsl:template match='/'><b/></xsl:template>"), ENCODING, encoding, wrong);
            }
            buildFails("serialize() written " + encoding, FunctionsNotThereTest.stylesheet("3.0", "<xsl:template match='/'>"
                    + "<xsl:value-of select=\"serialize(/V/Value, map{'encoding': '" + encoding + "'})\"/></xsl:template>"), ENCODING, encoding, wrong);
            try {
                flow.xpath.value("serialize(/V/Value, map{'encoding': '" + encoding + "'})", flow.resources());
                wrong.add("serialize() written in an expression " + encoding + " -> built");
            } catch (IllegalArgumentException refused) {
                if (!refused.getMessage().contains(ENCODING) || refused.getMessage().contains(encoding)) {
                    wrong.add("serialize() written in an expression " + encoding + " -> " + refused.getMessage());
                }
            }
            for (String call : List.of("serialize#2(/V/Value, map{'encoding': '" + encoding + "'})",
                    "serialize(/V/Value, map{'encoding': '" + encoding + "', 'indent': /V/Value = 'x'})",
                    "serialize(/V/Value, map{'indent': /V/Value = 'x', 'encoding': ' " + encoding + "'})",
                    "serialize(?, map{'encoding': '" + encoding + "'})(/V/Value)",
                    "serialize#2(/V/Value, map{'encoding': '" + encoding + "', 'indent': /V/Value = 'x'})")) {
                buildFails(call + " in a stylesheet", FunctionsNotThereTest.stylesheet("3.0", "<xsl:template match='/'><xsl:value-of select=\"" + call + "\"/>"
                        + "</xsl:template>"), ENCODING, encoding, wrong);
                try {
                    flow.xpath.value(call, flow.resources());
                    wrong.add(call + " in an expression -> built");
                } catch (IllegalArgumentException refused) {
                    if (!refused.getMessage().contains(ENCODING)) wrong.add(call + " in an expression -> " + refused.getMessage());
                }
            }
            messageFails("serialize#2 bound to a variable " + encoding, template("ev.xsl", "<xsl:try><xsl:value-of select=\"let $s := serialize#2 return "
                    + "$s(/V/Value, map{'encoding': '" + encoding + "'})\"/><xsl:catch>caught</xsl:catch></xsl:try>"), encoding, ENCODING, wrong);
            Stage computed = template("e.xsl", "<xsl:value-of select=\"serialize(/V, map{'method': 'xml', 'encoding': string(/V/Value)})\"/>");
            messageFails("serialize() " + encoding, computed, encoding, ENCODING, wrong);
            messageFails("serialize() in xsl:try " + encoding, template("et.xsl", "<xsl:try><xsl:value-of select=\"serialize(/V, map{'method': 'xml', "
                    + "'encoding': string(/V/Value)})\"/><xsl:catch>caught</xsl:catch></xsl:try>"), encoding, ENCODING, wrong);
            expressionFails("an expression " + encoding, "serialize(/V, map{'method': 'xml', 'encoding': string(/V/Value)})", encoding, ENCODING, wrong);
        }
        assertTrue(wrong.isEmpty(), wrong.size() + " cases:\n" + String.join("\n", wrong));
        askedNothing();
    }

    @Test
    void anOutputMethodWithAPrefixOrABracedUriFailsTheBuild() {
        List<String> wrong = new ArrayList<>();
        buildFails("a prefix", FunctionsNotThereTest.stylesheet("3.0", "<xsl:output xmlns:m='urn:rail8:method' method='m:own'/>"
                + "<xsl:template match='/'><b/></xsl:template>"), METHOD, "urn:rail8:method", wrong);
        buildFails("a braced URI", FunctionsNotThereTest.stylesheet("3.0", "<xsl:output method='Q{urn:rail8:method}own'/>"
                + "<xsl:template match='/'><b/></xsl:template>"), METHOD, "urn:rail8:method", wrong);
        buildFails("the vendor's", FunctionsNotThereTest.stylesheet("3.0", "<xsl:output xmlns:saxon='http://saxon.sf.net/' method='saxon:base64Binary'/>"
                + "<xsl:template match='/'><b/></xsl:template>"), METHOD, "base64Binary", wrong);
        buildFails("a named output, a shadow attribute", FunctionsNotThereTest.stylesheet("3.0", "<xsl:output name='fmt' _method=\"{'Q{urn:rail8:method}own'}\"/>"
                + "<xsl:template match='/'><b/></xsl:template>"), METHOD, "urn:rail8:method", wrong);
        assertTrue(wrong.isEmpty(), wrong.size() + " cases:\n" + String.join("\n", wrong));
        askedNothing();
    }

    @Test
    void aSerializationParameterOfTheVendorFailsTheBuildWhenWrittenAndTheMessageWhenComputed() {
        List<String> wrong = new ArrayList<>();
        buildFails("xsl:output", FunctionsNotThereTest.stylesheet("3.0", "<xsl:output xmlns:saxon='http://saxon.sf.net/' method='xml' saxon:indent-spaces='7'/>"
                + "<xsl:template match='/'><b/></xsl:template>"), PARAMETER, "indent-spaces", wrong);
        Stage computed = template("p.xsl", "<xsl:value-of select=\"serialize(/V, map{QName('http://saxon.sf.net/', string(/V/Value)): 7})\"/>");
        messageFails("serialize()", computed, "indent-spaces", PARAMETER, wrong);
        expressionFails("an expression", "serialize(/V, map{QName('http://saxon.sf.net/', string(/V/Value)): 7})", "indent-spaces", PARAMETER, wrong);
        assertTrue(wrong.isEmpty(), wrong.size() + " cases:\n" + String.join("\n", wrong));
        askedNothing();
    }

    @Test
    void aCollationOffTheListFailsTheBuildWhenWrittenAndTheMessageWhenComputed() {
        List<String> wrong = new ArrayList<>();
        for (String collation : COLLATIONS) {
            String c = collation.replace("&", "&amp;");
            buildFails("xsl:sort " + collation, FunctionsNotThereTest.stylesheet("3.0", "<xsl:output method='text'/><xsl:template match='/'>"
                    + "<xsl:for-each select=\"('b', 'a')\"><xsl:sort select='.' collation='" + c + "'/><xsl:value-of select='.'/></xsl:for-each>"
                    + "</xsl:template>"), COLLATION, collation, wrong);
            buildFails("default-collation " + collation, "<xsl:stylesheet xmlns:xsl='" + Flow.XSLT + "' version='3.0' default-collation='" + c + "'>"
                    + "<xsl:output method='text'/><xsl:template match='/'><xsl:value-of select=\"compare('a', 'b')\"/></xsl:template></xsl:stylesheet>",
                    COLLATION, collation, wrong);
            messageFails("compare() " + collation, template("c.xsl", "<xsl:value-of select=\"compare('a', 'b', string(/V/Value))\"/>"),
                    collation, COLLATION, wrong);
            messageFails("sort() " + collation, template("s.xsl", "<xsl:value-of select=\"sort(('b', 'a'), string(/V/Value))\"/>"),
                    collation, COLLATION, wrong);
            expressionFails("compare() in an expression " + collation, "string(compare('a', 'b', string(/V/Value)))", collation, COLLATION, wrong);
            buildFails("compare() written " + collation, FunctionsNotThereTest.stylesheet("3.0", "<xsl:output method='text'/><xsl:template match='/'>"
                    + "<xsl:value-of xml:base='http://www.w3.org/2013/collation/' select=\"compare('a', 'b', '" + c + "')\"/></xsl:template>"),
                    COLLATION, collation, wrong);
            buildFails("xsl:sort under a base " + collation, FunctionsNotThereTest.stylesheet("3.0", "<xsl:output method='text'/><xsl:template match='/'>"
                    + "<xsl:for-each select=\"('b', 'a')\" xml:base='http://www.w3.org/2013/collation/'><xsl:sort select='.' collation='" + c + "'/>"
                    + "<xsl:value-of select='.'/></xsl:for-each></xsl:template>"), COLLATION, collation, wrong);
            messageFails("xsl:sort computed in xsl:try " + collation, template("u.xsl", "<xsl:try xml:base='http://www.w3.org/2013/collation/'>"
                    + "<xsl:for-each select=\"('b', 'a')\"><xsl:sort select='.' collation='{/V/Value}'/><xsl:value-of select='.'/></xsl:for-each>"
                    + "<xsl:catch>caught</xsl:catch></xsl:try>"), collation, COLLATION, wrong);
            messageFails("xsl:for-each-group computed in xsl:try " + collation, template("g.xsl", "<xsl:try xml:base='http://www.w3.org/2013/collation/'>"
                    + "<xsl:for-each-group select=\"('b', 'a')\" group-by='.' collation='{/V/Value}'><xsl:value-of select='.'/></xsl:for-each-group>"
                    + "<xsl:catch>caught</xsl:catch></xsl:try>"), collation, COLLATION, wrong);
            buildFails("xsl:merge-key under a base " + collation, FunctionsNotThereTest.stylesheet("3.0", "<xsl:output method='text'/><xsl:template match='/'>"
                    + "<xsl:merge xml:base='http://www.w3.org/2013/collation/'><xsl:merge-source select=\"('a', 'b')\"><xsl:merge-key select='.' collation='" + c + "'/>"
                    + "</xsl:merge-source><xsl:merge-action><xsl:value-of select='current-merge-group()'/></xsl:merge-action></xsl:merge></xsl:template>"),
                    COLLATION, collation, wrong);
            messageFails("xsl:merge-key computed in xsl:try " + collation, template("mk.xsl", "<xsl:variable name='c' select='string(/V/Value)'/><xsl:try xml:base='http://www.w3.org/2013/collation/'>"
                    + "<xsl:merge><xsl:merge-source select=\"('a', 'b')\"><xsl:merge-key select='.' collation='{$c}'/></xsl:merge-source>"
                    + "<xsl:merge-action><xsl:value-of select='current-merge-group()'/></xsl:merge-action></xsl:merge><xsl:catch>caught</xsl:catch></xsl:try>"),
                    collation, COLLATION, wrong);
            buildFails("xsl:for-each-group under a base " + collation, FunctionsNotThereTest.stylesheet("3.0", "<xsl:output method='text'/><xsl:template match='/'>"
                    + "<xsl:for-each-group select=\"('b', 'a')\" group-by='.' collation='" + c + "' xml:base='http://www.w3.org/2013/collation/'>"
                    + "<xsl:value-of select='.'/></xsl:for-each-group></xsl:template>"), COLLATION, collation, wrong);
            for (String avt : List.of("{'" + c + "'}", "{''}" + c, " {'" + c + "'} ", "{concat('', '" + c + "')}")) {
                String what = "xsl:for-each-group computed as " + avt + " under a base";
                try {
                    messageFails(what, template("fg.xsl", "<xsl:try xml:base='http://www.w3.org/2013/collation/'>"
                            + "<xsl:for-each-group select=\"('A', 'a')\" group-by='.' collation=\"" + avt + "\"><xsl:value-of select='.'/></xsl:for-each-group>"
                            + "<xsl:catch>caught</xsl:catch></xsl:try>"), collation, COLLATION, wrong);
                } catch (IllegalArgumentException built) {
                    wrong.add(what + " -> refused at the build, though it is computed: " + built.getMessage());
                }
            }
            for (String sort : List.of("sort(/V/*, '" + c + "')", "sort(/V/*, '" + c + "', function($n) {string($n)})", "array:sort([string(/V)], '" + c + "')",
                    "array:sort([string(/V)], '" + c + "', function($n) {$n})", "sort(/V/*, ' " + c + " ')", "deep-equal(/V/*, /V/*, '" + c + "')")) {
                buildFails(sort + " under a base", FunctionsNotThereTest.stylesheet("3.0", "<xsl:output method='text'/><xsl:template match='/'>"
                        + "<xsl:value-of xml:base='http://www.w3.org/2013/collation/' select=\"" + sort + "\" xmlns:array='http://www.w3.org/2005/xpath-functions/array'/>"
                        + "</xsl:template>"), COLLATION, collation, wrong);
            }
            messageFails("sort#2 as an item in xsl:try " + collation, template("si.xsl", "<xsl:try xml:base='http://www.w3.org/2013/collation/'>"
                    + "<xsl:value-of select=\"let $s := sort#2 return $s(('b', 'a'), string(/V/Value))\"/><xsl:catch>caught</xsl:catch></xsl:try>"),
                    collation, COLLATION, wrong);
            messageFails("deep-equal() computed in xsl:try " + collation, template("de.xsl", "<xsl:try xml:base='http://www.w3.org/2013/collation/'>"
                    + "<xsl:value-of select=\"deep-equal('a', 'a', string(/V/Value))\"/><xsl:catch>caught</xsl:catch></xsl:try>"), collation, COLLATION, wrong);
            messageFails("array:sort partly applied in xsl:try " + collation, template("sp.xsl", "<xsl:try xml:base='http://www.w3.org/2013/collation/'>"
                    + "<xsl:value-of select=\"array:sort(?, string(/V/Value))(['b', 'a'])?*\" xmlns:array='http://www.w3.org/2005/xpath-functions/array'/>"
                    + "<xsl:catch>caught</xsl:catch></xsl:try>"), collation, COLLATION, wrong);
            buildFails("default-collation under a base " + collation, "<xsl:stylesheet xmlns:xsl='" + Flow.XSLT + "' version='3.0' default-collation='" + c
                    + "' xml:base='http://www.w3.org/2013/collation/'><xsl:output method='text'/><xsl:template match='/'><xsl:value-of select=\"compare('a', 'b')\"/>"
                    + "</xsl:template></xsl:stylesheet>", COLLATION, collation, wrong);
            buildFails("xsl:default-collation under a base " + collation, FunctionsNotThereTest.stylesheet("3.0", "<xsl:template match='/'>"
                    + "<out xsl:default-collation='" + c + "' xml:base='http://www.w3.org/2013/collation/'><xsl:value-of select=\"compare('a', 'b')\"/></out>"
                    + "</xsl:template>"), COLLATION, collation, wrong);
            buildFails("xsl:key " + collation, FunctionsNotThereTest.stylesheet("3.0", "<xsl:key name='k' match='V' use='.' collation='" + c
                    + "' xml:base='http://www.w3.org/2013/collation/'/><xsl:output method='text'/><xsl:template match='/'>"
                    + "<xsl:value-of select=\"count(key('k', 'a'))\"/></xsl:template>"), COLLATION, collation, wrong);
            messageFails("compare() in xsl:try " + collation, template("t.xsl", "<xsl:try xml:base='http://www.w3.org/2013/collation/'>"
                    + "<xsl:value-of select=\"compare('a', 'b', string(/V/Value))\"/><xsl:catch>caught</xsl:catch></xsl:try>"),
                    collation, COLLATION, wrong);
        }
        assertTrue(wrong.isEmpty(), wrong.size() + " cases:\n" + String.join("\n", wrong));
        askedNothing();
    }

    @Test
    void aTypeNameOfJavaTypesFailsTheBuildWhereverATypeIsWrittenAndIsNotAvailable() {
        List<String> wrong = new ArrayList<>();
        String type = "Q{" + JAVA + "}java.lang.String";
        buildFails("as", FunctionsNotThereTest.stylesheet("3.0", "<xsl:variable name='v' as='" + type + "?' select='()'/>"
                + "<xsl:template match='/'><xsl:value-of select='empty($v)'/></xsl:template>"), JAVA_TYPE, "java.lang.String", wrong);
        buildFails("instance of", FunctionsNotThereTest.stylesheet("3.0",
                "<xsl:template match='/'><xsl:value-of select=\"'a' instance of " + type + "\"/></xsl:template>"), JAVA_TYPE, "java.lang.String", wrong);
        buildFails("a prefix", FunctionsNotThereTest.stylesheet("3.0", "<xsl:template match='/' xmlns:j='" + JAVA + "'>"
                + "<xsl:value-of select=\"'a' instance of j:java.io.File\"/></xsl:template>"), JAVA_TYPE, "java.io.File", wrong);
        try {
            flow.xpath.predicate("'a' instance of " + type, flow.resources());
            wrong.add("an expression -> built");
        } catch (IllegalArgumentException refused) {
            if (!refused.getMessage().contains(JAVA_TYPE)) wrong.add("an expression -> " + refused.getMessage());
        }
        try {
            assertEquals("false false", flow.run(template("t.xsl", "<xsl:value-of select=\"type-available('" + type + "'), "
                    + "type-available('Q{" + JAVA + "}java.io.File')\"/>")), "type-available()");
        } catch (AssertionError | RuntimeException x) {
            wrong.add("type-available() -> " + x.getMessage());
        }
        assertTrue(wrong.isEmpty(), wrong.size() + " cases:\n" + String.join("\n", wrong));
        askedNothing();
    }

    /** The provider that records is on the JVM's search path: a name the JDK does not have reaches it. */
    @Test
    void theRecordingProviderIsAskedForANameTheJdkDoesNotHave() {
        assertTrue(!java.nio.charset.Charset.isSupported("x-rail8-fixture") && RecordingCharsets.ASKED.contains("x-rail8-fixture"), RecordingCharsets.ASKED.toString());
    }

    @Test
    void theOrdinaryPathPassesAndAsksNeither() {
        Stage stage = template("ok.xsl", "<xsl:value-of select=\"serialize(parse-xml('&lt;a/&gt;'), map{'method': 'xml', 'encoding': 'UTF-8', "
                + "'omit-xml-declaration': true()})\"/>|<xsl:for-each select=\"('b', 'a', 'B')\">"
                + "<xsl:sort select='.' collation='" + UCA + "?lang=en;strength=primary'/><xsl:value-of select='.'/></xsl:for-each>"
                + "|<xsl:value-of select=\"compare('a', 'A', '" + UCA + "?lang=en;strength=primary')\"/>");
        assertEquals("<a/>|aBb|0", flow.run(stage).replace("bB", "Bb"));
        flow.module("xml.xsl", FunctionsNotThereTest.stylesheet("3.0", "<xsl:output method='xml' encoding='UTF-8' omit-xml-declaration='yes'/>"
                + "<xsl:template match='/'><b/></xsl:template>"));
        assertEquals("<b/>", flow.run(flow.build("xml.xsl")));
        assertEquals(Optional.of("4711"), flow.xpath.value("serialize(/V/Value, map{'method': 'text'})", flow.resources()).apply(message("4711")));
        askedNothing();
    }
}
