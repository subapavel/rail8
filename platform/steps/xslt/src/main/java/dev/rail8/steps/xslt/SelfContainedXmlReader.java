package dev.rail8.steps.xslt;

import org.xml.sax.ContentHandler;
import org.xml.sax.DTDHandler;
import org.xml.sax.EntityResolver;
import org.xml.sax.ErrorHandler;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.SAXNotRecognizedException;
import org.xml.sax.SAXNotSupportedException;
import org.xml.sax.XMLReader;
import org.xml.sax.helpers.XMLFilterImpl;

import javax.xml.parsers.ParserConfigurationException;
import javax.xml.parsers.SAXParserFactory;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;

/**
 * The parser of every document the module parses that is not a stylesheet: a message's body and the text given to
 * {@code parse-xml()} and {@code parse-xml-fragment()}. It opens nothing a document names — no file, no connection:
 * <ul>
 *   <li>an external DTD subset and an external parameter entity are not read: the document is parsed as if they
 *       were empty, so a body with a DOCTYPE that names a DTD is still parsed;</li>
 *   <li>a reference to an external general entity, or to an entity the document does not declare itself, fails the
 *       parse; nothing is left out silently.</li>
 * </ul>
 * It is the JDK's own SAX parser with its features for external DTDs and external entities switched off, which a
 * caller cannot switch back on; the parser's limits on entity expansion stay as they are. Its entity resolver refuses
 * every request and cannot be replaced: with those features off the parser makes none. No validation and no XInclude
 * unless the caller asks for them, as with the JDK's parser.
 *
 * <p>One instance serves one parse. It borrows a JDK parser from a pool of at most {@value #POOL_SIZE} the class holds,
 * or makes one from the class's factory when the pool is empty, so no parser implementation is looked up and, while
 * the pool lasts, none is built per parse. After a parse that ended normally the JDK parser goes back to the pool with
 * its handlers cleared and every feature and property this instance set restored; after a parse that failed it is
 * dropped. Once the parse is over every call on this instance is refused.
 */
final class SelfContainedXmlReader implements XMLReader {

    /** The most JDK parsers kept for reuse; more parses at once each make their own. */
    static final int POOL_SIZE = 64;

    /** Each feature the JDK parser keeps at the value given here, whatever a caller asks. */
    static final Map<String, Boolean> LOCKED = Map.of(
            "http://apache.org/xml/features/nonvalidating/load-external-dtd", false,
            "http://xml.org/sax/features/external-general-entities", false,
            "http://xml.org/sax/features/external-parameter-entities", false,
            "http://xml.org/sax/features/use-entity-resolver2", false);

    private static final SAXParserFactory FACTORY = factory();
    private static final BlockingQueue<XMLReader> POOL = new ArrayBlockingQueue<>(POOL_SIZE);
    private static final String LEXICAL_HANDLER = "http://xml.org/sax/properties/lexical-handler";

    /** The borrowed JDK parser; {@code null} once the parse is over. */
    private XMLReader jdk;
    /** The value each feature and property had before this instance first set it. */
    private final Map<String, Boolean> features = new HashMap<>();
    private final Map<String, Object> properties = new HashMap<>();

    SelfContainedXmlReader() {
        XMLReader pooled = POOL.poll();
        jdk = pooled != null ? pooled : fresh();
        jdk.setEntityResolver(NothingOpened.RESOLVER);
        jdk.setContentHandler(new NoSkippedEntity(null));   // a skipped entity fails also when no handler is set
    }

    private static SAXParserFactory factory() {
        SAXParserFactory factory = SAXParserFactory.newDefaultInstance();   // the JDK's own: no lookup of an implementation
        factory.setNamespaceAware(true);
        return factory;
    }

    private static XMLReader fresh() {
        try {
            XMLReader parser = FACTORY.newSAXParser().getXMLReader();
            for (Map.Entry<String, Boolean> f : LOCKED.entrySet()) parser.setFeature(f.getKey(), f.getValue());
            return parser;
        } catch (ParserConfigurationException | SAXException x) {
            throw new IllegalStateException("the JDK's SAX parser cannot be set up: " + x.getMessage(), x);
        }
    }

    /** The JDK parsers in the pool now. */
    static int pooled() { return POOL.size(); }

