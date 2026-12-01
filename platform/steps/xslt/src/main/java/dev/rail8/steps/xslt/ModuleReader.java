package dev.rail8.steps.xslt;

import net.sf.saxon.event.ProxyReceiver;
import net.sf.saxon.event.Receiver;
import net.sf.saxon.event.ReceivingContentHandler;
import net.sf.saxon.expr.Expression;
import net.sf.saxon.expr.StaticContext;
import net.sf.saxon.expr.StringLiteral;
import net.sf.saxon.om.NamespaceUri;
import net.sf.saxon.style.AttributeValueTemplate;
import net.sf.saxon.style.UseWhenFilter;
import net.sf.saxon.style.UseWhenStaticContext;
import net.sf.saxon.trans.XPathException;
import net.sf.saxon.tree.AttributeLocation;
import net.sf.saxon.value.DateTimeValue;
import org.xml.sax.Attributes;
import org.xml.sax.ContentHandler;
import org.xml.sax.EntityResolver;
import org.xml.sax.InputSource;
import org.xml.sax.Locator;
import org.xml.sax.SAXException;
import org.xml.sax.SAXNotSupportedException;
import org.xml.sax.ext.EntityResolver2;
import org.xml.sax.helpers.AttributesImpl;
import org.xml.sax.helpers.NamespaceSupport;
import org.xml.sax.helpers.XMLFilterImpl;

