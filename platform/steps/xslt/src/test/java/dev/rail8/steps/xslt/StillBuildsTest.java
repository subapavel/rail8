package dev.rail8.steps.xslt;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** What a flow's code does today with the allowed functions, elements and modules builds and answers as before. */
class StillBuildsTest {

    static final Path EXAMPLES = Path.of("../../../examples");

    @TempDir Path tmp;

    @Test
    void aStylesheetOfTheOrdinaryFeaturesBuildsAndAnswersAsBefore() throws IOException {
        try (Flow flow = new Flow(tmp)) {
            flow.module("lib/inc.xsl", "<xsl:stylesheet xmlns:xsl='" + Flow.XSLT + "' version='3.0'><xsl:template name='inc'>inc</xsl:template></xsl:stylesheet>");
            flow.module("lib/imp.xsl", "<xsl:stylesheet xmlns:xsl='" + Flow.XSLT + "' version='3.0'><xsl:template name='imp'>imp</xsl:template></xsl:stylesheet>");
            flow.module("lib/text.ent", "ent");
            String err = "xmlns:err='http://www.w3.org/2005/xqt-errors'";
            flow.module("main.xsl", "<!DOCTYPE xsl:stylesheet [<!ENTITY e SYSTEM 'lib/text.ent'>]>"
                    + "<xsl:stylesheet xmlns:xsl='" + Flow.XSLT + "' version='3.0'><xsl:import href='lib/imp.xsl'/><xsl:include href='lib/inc.xsl'/>"
                    + "<xsl:output method='text'/><xsl:key name='sku' match='Line' use='Sku'/>"
                    + "<xsl:template match='/'>"
                    + "<xsl:call-template name='inc'/>|<xsl:call-template name='imp'/>|&e;|"
                    + "<xsl:try><xsl:sequence select=\"error(QName('urn:e', 'e:own'), 'own')\"/>"
                    + "<xsl:catch " + err + "><xsl:value-of select='local-name-from-QName($err:code)'/></xsl:catch></xsl:try>|"
                    + "<xsl:value-of select=\"map{'a': 1, 'b': 2}?b\"/>|"
                    + "<xsl:value-of select='/Invoice/Lines/Line[2]/Sku'/>|"
                    + "<xsl:value-of select=\"key('sku', 'B-7')/Price\"/>|"
                    + "<xsl:value-of select=\"parse-xml('&lt;r&gt;p&lt;/r&gt;')/r\"/>|"
                    + "<xsl:value-of select=\"serialize(parse-xml('&lt;r&gt;s&lt;/r&gt;'), map{'method': 'xml', 'omit-xml-declaration': true()})\"/>|"
                    + "<xsl:merge><xsl:merge-source select='/Invoice/Lines/Line'><xsl:merge-key select='Sku'/></xsl:merge-source>"
                    + "<xsl:merge-action><xsl:value-of select='current-merge-key()'/>;</xsl:merge-action></xsl:merge>|"
                    + "<xsl:iterate select='/Invoice/Lines/Line'><xsl:param name='total' select='0'/>"
                    + "<xsl:on-completion><xsl:value-of select='$total'/></xsl:on-completion>"
                    + "<xsl:next-iteration><xsl:with-param name='total' select='$total + Qty * Price'/></xsl:next-iteration></xsl:iterate>"
                    + "</xsl:template></xsl:stylesheet>");
            assertEquals("inc|imp|ent|own|2|B-7|350.5|p|<r>s</r>|A-1;B-7;|550.5", flow.run(flow.build("main.xsl")));
        }
    }

    @Test
    void everyStylesheetUnderTheExamplesBuildsAndTransformsAnInvoice() throws IOException {
        List<Path> stylesheets;
        try (Stream<Path> files = Files.walk(EXAMPLES)) {
            stylesheets = files.filter(f -> f.toString().endsWith(".xsl") || f.toString().endsWith(".xslt")).sorted().toList();
        }
        assertFalse(stylesheets.isEmpty(), "the examples hold stylesheets");
        try (Flow flow = new Flow(tmp)) {
            for (Path stylesheet : stylesheets) {
                Path relative = EXAMPLES.relativize(stylesheet);
                flow.module(relative.toString(), Files.readString(stylesheet));
                String out = flow.run(flow.build(relative.toString()));
                assertFalse(out.isBlank(), relative + " transforms an invoice");
            }
        }
    }
}
