package dev.rail8.xslt.w3c;

import net.sf.saxon.lib.ResourceResolver;
import net.sf.saxon.lib.UnparsedTextURIResolver;
import net.sf.saxon.s9api.Processor;
import net.sf.saxon.s9api.QName;
import net.sf.saxon.s9api.SaxonApiException;
import net.sf.saxon.s9api.Serializer;
import net.sf.saxon.s9api.WhitespaceStrippingPolicy;
import net.sf.saxon.s9api.XPathCompiler;
import net.sf.saxon.s9api.XPathSelector;
import net.sf.saxon.s9api.XdmAtomicValue;
import net.sf.saxon.s9api.XdmDestination;
import net.sf.saxon.s9api.XdmItem;
import net.sf.saxon.s9api.XdmNode;
import net.sf.saxon.s9api.XdmValue;
import net.sf.saxon.s9api.Xslt30Transformer;
import net.sf.saxon.s9api.XsltCompiler;
import net.sf.saxon.s9api.XsltExecutable;
import net.sf.saxon.trans.DecimalSymbols;
import net.sf.saxon.trans.XPathException;
import org.w3c.dom.Element;

import javax.xml.transform.Source;
import javax.xml.transform.stream.StreamSource;
import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.Charset;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Saxon-HE as a candidate: the baseline the engine's pass counts are measured against. It runs each case through s9api
 * as the suites' guides describe a driver; what Saxon-HE cannot do (schema awareness, a validated source) is
 * {@link Outcome.Incapable}, a failure.
 */
public final class SaxonCandidate implements Candidate {

    private static final String XS = "http://www.w3.org/2001/XMLSchema";
    /** The base of the principal result's URI; a secondary result's href resolves against it. */
    private static final URI OUTPUT = URI.create("http://rail8.invalid/output/principal.xml");

    private final Processor processor = new Processor(false);

    @Override public String name() { return "Saxon-HE " + processor.getSaxonProductVersion(); }

    // ---- QT3

    @Override
    public Outcome xpath(Catalog.Case c) throws NotRun {
        Element test = Catalog.child(c.element(), "test").orElseThrow(() -> new NotRun("no test element"));
        String expression = test.hasAttribute("file") ? read(c.setFile().resolveSibling(test.getAttribute("file"))) : test.getTextContent();
        XPathCompiler xc = compiler(Map.of());
        xc.setBaseURI(c.setFile().toUri());
        Files files = new Files();
        XdmItem context = null;
        Map<QName, XdmValue> variables = new LinkedHashMap<>();
        Optional<Catalog.Environment> env = c.catalog().environment(c);
        try {
            if (env.isPresent()) {
                Catalog.Environment e = env.get();
                for (Element x : Catalog.children(e.element())) {
                    switch (x.getLocalName()) {
                        case "description", "created", "modified" -> { }
                        case "namespace" -> xc.declareNamespace(x.getAttribute("prefix"), x.getAttribute("uri"));
                        case "static-base-uri" -> {
                            if (x.getAttribute("uri").equals("#UNDEFINED")) throw new NotRun("an undefined static base URI");
                            xc.setBaseURI(URI.create(x.getAttribute("uri")));
                        }
                        case "collation" -> {
                            if ("true".equals(x.getAttribute("default"))) xc.declareDefaultCollation(x.getAttribute("uri"));
                        }
                        case "schema" -> { return new Outcome.Incapable("a schema: Saxon-HE is not schema-aware"); }
                        case "resource" -> files.add(x.getAttribute("uri"), e.resolve(x.getAttribute("file")), x.getAttribute("encoding"));
                        case "source" -> {
                            if (!x.getAttribute("validation").isEmpty() && !x.getAttribute("validation").equals("skip")) {
                                return new Outcome.Incapable("a validated source: Saxon-HE is not schema-aware");
                            }
                            XdmNode doc = source(x, e, files);
                            String role = x.getAttribute("role");
                            if (role.equals(".")) context = doc;
                            else if (role.startsWith("$")) variables.put(new QName(role.substring(1)), doc);
                        }
                        case "param" -> {
                            if (x.hasAttribute("source")) throw new NotRun("a param bound to a source");
                            QName name = qname(x.getAttribute("name"), x);
                            XdmValue value = x.hasAttribute("select") ? evaluate(x.getAttribute("select"), x, null) : XdmValue.makeSequence(List.of());
                            variables.put(name, value);
                        }
                        case "context-item" -> context = evaluate(x.getAttribute("select"), x, null).itemAt(0);
                        case "decimal-format" -> {
                            // the unnamed format when it has no name; every other attribute is one of its properties
                            QName format = x.hasAttribute("name") ? qname(x.getAttribute("name"), x) : null;
                            var attributes = x.getAttributes();
                            for (int i = 0; i < attributes.getLength(); i++) {
                                var a = attributes.item(i);
                                if (a.getNamespaceURI() != null || a.getLocalName().equals("name")) continue;
                                if (format != null) xc.setDecimalFormatProperty(format, a.getLocalName(), a.getNodeValue());
                                else unnamedDecimalFormat(xc, a.getLocalName(), a.getNodeValue());
                            }
                        }
                        default -> throw new NotRun("the runner does not set up the environment's " + x.getLocalName());
                    }
                }
            }
            for (QName v : variables.keySet()) xc.declareVariable(v);
            XPathSelector s = xc.compile(expression).load();
            s.setResourceResolver(files);
            s.setUnparsedTextResolver(files);
            if (context != null) s.setContextItem(context);
            for (var v : variables.entrySet()) s.setVariable(v.getKey(), v.getValue());
            XdmValue value = s.evaluate();
            return new SaxonResult(value, null, () -> serialize(value), Map.of(), List.of());
        } catch (SaxonApiException x) {
            return raised(x);
        }
    }