import javax.xml.parsers.ParserConfigurationException;
import javax.xml.parsers.SAXParserFactory;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The parser of every stylesheet module: the JDK's own SAX parser behind a check of each module as the compiler
 * receives it, the principal module, every included and imported one and what their entities bring in alike, before
 * the processor discards anything.
 * <ul>
 *   <li>It parses only the bytes or characters it is handed: a source that only names a file or an address is
 *       refused, at both entry points. An encoding a module or an entity declares is looked up only by the standard
 *       name the parser itself maps to the JDK's, never as a Java name the search for providers would be asked for.</li>
 *   <li>An entity is read through the compilation open on the thread ({@link BuildScope#read}), from the module or
 *       entity that names it; without a compilation every entity is refused. Its resolver cannot be replaced.</li>
 *   <li>The {@code href} of {@code xsl:include} and {@code xsl:import} reaches the processor as a token of its own
 *       ({@link #REFERENCE}), different for each, and a shadow {@code _href} as a shadow that gives such a token; the
 *       compilation keeps the reference under it ({@link BuildScope#reference}). So the processor makes no key of what
 *       the module wrote or its shadow computed, and reads no module again for another reference: the resolver decides
 *       the reference as written, from the module that writes it. One under a base that {@code xml:base} changed is refused
 *       here, before the processor resolves that base.</li>
 *   <li>The outermost element is an element of the XSLT namespace; an XSLT element is on {@link Allowed#ELEMENTS},
 *       and each attribute of no namespace it holds, also as a shadow attribute, is one {@link Allowed#attribute} gives
 *       it, and it holds no attribute of the XSLT namespace; an element outside that namespace holds only the attributes
 *       of the XSLT namespace that {@link Allowed#literalAttribute} gives, also as shadow attributes; no element or
 *       attribute of a namespace of the vendor. An attribute of {@code xsl:output} in a namespace is a serialization
 *       parameter off the list.</li>
 *   <li>An element that carries {@code use-when} (on an XSLT element, also its shadow {@code _use-when}), and everything inside it, is read as text: every attribute of an XSLT
 *       element, and what stands in curly brackets in any other attribute and in text. There a name followed by
 *       {@code (} or by {@code #} and a number is refused when it names a function in a namespace of the standard's
 *       functions that the stylesheet's list does not name, with that number of arguments when one is written, a name of a namespace of the vendor, or a prefix that is not
 *       declared; XPath's own words written with a parenthesis are not function names.</li>
 * </ul>
 * Before the first element it fixes the clock the processor evaluates the module's static expressions with at one
 * instant in UTC ({@link #STATIC_INSTANT}); when it cannot, the module is not built.
 * A refusal is recorded in the compilation and fails the parse. One instance serves one parse.
 */
final class ModuleReader extends XMLFilterImpl implements EntityResolver2 {

    private static final SAXParserFactory FACTORY = factory();

    /** Each feature the JDK parser keeps at the value given here, whatever a caller asks. */
    private static final Map<String, Boolean> LOCKED = Map.of(
            "http://xml.org/sax/features/use-entity-resolver2", true,
            "http://apache.org/xml/features/xinclude", false,
            "http://apache.org/xml/features/allow-java-encodings", false);

    /** XPath's own words that may stand before a parenthesis: node tests, type names, keywords and operators. */
    private static final Set<String> WORDS = Set.of("attribute", "comment", "document-node", "element", "empty-sequence", "function", "if",
            "item", "map", "namespace-node", "node", "processing-instruction", "schema-attribute", "schema-element", "switch", "text",
            "typeswitch", "array", "and", "or", "div", "idiv", "mod", "union", "intersect", "except", "return", "then", "else", "in",
            "satisfies", "to", "eq", "ne", "lt", "le", "gt", "ge", "is", "as", "of", "cast", "castable", "treat", "instance", "let", "for",
            "some", "every");

    private static final String NCNAME = "[\\p{L}_][\\p{L}\\p{N}._\\-]*";
    /**
     * A variable's name with its {@code $}, which {@link #names} passes over, or a name, prefixed, braced or plain,
     * whose following text {@link #names} reads.
     */
    private static final Pattern CALL = Pattern.compile("(\\$\\s*(?:Q\\{[^{}]*\\}" + NCNAME + "|(?:" + NCNAME + ":)?" + NCNAME + "))"
            + "|(?<![\\p{L}\\p{N}_$:}])(Q\\{([^{}]*)\\}(" + NCNAME + ")|(?:(" + NCNAME + "):)?(" + NCNAME + "))");

    private static final String OUTERMOST = "has an outermost element that is not an XSLT element";

    private final NamespaceSupport namespaces = new NamespaceSupport();
    private Locator locator;
    private int depth;
    /** The depth of the outermost element under {@code use-when} being read as text; 0 when none is. */
    private int textFrom;
    private final StringBuilder text = new StringBuilder();
    private boolean contextPushed;
    private boolean done;
    /** For each open element: the module or entity it stands in, by spelling, and its base, {@code null} when not a URI. */
    private final Deque<String[]> bases = new ArrayDeque<>();

    /**
     * The start of every module reference the processor gets: the prefix and a number of its own, the reference itself
     * kept by the compilation under that token. A written {@code href} is the token; a shadow {@code _href} becomes a
     * shadow that gives the token, and the reference its module wrote is computed, then kept, when the processor
     * evaluates it ({@link #shadowed}).
     */
    static final String REFERENCE = "rail8-reference:";
    static final AtomicLong REFERENCES = new AtomicLong();
    private static final String XML = "http://www.w3.org/XML/1998/namespace";

    ModuleReader() {
        try {
            setParent(FACTORY.newSAXParser().getXMLReader());
            for (Map.Entry<String, Boolean> f : LOCKED.entrySet()) getParent().setFeature(f.getKey(), f.getValue());
        } catch (ParserConfigurationException | SAXException x) {
            throw new IllegalStateException("the JDK's SAX parser cannot be set up: " + x.getMessage(), x);
        }
        super.setEntityResolver(this);
    }

    private static SAXParserFactory factory() {
        SAXParserFactory factory = SAXParserFactory.newDefaultInstance();   // the JDK's own: no lookup of an implementation
        factory.setNamespaceAware(true);
        return factory;
    }

    /** Does nothing: the resolver is always this reader's own. */
    @Override public void setEntityResolver(EntityResolver resolver) { }

    @Override public EntityResolver getEntityResolver() { return this; }

    /** Refuses a value other than its own for a feature this reader keeps. */
    @Override
    public void setFeature(String name, boolean value) throws org.xml.sax.SAXNotRecognizedException, SAXNotSupportedException {
        Boolean locked = LOCKED.get(name);
        if (locked != null && locked != value) throw new SAXNotSupportedException(name + " stays " + locked);
        super.setFeature(name, value);
    }

    /** Parses {@code input}'s bytes or characters under its system identifier, the module's spelling; refuses one that has neither. */
    @Override
    public void parse(InputSource input) throws SAXException, IOException {
        if (done) throw new SAXException("this reader has parsed its module and takes no further call");
        done = true;
        if (input == null || input.getByteStream() == null && input.getCharacterStream() == null) {
            throw new SAXException("a module is parsed only from the bytes or characters it is handed");
        }
        BuildScope scope = Refusals.current() instanceof BuildScope b ? b : null;
        if (scope != null) scope.parsing(input.getSystemId());
        try {
            super.parse(input);
        } finally {
            if (scope != null) scope.parsed();
        }
    }

    @Override
    public void parse(String systemId) throws SAXException {
        throw new SAXException("a module is parsed only from the bytes or characters it is handed");
    }

    @Override
    public InputSource resolveEntity(String name, String publicId, String baseURI, String systemId) throws SAXException {
        if (!(Refusals.current() instanceof BuildScope scope)) throw refused(Refusals.Kind.READ);
        try {
            BuildScope.Read read = scope.read(baseURI, systemId);
            InputSource source = new InputSource(new ByteArrayInputStream(read.bytes()));
            source.setSystemId(read.spelling());
            source.setPublicId(publicId);
            return source;
        } catch (XPathException x) {
            throw new SAXException(x.getMessage());
        }
    }

    @Override
    public InputSource resolveEntity(String publicId, String systemId) throws SAXException {
        return resolveEntity(null, publicId, null, systemId);
    }

    /** No external subset is added to a module that declares none. */
    @Override public InputSource getExternalSubset(String name, String baseURI) { return null; }

    private static SAXException refused(Refusals.Kind kind) {
        return new SAXException(Refusals.refuse(kind).getMessage());
    }

    /** The module or entity the parser is in now, by spelling. */
    private String here() { return locator == null ? null : locator.getSystemId(); }

    /** Records that the module here uses {@code what}, which is not available, and fails the parse. */
    private SAXException unavailable(String what) {
        Refusals.unavailable(here(), what);
        return new SAXException("uses " + what + ", which is not available");
    }

    /** The instant, in UTC, at which every static expression of a module is evaluated, whatever the node's clock and time zone. */
    static final DateTimeValue STATIC_INSTANT = DateTimeValue.fromJavaInstant(Instant.EPOCH);

    /** Why a module is not built when the processor's clock for its static expressions cannot be fixed. */
    static final String NO_STATIC_CLOCK = "was not built: the processor's clock for static expressions could not be fixed";

    /**
     * Fixes the clock of the processor's filter for {@code use-when}, static variables and shadow attributes, which the
     * parse feeds, at {@link #STATIC_INSTANT} before the module's first element; the build fails when it cannot.
     */
    @Override
    public void startDocument() throws SAXException {
        try {
            fixStaticClock(useWhenFilter(getContentHandler()));
        } catch (SAXException notFixed) {
            Refusals.record(here(), NO_STATIC_CLOCK);
            throw notFixed;
        }
        super.startDocument();
    }

    /** The processor's filter for {@code use-when} that {@code handler} feeds; {@code null} when it feeds none. */
    private static Object useWhenFilter(ContentHandler handler) {
        if (!(handler instanceof ReceivingContentHandler receiving)) return null;
        for (Receiver next = receiving.getReceiver(); next instanceof ProxyReceiver proxy; next = proxy.getNextReceiver()) {
            if (proxy instanceof UseWhenFilter) return proxy;
        }
        return null;
    }

    /**
     * Sets the processor's own clock of {@code filter}, the private field the processor reads the current date and time
     * and the implicit time zone of a static expression from, to {@link #STATIC_INSTANT}.
     *
     * @throws SAXException {@link #NO_STATIC_CLOCK} when {@code filter} is not the processor's filter for {@code use-when},
     *                      the field is not there, or the write is refused
     */
    static void fixStaticClock(Object filter) throws SAXException {
        try {
            if (!(filter instanceof UseWhenFilter)) throw new NoSuchFieldException("currentDateTime");
            Field clock = UseWhenFilter.class.getDeclaredField("currentDateTime");
            if (clock.getType() != DateTimeValue.class) throw new NoSuchFieldException("currentDateTime");
            clock.setAccessible(true);
            clock.set(filter, STATIC_INSTANT);
            if (clock.get(filter) != STATIC_INSTANT) throw new IllegalAccessException("currentDateTime");
        } catch (ReflectiveOperationException | RuntimeException refused) {
            throw new SAXException(NO_STATIC_CLOCK);
        }
    }

    @Override
    public void setDocumentLocator(Locator locator) {
        this.locator = locator;
        super.setDocumentLocator(locator);
    }

    @Override
    public void startPrefixMapping(String prefix, String uri) throws SAXException {
        if (!contextPushed) {
            namespaces.pushContext();
            contextPushed = true;
        }
        namespaces.declarePrefix(prefix, uri);
        super.startPrefixMapping(prefix, uri);
    }

    @Override
    public void startElement(String uri, String localName, String qName, Attributes atts) throws SAXException {
        if (!contextPushed) namespaces.pushContext();
        contextPushed = false;
        scanText();
        depth++;
        boolean xslt = Allowed.XSLT.equals(uri);
        if (depth == 1 && !xslt) {
            Refusals.record(here(), OUTERMOST);
            throw new SAXException(OUTERMOST);
        }
        if (xslt && !Allowed.ELEMENTS.contains(localName) || Allowed.vendor(uri)) throw unavailable("the element " + qName);
        for (int i = 0; i < atts.getLength(); i++) {
            String attributeUri = atts.getURI(i);
            String attribute = atts.getLocalName(i);
            if (xslt && localName.equals("output") && !attributeUri.isEmpty()) throw new SAXException(Refusals.refuse(Refusals.Kind.PARAMETER, here()).getMessage());
            String unshadowed = attribute.startsWith("_") ? attribute.substring(1) : attribute;
            boolean inXslt = Allowed.XSLT.equals(attributeUri);
            if (Allowed.vendor(attributeUri) || xslt && attributeUri.isEmpty() && !Allowed.attribute(localName, unshadowed)
                    || xslt && inXslt || !xslt && inXslt && !Allowed.literalAttribute(unshadowed)) {
                throw unavailable("the attribute " + atts.getQName(i) + " of " + qName);
            }
        }
        if (textFrom == 0) {
            boolean useWhen = xslt ? atts.getIndex("", "use-when") >= 0 || atts.getIndex("", "_use-when") >= 0
                    : atts.getIndex(Allowed.XSLT, "use-when") >= 0;
            if (useWhen) textFrom = depth;
        }
        if (textFrom > 0) {
            for (int i = 0; i < atts.getLength(); i++) scan(atts.getValue(i), !xslt);
        }
        String base = base(atts.getValue(XML, "base"));
        if (xslt && (localName.equals("include") || localName.equals("import"))) atts = references(atts, base);
        super.startElement(uri, localName, qName, atts);
    }

    /**
     * The base of the element starting here, as the processor makes it: that of the element around it in the same module
     * or entity, else the spelling of the module or entity, resolved against {@code xmlBase} when one is written.
     */
    private String base(String xmlBase) {
        String systemId = here();
        String[] around = bases.peek();
        String base = around != null && Objects.equals(around[0], systemId) ? around[1] : systemId;
        if (xmlBase != null && base != null) {
            try {
                base = new URI(base).resolve(xmlBase).toString();
            } catch (java.net.URISyntaxException | IllegalArgumentException notAUri) {
                base = null;
            }
        }
        bases.push(new String[] {systemId, base});
        return base;
    }

    /**
     * {@code atts} with {@code href} as a token of its own ({@link #REFERENCE}) and {@code _href} as a shadow that gives
     * one, each reference kept by the compilation under its token; refused when {@code base} is not the module or entity
     * that writes them, as the compilation open on the thread read it.
     */
    private Attributes references(Attributes atts, String base) throws SAXException {
        int shadow = atts.getIndex("", "_href");
        int href = shadow >= 0 ? shadow : atts.getIndex("", "href");
        if (href < 0) return atts;
        BuildScope scope = Refusals.current() instanceof BuildScope open ? open : null;
        if (scope != null) {
            try {
                scope.under(here(), base, atts.getValue(href));
            } catch (XPathException refused) {
                throw new SAXException(refused.getMessage());
            }
        }
        AttributesImpl tagged = new AttributesImpl(atts);
        for (int i = 0; i < tagged.getLength(); i++) {
            String name = tagged.getLocalName(i);
            if (!tagged.getURI(i).isEmpty() || !name.equals("href") && !name.equals("_href")) continue;
            String token = REFERENCE + REFERENCES.incrementAndGet();
            if (name.equals("href")) {
                if (scope != null) scope.written(token, tagged.getValue(i));
                tagged.setValue(i, token);
            } else {
                if (scope != null) scope.shadow(token, tagged.getValue(i));
                tagged.setValue(i, "{'" + token + "'}");
            }
        }
        return tagged;
    }

    /**
     * {@code parsed}, the token that stands for a shadow {@code _href} as the processor parses it, as the shadow its
     * module wrote: a call that computes it, keeps what it computes under the token and gives the token. Any other
     * expression is {@code parsed} itself.
     */
    static Expression shadowed(Expression parsed, StaticContext context) throws XPathException {
        if (!(parsed instanceof StringLiteral literal) || !(context instanceof UseWhenStaticContext)
                || !(Refusals.current() instanceof BuildScope scope)
                || !(context.getContainingLocation() instanceof AttributeLocation attribute)
                || !attribute.getElementName().hasURI(NamespaceUri.XSLT)
                || !attribute.getAttributeName().getNamespaceUri().isEmpty()
                || !attribute.getAttributeName().getLocalPart().equals("_href")) {
            return parsed;
        }
        String token = literal.stringify();
        String written = scope.shadowed(token);
        if (written == null) return parsed;
        return Unfolded.call(AttributeValueTemplate.make(written, context), context, computed -> {
            scope.written(token, computed);
            return token;
        });
    }

    @Override
    public void endElement(String uri, String localName, String qName) throws SAXException {
        scanText();
        if (textFrom == depth) textFrom = 0;
        depth--;
        bases.pop();
        namespaces.popContext();
        super.endElement(uri, localName, qName);
    }

    @Override
    public void characters(char[] ch, int start, int length) throws SAXException {
        if (textFrom > 0) text.append(ch, start, length);
        super.characters(ch, start, length);
    }

    private void scanText() {
        if (text.isEmpty()) return;
        String held = text.toString();
        text.setLength(0);
        scan(held, true);
    }

    /** Reads {@code value} as text: whole, or only what stands in curly brackets when {@code bracketsOnly}. */
    private void scan(String value, boolean bracketsOnly) {
        if (!bracketsOnly) {
            names(value);
            return;
        }
        int open = -1;
        int nesting = 0;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '{') {
                if (nesting == 0) open = i + 1;
                nesting++;
            } else if (c == '}' && nesting > 0) {
                nesting--;
                if (nesting == 0) names(value.substring(open, i));
            }
        }
        if (nesting > 0) names(value.substring(open));
    }

    /**
     * Records the first name in {@code text} followed by a parenthesis or by {@code #} and an arity that names a function
     * off the list, with that arity when one is written. Whitespace and comments may stand between the name, the
     * {@code #} and the arity, as in XPath.
     * The parse goes on, so that where the processor binds the name its own refusal names it; the one found here decides
     * when nothing else is refused, as in a branch {@code use-when} discards.
     */
    private void names(String text) {
        Matcher m = CALL.matcher(text);
        while (m.find()) {
            if (m.group(1) != null) continue;
            int after = skip(text, m.end());
            String arity = null;
            if (after < text.length() && text.charAt(after) == '#') {
                int from = skip(text, after + 1);
                int to = from;
                while (to < text.length() && text.charAt(to) >= '0' && text.charAt(to) <= '9') to++;
                if (to == from) continue;
                arity = text.substring(from, to);
            } else if (after >= text.length() || text.charAt(after) != '(') {
                continue;
            }
            String namespace;
            String local;
            if (m.group(3) != null) {
                namespace = m.group(3).strip();
                local = m.group(4);
            } else if (m.group(5) != null) {
                namespace = namespaces.getURI(m.group(5));
                local = m.group(6);
                if (namespace == null) {
                    Refusals.unavailableInText(here(), "the function " + written(m, arity));
                    return;
                }
            } else {
                if (WORDS.contains(m.group(6))) continue;
                namespace = Allowed.FN;
                local = m.group(6);
            }
            boolean listed = arity == null ? Allowed.function(Allowed.Kind.STYLESHEET, namespace, local)
                    : arity.length() <= 9 && Allowed.function(Allowed.Kind.STYLESHEET, namespace, local, Integer.parseInt(arity));
            if (Allowed.vendor(namespace) || Allowed.standardFunctions(namespace) && !listed) {
                Refusals.unavailableInText(here(), "the function " + written(m, arity));
                return;
            }
        }
    }

    /** The name as written, with its arity when one is written. */
    private static String written(Matcher m, String arity) {
        return m.group(2) + (arity != null ? "#" + arity : "");
    }

    /** The first place in {@code text} from {@code at} that is not whitespace or a comment, nested or not. */
    private static int skip(String text, int at) {
        int i = at;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                i++;
            } else if (text.startsWith("(:", i)) {
                int nesting = 0;
                while (i < text.length()) {
                    if (text.startsWith("(:", i)) {
                        nesting++;
                        i += 2;
                    } else if (text.startsWith(":)", i)) {
                        i += 2;
                        if (--nesting == 0) break;
                    } else {
                        i++;
                    }
                }
            } else {
                break;
            }
        }
        return i;
    }
}
