package dev.rail8.xslt;

import dev.rail8.xslt.run.Run;
import dev.rail8.xslt.ser.Serializer;
import dev.rail8.xslt.xsl.Sheet;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * A stylesheet's principal result serialized to a stream as it is made: the bytes are those of the result built whole and
 * then serialized, and they reach the stream before the run ends.
 */
class StreamedResultTest {

    private static final Engine ENGINE = new Engine(Host.sandboxed(), Limits.defaults());
    private static final String XSL = "xmlns:xsl=\"http://www.w3.org/1999/XSL/Transform\"";

    private static Program compile(String sheet) {
        byte[] b = sheet.getBytes(StandardCharsets.UTF_8);
        return ENGINE.compile(Source.stylesheet("file:///s/main.xsl", Files.of(Map.of("file:///s/main.xsl", b)), Files.none(),
                Options.defaults()));
    }

    private static Input input(String xml) {
        byte[] b = xml.getBytes(StandardCharsets.UTF_8);
        return Input.of(() -> new ByteArrayInputStream(b), b.length, b.length);
    }

    /** A stylesheet of {@code version} with {@code output} as its xsl:output and {@code body} its templates. */
    private static String sheet(String version, String output, String body) {
        return "<xsl:stylesheet " + XSL + " version=\"" + version + "\" exclude-result-prefixes=\"#all\">" + output + body
                + "</xsl:stylesheet>";
    }

    /** The bytes of the run streamed, and of the result built whole and serialized after, with their media types. */
    private static void sameBothWays(String sheet, String xml) {
        Program p = compile(sheet);
        ByteArrayOutputStream streamed = new ByteArrayOutputStream();
        Serialized s = p.run(input(xml), Want.serialized(streamed, Long.MAX_VALUE), Bindings.none());

        ByteArrayOutputStream built = new ByteArrayOutputStream();
        Run run = p.start();
        Sheet.Result r = p.execute(run, input(xml), Bindings.none(), null, true, null);
        Serializer.Written w = Serializer.write(r.principal().iterate(), p.sheet().output(r.principal()), built, Long.MAX_VALUE, run);

        assertThat(streamed.toString(StandardCharsets.ISO_8859_1)).as(sheet).isEqualTo(built.toString(StandardCharsets.ISO_8859_1));
        assertThat(s.bytes()).isEqualTo(w.bytes());
        assertThat(s.mediaType()).isEqualTo(w.mediaType());
    }

    @Test
    void theMethodTheContentChoosesIsThatOfTheFinishedResult() {
        String before = "<xsl:text>  </xsl:text><xsl:comment>c</xsl:comment><xsl:processing-instruction name=\"p\">d</xsl:processing-instruction>";
        // html in no namespace chooses html, after whitespace, a comment and a PI that are written first
        sameBothWays(sheet("3.0", "", "<xsl:template match=\"/\">" + before
                + "<HTML><body><p>a<br/>b</p><script>if (a &lt; b) x();</script></body></HTML></xsl:template>"), "<x/>");
        // XHTML's html chooses xhtml, and xml where the principal module is of version 1.0
        for (String v : new String[] {"3.0", "1.0"}) {
            sameBothWays(sheet(v, "", "<xsl:template match=\"/\">" + before
                    + "<html xmlns=\"http://www.w3.org/1999/xhtml\"><head/><body><br/></body></html></xsl:template>"), "<x/>");
        }
        // text that is not whitespace chooses xml before any element; a result with neither chooses xml
        sameBothWays(sheet("3.0", "", "<xsl:template match=\"/\">" + before + "t<html/></xsl:template>"), "<x/>");
        sameBothWays(sheet("3.0", "", "<xsl:template match=\"/\">" + before + "</xsl:template>"), "<x/>");
        sameBothWays(sheet("3.0", "", "<xsl:template match=\"/\"/>"), "<x/>");
        // a copied element chooses as one made does
        sameBothWays(sheet("3.0", "", "<xsl:template match=\"/\"><xsl:comment>c</xsl:comment><xsl:copy-of select=\"/*\"/></xsl:template>"),
                "<html><p>x</p></html>");
    }

    @Test
    void eachMethodWritesTheSameBytes() {
        String body = "<xsl:template match=\"/\"><xsl:comment>c</xsl:comment><r a=\"1\" b=\"22\" c=\"3&#233;3\">"
                + "<s>t &amp; u</s><xsl:processing-instruction name=\"p\">d</xsl:processing-instruction>"
                + "<w><v>  </v>x<!-- not a comment of the result --></w><xsl:value-of select=\"1, 2, 3\"/></r></xsl:template>";
        for (String output : new String[] {"", "<xsl:output method=\"xml\" indent=\"yes\"/>",
                "<xsl:output method=\"xml\" omit-xml-declaration=\"yes\" encoding=\"ISO-8859-1\"/>",
                "<xsl:output method=\"html\" indent=\"yes\"/>", "<xsl:output method=\"xhtml\"/>", "<xsl:output method=\"text\"/>",
                "<xsl:output method=\"xml\" cdata-section-elements=\"s\" standalone=\"yes\" doctype-system=\"r.dtd\"/>"}) {
            sameBothWays(sheet("3.0", output, body), "<x/>");
        }
    }