    // ---- XSD

    @Override
    public Outcome xsd(Catalog.Case c) {
        return new Outcome.Incapable("Saxon-HE has no schema validator");
    }

    // ---- XSLT 3.0

    @Override
    public Outcome xslt(Catalog.Case c) throws NotRun {
        Element test = Catalog.child(c.element(), "test").orElseThrow(() -> new NotRun("no test element"));
        Optional<Catalog.Environment> env = c.catalog().environment(c);
        List<Element> parts = new ArrayList<>();
        env.ifPresent(e -> parts.addAll(Catalog.children(e.element())));
        parts.addAll(Catalog.children(test));
        Files files = new Files();
        XsltCompiler compiler = processor.newXsltCompiler();
        // a case that depends on enable_assertions runs with xsl:assert on, unless it says satisfied="false"
        compiler.setAssertionsEnabled(Profile.dependencies(c).stream()
                .anyMatch(d -> d.type().equals("enable_assertions") && d.satisfied()));
        List<String> compileErrors = new ArrayList<>();
        compiler.setErrorReporter(err -> {
            if (!err.isWarning() && err.getErrorCode() != null) compileErrors.add(err.getErrorCode().getLocalName());
        });
        compiler.setResourceResolver(files);
        Path principal = null;
        XdmItem source = null;
        Map<QName, XdmValue> params = new LinkedHashMap<>();
        Map<QName, XdmValue> templateParams = new LinkedHashMap<>();
        Map<QName, XdmValue> tunnelParams = new LinkedHashMap<>();
        QName initialTemplate = null;
        QName initialMode = null;
        QName initialFunction = null;
        List<XdmValue> functionArgs = new ArrayList<>();
        boolean outputUri = true;
        try {
            for (Element x : parts) {
                Path base = x.getParentNode() == test ? c.setFile() : env.get().declaredIn();
                switch (x.getLocalName()) {
                    case "description", "created", "modified" -> { }
                    // a case can ask for the base output URI to be absent
                    case "output" -> outputUri = !"#absent".equals(x.getAttribute("file"));
                    case "schema" -> { return new Outcome.Incapable("a schema: Saxon-HE is not schema-aware"); }
                    case "stylesheet" -> {
                        if (!x.hasAttribute("file")) throw new NotRun("an inline stylesheet");
                        if (!"secondary".equals(x.getAttribute("role"))) principal = base.resolveSibling(x.getAttribute("file")).normalize();
                    }
                    case "package" -> {
                        Path file = base.resolveSibling(x.getAttribute("file")).normalize();
                        if ("principal".equals(x.getAttribute("role"))) principal = file;
                        else compiler.importPackage(compiler.compilePackage(new StreamSource(file.toFile())));
                    }
                    case "source" -> {
                        if (!x.getAttribute("validation").isEmpty() && !x.getAttribute("validation").equals("skip")
                                && !x.getAttribute("validation").equals("strip")) {
                            return new Outcome.Incapable("a validated source: Saxon-HE is not schema-aware");
                        }
                        XdmNode doc = source(x, new Catalog.Environment(x, base), files);
                        if (x.getAttribute("role").equals(".")) {
                            source = x.hasAttribute("select") ? evaluate(x.getAttribute("select"), x, doc).itemAt(0) : doc;
                        }
                    }
                    case "resource" -> files.add(x.getAttribute("uri"), base.resolveSibling(x.getAttribute("file")).normalize(), x.getAttribute("encoding"));
                    case "param" -> {
                        QName name = qname(x.getAttribute("name"), x);
                        XdmValue value = evaluate(x.getAttribute("select"), x, null);
                        if ("yes".equals(x.getAttribute("static")) || "true".equals(x.getAttribute("static"))) compiler.setParameter(name, value);
                        else params.put(name, value);
                    }
                    case "initial-template" -> {
                        initialTemplate = qname(x.getAttribute("name"), x);
                        templateParams(x, templateParams, tunnelParams);
                    }
                    case "initial-mode" -> {
                        if (x.hasAttribute("name")) initialMode = qname(x.getAttribute("name"), x);
                        if (x.hasAttribute("select")) source = evaluate(x.getAttribute("select"), x, source).itemAt(0);
                        templateParams(x, templateParams, tunnelParams);
                    }
                    case "initial-function" -> {
                        initialFunction = qname(x.getAttribute("name"), x);
                        for (Element p : Catalog.children(x, "param")) functionArgs.add(evaluate(p.getAttribute("select"), p, null));
                    }
                    default -> throw new NotRun("the runner does not set up the test's " + x.getLocalName());
                }
            }
            if (principal == null) throw new NotRun("no principal stylesheet");
            XsltExecutable exe;
            try {
                exe = compiler.compile(new StreamSource(principal.toFile()));
            } catch (SaxonApiException x) {
                return compileErrors.isEmpty() ? raised(x) : new Outcome.Raised(compileErrors.getFirst(), x.getMessage());
            }
            Run run = new Run(exe, files, source, params, templateParams, tunnelParams, initialTemplate, initialMode, initialFunction,
                    functionArgs, outputUri);
            XdmDestination principalResult = new XdmDestination();
            if (outputUri) principalResult.setBaseURI(OUTPUT);
            Map<URI, XdmDestination> secondary = new ConcurrentHashMap<>();
            List<XdmNode> messages = new ArrayList<>();
            Xslt30Transformer t = run.transformer();
            t.setResultDocumentHandler(uri -> {
                XdmDestination d = new XdmDestination();
                d.setBaseURI(uri);
                secondary.put(uri, d);
                return d;
            });
            t.setMessageHandler(m -> {
                synchronized (messages) {
                    messages.add(m.getContent());
                }
            });
            run.into(t, principalResult);
            XdmNode doc = principalResult.getXdmNode();
            Map<URI, Supplier<XdmNode>> others = new HashMap<>();
            secondary.forEach((uri, d) -> others.put(uri, d::getXdmNode));
            List<XdmNode> said;
            synchronized (messages) {
                said = List.copyOf(messages);
            }
            return new SaxonResult(doc, doc, () -> run.serialized(), others, said);
        } catch (SaxonApiException x) {
            return raised(x);
        }
    }

