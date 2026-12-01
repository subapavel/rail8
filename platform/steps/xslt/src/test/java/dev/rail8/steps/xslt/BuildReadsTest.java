package dev.rail8.steps.xslt;

import dev.rail8.api.StepResources;
import net.sf.saxon.Controller;
import net.sf.saxon.lib.ResourceRequest;
import net.sf.saxon.trans.XPathException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * At the build only the two readers read: the compiler including a module, and the reader of a module resolving its
 * entities. Every other request is refused, also on the thread that compiles while its compilation is open: what is
 * refused is not opened and is not among the build's reads.
 */
class BuildReadsTest {

    static final String SERIALIZATION = "http://www.w3.org/2010/xslt-xquery-serialization";

    @TempDir Path tmp;
    Flow flow;

    @BeforeEach
    void flow() {
        flow = new Flow(tmp);
        String params = "<serialization-parameters xmlns='" + SERIALIZATION + "'><method value='text'/></serialization-parameters>";
        flow.write("outside-params.xml", params);
        flow.module("inside-params.xml", params);
    }

    @AfterEach
    void close() throws IOException { flow.close(); }

    /**
     * {@code serialize()} with a parameter document in the form Saxon-HE 12.4 acts on: an {@code output:parameter-document}
     * element among the serialization parameters of an element, here made by {@code parse-xml()}.
     */
    static String serializeWithParameterDocument(String target) {
        return "serialize(parse-xml('&lt;a&gt;x&lt;/a&gt;'), parse-xml('&lt;s:serialization-parameters xmlns:s=&quot;" + SERIALIZATION
                + "&quot;&gt;&lt;s:parameter-document value=&quot;" + target + "&quot;/&gt;&lt;/s:serialization-parameters&gt;')/*)";
    }

    /** The targets: the inside file, the outside file, one at the socket. */
    List<String> targets() {
        return List.of("inside-params.xml", flow.root.resolve("outside-params.xml").toUri().toString(), flow.socketUrl("params.xml"));
    }

    @Test
    void aParameterDocumentInAStaticExpressionIsRefusedNotOpenedAndNotAmongTheReads() {
        List<String> wrong = new ArrayList<>();
        for (String target : targets()) {
            String call = serializeWithParameterDocument(target);
            String[] places = {
                    "<xsl:template match='/' use-when=\"" + call + " eq 'x'\">T</xsl:template>",
                    "<xsl:variable name='s' static='yes' select=\"" + call + "\"/><xsl:template match='/'><xsl:value-of select='$s'/></xsl:template>",
                    "<xsl:template match='/'><xsl:sequence _select=\"{" + call + "}\"/></xsl:template>"};
            for (String place : places) {
                flow.reads.clear();
                String m;
                try {
                    m = flow.buildError("x.xsl", FunctionsNotThereTest.stylesheet("3.0", "<xsl:output method='text'/>" + place));
                } catch (AssertionError built) {
                    wrong.add(target + " in " + place + " -> " + built.getMessage());
                    continue;
                }
                if (!m.contains("rail8:///x.xsl " + Flow.READ_REFUSED) || m.contains("params.xml")) wrong.add(target + " in " + place + " -> " + m);
                if (!flow.reads.equals(List.of(flow.dir.resolve("x.xsl")))) wrong.add(target + " in " + place + " -> read " + flow.reads);
            }
        }
        assertTrue(wrong.isEmpty(), wrong.size() + " cases:\n" + String.join("\n", wrong));
        flow.nothingOpened("a parameter document in a static expression");
    }

    @Test
    void aParameterDocumentInAnExpressionOfConstantOperandsDoesNotBuild() {
        List<String> wrong = new ArrayList<>();
        for (String target : targets()) {
            flow.reads.clear();
            String m;
            try {
                m = flow.buildError("c.xsl", FunctionsNotThereTest.stylesheet("3.0", "<xsl:output method='text'/>"
                        + "<xsl:template match='/'><xsl:value-of select=\"" + serializeWithParameterDocument(target) + "\"/></xsl:template>"));
            } catch (AssertionError built) {
                wrong.add(target + " -> " + built.getMessage());
                continue;
            }
            if (!m.contains("rail8:///c.xsl " + Flow.READ_REFUSED) || m.contains("params.xml")) wrong.add(target + " -> " + m);
            if (!flow.reads.equals(List.of(flow.dir.resolve("c.xsl")))) wrong.add(target + " -> read " + flow.reads);
        }
        assertTrue(wrong.isEmpty(), wrong.size() + " cases:\n" + String.join("\n", wrong));
        flow.nothingOpened("a parameter document in an expression of constant operands");
    }

