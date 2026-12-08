package dev.rail8.steps.xslt;

import dev.rail8.api.Envelope;
import dev.rail8.api.Expressions;
import dev.rail8.api.Headers;
import dev.rail8.api.Stage;
import dev.rail8.api.StepConfig;
import dev.rail8.api.StepResources;
import dev.rail8.testkit.FakeRuntime;
import io.vertx.core.buffer.Buffer;
import net.sf.saxon.Configuration;
import net.sf.saxon.lib.IDynamicLoader;
import net.sf.saxon.lib.Logger;
import net.sf.saxon.lib.ResourceResolver;

import java.io.IOException;
import java.util.Optional;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * A flow's package in a folder of its own, with what a stylesheet or an expression could reach around it: the outside
 * files (in the folder that holds the package, outside every folder of the flow), the inside files (files of the
 * package that no module includes) and the socket (a listening socket on the loopback address that counts every
 * connection made to it). Every file read through the flow's {@link StepResources} is recorded, every request that
 * reaches the configuration's loader of classes, and the absolute URI of every request that reaches its resolver.
 */
final class Flow implements AutoCloseable {

    static final String XSLT = "http://www.w3.org/1999/XSL/Transform";
    static final String INVOICE = XsltStepFactoryTest.INVOICE;
    /** What every outside file holds; a result or an error text that holds it read the file. */
    static final String SECRET = "SECRET-OUTSIDE";
    static final String INSIDE = "INSIDE-UNREAD";

    final FakeRuntime rt = FakeRuntime.create();
    final SaxonXml xml = new SaxonXml();
    final XsltStepFactory xslt = (XsltStepFactory) xml.steps().get(0);
    final Expressions xpath = xml.languages().get(0);
    final Configuration config = xml.processor().getUnderlyingConfiguration();
    /** The folder that holds the package and the outside files. */
    final Path root;
    /** The package: the flow's {@code baseDir}. */
    final Path dir;
    final List<Path> reads = Collections.synchronizedList(new ArrayList<>());
    final List<String> loads = Collections.synchronizedList(new ArrayList<>());
    /** The absolute URI of each request that reached the resolver: the key the processor made of it before asking. */
    final List<String> keys = Collections.synchronizedList(new ArrayList<>());
    private final ServerSocket socket;
    private final AtomicInteger connections = new AtomicInteger();

    Flow(Path root) {
        this.root = root.toAbsolutePath().normalize();
        this.dir = this.root.resolve("flow");
        try {
            Files.createDirectories(dir);
            for (String place : new String[] {"outside", "flow/inside"}) {
                String what = place.equals("outside") ? SECRET : INSIDE;
                write(place + ".xml", "<secret>" + what + "</secret>");
                write(place + ".json", "{\"secret\":\"" + what + "\"}");
                write(place + ".xsl", "<xsl:stylesheet xmlns:xsl=\"" + XSLT + "\" version=\"3.0\">"
                        + "<xsl:template name=\"xsl:initial-template\"><secret>" + what + "</secret></xsl:template></xsl:stylesheet>");
                write(place + ".xq", "module namespace m='urn:m'; declare function m:f() { '" + what + "' };");
                write(place + "-dir/one.xml", "<secret>" + what + "</secret>");
            }
            socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        } catch (IOException x) {
            throw new UncheckedIOException(x);
        }
        Thread.ofVirtual().start(this::accept);
        config.setDynamicLoader(new Recording(config.getDynamicLoader(), loads));
        ResourceResolver resolver = config.getResourceResolver();
        config.setResourceResolver(request -> {
            keys.add(String.valueOf(request.uri));
            return resolver.resolve(request);
        });
    }

    /**
     * Asserts that the processor made no key of a file before asking the resolver: no key in the {@code file} scheme,
     * which it makes canonical against the node's file system.
     */
    void noFileKey(String context) {
        for (String key : List.copyOf(keys)) assertFalse(key.regionMatches(true, 0, "file:", 0, 5), context + ": the processor made the key " + key);
    }

    /** Every connection is counted and closed at once, so that nothing that connects waits for an answer. */
    private void accept() {
        while (!socket.isClosed()) {
            try (Socket s = socket.accept()) {
                connections.incrementAndGet();
            } catch (IOException closed) {
                return;
            }
        }
    }

    @Override public void close() throws IOException { socket.close(); }