    /**
     * One transformation's setup, run again when the assertions ask for the serialized result; {@code outputUri} is
     * whether it has a base output URI.
     */
    private record Run(XsltExecutable exe, Files files, XdmItem source, Map<QName, XdmValue> params, Map<QName, XdmValue> templateParams,
                       Map<QName, XdmValue> tunnelParams, QName initialTemplate, QName initialMode, QName initialFunction,
                       List<XdmValue> functionArgs, boolean outputUri) {

        Xslt30Transformer transformer() throws SaxonApiException {
            Xslt30Transformer t = exe.load30();
            t.setResourceResolver(files);
            t.setUnparsedTextResolver(files);
            if (outputUri) t.setBaseOutputURI(OUTPUT.toString());
            t.setStylesheetParameters(params);
            if (!templateParams.isEmpty()) t.setInitialTemplateParameters(templateParams, false);
            if (!tunnelParams.isEmpty()) t.setInitialTemplateParameters(tunnelParams, true);
            if (initialMode != null) t.setInitialMode(initialMode);
            return t;
        }

        void into(Xslt30Transformer t, net.sf.saxon.s9api.Destination d) throws SaxonApiException {
            if (source != null && (initialTemplate != null || initialFunction != null)) t.setGlobalContextItem(source);
            if (initialFunction != null) t.callFunction(initialFunction, functionArgs.toArray(XdmValue[]::new), d);
            else if (initialTemplate != null) t.callTemplate(initialTemplate, d);
            else if (source != null) {
                if (source instanceof XdmNode) t.setGlobalContextItem(source);
                t.applyTemplates(source, d);
            } else t.callTemplate(null, d);
        }

        Serialized serialized() {
            try {
                Xslt30Transformer t = transformer();
                t.setMessageHandler(m -> { });
                t.setResultDocumentHandler(uri -> new XdmDestination());
                StringWriter out = new StringWriter();
                into(t, t.newSerializer(out));
                return new Serialized(out.toString(), null);
            } catch (SaxonApiException x) {
                return new Serialized(null, code(x));
            }
        }
    }

