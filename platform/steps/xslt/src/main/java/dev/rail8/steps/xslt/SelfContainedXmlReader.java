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
import org.xml.sax.ext.DeclHandler;
import org.xml.sax.ext.LexicalHandler;
import org.xml.sax.helpers.XMLFilterImpl;

import javax.xml.parsers.ParserConfigurationException;
import javax.xml.parsers.SAXParserFactory;
import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;

/**
 * The parser of every document the module parses that is not a stylesheet: a message's body and the text given to
 * {@code parse-xml()} and {@code parse-xml-fragment()}. It opens nothing a document names — no file, no connection:
 * <ul>
 *   <li>a document whose DOCTYPE names an external DTD is parsed as if it named none ({@link ExternalId}): it may use
 *       the predefined entities, character references and the entities its internal subset declares, so such a body
 *       is still parsed; an attribute default or type that only the external DTD gives is not known, and is absent;
 *       when the external ID cannot be set aside the parse fails;</li>
 *   <li>an external parameter entity is not read: the internal subset is parsed as if it were empty;</li>
 *   <li>a reference to an external general entity, or to an entity the document does not declare itself, fails the
 *       parse, in an attribute value as in text; nothing is left out silently. In text, a reference to an external
 *       general entity the document declares is a request to read, refused as such ({@link Refusals}).</li>
 * </ul>
 * It is the JDK's own SAX parser with its features for external DTDs and external entities switched off, and an
 * encoding a document declares looked up only by the standard name the parser itself maps to the JDK's, never as a
 * Java name the search for providers of charsets would be asked for; a caller cannot switch these back; the parser's limits on entity expansion stay as they are. Its entity resolver refuses
 * every request and cannot be replaced: with those features off the parser makes none. No validation and no XInclude
 * unless the caller asks for them, as with the JDK's parser. The system identifier of an unparsed entity or a notation
 * is reported as the document writes it, never made absolute against a base. It parses only the bytes or characters
 * it is handed: a source that only names a file or an address is refused, at both entry points.
 *
 * <p>One instance serves one parse. On the first call that needs one it borrows a JDK parser from a pool of at most
 * {@value #POOL_SIZE} the class holds, or makes one from the class's factory when the pool is empty, so no parser
 * implementation is looked up and, while the pool lasts, none is built per parse; an instance that never needs one,
 * such as one only asked for its resolver, takes nothing from the pool. After a parse that ended normally the JDK parser goes back to the pool with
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
            "http://xml.org/sax/features/use-entity-resolver2", false,
            "http://xml.org/sax/features/resolve-dtd-uris", false,
            "http://apache.org/xml/features/allow-java-encodings", false);

    private static final SAXParserFactory FACTORY = factory();
    private static final BlockingQueue<XMLReader> POOL = new ArrayBlockingQueue<>(POOL_SIZE);
    private static final String LEXICAL_HANDLER = "http://xml.org/sax/properties/lexical-handler";
    private static final String DECLARATION_HANDLER = "http://xml.org/sax/properties/declaration-handler";

    /** The borrowed JDK parser; {@code null} before the first call that needs it and once the parse is over. */
    private XMLReader jdk;
    /** Whether the parse is over. */
    private boolean done;
    /** The value each feature and property had before this instance first set it. */
    private final Map<String, Boolean> features = new HashMap<>();
    private final Map<String, Object> properties = new HashMap<>();
    /** The general entities the document declares external, by name. */
    private final Set<String> external = new HashSet<>();

    SelfContainedXmlReader() { }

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

    private void open() {
        if (done) throw new IllegalStateException("this reader has parsed its document and takes no further call");
    }

    /** The borrowed JDK parser, borrowed now on the first call. */
    private XMLReader jdk() throws SAXNotRecognizedException, SAXNotSupportedException {
        open();
        if (jdk == null) {
            XMLReader pooled = POOL.poll();
            XMLReader parser = pooled != null ? pooled : fresh();
            parser.setEntityResolver(NothingOpened.RESOLVER);
            parser.setContentHandler(new NoSkippedEntity(null, external));   // a skipped entity fails also when no handler is set
            parser.setProperty(LEXICAL_HANDLER, new NoExternalId(null));   // as must an external ID left in place
            parser.setProperty(DECLARATION_HANDLER, new ExternalNames(null, external));
            jdk = parser;
        }
        return jdk;
    }

    /** {@link #jdk()} for the calls whose signature declares no SAX exception, which the JDK parser never throws there. */
    private XMLReader parser() {
        try {
            return jdk();
        } catch (SAXNotRecognizedException | SAXNotSupportedException x) {
            throw new IllegalStateException("the JDK's SAX parser takes no lexical handler: " + x.getMessage(), x);
        }
    }

    /** Does nothing: the resolver is always the one that refuses every request. */
    @Override public void setEntityResolver(EntityResolver resolver) { open(); }

    @Override public EntityResolver getEntityResolver() { open(); return NothingOpened.RESOLVER; }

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

    /** The lexical handler, or none, gets every event; a DOCTYPE that still names an external ID fails the parse instead. */
    @Override
    public void setProperty(String name, Object value) throws SAXNotRecognizedException, SAXNotSupportedException {
        XMLReader parser = jdk();
        if (LEXICAL_HANDLER.equals(name)) {
            if (value != null && !(value instanceof LexicalHandler)) throw new SAXNotSupportedException(name + " takes a LexicalHandler");
            parser.setProperty(name, new NoExternalId((LexicalHandler) value));
            return;
        }
        if (DECLARATION_HANDLER.equals(name)) {
            if (value != null && !(value instanceof DeclHandler)) throw new SAXNotSupportedException(name + " takes a DeclHandler");
            parser.setProperty(name, new ExternalNames((DeclHandler) value, external));
            return;
        }
        if (!properties.containsKey(name)) properties.put(name, parser.getProperty(name));
        parser.setProperty(name, value);
    }

    @Override
    public Object getProperty(String name) throws SAXNotRecognizedException, SAXNotSupportedException {
        Object value = jdk().getProperty(name);
        if (value instanceof ExternalNames names) return names.handler;
        return value instanceof NoExternalId wrapped ? wrapped.handler : value;
    }

    /** The handler, or none, gets every event of the document; an entity the parser skipped fails the parse instead. */
    @Override
    public void setContentHandler(ContentHandler handler) {
        parser().setContentHandler(new NoSkippedEntity(handler, external));
    }

    @Override
    public ContentHandler getContentHandler() {
        return ((NoSkippedEntity) parser().getContentHandler()).getContentHandler();
    }

    @Override public void setDTDHandler(DTDHandler handler) { parser().setDTDHandler(handler); }

    @Override public DTDHandler getDTDHandler() { return parser().getDTDHandler(); }

    @Override public void setErrorHandler(ErrorHandler handler) { parser().setErrorHandler(handler); }

    @Override public ErrorHandler getErrorHandler() { return parser().getErrorHandler(); }

    /** Refuses a source that brings neither bytes nor characters, which the parser would open by its name. */
    @Override
    public void parse(InputSource input) throws IOException, SAXException {
        if (input == null || input.getByteStream() == null && input.getCharacterStream() == null) {
            open();
            done = true;
            throw new SAXException("a source to parse brings neither bytes nor characters, and is not opened");
        }
        XMLReader parser = jdk();
        jdk = null;
        done = true;
        parser.parse(ExternalId.setAside(input));   // a parse that throws leaves the parser out of the pool
        giveBack(parser);
    }

    /** Refuses: a system identifier only names a file or an address, which is not opened. */
    @Override
    public void parse(String systemId) throws SAXException {
        open();
        done = true;
        throw new SAXException("a source to parse brings neither bytes nor characters, and is not opened");
    }

    /** {@code parser} back in the pool, as this instance found it; dropped when it cannot be restored or the pool is full. */
    private void giveBack(XMLReader parser) {
        try {
            parser.setContentHandler(null);
            parser.setDTDHandler(null);
            parser.setErrorHandler(null);
            parser.setProperty(LEXICAL_HANDLER, null);
            parser.setProperty(DECLARATION_HANDLER, null);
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
     * Passes every lexical event on to {@code handler}, if any, except the start of a DOCTYPE that still names an
     * external ID, which fails the parse: the ID could not be set aside, and an entity it would declare is not read.
     */
    private record NoExternalId(LexicalHandler handler) implements LexicalHandler {

        @Override
        public void startDTD(String name, String publicId, String systemId) throws SAXException {
            if (systemId != null) throw new SAXException("the DOCTYPE names an external DTD that could not be set aside unread");
            if (handler != null) handler.startDTD(name, publicId, null);
        }

        @Override public void endDTD() throws SAXException { if (handler != null) handler.endDTD(); }

        @Override public void startEntity(String name) throws SAXException { if (handler != null) handler.startEntity(name); }

        @Override public void endEntity(String name) throws SAXException { if (handler != null) handler.endEntity(name); }

        @Override public void startCDATA() throws SAXException { if (handler != null) handler.startCDATA(); }

        @Override public void endCDATA() throws SAXException { if (handler != null) handler.endCDATA(); }

        @Override
        public void comment(char[] ch, int start, int length) throws SAXException {
            if (handler != null) handler.comment(ch, start, length);
        }
    }

    /**
     * Passes every declaration on to {@code handler}, if any, and keeps in {@code external} the name of each general
     * entity declared external.
     */
    private record ExternalNames(DeclHandler handler, Set<String> external) implements DeclHandler {

        @Override
        public void externalEntityDecl(String name, String publicId, String systemId) throws SAXException {
            if (!name.startsWith("%")) external.add(name);
            if (handler != null) handler.externalEntityDecl(name, publicId, systemId);
        }

        @Override
        public void elementDecl(String name, String model) throws SAXException { if (handler != null) handler.elementDecl(name, model); }

        @Override
        public void attributeDecl(String eName, String aName, String type, String mode, String value) throws SAXException {
            if (handler != null) handler.attributeDecl(eName, aName, type, mode, value);
        }

        @Override
        public void internalEntityDecl(String name, String value) throws SAXException { if (handler != null) handler.internalEntityDecl(name, value); }
    }

    /**
     * Passes every event on, except an entity the parser skipped — an external general entity, or one the document
     * does not declare — which fails the parse: one of {@code external}, the general entities the document declares
     * external, as a refused request to read.
     */
    private static final class NoSkippedEntity extends XMLFilterImpl {

        private final Set<String> external;

        NoSkippedEntity(ContentHandler handler, Set<String> external) {
            this.external = external;
            setContentHandler(handler);
        }

        @Override
        public void skippedEntity(String name) throws SAXException {
            if (external.contains(name)) throw new SAXException(Refusals.refuse(Refusals.Kind.READ).getMessage());
            throw new SAXException("the entity '" + name + "' is external or not declared in the document, and is not read");
        }
    }
}
