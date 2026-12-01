package dev.rail8.steps.xslt;

import com.sun.net.httpserver.HttpServer;
import dev.rail8.api.Envelope;
import dev.rail8.api.Expressions;
import dev.rail8.api.Fault;
import dev.rail8.api.Headers;
import dev.rail8.api.StepConfig;
import dev.rail8.api.StepResources;
import dev.rail8.testkit.FakeRuntime;
import io.vertx.core.buffer.Buffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.xml.sax.InputSource;

import java.io.IOException;
import java.io.StringReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The parser of a message's body and of {@code parse-xml()} reads the text it is given and nothing else: an external
 * DTD is skipped unread, an external or undeclared entity fails the parse, no file is opened and no connection is made.
 * The URLs point at an HTTP server on the loopback address that counts every request it gets and answers each with
 * text that would be visible in the result.
 */
class SelfContainedParserTest {

    static final String SECRET = "SECRET-OF-THE-NODE";

    final FakeRuntime rt = FakeRuntime.create();
    final SaxonXml xml = new SaxonXml();
    final Expressions xpath = xml.languages().get(0);
    final StepResources res = new StepResources(rt.clock(), rt.timer(), rt.ids(), rt.blobs(), rt.hasher(), 65536, Path.of(""));

    HttpServer server;
    final AtomicInteger requests = new AtomicInteger();