    /** The parameters of the initial template, from the param elements inside initial-template or initial-mode. */
    private void templateParams(Element x, Map<QName, XdmValue> plain, Map<QName, XdmValue> tunnel) throws SaxonApiException {
        for (Element p : Catalog.children(x, "param")) {
            boolean isTunnel = "yes".equals(p.getAttribute("tunnel")) || "true".equals(p.getAttribute("tunnel"));
            (isTunnel ? tunnel : plain).put(qname(p.getAttribute("name"), p), evaluate(p.getAttribute("select"), p, null));
        }
    }

    // ---- the result and its questions

    private final class SaxonResult implements Result {
        private final XdmValue value;
        private final XdmItem contextItem;
        private final Supplier<Serialized> serialization;
        private final Map<URI, Supplier<XdmNode>> secondary;
        private final List<XdmNode> messages;

        SaxonResult(XdmValue value, XdmItem contextItem, Supplier<Serialized> serialization, Map<URI, Supplier<XdmNode>> secondary, List<XdmNode> messages) {
            this.value = value;
            this.contextItem = contextItem;
            this.serialization = serialization;
            this.secondary = secondary;
            this.messages = messages;
        }

        @Override
        public boolean holds(String xpath, Map<String, String> namespaces, Map<String, String> strings) {
            try {
                XPathCompiler xc = compiler(namespaces);
                xc.declareVariable(new QName("result"));
                for (String s : strings.keySet()) xc.declareVariable(new QName(s));
                XPathSelector s = xc.compile(xpath).load();
                s.setVariable(new QName("result"), value);
                for (var e : strings.entrySet()) s.setVariable(new QName(e.getKey()), new XdmAtomicValue(e.getValue()));
                if (contextItem != null) s.setContextItem(contextItem);
                return s.effectiveBooleanValue();
            } catch (SaxonApiException | RuntimeException e) {
                return false;
            }
        }

        @Override public Serialized serialized() { return serialization.get(); }

