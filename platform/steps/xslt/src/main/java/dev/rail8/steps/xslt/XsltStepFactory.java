package dev.rail8.steps.xslt;

import dev.rail8.api.Body;
import dev.rail8.api.Envelope;
import dev.rail8.api.Stage;
import dev.rail8.api.StepConfig;
import dev.rail8.api.StepFactory;
import dev.rail8.api.StepResources;
import io.vertx.core.buffer.Buffer;
import net.sf.saxon.s9api.SaxonApiException;
import net.sf.saxon.s9api.Serializer;
import net.sf.saxon.s9api.Xslt30Transformer;
import net.sf.saxon.s9api.XsltCompiler;
import net.sf.saxon.s9api.XsltExecutable;
import net.sf.saxon.trans.XPathException;

import javax.xml.transform.stream.StreamSource;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The {@code xslt} step: {@code stylesheet} (a path relative to the flow file) compiled at build time and applied to the
 * body's document view; the result is the next step's body, written to the blob store under the envelope's
 * {@link Envelope#nextKey() next key} (the run's own from its second attempt on) and the flow's body limit, with
 * {@code content-type} from the stylesheet's output method.
 *
 * <p>The stylesheet is compiled against the module's lists under its configuration ({@link ClosedConfiguration}): the
 * principal module and every module it includes or imports, and every entity they name, are read by the build
 * ({@link BuildScope}), confined to the package and its dependencies and reported as read, and handed to the processor
 * under their spellings, never under a path of the node. A refusal during the compilation is a build error naming the
 * step, the principal module, the module it happened in and what was refused, whatever the processor did with it. While
 * a message runs nothing is read: a refusal there fails the message with the fixed sentence of its kind, also when the
 * stylesheet caught it, and no result is delivered.
 *
 * <p>One compilation serves every build whose principal module has the same spelling and the same bytes and in which
 * every module and entity the compilation read resolves again to a file of the same spelling and bytes
 * ({@link CompiledFiles}); a build elsewhere compiles its own.
 *
 * @since 0.1
 */
public final class XsltStepFactory implements StepFactory {

    static final String CONFIG_SCHEMA = """
            {"type":"object","required":["stylesheet"],"properties":{"stylesheet":{"type":"string","minLength":1}}}""";

    private final SaxonXml xml;
    /** By the principal module's spelling and bytes: one per distinct set of files its compilation read. */
    private final Map<CompiledFiles.Key, List<Compiled>> compiled = new ConcurrentHashMap<>();

    XsltStepFactory(SaxonXml xml) {
        this.xml = xml;
    }

    @Override public String type() { return "xslt"; }

    @Override public String configSchema() { return CONFIG_SCHEMA; }

    /** Stylesheets compiled and kept so far: one per principal module and distinct set of files the compilation read. */
    public int compiledStylesheets() { return compiled.values().stream().mapToInt(List::size).sum(); }

    /** A compiled stylesheet and what its compilation read. */
    private record Compiled(CompiledFiles files, XsltExecutable executable) { }

    @Override
    public Stage create(StepConfig step, StepResources resources) {
        String stylesheet = step.requireString("stylesheet");
        Path file;
        try {
            file = resources.file(stylesheet);
        } catch (IllegalArgumentException outside) {   // its text names folders of the node: not passed on
            throw new IllegalArgumentException(step + ": the stylesheet is not a file of the flow's package or of a dependency");
        }
        XsltExecutable executable = compile(step, stylesheet, file, resources);
        long maxBodyBytes = resources.maxBodyBytes();
        return Stage.of(e -> {
            byte[] out;
            String contentType;
            try (Refusals.Run run = new Refusals.Run()) {
                try {
                    Xslt30Transformer t = executable.load30();
                    ByteArrayOutputStream buffer = new ByteArrayOutputStream();
                    Serializer serializer = t.newSerializer(buffer);
                    t.transform(xml.document(e).asSource(), serializer);
                    out = buffer.toByteArray();
                    contentType = contentType(serializer.getOutputProperty(Serializer.Property.METHOD));
                } catch (SaxonApiException x) {
                    if (run.first() != null) throw refused(e, step, run);
                    throw new XmlException(e.id(), dev.rail8.api.Fault.Kind.INTERNAL, step + " failed", x);
                }
                if (run.first() != null) throw refused(e, step, run);
            }
            Body body = resources.blobs().write(e.nextKey(), Buffer.buffer(out), maxBodyBytes).await();
            return e.next(body).withHeader(Envelope.H_CONTENT_TYPE, contentType);
        });
    }

    /** The failure of a message in which the module refused a request or a value: the fixed sentence of its kind. */
    private static XmlException refused(Envelope e, StepConfig step, Refusals.Run run) {
        return new XmlException(e.id(), dev.rail8.api.Fault.Kind.INTERNAL, step + " failed: " + run.first().what());
    }

    private XsltExecutable compile(StepConfig step, String stylesheet, Path file, StepResources resources) {
        byte[] source;
        try {
            source = Files.readAllBytes(file);
        } catch (NoSuchFileException x) {
            throw new IllegalArgumentException(step + ": stylesheet not found: " + stylesheet, x);
        } catch (IOException x) {
            throw new IllegalArgumentException(step + ": stylesheet " + stylesheet + " cannot be read", x);
        }
        XsltExecutable fresh;
        CompiledFiles.Recorder reads;
        try (BuildScope scope = new BuildScope(resources, file, source)) {
            reads = scope.reads();
            for (Compiled entry : compiled.getOrDefault(reads.key(), List.of())) {
                if (entry.files().sameIn(scope.principal(), file, resources)) return entry.executable();   // reported what it read, as a compile here would
            }
            try {
                StreamSource in = new StreamSource(new ByteArrayInputStream(source), scope.principal());
                XsltCompiler compiler = xml.processor().newXsltCompiler();
                compiler.setResourceResolver(xml.processor().getUnderlyingConfiguration().getResourceResolver());
                fresh = compiler.compile(in);
                ClosedConfiguration.checkSerialization(fresh.getUnderlyingCompiledStylesheet().getDeclaredSerializationProperties().getProperties());
            } catch (SaxonApiException x) {
                throw doesNotCompile(step, scope, x.getMessage(), x);
            } catch (XPathException x) {
                throw doesNotCompile(step, scope, x.getMessage(), x);
            } catch (RuntimeException x) {   // Saxon failing inside: still the flow's build error
                throw doesNotCompile(step, scope, x.toString(), x);
            }
            // a refusal the processor put off until the code runs, or passed over: still the build's
            if (scope.first() != null) throw doesNotCompile(step, scope, null, null);
        }
        // two builds of the same files at once may both keep theirs: the second is never served, the first matches first
        compiled.computeIfAbsent(reads.key(), k -> new CopyOnWriteArrayList<>()).add(new Compiled(reads.files(), fresh));
        return fresh;
    }

    /** The build error: the module's refusal when the compilation recorded one, else the processor's text. */
    private static IllegalArgumentException doesNotCompile(StepConfig step, BuildScope scope, String saxons, Exception x) {
        Refusals.Refusal refusal = scope.first();
        String why = refusal != null ? refusal.module() + " " + refusal.what() : saxons;
        return new IllegalArgumentException(step + ": stylesheet " + scope.principal() + " does not compile: " + why, refusal != null ? null : x);
    }
    /** The reply's content type from the stylesheet's output method; {@code application/xml} when it declares none. */
    static String contentType(String method) {
        if (method == null) return "application/xml";
        return switch (method) {
            case "text" -> "text/plain";
            case "json" -> "application/json";
            case "html" -> "text/html";
            case "xhtml" -> "application/xhtml+xml";
            default -> "application/xml";
        };
    }
}