    @Test
    void namespacesAreDeclaredAsTheBuiltResultHasThem() {
        String xml = "<a xmlns:p=\"urn:p\" xmlns:q=\"urn:q\"><p:b q:at=\"1\"><c xmlns=\"urn:d\"><e xmlns=\"\"/><p:h xmlns=\"\"/></c>"
                + "</p:b><f/></a>";
        // copies into the scope of a default namespace, the copy's own bindings in scope declared on it, and the default
        // undeclared on one that undeclares it, though its name needs no default
        sameBothWays(sheet("3.0", "", "<xsl:template match=\"/\"><r xmlns=\"urn:r\"><xsl:copy-of select=\"/a/*\"/>"
                + "<xsl:copy-of select=\"//*:c\"/><xsl:copy-of select=\"//*:h\"/></r></xsl:template>"), xml);
        // elements and attributes made in namespaces whose prefixes clash, and children that do not inherit namespaces
        sameBothWays(sheet("3.0", "", "<xsl:template match=\"/\"><r xmlns:p=\"urn:one\">"
                + "<xsl:element name=\"p:e\" namespace=\"urn:two\"><xsl:attribute name=\"p:a\" namespace=\"urn:three\">v</xsl:attribute></xsl:element>"
                + "<xsl:element name=\"x\" namespace=\"urn:x\" inherit-namespaces=\"no\"><y/><xsl:copy-of select=\"/a/f\"/></xsl:element>"
                + "</r></xsl:template>"), xml);
        // the identity, element by element
        sameBothWays(sheet("3.0", "", "<xsl:template match=\"@*|node()\"><xsl:copy><xsl:apply-templates select=\"@*|node()\"/></xsl:copy>"
                + "</xsl:template>"), xml);
    }

    @Test
    void textWrittenWithoutEscapingAndItemsAtTheTopLevelAreAsBuilt() {
        sameBothWays(sheet("3.0", "", "<xsl:template match=\"/\"><xsl:text disable-output-escaping=\"yes\">&lt;raw/&gt;</xsl:text>"
                + "<r><xsl:text disable-output-escaping=\"yes\">&lt;in/&gt;</xsl:text>&amp;<xsl:value-of select=\"'&lt;'\""
                + " disable-output-escaping=\"yes\"/></r></xsl:template>"), "<x/>");
        sameBothWays(sheet("3.0", "<xsl:output item-separator=\"|\"/>",
                "<xsl:template match=\"/\"><xsl:sequence select=\"1, 'two', 3\"/><r/><xsl:sequence select=\"4\"/></xsl:template>"), "<x/>");
        sameBothWays(sheet("3.0", "", "<xsl:template match=\"/\"><xsl:sequence select=\"1, 'two'\"/> <r/>"
                + "<xsl:copy-of select=\"/x/text()\"/></xsl:template>"), "<x>copied</x>");
    }

    @Test
    void theResultReachesTheStreamBeforeTheRunEnds() {
        // a result of some 600 kB, then an error: the stream holds the part made before it, which the caller discards
        Program p = compile(sheet("3.0", "", "<xsl:template match=\"/\"><r><xsl:for-each select=\"1 to 100000\"><i/></xsl:for-each>"
                + "<xsl:sequence select=\"error()\"/></r></xsl:template>"));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        RunError e = catchThrowableOfType(RunError.class, () -> p.run(input("<x/>"), Want.serialized(out, Long.MAX_VALUE), Bindings.none()));
        assertThat(e.code().getLocalPart()).isEqualTo("FOER0000");
        assertThat(out.size()).isGreaterThan(100_000);
        assertThat(out.toString(StandardCharsets.UTF_8)).startsWith("<?xml version=\"1.0\" encoding=\"UTF-8\"?><r><i/><i/>");
    }

    @Test
    void anOutputOverItsMaximumIsLimitOutputAndNoMoreIsWritten() {
        Program p = compile(sheet("3.0", "<xsl:output omit-xml-declaration=\"yes\"/>",
                "<xsl:template match=\"/\"><r><xsl:for-each select=\"1 to 100000\"><i/></xsl:for-each></r></xsl:template>"));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        RunError e = catchThrowableOfType(RunError.class, () -> p.run(input("<x/>"), Want.serialized(out, 99_999), Bindings.none()));
        assertThat(e.code().getLocalPart()).isEqualTo("LIMIT-OUTPUT");
        assertThat(out.size()).isLessThanOrEqualTo(99_999);

        ByteArrayOutputStream exact = new ByteArrayOutputStream();
        assertThat(p.run(input("<x/>"), Want.serialized(exact, 400_007), Bindings.none()).bytes()).isEqualTo(400_007);
    }
}