        @Override
        public boolean isXml(String xml) {
            Serialized actual = serialize(value);
            if (actual.errorCode() != null) return false;
            String expected = xml.strip().replaceFirst("^<\\?xml[^>]*\\?>", "");
            return sameXml(actual.text(), expected, false) || sameXml(actual.text(), expected, true);
        }

        @Override
        public Optional<Result> secondary(String href) {
            Supplier<XdmNode> doc = secondary.get(OUTPUT.resolve(href));
            if (doc == null) return Optional.empty();
            XdmNode node = doc.get();
            return Optional.of(new SaxonResult(node, node, () -> serialize(node), Map.of(), List.of()));
        }

        @Override
        public List<Result> messages() {
            List<Result> out = new ArrayList<>();
            for (XdmNode m : messages) out.add(new SaxonResult(m, m, () -> serialize(m), Map.of(), List.of()));
            return out;
        }
    }

    /** Whether two XML fragments are deep-equal once each is wrapped in one element; {@code strip} drops whitespace-only text. */
    private boolean sameXml(String a, String b, boolean strip) {
        try {
            var builder = processor.newDocumentBuilder();
            if (strip) builder.setWhitespaceStrippingPolicy(WhitespaceStrippingPolicy.ALL);
            XdmNode x = builder.build(new StreamSource(new StringReader("<z>" + a + "</z>")));
            XdmNode y = builder.build(new StreamSource(new StringReader("<z>" + b + "</z>")));
            XPathCompiler xc = compiler(Map.of());
            xc.declareVariable(new QName("a"));
            xc.declareVariable(new QName("b"));
            XPathSelector s = xc.compile("deep-equal($a/*/node(), $b/*/node())").load();
            s.setVariable(new QName("a"), x);
            s.setVariable(new QName("b"), y);
            return s.effectiveBooleanValue();
        } catch (SaxonApiException e) {
            return false;
        }
    }

    private Serialized serialize(XdmValue value) {
        try {
            StringWriter out = new StringWriter();
            Serializer s = processor.newSerializer(out);
            s.setOutputProperty(Serializer.Property.OMIT_XML_DECLARATION, "yes");
            s.serializeXdmValue(value);
            return new Serialized(out.toString(), null);
        } catch (SaxonApiException e) {
            return new Serialized(null, code(e));
        }
    }

    // ---- helpers

    private XPathCompiler compiler(Map<String, String> namespaces) {
        XPathCompiler xc = processor.newXPathCompiler();
        // the prefixes the suites take as statically known
        xc.declareNamespace("xs", XS);
        xc.declareNamespace("xsi", "http://www.w3.org/2001/XMLSchema-instance");
        xc.declareNamespace("fn", "http://www.w3.org/2005/xpath-functions");
        xc.declareNamespace("map", "http://www.w3.org/2005/xpath-functions/map");
        xc.declareNamespace("array", "http://www.w3.org/2005/xpath-functions/array");
        xc.declareNamespace("math", "http://www.w3.org/2005/xpath-functions/math");
        xc.declareNamespace("err", "http://www.w3.org/2005/xqt-errors");
        namespaces.forEach((prefix, uri) -> {
            if (!prefix.isEmpty()) xc.declareNamespace(prefix, uri);
        });
        return xc;
    }

    private XdmValue evaluate(String select, Element owner, XdmItem context) throws SaxonApiException {
        XPathSelector s = compiler(Catalog.namespaces(owner)).compile(select).load();
        if (context != null) s.setContextItem(context);
        return s.evaluate();
    }

    private XdmNode source(Element x, Catalog.Environment e, Files files) throws SaxonApiException, NotRun {
        var builder = processor.newDocumentBuilder();
        Optional<Element> content = Catalog.child(x, "content");
        if (content.isPresent()) {
            builder.setBaseURI(e.declaredIn().toUri());
            return builder.build(new StreamSource(new StringReader(content.get().getTextContent())));
        }
        if (!x.hasAttribute("file")) throw new NotRun("a source with neither file nor content");
        Path file = e.resolve(x.getAttribute("file"));
        if (x.hasAttribute("uri")) files.add(x.getAttribute("uri"), file, "");
        if (!x.hasAttribute("uri")) return builder.build(new StreamSource(file.toFile()));
        // the document is read from its file and known by its URI
        try (var in = java.nio.file.Files.newInputStream(file)) {
            return builder.build(new StreamSource(in, e.declaredIn().toUri().resolve(x.getAttribute("uri")).toString()));
        } catch (IOException io) {
            throw new UncheckedIOException(io);
        }
    }