    private XMLReader jdk() {
        if (jdk == null) throw new IllegalStateException("this reader has parsed its document and takes no further call");
        return jdk;
    }

    /** Does nothing: the resolver is always the one that refuses every request. */
    @Override public void setEntityResolver(EntityResolver resolver) { jdk(); }

    @Override public EntityResolver getEntityResolver() { return jdk().getEntityResolver(); }

    /** Refuses a value other than its own for a feature of {@link #LOCKED}. */
    @Override
    public void setFeature(String name, boolean value) throws SAXNotRecognizedException, SAXNotSupportedException {
        XMLReader parser = jdk();
        Boolean locked = LOCKED.get(name);
        if (locked != null && locked != value) throw new SAXNotSupportedException(name + " stays " + locked);
        if (!features.containsKey(name)) features.put(name, parser.getFeature(name));
        parser.setFeature(name, value);
    }

    @Override public boolean getFeature(String name) throws SAXNotRecognizedException, SAXNotSupportedException { return jdk().getFeature(name); }

    @Override
    public void setProperty(String name, Object value) throws SAXNotRecognizedException, SAXNotSupportedException {
        XMLReader parser = jdk();
        if (!properties.containsKey(name)) properties.put(name, parser.getProperty(name));
        parser.setProperty(name, value);
    }

    @Override public Object getProperty(String name) throws SAXNotRecognizedException, SAXNotSupportedException { return jdk().getProperty(name); }

    /** The handler, or none, gets every event of the document; an entity the parser skipped fails the parse instead. */
    @Override
    public void setContentHandler(ContentHandler handler) {
        jdk().setContentHandler(new NoSkippedEntity(handler));
    }

    @Override
    public ContentHandler getContentHandler() {
        return ((NoSkippedEntity) jdk().getContentHandler()).getContentHandler();
    }

    @Override public void setDTDHandler(DTDHandler handler) { jdk().setDTDHandler(handler); }

    @Override public DTDHandler getDTDHandler() { return jdk().getDTDHandler(); }

    @Override public void setErrorHandler(ErrorHandler handler) { jdk().setErrorHandler(handler); }

    @Override public ErrorHandler getErrorHandler() { return jdk().getErrorHandler(); }

    @Override
    public void parse(InputSource input) throws IOException, SAXException {
        XMLReader parser = jdk();
        jdk = null;
        parser.parse(input);   // a parse that throws leaves the parser out of the pool
        giveBack(parser);
    }

    @Override public void parse(String systemId) throws IOException, SAXException { parse(new InputSource(systemId)); }

    /** {@code parser} back in the pool, as this instance found it; dropped when it cannot be restored or the pool is full. */
    private void giveBack(XMLReader parser) {
        try {
            parser.setContentHandler(null);
            parser.setDTDHandler(null);
            parser.setErrorHandler(null);
            if (!properties.containsKey(LEXICAL_HANDLER)) properties.put(LEXICAL_HANDLER, null);
            for (Map.Entry<String, Object> p : properties.entrySet()) parser.setProperty(p.getKey(), p.getValue());
            for (Map.Entry<String, Boolean> f : features.entrySet()) parser.setFeature(f.getKey(), f.getValue());
        } catch (SAXException | RuntimeException x) {
            return;   // not as it was found: never reused
        }
        POOL.offer(parser);
    }

    /** Refuses every request and never answers {@code null}, which would let the parser open the name itself. */
    static final class NothingOpened implements EntityResolver {

        static final NothingOpened RESOLVER = new NothingOpened();

        private NothingOpened() { }

        @Override
        public InputSource resolveEntity(String publicId, String systemId) throws SAXException {
            throw new SAXException("an external entity or DTD is not read");
        }
    }

    /**
     * Passes every event on, except an entity the parser skipped — an external general entity, or one the document
     * does not declare — which fails the parse.
     */
    private static final class NoSkippedEntity extends XMLFilterImpl {

        NoSkippedEntity(ContentHandler handler) { setContentHandler(handler); }

        @Override
        public void skippedEntity(String name) throws SAXException {
            throw new SAXException("the entity '" + name + "' is external or not declared in the document, and is not read");
        }
    }
}
