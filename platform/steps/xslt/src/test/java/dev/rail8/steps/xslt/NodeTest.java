package dev.rail8.steps.xslt;

import dev.rail8.api.Stage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A flow's code learns nothing of the node it runs on: no environment variable, no system property but XSLT's own
 * fourteen, no base of an expression, and no folder of the node in any result or error text.
 */
class NodeTest {

    static final List<String> PROPERTIES = List.of("version", "vendor", "vendor-url", "product-name", "product-version", "is-schema-aware",
            "supports-serialization", "supports-backwards-compatibility", "supports-namespace-axis", "supports-streaming",
            "supports-dynamic-evaluation", "supports-higher-order-functions", "xpath-version", "xsd-version");

    static final Pattern NCNAME = Pattern.compile("[A-Za-z_][A-Za-z0-9._-]*");

    @TempDir Path tmp;
    Flow flow;
    final List<String> texts = new ArrayList<>();

    @BeforeEach
    void flow() { flow = new Flow(tmp); }

    @AfterEach
    void close() throws IOException {
        try {
            for (String text : texts) flow.noFolder(text, "a result or an error text");
        } finally {
            flow.close();
        }
    }

    String run(String path, String body) {
        flow.module(path, FunctionsNotThereTest.stylesheet("3.0", "<xsl:output method='text'/>" + body));
        String out = flow.run(flow.build(path));
        texts.add(out);
        return out;
    }

    String buildError(String path, String content) {
        String m = flow.buildError(path, content);
        texts.add(m);
        return m;
    }

    @Test
    void systemPropertyAnswersXsltsOwnFourteenAndTheEmptyStringForEveryOtherName() {
        StringBuilder each = new StringBuilder();
        for (String p : PROPERTIES) each.append("<xsl:value-of select=\"system-property('xsl:").append(p).append("')\"/>|");
        String[] answers = run("own.xsl", "<xsl:template match='/'>" + each + "</xsl:template>").split("\\|", -1);
        for (int i = 0; i < PROPERTIES.size(); i++) assertTrue(!answers[i].isEmpty(), PROPERTIES.get(i) + " answers");
        assertEquals("no", answers[PROPERTIES.indexOf("supports-dynamic-evaluation")]);

        TreeSet<String> others = new TreeSet<>();
        for (String name : System.getProperties().stringPropertyNames()) if (NCNAME.matcher(name).matches()) others.add(name);
        others.add("rail8-made-up");
        assertTrue(others.contains("user.dir") && others.contains("java.version"), others.toString());
        StringBuilder all = new StringBuilder();
        for (String name : others) all.append("<xsl:value-of select=\"system-property('").append(name).append("')\"/>");
        for (String name : List.of("xsl:rail8-made-up", "Q{http://saxon.sf.net/}java-version")) {
            all.append("<xsl:value-of select=\"system-property('").append(name).append("')\"/>");
        }
        assertEquals("", run("other.xsl", "<xsl:template match='/'>" + all + "</xsl:template>"), "every other name answers the empty string");
        assertEquals("ok", run("static.xsl", "<xsl:template match='/' use-when=\"system-property('user.dir') eq ''\">ok</xsl:template>"
                + "<xsl:template match='/' use-when=\"system-property('user.dir') ne ''\">named</xsl:template>"), "in a static expression");

        StringBuilder expected = new StringBuilder();
        for (String p : new TreeSet<>(PROPERTIES)) expected.append("Q{").append(Flow.XSLT).append('}').append(p).append(' ');
        assertEquals(expected.toString().trim(), run("available.xsl", "<xsl:template match='/'>"
                + "<xsl:value-of select=\"sort(available-system-properties() ! string(.))\"/></xsl:template>")
                .replace("xsl:", "Q{" + Flow.XSLT + "}"));
    }

    @Test
    void theEnvironmentDoesNotBuild() {
        for (String call : List.of("environment-variable('PATH')", "available-environment-variables()")) {
            String name = call.substring(0, call.indexOf('('));
            int arity = call.endsWith("()") ? 0 : 1;
            assertTrue(buildError("env.xsl", FunctionsNotThereTest.stylesheet("3.0", "<xsl:template match='/'><xsl:value-of select=\"" + call
                    + "\"/></xsl:template>")).contains(Flow.function(name, arity)), call);
        }
    }

    String expressionError(String expression) {
        try {
            flow.xpath.value(expression, flow.resources());
        } catch (IllegalArgumentException refused) {
            texts.add(refused.getMessage());
            return refused.getMessage();
        }
        return "built";
    }

