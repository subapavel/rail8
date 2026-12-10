package dev.rail8.steps.xslt;

import dev.rail8.api.BlobKey;
import dev.rail8.api.Body;
import dev.rail8.api.Envelope;
import dev.rail8.api.Expressions;
import dev.rail8.api.StepResources;
import io.vertx.core.buffer.Buffer;
import net.sf.saxon.s9api.SaxonApiException;
import net.sf.saxon.s9api.SaxonApiUncheckedException;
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
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * XPath 3.1 over the body's document view: the {@code xpath} language of the flow's {@code route}, {@code filter},
 * {@code extractKey}, {@code setProp}, {@code validate} and {@code split}. Compiled at build time (a bad expression is an
 * {@link IllegalArgumentException} there); a condition is the effective boolean value, a value is the string value
 * of the first selected item, empty when nothing is selected; the values are the string values of the selected items in
 * document order, at most a given number, the evaluation going at most one item past it; the parts of a split are the selected nodes, each
 * serialized (no XML declaration) and stored as an attachment of the parent under the child's step —
 * {@code split-<i>}, through {@link Envelope#nextKey(String)}, so suffixed with the run's attempt from the
 * second on — within the flow's body limit. An atomic item cannot be a part: the message fails.
 *
 * <p>An expression is compiled under the module's configuration ({@link ClosedConfiguration}) and reads nothing, at the
 * build or at a message. A function off the module's list does not build: the error names the function and never the
 * text of the expression. A request or a value the module refuses while a message is evaluated fails the message with
 * the fixed sentence of its kind, whatever the processor did with it.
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
        XPathExecutable compiled = compile(expression, resources);
        return e -> evaluate(e, expression, () -> selector(compiled, e).effectiveBooleanValue());
    }

    @Override
    public Function<Envelope, Optional<String>> value(String expression, StepResources resources) {
        XPathExecutable compiled = compile(expression, resources);
        return e -> evaluate(e, expression, () -> {
            XdmValue v = selector(compiled, e).evaluate();
            return v.size() == 0 ? Optional.<String>empty() : Optional.of(v.itemAt(0).getStringValue());
        });
    }

    @Override
    public Function<Envelope, List<String>> values(String expression, int max, StepResources resources) {
        if (max < 1) throw new IllegalArgumentException("values: max must be at least 1, was " + max);
        XPathExecutable compiled = compile(expression, resources);
        return e -> evaluate(e, expression, () -> {
            List<String> values = new ArrayList<>(Math.min(max, 16));
            Iterator<XdmItem> items = selector(compiled, e).iterator();
            try {
                while (values.size() < max && items.hasNext()) values.add(items.next().getStringValue());   // lazily: Saxon evaluates one item ahead, never more
            } catch (SaxonApiUncheckedException failed) {
                throw new SaxonApiException(failed.getCause());
            }
            return List.copyOf(values);
        });
    }

    @Override
    public Function<Envelope, List<Body>> parts(String expression, StepResources resources) {
        XPathExecutable compiled = compile(expression, resources);
        long maxBodyBytes = resources.maxBodyBytes();
        return e -> evaluate(e, expression, () -> {
            List<Body> parts = new ArrayList<>();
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
            return List.copyOf(parts);
        });
    }

    /** One evaluation for {@code e}, which the processor's errors and the module's refusals fail. */
    private interface Evaluation<T> {
        T run() throws SaxonApiException;
    }

    private static <T> T evaluate(Envelope e, String expression, Evaluation<T> evaluation) {
        try (Refusals.Run run = new Refusals.Run()) {
            T result;
            try {
                result = evaluation.run();
            } catch (SaxonApiException | XmlException x) {
                if (run.first() != null) throw refused(e, run);
                if (x instanceof XmlException failed) throw failed;
                throw new XmlException(e.id(), dev.rail8.api.Fault.Kind.INTERNAL, "xpath '" + expression + "' failed", x);
            }
            if (run.first() != null) throw refused(e, run);
            return result;
        }
    }

    /** The failure of a message in which the module refused a request or a value: the fixed sentence of its kind. */
    private static XmlException refused(Envelope e, Refusals.Run run) {
        return new XmlException(e.id(), dev.rail8.api.Fault.Kind.INTERNAL, "an xpath expression failed: " + run.first().what());
    }

    private XPathExecutable compile(String expression, StepResources resources) {
        Objects.requireNonNull(expression, "expression");
        try (BuildScope scope = new BuildScope(resources)) {
            XPathExecutable compiled;
            try {
                XPathCompiler compiler = xml.processor().newXPathCompiler();
                compiler.setBaseURI(BASE_URI);
                compiled = compiler.compile(expression);
            } catch (SaxonApiException e) {
                if (scope.first() != null) throw doesNotBuild(scope);
                throw new IllegalArgumentException("not a valid xpath '" + expression + "': " + e.getMessage(), e);
            }
            if (scope.first() != null) throw doesNotBuild(scope);
            return compiled;
        }
    }

    /** The build error of an expression the module refused something in: what was refused, never the expression's text. */
    private static IllegalArgumentException doesNotBuild(BuildScope scope) {
        String what = scope.first().what();
        return new IllegalArgumentException(what.startsWith("uses ") ? "an xpath expression " + what : "an xpath expression does not build: " + what);
    }

    private XPathSelector selector(XPathExecutable compiled, Envelope e) throws SaxonApiException {
        XPathSelector s = compiled.load();
        s.setContextItem(xml.document(e));
        return s;
    }
}
