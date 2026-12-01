package dev.rail8.steps.xslt;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.xml.sax.Attributes;
import org.xml.sax.EntityResolver;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.ext.DefaultHandler2;
import org.xml.sax.helpers.DefaultHandler;

import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The reader on its own: its resolver, and a JDK parser reused from one parse to the next carrying nothing over. */
class SelfContainedXmlReaderTest {

    /** The names of the elements it saw. */
    static final class Elements extends DefaultHandler {
        final List<String> seen = new ArrayList<>();

        @Override public void startElement(String uri, String local, String qName, Attributes attributes) { seen.add(local); }
    }

    static final String NAMESPACES = "http://xml.org/sax/features/namespaces";

    static InputSource text(String xml) { return new InputSource(new StringReader(xml)); }

    @Test
    void theResolverRefusesEveryRequestAndNeverAnswersNull() {
        EntityResolver resolver = SelfContainedXmlReader.NothingOpened.RESOLVER;
        SAXException file = assertThrows(SAXException.class, () -> resolver.resolveEntity(null, "file:///etc/passwd"));
        assertFalse(file.getMessage().contains("passwd"), "names nothing it was asked for: " + file.getMessage());
        assertThrows(SAXException.class, () -> resolver.resolveEntity("-//x//y", "http://127.0.0.1:9/a.dtd"));
        assertThrows(SAXException.class, () -> resolver.resolveEntity(null, null));
        assertEquals(resolver, new SelfContainedXmlReader().getEntityResolver());
    }

    @Test
    void theResolverCannotBeReplacedNorTheLockedFeaturesSwitchedBackOn(@TempDir Path dir) throws IOException, SAXException {
        Path secret = Files.writeString(dir.resolve("secret.txt"), "SECRET");
        SelfContainedXmlReader reader = new SelfContainedXmlReader();
        reader.setEntityResolver((publicId, systemId) -> null);
        assertSame(SelfContainedXmlReader.NothingOpened.RESOLVER, reader.getEntityResolver(), "the resolver stays");
        for (Map.Entry<String, Boolean> locked : SelfContainedXmlReader.LOCKED.entrySet()) {
            assertEquals(locked.getValue(), reader.getFeature(locked.getKey()), locked.getKey());
            assertThrows(SAXException.class, () -> reader.setFeature(locked.getKey(), !locked.getValue()), locked.getKey());
            reader.setFeature(locked.getKey(), locked.getValue());   // its own value is accepted
        }
        Elements seen = new Elements();
        reader.setContentHandler(seen);
        SAXException x = assertThrows(SAXException.class,
                () -> reader.parse(text("<!DOCTYPE a [<!ENTITY e SYSTEM \"" + secret.toUri() + "\">]><a>&e;</a>")));
        assertEquals(Refusals.Kind.READ.sentence, x.getMessage(), "a declared external entity is a refused request to read");
    }

    @Test
    void aReaderThatNeverParsesTakesNothingFromThePool() throws SAXException, IOException {
        new SelfContainedXmlReader().parse(text("<a/>"));   // at least one parser in the pool
        int before = SelfContainedXmlReader.pooled();
        SelfContainedXmlReader discarded = new SelfContainedXmlReader();
        assertSame(SelfContainedXmlReader.NothingOpened.RESOLVER, discarded.getEntityResolver());
        discarded.setEntityResolver(null);
        assertEquals(before, SelfContainedXmlReader.pooled(), "built, asked for its resolver and dropped: nothing borrowed");
    }

