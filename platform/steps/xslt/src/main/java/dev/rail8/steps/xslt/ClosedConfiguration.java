package dev.rail8.steps.xslt;

import net.sf.saxon.Configuration;
import net.sf.saxon.event.PipelineConfiguration;
import net.sf.saxon.event.Receiver;
import net.sf.saxon.expr.Expression;
import net.sf.saxon.expr.StaticContext;
import net.sf.saxon.expr.XPathContext;
import net.sf.saxon.expr.parser.XPathParser;
import net.sf.saxon.pattern.Pattern;
import net.sf.saxon.pattern.PatternParser;
import net.sf.saxon.functions.FunctionLibraryList;
import net.sf.saxon.lib.CollectionFinder;
import net.sf.saxon.lib.Feature;
import net.sf.saxon.lib.IDynamicLoader;
import net.sf.saxon.lib.Logger;
import net.sf.saxon.lib.ResourceCollection;
import net.sf.saxon.lib.ResourceRequest;
import net.sf.saxon.lib.ResourceResolver;
import net.sf.saxon.lib.SaxonOutputKeys;
import net.sf.saxon.lib.SerializerFactory;
import net.sf.saxon.lib.StringCollator;
import net.sf.saxon.serialize.SerializationProperties;
import net.sf.saxon.style.Compilation;
import net.sf.saxon.style.StyleNodeFactory;
import net.sf.saxon.trans.XPathException;
import org.xml.sax.XMLReader;

import javax.xml.transform.Result;
import javax.xml.transform.Source;
import javax.xml.transform.stream.StreamSource;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.Properties;

/**
 * Saxon-HE's configuration for a flow's code: everything that holds the module's lists and its rule that an allowed
 * operation opens or loads nothing by itself, installed where the module makes its processor.
 * <ul>
 *   <li>Every list of functions the processor makes for a flow's code answers by {@link Allowed} ({@link ListedLibrary}).</li>
 *   <li>The parser of a stylesheet module is a {@link ModuleReader}; that of every other document a
 *       {@link SelfContainedXmlReader}. The elements of a stylesheet's tree are made by {@link ListedStyleNodes}.</li>
 *   <li>The resolver of resources hands a module that a compilation includes or imports, read by the compilation
 *       ({@link BuildScope#read}) and named by its spelling, and refuses every other request; the finder of
 *       collections refuses every request. Neither answers {@code null} nor asks the processor's own.</li>
 *   <li>External functions and dynamic evaluation are switched off, so {@code system-property()} answers XSLT's own
 *       names only; the loader of classes and resources refuses every request.</li>
 *   <li>A type of the vendor's namespace for Java types, a collation, and the method, encoding and parameter document
 *       of a serializer are checked against their lists before the processor acts on them.</li>
 * </ul>
 * A refusal is recorded in the compilation or the evaluation open on the thread ({@link Refusals}) and thrown with the
 * sentence of its kind.
 */
final class ClosedConfiguration extends Configuration {

    ClosedConfiguration() {
        Refusing refusing = new Refusing();
        setResourceResolver(refusing);
        setCollectionFinder(refusing);
        setDynamicLoader(new RefusingLoader());
        setBooleanProperty(Feature.ALLOW_EXTERNAL_FUNCTIONS, false);
        setBooleanProperty(Feature.DISABLE_XSL_EVALUATE, true);
        setSerializerFactory(new CheckedSerializerFactory(this));
    }

    @Override public XMLReader getSourceParser() { return new SelfContainedXmlReader(); }

    /** Does nothing: each reader returns its JDK parser to its own pool when its parse ends. */
    @Override public void reuseSourceParser(XMLReader parser) { }

    @Override public XMLReader getStyleParser() { return new ModuleReader(); }

    @Override
    public StyleNodeFactory makeStyleNodeFactory(Compilation compilation) { return new ListedStyleNodes(this, compilation); }

    /** Does nothing: a module reader serves one parse. */
    @Override public void reuseStyleParser(XMLReader parser) { }

    @Override
    public void addExtensionBinders(FunctionLibraryList list) {
        super.addExtensionBinders(list);
        ListedLibrary.install(list);
    }

    /** Refused: the processor asks for a class here only for a type of the vendor's namespace for Java types. */
    @Override
    public Class<?> getClass(String className, boolean tracing) throws XPathException {
        throw Refusals.refuse(Refusals.Kind.JAVA_TYPE);
    }

