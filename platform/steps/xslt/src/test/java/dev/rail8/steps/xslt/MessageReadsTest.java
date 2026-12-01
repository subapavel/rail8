package dev.rail8.steps.xslt;

import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.Stage;
import io.vertx.core.buffer.Buffer;
import net.sf.saxon.Controller;
import net.sf.saxon.lib.Logger;
import net.sf.saxon.lib.ResourceRequest;
import net.sf.saxon.lib.StandardLogger;
import net.sf.saxon.trans.XPathException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * At a message nothing reads. A refused request ends the step's message when the processor returns, with a result or
 * with an error, even when the stylesheet caught it; nothing the module's resolver has behind it is asked, no result
 * is delivered, and the failure's text is a fixed sentence: no target, no expression. A request made straight to the
 * resolver or to the finder is refused at any time, on any thread.
 */
class MessageReadsTest {

    @TempDir Path tmp;
    Flow flow;

    @BeforeEach
    void flow() {
        flow = new Flow(tmp);
        String params = "<serialization-parameters xmlns='" + BuildReadsTest.SERIALIZATION + "'><method value='text'/></serialization-parameters>";
        flow.write("outside-params.xml", params);
        flow.module("inside-params.xml", params);
    }

    @AfterEach
    void close() throws IOException { flow.close(); }

    List<String> targets() {
        return List.of(flow.dir.resolve("inside-params.xml").toUri().toString(), flow.root.resolve("outside-params.xml").toUri().toString(),
                flow.socketUrl("params.xml"));
    }

    /** The parameters of {@code serialize()} naming the target the expression {@code target} gives. */
    static String serializeWithParameterDocument(String target, boolean inXml) {
        String quote = inXml ? "&quot;" : "\"";
        String lt = inXml ? "&lt;" : "<";
        return "serialize(parse-xml('" + lt + "a>x" + lt + "/a>'), parse-xml(concat('" + lt + "s:serialization-parameters xmlns:s=" + quote
                + BuildReadsTest.SERIALIZATION + quote + ">" + lt + "s:parameter-document value=" + quote + "', " + target + ", '" + quote + "/>"
                + lt + "/s:serialization-parameters>'))/*)";
    }

    Envelope message(String target) {
        return flow.rt.ingress("f", Headers.empty(), Buffer.buffer("<Invoice><Id>4711</Id><Target>" + target + "</Target></Invoice>"));
    }

    void refused(XmlException failed, String target, String expression, List<String> wrong, String what) {
        String m = failed.getMessage();
        if (!m.contains(Flow.READ_REFUSED)) wrong.add(what + " -> not the fixed sentence: " + m);
        if (m.contains(target) || m.contains("params.xml") || m.contains(expression) || m.contains("parameter-document")) {
            wrong.add(what + " -> names the target or the expression: " + m);
        }
    }

    @Test
    void aParameterDocumentAtAMessageFailsTheStepWithAFixedSentenceAndAsksNothingBehindTheResolver() {
        List<String> wrong = new ArrayList<>();
        int n = 0;
        for (String target : targets()) {
            for (String written : new String[] {"'" + target + "'", "string(/Invoice/Target)"}) {
                String call = serializeWithParameterDocument(written, true);
                String[] bodies = {
                        "<xsl:template match='/'><xsl:value-of select=\"" + call + "\"/></xsl:template>",
                        "<xsl:template match='/'><xsl:try><xsl:value-of select=\"" + call + "\"/>"
                                + "<xsl:catch>caught: <xsl:value-of select='$err:description' xmlns:err='http://www.w3.org/2005/xqt-errors'/></xsl:catch>"
                                + "</xsl:try></xsl:template>"};
                for (String body : bodies) {
                    String path = "m" + n++ + ".xsl";
                    flow.module(path, FunctionsNotThereTest.stylesheet("3.0", "<xsl:output method='text'/>" + body));
                    Stage stage = flow.build(path);
                    try {
                        String out = stage.apply(message(target), e -> e).body().whole().toString();
                        wrong.add(path + " (" + written + ") -> a result was delivered: " + out);
                    } catch (XmlException failed) {
                        refused(failed, target, written, wrong, path + " (" + written + ")");
                    }
                }
                String expression = serializeWithParameterDocument(written, false);
                Function<Envelope, Optional<String>> value = flow.xpath.value(expression, flow.resources());
                try {
                    wrong.add("expression (" + written + ") -> a value: " + value.apply(message(target)));
                } catch (XmlException failed) {
                    refused(failed, target, written, wrong, "expression (" + written + ")");
                }
            }
        }
        assertTrue(wrong.isEmpty(), wrong.size() + " cases:\n" + String.join("\n", wrong));
        flow.nothingOpened("a parameter document at a message");
    }