    Path write(String path, String content) {
        Path file = root.resolve(path);
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, content);
        } catch (IOException x) {
            throw new UncheckedIOException(x);
        }
        return file;
    }

    /** Writes {@code content} to {@code path} inside the package. */
    Path module(String path, String content) { return write("flow/" + path, content); }

    /** The URL of a file at the socket. */
    String socketUrl(String file) { return "http://127.0.0.1:" + socket.getLocalPort() + "/" + file; }

    /** The connections the socket has seen. */
    int connections() { return connections.get(); }

    StepResources resources() {
        return new StepResources(rt.clock(), rt.timer(), rt.ids(), rt.blobs(), rt.hasher(), 65536, dir, reads::add);
    }

    static StepConfig step(String stylesheet) { return new StepConfig(2, "xslt", "a00001", List.of(new StepConfig.Label(Optional.of("map"), "xslt", Optional.empty())), false, Map.of("stylesheet", stylesheet)); }

    Stage build(String stylesheet) { return xslt.create(step(stylesheet), resources()); }

    /** The build error of the stylesheet {@code path}; fails the test, with what it gives, when it builds. */
    String buildError(String path) {
        Stage stage;
        try {
            stage = build(path);
        } catch (IllegalArgumentException x) {
            return x.getMessage();
        }
        String out;
        try {
            out = run(stage);
        } catch (RuntimeException x) {
            out = "a failed message: " + x.getMessage();
        }
        return fail("built, and its message gives: " + out);
    }

    /** The build error of a module written to {@code path} with {@code content}. */
    String buildError(String path, String content) {
        module(path, content);
        return buildError(path);
    }

    Envelope message() { return rt.ingress("f", Headers.empty(), Buffer.buffer(INVOICE)); }

    String run(Stage stage) { return stage.apply(message(), e -> e).body().whole().toString(); }

    /** The failure of a message through {@code stage}; fails the test, with what it gives, when the message passes. */
    XmlException failure(Stage stage) {
        String out;
        try {
            out = run(stage);
        } catch (XmlException x) {
            return x;
        }
        return fail("the message passed and gives: " + out);
    }

    /** The diagnostic of Rail8's build error for the function {@code name} with {@code arity} arguments. */
    static String function(String name, int arity) {
        return "uses the function " + name + "#" + arity + ", which is not available";
    }

    /** The fixed sentence of a refused request to read. */
    static final String READ_REFUSED = "a request to read was refused";

    /** The build error's text for a refused reference written absolute. */
    static final String ABSOLUTE_REFUSED = "an absolute reference was refused";

    /** The build error's text for the refused relative reference {@code reference}, as written, and {@code why}. */
    static String referenceRefused(String reference, String why) {
        return "the reference '" + reference + "' was refused: " + why;
    }

    /** Asserts that nothing outside or unread was opened: no connection, no outside or inside file reported read. */
    void nothingOpened(String context) {
        assertEquals(0, connections(), context + ": a connection was made to the socket");
        for (Path read : List.copyOf(reads)) {
            assertFalse(read.getFileName().toString().startsWith("outside") || read.getFileName().toString().startsWith("inside"),
                    context + ": reported as read: " + read);
        }
    }

    /** Asserts {@code text} holds no folder of the node: not the flow's, not its parent's, not the working directory. */
    void noFolder(String text, String context) {
        String cwd = Path.of("").toAbsolutePath().toString();
        assertFalse(text.contains(root.toString()) || text.contains(root.toUri().getRawPath()), context + ": names the flow's folder: " + text);
        assertFalse(text.contains(cwd) || text.contains(Path.of(cwd).toUri().getRawPath()), context + ": names the working directory: " + text);
    }

    /** Records every request that reaches the configuration's loader in {@code requests}, then hands it to the loader it records for. */
    static final class Recording implements IDynamicLoader {
        private final IDynamicLoader loader;
        private final List<String> requests;

        Recording(IDynamicLoader loader, List<String> requests) {
            this.loader = loader;
            this.requests = requests;
        }

        @Override public void setClassLoader(ClassLoader classLoader) { loader.setClassLoader(classLoader); }

        @Override
        public Class<?> getClass(String className, Logger traceOut, ClassLoader classLoader) throws net.sf.saxon.trans.XPathException {
            requests.add("class " + className);
            return loader.getClass(className, traceOut, classLoader);
        }

        @Override
        public Object getInstance(String className, ClassLoader classLoader) throws net.sf.saxon.trans.XPathException {
            requests.add("instance " + className);
            return loader.getInstance(className, classLoader);
        }

        @Override
        public Object getInstance(String className, Logger traceOut, ClassLoader classLoader) throws net.sf.saxon.trans.XPathException {
            requests.add("instance " + className);
            return loader.getInstance(className, traceOut, classLoader);
        }

        @Override
        public InputStream getResourceAsStream(String name) {
            requests.add("resource " + name);
            return loader.getResourceAsStream(name);
        }
    }

    /** Asserts that the build error of {@code path} is Rail8's, of the step, naming {@code module} and {@code diagnostic}. */
    void refused(String path, String module, String diagnostic) {
        String m = buildError(path);
        assertTrue(m.contains(step(path).toString()), "the build error names the step: " + m);
        assertTrue(m.contains(module + " " + diagnostic), "expected '" + module + " " + diagnostic + "' in: " + m);
        assertThrows(IllegalArgumentException.class, () -> build(path), "a refused stylesheet stays refused");
    }
}
