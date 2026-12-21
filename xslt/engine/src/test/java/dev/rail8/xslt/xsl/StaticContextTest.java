package dev.rail8.xslt.xsl;

import dev.rail8.xslt.Bindings;
import dev.rail8.xslt.Engine;
import dev.rail8.xslt.Files;
import dev.rail8.xslt.Host;
import dev.rail8.xslt.Input;
import dev.rail8.xslt.Limits;
import dev.rail8.xslt.Options;
import dev.rail8.xslt.Program;
import dev.rail8.xslt.Source;
import dev.rail8.xslt.Want;
import dev.rail8.xslt.XmlError;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What a stylesheet sets in the static context of its expressions: the default collation, which an element's
 * {@code [xsl:]default-collation} names for the expressions inside it, and the decimal formats its
 * {@code xsl:decimal-format} declarations define, by import precedence.
 */
class StaticContextTest {

    private static final Engine ENGINE = new Engine(Host.sandboxed(), Limits.defaults());
    private static final String DIR = "file:///s/";
    private static final String XSL = "xmlns:xsl=\"http://www.w3.org/1999/XSL/Transform\"";
    private static final String HTML = "http://www.w3.org/2005/xpath-functions/collation/html-ascii-case-insensitive";

    /** A stylesheet of version 3.0 whose declarations are {@code body}, its root element with {@code attributes}. */
    private static String sheet(String attributes, String body) {
        return "<xsl:stylesheet " + XSL + " xmlns:f=\"urn:f\" exclude-result-prefixes=\"#all\" version=\"3.0\" " + attributes
                + "><xsl:output method=\"text\"/>" + body + "</xsl:stylesheet>";
    }

    /** A stylesheet whose template {@code main} writes {@code content}, its root element with {@code attributes}. */
    private static String main(String attributes, String declarations, String content) {
        return sheet(attributes, declarations + "<xsl:template name=\"main\">" + content + "</xsl:template>");
    }

    private static Program compile(Map<String, String> files) {
        Map<String, byte[]> bytes = new LinkedHashMap<>();
        files.forEach((name, text) -> bytes.put(DIR + name, text.getBytes(StandardCharsets.UTF_8)));
        return ENGINE.compile(Source.stylesheet(DIR + "main.xsl", Files.of(bytes), Files.none(), Options.defaults()));
    }

    private static String run(String main, String... others) {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("main.xsl", main);
        for (int i = 0; i < others.length; i += 2) files.put(others[i], others[i + 1]);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        compile(files).run(Input.absent(), Want.serialized(out, Long.MAX_VALUE), Bindings.builder().initialTemplate("main").build());
        return out.toString(StandardCharsets.UTF_8);
    }

    /** The local part of the code of the error that compiling {@code main} raises. */
    private static String error(String main) {
        try {
            compile(Map.of("main.xsl", main));
        } catch (XmlError e) {
            return e.code().getLocalPart();
        }
        throw new AssertionError("no error");
    }

    // ----- the default collation

    @Test
    void theDefaultCollationComparesStringsAndIsWhatFunctionsLeftWithoutOneUse() {
        String values = "<xsl:variable name=\"untyped\">ABC</xsl:variable>"
                + "<xsl:value-of select=\"'ABC' = 'abc', $untyped = 'abc', 'ABC' eq 'abc', 'B' gt 'a', compare('A', 'a'),"
                + " contains('xAx', 'a'), count(distinct-values(('a', 'A')))\"/>";
        assertThat(run(main("default-collation=\"" + HTML + "\"", "", values))).isEqualTo("true true true true 0 true 1");
        assertThat(run(main("", "", values))).isEqualTo("false false false false -1 false 2");
    }

    @Test
    void anInnerElementNamesTheCollationOfTheExpressionsInsideIt() {
        String content = "<xsl:value-of select=\"'A' = 'a'\"/>"
                + "<xsl:if test=\"true()\" default-collation=\"http://www.w3.org/2005/xpath-functions/collation/codepoint\">"
                + "<xsl:value-of select=\"'', 'A' = 'a', default-collation()\"/></xsl:if>";
        assertThat(run(main("default-collation=\"" + HTML + "\"", "", content)))
                .isEqualTo("true false http://www.w3.org/2005/xpath-functions/collation/codepoint");
    }

    @Test
    void theFirstCollationOfTheListTheEngineHasIsTheDefault() {
        String list = "default-collation=\"http://example.com/none " + HTML + "\"";
        assertThat(run(main(list, "", "<xsl:value-of select=\"default-collation()\"/>"))).isEqualTo(HTML);
        assertThat(error(main("default-collation=\"http://example.com/none\"", "", "x"))).isEqualTo("XTSE0125");
    }