    @BeforeEach
    void serve() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            byte[] answer = ("<!ENTITY fromDtd \"" + SECRET + "\">").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, answer.length);
            exchange.getResponseBody().write(answer);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stop() { server.stop(0); }

    String url(String path) { return "http://127.0.0.1:" + server.getAddress().getPort() + "/" + path; }

    Envelope body(String text) { return rt.ingress("f", Headers.empty(), Buffer.buffer(text)); }

    Optional<String> text(Envelope e) { return xpath.value("string(/a)", res).apply(e); }

    /** The body fails as malformed, and nothing it named reached the result or the fault. */
    void malformed(Envelope e) {
        XmlException x = assertThrows(XmlException.class, () -> text(e));
        assertEquals(Fault.Kind.MALFORMED, x.kind(), x.getMessage());
        assertNothingLeaked(x);
    }

    static void assertNothingLeaked(Throwable x) {
        for (Throwable t = x; t != null; t = t.getCause()) {
            assertFalse(String.valueOf(t.getMessage()).contains(SECRET), "what was named is in no fault: " + t.getMessage());
        }
    }

    @Test
    void aBodyNamingALocalFileAsAnExternalEntityIsMalformedAndTheFileIsNotRead(@TempDir Path dir) throws IOException {
        Path secret = Files.writeString(dir.resolve("secret.txt"), SECRET);
        malformed(body("<!DOCTYPE a [<!ENTITY e SYSTEM \"" + secret.toUri() + "\">]><a>&e;</a>"));
        malformed(body("<!DOCTYPE a [<!ENTITY e SYSTEM \"secret.txt\">]><a>&e;</a>"));
        malformed(body("<!DOCTYPE a [<!ENTITY e PUBLIC \"-//x//y\" \"" + secret.toUri() + "\">]><a>&e;</a>"));
    }

    @Test
    void aBodyNamingAUrlAsAnExternalEntityIsMalformedAndNoConnectionIsMade() {
        malformed(body("<!DOCTYPE a [<!ENTITY e SYSTEM \"" + url("entity") + "\">]><a>&e;</a>"));
        assertEquals(0, requests.get(), "no request reached the server");
    }

    @Test
    void anExternalDtdNamedByFileIsSkippedUnreadAndTheBodyIsParsed(@TempDir Path dir) throws IOException {
        Path notADtd = Files.writeString(dir.resolve("not-a.dtd"), "this file is no DTD <\n");   // a parser that read it would fail on it
        assertEquals(Optional.of("ok"), text(body("<!DOCTYPE a SYSTEM \"" + notADtd.toUri() + "\"><a>ok</a>")));
        assertEquals(Optional.of("ok"), text(body("<!DOCTYPE a PUBLIC \"-//x//y\" \"" + notADtd.toUri() + "\"><a>ok</a>")));
        assertEquals(Optional.of("ok"), text(body("<!DOCTYPE a [<!ENTITY % p SYSTEM \"" + notADtd.toUri() + "\"> %p;]><a>ok</a>")),
                "an external parameter entity is not read either");
    }

    @Test
    void anExternalDtdNamedByUrlIsSkippedWithoutAConnectionAndTheBodyIsParsed() {
        assertEquals(Optional.of("ok"), text(body("<!DOCTYPE a SYSTEM \"" + url("a.dtd") + "\"><a>ok</a>")));
        assertEquals(Optional.of("ok"), text(body("<!DOCTYPE a [<!ENTITY % p SYSTEM \"" + url("p.dtd") + "\"> %p;]><a>ok</a>")));
        assertEquals(0, requests.get(), "no request reached the server");
    }

    @Test
    void anEntityDeclaredOnlyInTheSkippedExternalDtdFailsTheParse(@TempDir Path dir) throws IOException {
        Path dtd = Files.writeString(dir.resolve("a.dtd"), "<!ENTITY fromDtd \"" + SECRET + "\">");
        malformed(body("<!DOCTYPE a SYSTEM \"" + dtd.toUri() + "\"><a>&fromDtd;</a>"));
        malformed(body("<!DOCTYPE a SYSTEM \"" + url("a.dtd") + "\"><a>&fromDtd;</a>"));
        malformed(body("<!DOCTYPE a [<!ENTITY % p SYSTEM \"" + url("p.dtd") + "\"> %p;]><a>&fromDtd;</a>"));
        malformed(body("<a>&undeclared;</a>"));
        assertEquals(0, requests.get(), "no request reached the server");
    }

    /** The value of the root's attribute {@code b}. */
    Optional<String> attribute(Envelope e) { return xpath.value("string(/a/@b)", res).apply(e); }

    @Test
    void anUndeclaredEntityInAnAttributeOfABodyNamingAnExternalDtdFailsTheParse() {
        XmlException x = assertThrows(XmlException.class,
                () -> attribute(body("<!DOCTYPE a SYSTEM \"" + url("a.dtd") + "\"><a b='x&ent;y'/>")));
        assertEquals(Fault.Kind.MALFORMED, x.kind(), x.getMessage());
        malformed(body("<!DOCTYPE a PUBLIC \"-//x//y\" \"" + url("a.dtd") + "\"><a b='x&fromDtd;y'>ok</a>"));
        malformed(body("<!DOCTYPE a SYSTEM \"" + url("a.dtd") + "\" [<!ENTITY i \"inner\">]><a b='&i;&ent;'>ok</a>"));
        malformed(body("<!DOCTYPE a SYSTEM \"" + url("a.dtd") + "\"><a><c b='&ent;'/>ok</a>"));
        assertEquals(0, requests.get(), "no request reached the server");
    }

    @Test
    void anEntityOfTheInternalSubsetThatRefersToAnUndeclaredOneFailsTheParse() {
        String dtd = "<!DOCTYPE a SYSTEM \"" + url("a.dtd") + "\" [<!ENTITY i \"in&ent;ner\">]>";
        malformed(body(dtd + "<a>&i;</a>"));
        malformed(body(dtd + "<a b='&i;'>ok</a>"));
        assertEquals(0, requests.get(), "no request reached the server");
    }

    @Test
    void aBodyNamingAnExternalDtdThatUsesOnlyWhatItDeclaresItselfIsParsed() {
        String dtd = "<!DOCTYPE a SYSTEM \"" + url("a.dtd") + "\" [<!ENTITY i \"inner\"><!ATTLIST a d CDATA 'given'>]>";
        Envelope e = body(dtd + "<a b='&lt;&amp;&gt;&quot;&apos;&#65;&#x42;&i;'>&i;&amp;&#67;</a>");
        assertEquals(Optional.of("<&>\"'ABinner"), attribute(e));
        assertEquals(Optional.of("inner&C"), text(e));
        assertEquals(Optional.of("given"), xpath.value("string(/a/@d)", res).apply(e), "a default of the internal subset");
        assertEquals(Optional.of(""), xpath.value("string(/a/@fromDtd)", res).apply(
                body("<!DOCTYPE a SYSTEM \"" + url("a.dtd") + "\"><a>ok</a>")),
                "a default only the skipped external subset could give is absent");
        assertEquals(Optional.of("&ent;ok"), text(body("<!DOCTYPE a SYSTEM \"" + url("a.dtd") + "\"><a><![CDATA[&ent;]]><!-- &ent; -->ok</a>")),
                "text that only looks like a reference is no reference");
        assertEquals(0, requests.get(), "no request reached the server");
    }

    @Test
    void anUndeclaredEntityAfterAParameterEntityReferenceInTheInternalSubsetFailsTheParse() {
        String dtd = "<!DOCTYPE a [<!ENTITY % p SYSTEM \"" + url("p.dtd") + "\"> %p;]>";
        malformed(body(dtd + "<a b='x&fromDtd;y'>ok</a>"));
        malformed(body(dtd + "<a>&fromDtd;</a>"));
        assertEquals(0, requests.get(), "no request reached the server");
    }

    @Test
    void aBodyWithAnEntityOfItsOwnInternalSubsetIsParsed() {
        assertEquals(Optional.of("inner"), text(body("<!DOCTYPE a [<!ENTITY i \"inner\">]><a>&i;</a>")));
        assertEquals(Optional.of("x"), text(body("<!DOCTYPE a><a>x</a>")), "a DOCTYPE alone");
        assertEquals(Optional.of("plain"), text(body("<a>plain</a>")));
    }

    @Test
    void theParsersOwnLimitOnEntityExpansionStaysOn() {
        StringBuilder doctype = new StringBuilder("<!DOCTYPE a [<!ENTITY l0 \"lol\">");
        for (int i = 1; i <= 10; i++) {
            doctype.append("<!ENTITY l").append(i).append(" \"").append(("&l" + (i - 1) + ";").repeat(10)).append("\">");
        }
        XmlException x = assertThrows(XmlException.class, () -> text(body(doctype + "]><a>&l10;</a>")));
        assertEquals(Fault.Kind.MALFORMED, x.kind(), x.getMessage());
    }

    /** {@code text} as the string content of the body's root, so that an XPath can hand it to {@code parse-xml()}. */
    Envelope carrying(String text) {
        return body("<doc>" + text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;") + "</doc>");
    }

    Optional<String> parsed(Envelope e) { return xpath.value("string(parse-xml(string(/doc))/a)", res).apply(e); }

    void refusedByParseXml(Envelope e) {
        XmlException x = assertThrows(XmlException.class, () -> parsed(e));
        assertEquals(Fault.Kind.INTERNAL, x.kind(), x.getMessage());
        assertNothingLeaked(x);
    }

    @Test
    void parseXmlReadsNothingOutsideTheTextItIsGiven(@TempDir Path dir) throws IOException {
        Path secret = Files.writeString(dir.resolve("secret.txt"), SECRET);
        Path notADtd = Files.writeString(dir.resolve("not-a.dtd"), "this file is no DTD <\n");
        refusedByParseXml(carrying("<!DOCTYPE a [<!ENTITY e SYSTEM \"" + secret.toUri() + "\">]><a>&e;</a>"));
        refusedByParseXml(carrying("<!DOCTYPE a [<!ENTITY e SYSTEM \"" + url("entity") + "\">]><a>&e;</a>"));
        refusedByParseXml(carrying("<!DOCTYPE a SYSTEM \"" + url("a.dtd") + "\"><a>&fromDtd;</a>"));
        assertEquals(Optional.of("ok"), parsed(carrying("<!DOCTYPE a SYSTEM \"" + notADtd.toUri() + "\"><a>ok</a>")));
        assertEquals(Optional.of("ok"), parsed(carrying("<!DOCTYPE a SYSTEM \"" + url("a.dtd") + "\"><a>ok</a>")));
        assertEquals(Optional.of("inner"), parsed(carrying("<!DOCTYPE a [<!ENTITY i \"inner\">]><a>&i;</a>")));
        assertEquals(0, requests.get(), "no request reached the server");
    }

    @Test
    void parseXmlFailsOnAnUndeclaredEntityInAnAttributeOfATextNamingAnExternalDtd() {
        Envelope e = carrying("<!DOCTYPE a SYSTEM \"" + url("a.dtd") + "\"><a b='x&ent;y'/>");
        XmlException x = assertThrows(XmlException.class, () -> xpath.value("string(parse-xml(string(/doc))/a/@b)", res).apply(e));
        assertEquals(Fault.Kind.INTERNAL, x.kind(), x.getMessage());
        assertEquals(0, requests.get(), "no request reached the server");
    }

    @Test
    void parseXmlFragmentTakesNoReaderFromThePool() throws Exception {
        Envelope e = carrying("<a>one</a><a>two</a>");
        assertEquals(Optional.of("<a>one</a><a>two</a>"), xpath.value("string(/doc)", res).apply(e));   // the body parsed once
        List<SelfContainedXmlReader> readers = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            SelfContainedXmlReader r = new SelfContainedXmlReader();
            r.getFeature("http://xml.org/sax/features/namespaces");   // each borrows its own JDK parser
            readers.add(r);
        }
        for (SelfContainedXmlReader r : readers) r.parse(new InputSource(new StringReader("<a/>")));
        int before = SelfContainedXmlReader.pooled();
        assertTrue(before >= 4, "the pool holds parsers to take: " + before);
        for (int i = 0; i < 4; i++) {
            assertEquals(Optional.of("2"), xpath.value("string(count(parse-xml-fragment(string(/doc))/a))", res).apply(e));
        }
        assertEquals(before, SelfContainedXmlReader.pooled(), "no JDK parser taken and kept");
    }

    /** No part of the node's working directory is in {@code x} or its causes. */
    static void assertNoWorkingDirectory(Throwable x) {
        String cwd = Path.of("").toAbsolutePath().toString();
        for (Throwable t = x; t != null; t = t.getCause()) {
            assertFalse(String.valueOf(t.getMessage()).contains(cwd), "no directory of the node in: " + t.getMessage());
        }
    }

    @Test
    void theFailureOfParseXmlAndParseXmlFragmentNamesNoDirectoryOfTheNode() {
        Envelope bad = carrying("<a>&ent;</a>");
        for (String function : List.of("parse-xml", "parse-xml-fragment")) {
            XmlException x = assertThrows(XmlException.class,
                    () -> xpath.value("string(" + function + "(string(/doc)))", res).apply(bad), function);
            assertEquals(Fault.Kind.INTERNAL, x.kind(), x.getMessage());
            assertNoWorkingDirectory(x);
        }
    }

    @Test
    void anXpathHasABaseUriThatNamesNoDirectoryOfTheNode() {
        Envelope e = body("<a/>");
        assertEquals(Optional.of(XPathExpressions.BASE_URI.toString()), xpath.value("static-base-uri()", res).apply(e));
        XmlException resolved = assertThrows(XmlException.class, () -> xpath.value("resolve-uri('target/x.xml')", res).apply(e),
                "a relative URI does not resolve against it");
        assertNoWorkingDirectory(resolved);
    }

    @Test
    void theStepParsesTheBodyWithTheSameParser(@TempDir Path dir) throws IOException {
        Path secret = Files.writeString(dir.resolve("secret.txt"), SECRET);
        Files.writeString(dir.resolve("copy.xsl"), "<xsl:stylesheet version=\"3.0\" xmlns:xsl=\"http://www.w3.org/1999/XSL/Transform\">"
                + "<xsl:output method=\"text\"/><xsl:template match=\"/\"><xsl:value-of select=\"/a\"/></xsl:template></xsl:stylesheet>");
        StepResources flow = new StepResources(rt.clock(), rt.timer(), rt.ids(), rt.blobs(), rt.hasher(), 65536, dir);
        var stage = xml.steps().get(0).create(new StepConfig(2, "xslt", "copy", false, Map.of("stylesheet", "copy.xsl")), flow);
        XmlException x = assertThrows(XmlException.class,
                () -> stage.apply(body("<!DOCTYPE a [<!ENTITY e SYSTEM \"" + secret.toUri() + "\">]><a>&e;</a>"), e -> e));
        assertEquals(Fault.Kind.MALFORMED, x.kind(), x.getMessage());
        assertNothingLeaked(x);
        Envelope out = stage.apply(body("<!DOCTYPE a SYSTEM \"" + url("a.dtd") + "\"><a>ok</a>"), e -> e);
        assertTrue(out.body().whole().toString().contains("ok"));
        assertEquals(0, requests.get(), "no request reached the server");
    }
}
