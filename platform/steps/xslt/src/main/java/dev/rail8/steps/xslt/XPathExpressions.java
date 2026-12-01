package dev.rail8.steps.xslt;

import dev.rail8.api.BlobKey;
import dev.rail8.api.Body;
import dev.rail8.api.Envelope;
import dev.rail8.api.Expressions;
import dev.rail8.api.StepResources;
import io.vertx.core.buffer.Buffer;
import net.sf.saxon.s9api.SaxonApiException;
import net.sf.saxon.s9api.Serializer;
import net.sf.saxon.s9api.XPathCompiler;
import net.sf.saxon.s9api.XPathExecutable;
import net.sf.saxon.s9api.XPathSelector;
import net.sf.saxon.s9api.XdmItem;
import net.sf.saxon.s9api.XdmNode;
import net.sf.saxon.s9api.XdmValue;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * XPath 3.1 over the body's document view: the {@code xpath} language of the flow's {@code route}, {@code filter},
 * {@code extractKey}, {@code validate} and {@code split}. Compiled at build time (a bad expression is an
 * {@link IllegalArgumentException} there); a condition is the effective boolean value, a value is the string value
 * of the first selected item, empty when nothing is selected; the parts of a split are the selected nodes, each
 * serialized (no XML declaration) and stored as an attachment of the parent under the child's step —
 * {@code split-<i>}, through {@link Envelope#nextKey(String)}, so suffixed with the run's attempt from the
 * second on — within the flow's body limit. An atomic item cannot be a part: the message fails.
 *
 * @since 0.1
 */
public final class XPathExpressions implements Expressions {

    /**
     * The static base URI of every expression: it names no file, so nothing relative resolves against the node's
     * working directory and no failure text shows it.
     */
    static final URI BASE_URI = URI.create("urn:rail8:xpath");

    private final SaxonXml xml;

    XPathExpressions(SaxonXml xml) { this.xml = Objects.requireNonNull(xml, "xml"); }

    @Override public String language() { return "xpath"; }

    @Override
    public Predicate<Envelope> predicate(String expression, StepResources resources) {
        XPathExecutable compiled = compile(expression);
        return e -> {
            try {
                return selector(compiled, e).effectiveBooleanValue();
            } catch (SaxonApiException x) {
                throw new XmlException(e.id(), dev.rail8.api.Fault.Kind.INTERNAL, "xpath '" + expression + "' failed", x);
            }
        };
    }

    @Override
    public Function<Envelope, Optional<String>> value(String expression, StepResources resources) {
        XPathExecutable compiled = compile(expression);
        return e -> {
            try {
                XdmValue v = selector(compiled, e).evaluate();
                return v.size() == 0 ? Optional.empty() : Optional.of(v.itemAt(0).getStringValue());
            } catch (SaxonApiException x) {
                throw new XmlException(e.id(), dev.rail8.api.Fault.Kind.INTERNAL, "xpath '" + expression + "' failed", x);
            }
        };
    }

    @Override
    public Function<Envelope, List<Body>> parts(String expression, StepResources resources) {
        XPathExecutable compiled = compile(expression);
        long maxBodyBytes = resources.maxBodyBytes();
        return e -> {
            List<Body> parts = new ArrayList<>();
            try {
                int i = 0;
                for (XdmItem item : selector(compiled, e).evaluate()) {
                    if (!(item instanceof XdmNode node)) {
                        throw new XmlException(e.id(), dev.rail8.api.Fault.Kind.INTERNAL, "xpath '" + expression + "' selected an item that is not a node", new SaxonApiException(String.valueOf(item)));
                    }
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    Serializer serializer = xml.processor().newSerializer(out);
                    serializer.setOutputProperty(Serializer.Property.OMIT_XML_DECLARATION, "yes");
                    serializer.serializeNode(node);
                    BlobKey key = e.nextKey("split-" + i++);
                    parts.add(resources.blobs().write(key, Buffer.buffer(out.toByteArray()), maxBodyBytes).await());
                }
            } catch (SaxonApiException x) {
                throw new XmlException(e.id(), dev.rail8.api.Fault.Kind.INTERNAL, "xpath '" + expression + "' failed", x);
            }
            return List.copyOf(parts);
        };
    }

    private XPathExecutable compile(String expression) {
        Objects.requireNonNull(expression, "expression");
        try {
            XPathCompiler compiler = xml.processor().newXPathCompiler();
            compiler.setBaseURI(BASE_URI);
            return compiler.compile(expression);
        } catch (SaxonApiException e) {
            throw new IllegalArgumentException("not a valid xpath '" + expression + "': " + e.getMessage(), e);
        }
    }

    private XPathSelector selector(XPathExecutable compiled, Envelope e) throws SaxonApiException {
        XPathSelector s = compiled.load();
        s.setContextItem(xml.document(e));
        return s;
    }
}