    @Test
    void anExpressionHasNoSystemPropertyNoStaticBaseAndNoRelativeCollation() {
        assertTrue(expressionError("system-property('user.dir')").contains(Flow.function("system-property", 1)));
        assertTrue(expressionError("static-base-uri()").contains(Flow.function("static-base-uri", 0)));
        assertTrue(expressionError("string(static-base-uri#0())").contains(Flow.function("static-base-uri", 0)));
        try {
            texts.add("" + flow.xpath.value("string(compare('a', 'b', 'relative-collation'))", flow.resources()).apply(flow.message()));
            throw new AssertionError("a relative collation in an expression answered");
        } catch (XmlException refused) {
            texts.add(refused.getMessage());
            assertTrue(refused.getMessage().contains(ValuesTest.COLLATION), refused.getMessage());
        } catch (IllegalArgumentException refused) {
            texts.add(refused.getMessage());
            assertTrue(refused.getMessage().contains(ValuesTest.COLLATION), refused.getMessage());
        }
    }

    @Test
    void theBaseOfATreeAnExpressionMadeIsTheExpressionsFixedName() {
        String made = flow.xpath.value("base-uri(parse-xml('<r/>'))", flow.resources()).apply(flow.message()).orElse("(none)");
        texts.add(made);
        assertEquals("urn:rail8:xpath", made);
    }

    @Test
    void noResultAndNoErrorTextHoldsAFolderOfTheNode() {
        flow.module("lib/inc.xsl", "<xsl:stylesheet xmlns:xsl='" + Flow.XSLT + "' version='3.0'>"
                + "<xsl:template name='inc'><xsl:value-of select='static-base-uri()'/>|<xsl:value-of select=\"resolve-uri('x')\"/></xsl:template>"
                + "</xsl:stylesheet>");
        String err = "xmlns:err='http://www.w3.org/2005/xqt-errors'";
        run("places.xsl", "<xsl:include href='lib/inc.xsl'/><xsl:variable name='t'><r/></xsl:variable><xsl:template match='/'>"
                + "<xsl:value-of select='static-base-uri()'/>|<xsl:value-of select='base-uri($t/*)'/>|<xsl:value-of select=\"resolve-uri('x')\"/>|"
                + "<xsl:value-of select=\"base-uri(parse-xml('&lt;r/&gt;'))\"/>|<xsl:call-template name='inc'/>|"
                + "<xsl:try><xsl:value-of select=\"error(QName('urn:e', 'e:own'), 'own')\"/><xsl:catch " + err + ">"
                + "<xsl:value-of select='$err:module, $err:description, $err:line-number'/></xsl:catch></xsl:try>|"
                + "<xsl:try><xsl:value-of select='1 div (count(/*) - 1)'/><xsl:catch " + err + "><xsl:value-of select='$err:module, $err:description'/>"
                + "</xsl:catch></xsl:try>|"
                + "<xsl:try><xsl:value-of select=\"parse-xml('&lt;r&gt;')\"/><xsl:catch " + err + "><xsl:value-of select='$err:module, $err:description'/>"
                + "</xsl:catch></xsl:try></xsl:template>");
        flow.module("entity.xsl", FunctionsNotThereTest.stylesheet("3.0", "<xsl:output method='text'/><xsl:template match='/'>"
                + "<xsl:try><xsl:value-of select=\"parse-xml('&lt;!DOCTYPE r [&lt;!ENTITY e SYSTEM &quot;e.txt&quot;&gt;]&gt;&lt;r&gt;&amp;e;&lt;/r&gt;' || /*/@absent)\"/>"
                + "<xsl:catch " + err + "><xsl:value-of select='$err:description'/></xsl:catch></xsl:try></xsl:template>"));
        texts.add(flow.failure(flow.build("entity.xsl")).getMessage());
        flow.module("fails.xsl", FunctionsNotThereTest.stylesheet("3.0", "<xsl:output method='text'/><xsl:template match='/'>"
                + "<xsl:value-of select='1 div (count(/*) - 1)'/></xsl:template>"));
        Stage fails = flow.build("fails.xsl");
        texts.add(flow.failure(fails).getMessage());
        buildError("syntax.xsl", FunctionsNotThereTest.stylesheet("3.0", "<xsl:template match='/'><xsl:value-of select='1 +'/></xsl:template>"));
        flow.module("lib/bad.xsl", "<xsl:stylesheet xmlns:xsl='" + Flow.XSLT + "' version='3.0'><xsl:template name='bad'><xsl:value-of select='1 +'/>"
                + "</xsl:template></xsl:stylesheet>");
        buildError("inc-bad.xsl", FunctionsNotThereTest.stylesheet("3.0", "<xsl:include href='lib/bad.xsl'/>"));
        buildError("missing.xsl", FunctionsNotThereTest.stylesheet("3.0", "<xsl:include href='lib/none.xsl'/>"));
        buildError("outside.xsl", FunctionsNotThereTest.stylesheet("3.0", "<xsl:include href='../outside.xsl'/>"));
        buildError("../outside.xsl");
        texts.add(expressionError("1 +"));
        try {
            texts.add("" + flow.xpath.value("string(1 div (count(/*) - 1))", flow.resources()).apply(flow.message()));
        } catch (XmlException failed) {
            texts.add(failed.getMessage());
        }
    }

    void buildError(String path) { texts.add(flow.buildError(path)); }
}