    @Test
    void aCleanParseReturnsItsParserAndAFailedOneDropsIt() throws SAXException, IOException {
        SelfContainedXmlReader clean = new SelfContainedXmlReader();
        clean.getFeature(NAMESPACES);   // the first call that needs a JDK parser borrows one
        int during = SelfContainedXmlReader.pooled();
        clean.parse(text("<a/>"));
        assertEquals(during + 1, SelfContainedXmlReader.pooled(), "back in the pool");
        SelfContainedXmlReader failing = new SelfContainedXmlReader();
        failing.getFeature(NAMESPACES);
        int borrowed = SelfContainedXmlReader.pooled();
        assertEquals(during, borrowed, "the next reader borrows it");
        assertThrows(SAXException.class, () -> failing.parse(text("<a>&undeclared;</a>")));
        assertEquals(borrowed, SelfContainedXmlReader.pooled(), "a parser whose parse failed is not reused");
    }

    @Test
    void aReusedParserCarriesNothingOverAndStillOpensNothing(@TempDir Path dir) throws SAXException, IOException {
        Path secret = Files.writeString(dir.resolve("secret.txt"), "SECRET");
        SelfContainedXmlReader first = new SelfContainedXmlReader();
        Elements firstSeen = new Elements();
        first.setContentHandler(firstSeen);
        first.setErrorHandler(firstSeen);
        first.setDTDHandler(firstSeen);
        first.setProperty("http://xml.org/sax/properties/lexical-handler", new DefaultHandler2());
        first.setFeature("http://xml.org/sax/features/namespace-prefixes", true);
        first.parse(text("<one/>"));
        int pooled = SelfContainedXmlReader.pooled();

        SelfContainedXmlReader second = new SelfContainedXmlReader();
        second.getFeature(NAMESPACES);
        assertEquals(pooled - 1, SelfContainedXmlReader.pooled(), "the second reader reuses the first one's parser");
        assertFalse(second.getFeature("http://xml.org/sax/features/namespace-prefixes"), "a feature the first set is as it was");
        assertNull(second.getContentHandler(), "no handler of the first");
        assertNull(second.getErrorHandler());
        assertNull(second.getDTDHandler());
        assertNull(second.getProperty("http://xml.org/sax/properties/lexical-handler"));
        Elements secondSeen = new Elements();
        second.setContentHandler(secondSeen);
        second.parse(text("<two/>"));
        assertEquals(List.of("one"), firstSeen.seen, "the first handler saw nothing of the second document");
        assertEquals(List.of("two"), secondSeen.seen);

        SelfContainedXmlReader third = new SelfContainedXmlReader();
        assertThrows(SAXException.class, () -> third.parse(text("<!DOCTYPE a [<!ENTITY e SYSTEM \"" + secret.toUri() + "\">]><a>&e;</a>")),
                "a reused parser still refuses an external entity");
    }

    @Test
    void afterItsParseTheReaderRefusesEveryCall() throws SAXException, IOException {
        SelfContainedXmlReader reader = new SelfContainedXmlReader();
        reader.parse(text("<a/>"));
        assertThrows(IllegalStateException.class, () -> reader.parse(text("<a/>")));
        assertThrows(IllegalStateException.class, () -> reader.setContentHandler(new DefaultHandler()));
        assertThrows(IllegalStateException.class, () -> reader.setErrorHandler(new DefaultHandler()));
        assertThrows(IllegalStateException.class, () -> reader.setDTDHandler(new DefaultHandler()));
        assertThrows(IllegalStateException.class, () -> reader.setFeature("http://xml.org/sax/features/namespaces", true));
        assertThrows(IllegalStateException.class, () -> reader.getFeature("http://xml.org/sax/features/namespaces"));
        assertThrows(IllegalStateException.class, () -> reader.setProperty("http://xml.org/sax/properties/lexical-handler", null));
        assertThrows(IllegalStateException.class, reader::getContentHandler);
        assertThrows(IllegalStateException.class, () -> reader.setEntityResolver(null));
        SelfContainedXmlReader failed = new SelfContainedXmlReader();
        assertThrows(SAXException.class, () -> failed.parse(text("<open>")));
        assertThrows(IllegalStateException.class, () -> failed.parse(text("<a/>")), "also after a parse that failed");
        assertTrue(SelfContainedXmlReader.POOL_SIZE > 0);
    }
}