    /**
     * The processor's parsers of XPath and of patterns, which check each call on {@code serialize#2} as an item after a
     * parse, keep a collation that {@code xsl:for-each-group} computes from being folded, and compute a shadow
     * {@code _href} behind its token.
     */
    @Override
    public XPathParser newExpressionParser(String language, boolean updating, StaticContext env) throws XPathException {
        if ("XP".equals(language)) {
            return new XPathParser(env) {
                @Override
                public Expression parse(String expression, int start, int terminator, StaticContext context) throws XPathException {
                    Expression parsed = super.parse(expression, start, terminator, context);
                    ListedLibrary.checkSerializeItems(parsed, context);
                    return ModuleReader.shadowed(ListedStyleNodes.unfolded(parsed, context), context);
                }
            };
        }
        if ("PATTERN".equals(language)) {
            return new PatternParser(env) {
                @Override
                public Pattern parsePattern(String pattern, StaticContext context) throws XPathException {
                    Pattern parsed = super.parsePattern(pattern, context);
                    ListedLibrary.checkSerializeItems(parsed, context);
                    return parsed;
                }
            };
        }
        return super.newExpressionParser(language, updating, env);
    }

    @Override
    public StringCollator getCollation(String collationName) throws XPathException {
        return super.getCollation(listed(collationName));
    }

    @Override
    public StringCollator getCollation(String collationURI, String baseURI) throws XPathException {
        return super.getCollation(listed(collationURI), baseURI);
    }

    @Override
    public StringCollator getCollation(String collationURI, String baseURI, String errorCode) throws XPathException {
        return super.getCollation(listed(collationURI), baseURI, errorCode);
    }

    /** {@code uri} when it is a collation on the list, or none ({@code null}: the codepoint collation); refused otherwise. */
    private static String listed(String uri) throws XPathException {
        if (uri != null && !Allowed.collation(uri)) throw Refusals.refuse(Refusals.Kind.COLLATION);
        return uri;
    }

    /** The resolver of resources and the finder of collections. */
    private static final class Refusing implements ResourceResolver, CollectionFinder {

        /**
         * A module a compilation open on this thread includes or imports, from a module it read, by the reference as the
         * module wrote it ({@link BuildScope#reference}); every other request is refused.
         */
        @Override
        public Source resolve(ResourceRequest request) throws XPathException {
            if (Refusals.current() instanceof BuildScope scope && ResourceRequest.XSLT_NATURE.equals(request.nature)) {
                String reference = scope.reference(request.relativeUri);
                if (reference != null) {
                    BuildScope.Read read = scope.read(request.baseUri, reference);
                    return new StreamSource(new ByteArrayInputStream(read.bytes()), read.spelling());
                }
            }
            throw Refusals.refuse(Refusals.Kind.READ);
        }

        @Override
        public ResourceCollection findCollection(XPathContext context, String collectionURI) throws XPathException {
            throw Refusals.refuse(Refusals.Kind.COLLECTION);
        }
    }

    /** Refuses every request to load a class or a resource. */
    private static final class RefusingLoader implements IDynamicLoader {

        @Override public void setClassLoader(ClassLoader classLoader) { }

        @Override
        public Class<?> getClass(String className, Logger traceOut, ClassLoader classLoader) throws XPathException {
            throw Refusals.refuse(Refusals.Kind.LOAD);
        }

        @Override
        public Object getInstance(String className, ClassLoader classLoader) throws XPathException {
            throw Refusals.refuse(Refusals.Kind.LOAD);
        }

        @Override
        public Object getInstance(String className, Logger traceOut, ClassLoader classLoader) throws XPathException {
            throw Refusals.refuse(Refusals.Kind.LOAD);
        }

        /** Answers that there is no such resource. */
        @Override
        public InputStream getResourceAsStream(String name) {
            Refusals.record(null, Refusals.Kind.LOAD.sentence);
            return null;
        }
    }

    /** Checks the method, the encoding and the parameter document of every serializer before the processor makes it. */
    private static final class CheckedSerializerFactory extends SerializerFactory {

        CheckedSerializerFactory(Configuration config) { super(config); }

        @Override
        public Receiver getReceiver(Result result, SerializationProperties params, PipelineConfiguration pipe) throws XPathException {
            checkSerialization(params.getProperties());
            return super.getReceiver(result, params, pipe);
        }
    }

    /**
     * Refuses serialization properties whose method or encoding is off its list, or that name a parameter document or a
     * next stylesheet, which would be read; an encoding on the list is set to the JDK's name of it, which the processor
     * then looks up.
     */
    static void checkSerialization(Properties properties) throws XPathException {
        for (String method : new String[] {properties.getProperty("method"), properties.getProperty("json-node-output-method")}) {
            if (method != null && !Allowed.METHODS.contains(method.strip())) throw Refusals.refuse(Refusals.Kind.METHOD);
        }
        String encoding = properties.getProperty("encoding");
        if (encoding != null) {
            String jdks = Allowed.encoding(encoding);
            if (jdks == null) throw Refusals.refuse(Refusals.Kind.ENCODING);
            properties.setProperty("encoding", jdks);
        }
        for (String read : new String[] {SaxonOutputKeys.PARAMETER_DOCUMENT, SaxonOutputKeys.NEXT_IN_CHAIN}) {
            String named = properties.getProperty(read);
            if (named != null && !named.isEmpty()) throw Refusals.refuse(Refusals.Kind.READ);
        }
    }
}