    @Test
    void theUcaIsNotACollationTheEngineHasYet() {
        String uca = "http://www.w3.org/2013/collation/UCA?strength=primary";
        String list = "default-collation=\"" + uca + " " + HTML + "\"";
        assertThat(run(main(list, "", "<xsl:value-of select=\"default-collation()\"/>"))).isEqualTo(HTML);
        assertThat(error(main("default-collation=\"" + uca + "\"", "", "x"))).isEqualTo("XTSE0125");
    }

    @Test
    void aFunctionLookedUpUsesTheDefaultCollationOfTheLookup() {
        String content = "<xsl:value-of select=\"function-lookup(QName('http://www.w3.org/2005/xpath-functions', 'compare'), 2)"
                + "('A', 'a')\"/>";
        assertThat(run(main("default-collation=\"" + HTML + "\"", "", content))).isEqualTo("0");
    }

    // ----- decimal formats

    @Test
    void theUnnamedAndTheNamedDecimalFormatsWriteNumbers() {
        String formats = "<xsl:decimal-format decimal-separator=\",\" grouping-separator=\".\"/>"
                + "<xsl:decimal-format name=\"f:plain\" NaN=\"none\" minus-sign=\"~\" infinity=\"lots\"/>";
        String content = "<xsl:value-of select=\"format-number(1234.5, '#.##0,00'), format-number(-1, '0', 'f:plain'),"
                + " format-number(number('x'), '0', 'f:plain'), format-number(1 div 0e0, '0', 'Q{urn:f}plain')\"/>";
        assertThat(run(main("", formats, content))).isEqualTo("1.234,50 ~1 none lots");
    }

    @Test
    void eachPropertyComesFromTheDeclarationOfHighestImportPrecedenceThatGivesIt() {
        String base = sheet("", "<xsl:decimal-format name=\"d\" decimal-separator=\"!\" percent=\"p\"/>");
        String main = main("", "<xsl:import href=\"base.xsl\"/><xsl:decimal-format name=\"d\" decimal-separator=\",\""
                + " grouping-separator=\".\"/>",
                "<xsl:value-of select=\"format-number(0.5, '0,0p', 'd')\"/>");
        assertThat(run(main, "base.xsl", base)).isEqualTo("50,0p");
    }

    @Test
    void aFormatNamedButNotDeclaredIsFodf1280() {
        String content = "<xsl:value-of select=\"format-number(1, '0', 'f:none')\"/>";
        try {
            run(main("", "", content));
            throw new AssertionError("no error");
        } catch (XmlError e) {
            assertThat(e.code().getLocalPart()).isEqualTo("FODF1280");
        }
    }

    @Test
    void aDecimalFormatThatIsNotOneIsAStaticError() {
        assertThat(error(main("", "<xsl:decimal-format decimal-separator=\"ab\"/>", "x"))).isEqualTo("XTSE0020");
        assertThat(error(main("", "<xsl:decimal-format zero-digit=\"a\"/>", "x"))).isEqualTo("XTSE1295");
        assertThat(error(main("", "<xsl:decimal-format zero-digit=\"1\"/>", "x"))).isEqualTo("XTSE1295");
        assertThat(error(main("", "<xsl:decimal-format percent=\".\"/>", "x"))).isEqualTo("XTSE1300");
        assertThat(error(main("", "<xsl:decimal-format digit=\"5\"/>", "x"))).isEqualTo("XTSE1300");
        assertThat(error(main("", "<xsl:decimal-format name=\"d\" NaN=\"a\"/><xsl:decimal-format name=\"d\" NaN=\"b\"/>", "x")))
                .isEqualTo("XTSE1290");
    }

    @Test
    void twoDeclarationsOfOnePrecedenceMayAgreeAndAHigherOneSettlesADisagreement() {
        String twice = "<xsl:decimal-format name=\"d\" NaN=\"a\"/><xsl:decimal-format name=\"d\" NaN=\"a\" percent=\"q\"/>";
        assertThat(run(main("", twice, "<xsl:value-of select=\"format-number(number('x'), '0', 'd')\"/>"))).isEqualTo("a");
        String base = sheet("", "<xsl:decimal-format name=\"d\" NaN=\"a\"/><xsl:decimal-format name=\"d\" NaN=\"b\"/>");
        String main = main("", "<xsl:import href=\"base.xsl\"/><xsl:decimal-format name=\"d\" NaN=\"c\"/>",
                "<xsl:value-of select=\"format-number(number('x'), '0', 'd')\"/>");
        assertThat(run(main, "base.xsl", base)).isEqualTo("c");
    }
}