    @Test
    void aRequestOtherThanTheTwoReadersMadeOnTheCompilingThreadIsRefused() {
        flow.module("lib.xsl", "<xsl:stylesheet xmlns:xsl='" + Flow.XSLT + "' version='3.0'><xsl:template name='lib'>lib</xsl:template></xsl:stylesheet>");
        flow.module("main.xsl", "<xsl:stylesheet xmlns:xsl='" + Flow.XSLT + "' version='3.0'><xsl:include href='lib.xsl'/><xsl:output method='text'/>"
                + "<xsl:template match='/'><xsl:call-template name='lib'/></xsl:template></xsl:stylesheet>");
        List<String> answers = new ArrayList<>();
        String outside = flow.root.resolve("outside.xml").toUri().toString();
        StepResources asking = new StepResources(flow.rt.clock(), flow.rt.timer(), flow.rt.ids(), flow.rt.blobs(), flow.rt.hasher(), 65536,
                flow.dir, path -> {
                    if (!path.endsWith("lib.xsl")) return;
                    try {   // the compilation is open on this thread: it is reading lib.xsl
                        flow.config.getCollectionFinder().findCollection(new Controller(flow.config).newXPathContext(), flow.root.toUri().toString());
                        answers.add("a collection was answered");
                    } catch (XPathException refused) {
                        answers.add("collection refused: " + refused.getMessage());
                    }
                    try {
                        ResourceRequest request = new ResourceRequest();
                        request.uri = outside;
                        request.relativeUri = outside;
                        request.nature = ResourceRequest.XML_NATURE;
                        request.purpose = ResourceRequest.ANY_PURPOSE;
                        answers.add("a document was answered: " + flow.config.getResourceResolver().resolve(request));
                    } catch (XPathException refused) {
                        answers.add("document refused: " + refused.getMessage());
                    }
                });
        String m;
        try {
            flow.xslt.create(Flow.step("main.xsl"), asking);
            m = "built";
        } catch (IllegalArgumentException x) {
            m = x.getMessage();
        }
        assertEquals(2, answers.size(), "the reads sink was told of lib.xsl, inside the compilation: " + answers);
        assertTrue(answers.get(0).startsWith("collection refused") && answers.get(1).startsWith("document refused"), answers.toString());
        assertTrue(m.contains("a request for a collection was refused"), "the refusal is final: the build fails: " + m);
        flow.nothingOpened("a request on the compiling thread");
    }

    @Test
    void anIncludeAnImportAndAnEntityReadAndAreRecordedAsBefore() {
        flow.module("lib/inc.xsl", "<xsl:stylesheet xmlns:xsl='" + Flow.XSLT + "' version='3.0'><xsl:template name='inc'>inc</xsl:template></xsl:stylesheet>");
        flow.module("lib/imp.xsl", "<xsl:stylesheet xmlns:xsl='" + Flow.XSLT + "' version='3.0'><xsl:template name='imp'>imp</xsl:template></xsl:stylesheet>");
        flow.module("lib/text.ent", "ent");
        flow.module("main.xsl", "<!DOCTYPE xsl:stylesheet [<!ENTITY e SYSTEM 'lib/text.ent'>]>"
                + "<xsl:stylesheet xmlns:xsl='" + Flow.XSLT + "' version='3.0'><xsl:import href='lib/imp.xsl'/><xsl:include href='lib/inc.xsl'/>"
                + "<xsl:output method='text'/><xsl:template match='/'><xsl:call-template name='inc'/>|<xsl:call-template name='imp'/>|&e;</xsl:template>"
                + "</xsl:stylesheet>");
        assertEquals("inc|imp|ent", flow.run(flow.build("main.xsl")));
        Set<Path> expected = Set.of(flow.dir.resolve("main.xsl"), flow.dir.resolve("lib/inc.xsl"), flow.dir.resolve("lib/imp.xsl"), flow.dir.resolve("lib/text.ent"));
        assertEquals(expected, new HashSet<>(flow.reads));
    }
}