    /** Sets {@code property} of the unnamed decimal format, which s9api reaches through the static context only. */
    private static void unnamedDecimalFormat(XPathCompiler xc, String property, String value) throws SaxonApiException {
        DecimalSymbols symbols = xc.getUnderlyingStaticContext().getDecimalFormatManager().getDefaultDecimalFormat();
        try {
            switch (property) {
                case "infinity" -> symbols.setInfinity(value);
                case "NaN" -> symbols.setNaN(value);
                default -> symbols.setIntProperty(property, value.codePointAt(0));
            }
        } catch (XPathException x) {
            throw new SaxonApiException(x);
        }
    }

    private static QName qname(String lexical, Element owner) {
        if (lexical.startsWith("Q{")) return QName.fromEQName(lexical);
        int colon = lexical.indexOf(':');
        if (colon < 0) return new QName(lexical);
        String prefix = lexical.substring(0, colon);
        String uri = Catalog.namespaces(owner).get(prefix);
        if (uri == null) throw new IllegalArgumentException("prefix " + prefix + " is not declared");
        return new QName(prefix, uri, lexical.substring(colon + 1));
    }

    private static Outcome raised(SaxonApiException x) { return new Outcome.Raised(code(x), x.getMessage()); }

    private static String code(SaxonApiException x) {
        QName code = x.getErrorCode();
        return code == null ? "UNKNOWN" : code.getEQName();
    }

    private static String read(Path file) {
        try {
            return java.nio.file.Files.readString(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The documents and text resources a case's environment maps from a URI to a file of the suite. */
    private static final class Files implements ResourceResolver, UnparsedTextURIResolver {
        private record Entry(Path file, String encoding) { }

        private final Map<String, Entry> byUri = new ConcurrentHashMap<>();

        void add(String uri, Path file, String encoding) { byUri.put(uri, new Entry(file, encoding)); }

        @Override
        public Source resolve(net.sf.saxon.lib.ResourceRequest request) throws XPathException {
            Entry e = request.uri == null ? null : byUri.get(request.uri);
            if (e == null && request.relativeUri != null) e = byUri.get(request.relativeUri);
            if (e == null && request.uri != null && request.uri.startsWith("http")) {
                // the run reads nothing from the network: a URI the case does not map is no document
                throw new XPathException("no resource " + request.uri, "FODC0002");
            }
            if (e == null) return null;
            // read from the file, known by the URI the case asked for; the parser closes the stream
            try {
                return new StreamSource(java.nio.file.Files.newInputStream(e.file()), request.uri);
            } catch (IOException x) {
                throw new XPathException("cannot read " + e.file() + ": " + x.getMessage(), "FODC0002");
            }
        }

        @Override
        public java.io.Reader resolve(URI absoluteURI, String encoding, net.sf.saxon.Configuration config) throws XPathException {
            Entry e = byUri.get(absoluteURI.toString());
            Path file = e != null ? e.file() : "file".equals(absoluteURI.getScheme()) ? Path.of(absoluteURI) : null;
            if (file == null) throw new XPathException("no resource " + absoluteURI, "FOUT1170");
            String charset = e != null && !e.encoding().isEmpty() ? e.encoding() : encoding == null ? "UTF-8" : encoding;
            try {
                return java.nio.file.Files.newBufferedReader(file, Charset.forName(charset));
            } catch (IOException | IllegalArgumentException x) {
                throw new XPathException("cannot read " + absoluteURI + ": " + x.getMessage(), "FOUT1170");
            }
        }
    }
}