    ResourceRequest request(String target, String nature) {
        ResourceRequest request = new ResourceRequest();
        request.uri = target;
        request.relativeUri = target;
        request.nature = nature;
        request.purpose = ResourceRequest.ANY_PURPOSE;
        return request;
    }

    /** Every request straight to the resolver and to the finder is refused. */
    void straightRequestsRefused(String when) {
        for (String target : targets()) {
            for (String nature : new String[] {ResourceRequest.XML_NATURE, ResourceRequest.XSLT_NATURE, ResourceRequest.TEXT_NATURE}) {
                assertThrows(XPathException.class, () -> flow.config.getResourceResolver().resolve(request(target, nature)), when + ": " + nature + " " + target);
            }
        }
        assertThrows(XPathException.class, () -> flow.config.getCollectionFinder()
                .findCollection(new Controller(flow.config).newXPathContext(), flow.root.toUri().toString()), when + ": a collection");
        assertThrows(XPathException.class, () -> flow.config.getCollectionFinder()
                .findCollection(new Controller(flow.config).newXPathContext(), null), when + ": the default collection");
    }

    @Test
    void aRequestStraightToTheResolverOrTheFinderIsRefusedAtAnyTimeOnAnyThread() throws Exception {
        straightRequestsRefused("before any build");
        flow.module("ok.xsl", FunctionsNotThereTest.stylesheet("3.0", "<xsl:output method='text'/><xsl:template match='/'>"
                + "<xsl:value-of select=\"trace(/Invoice/Id, 'running')\"/></xsl:template>"));
        Stage ok = flow.build("ok.xsl");
        straightRequestsRefused("after a build");
        assertEquals("4711", flow.run(ok));
        straightRequestsRefused("after a message");
        flow.module("fails.xsl", FunctionsNotThereTest.stylesheet("3.0", "<xsl:output method='text'/><xsl:template match='/'>"
                + "<xsl:value-of select=\"" + serializeWithParameterDocument("'" + targets().get(1) + "'", true) + "\"/></xsl:template>"));
        Stage fails = flow.build("fails.xsl");
        flow.failure(fails);
        straightRequestsRefused("after a failed message");

        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Logger held = new StandardLogger() {
            @Override
            public void println(String message, int severity) {
                running.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException x) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        flow.config.setLogger(held);
        CompletableFuture<String> step = CompletableFuture.supplyAsync(() -> flow.run(ok));
        assertTrue(running.await(10, TimeUnit.SECONDS), "the step reached trace()");
        try {
            straightRequestsRefused("on another thread while a step runs");
        } finally {
            release.countDown();
        }
        assertEquals("4711", step.get(10, TimeUnit.SECONDS), "the step that ran meanwhile is not touched by refusals on another thread");
        flow.nothingOpened("requests straight to the resolver and the finder");
    }

    /**
     * {@code parse-xml()} of a text that declares an external entity and refers to it fails the message with the fixed
     * sentence, also when the stylesheet catches it; a text that is not well-formed is an error the stylesheet catches.
     */
    @Test
    void anExternalEntityInTheTextOfParseXmlIsARequestToReadThatACatchDoesNotEnd() {
        String outside = flow.root.resolve("outside.xml").toUri().toString();
        flow.module("entity.xsl", FunctionsNotThereTest.stylesheet("3.0", "<xsl:output method='text'/><xsl:template match='/'><xsl:try>"
                + "<xsl:value-of select='parse-xml(string(/Invoice/Target))'/><xsl:catch>caught</xsl:catch></xsl:try></xsl:template>"));
        Stage stage = flow.build("entity.xsl");
        List<String> wrong = new ArrayList<>();
        for (String text : List.of("<!DOCTYPE a [<!ENTITY e SYSTEM '" + outside + "'>]><a>&e;</a>",
                "<!DOCTYPE a [<!ENTITY e PUBLIC 'p' '" + flow.socketUrl("e") + "'>]><a>x&e;</a>")) {
            Envelope e = flow.rt.ingress("f", Headers.empty(), Buffer.buffer("<Invoice><Target>" + text.replace("&", "&amp;").replace("<", "&lt;")
                    + "</Target></Invoice>"));
            try {
                wrong.add(text + " -> a result was delivered: " + stage.apply(e, x -> x).body().whole());
            } catch (XmlException failed) {
                refused(failed, outside, text, wrong, text);
            }
        }
        Envelope malformed = flow.rt.ingress("f", Headers.empty(), Buffer.buffer("<Invoice><Target>&lt;a></Target></Invoice>"));
        assertEquals("caught", stage.apply(malformed, x -> x).body().whole().toString(), "a text that is not well-formed is caught");
        assertTrue(wrong.isEmpty(), wrong.size() + " cases:\n" + String.join("\n", wrong));
        flow.nothingOpened("an external entity of parse-xml()");
    }
}
