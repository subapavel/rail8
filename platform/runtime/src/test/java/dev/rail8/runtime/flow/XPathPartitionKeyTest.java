package dev.rail8.runtime.flow;

import dev.rail8.api.Ack;
import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.core.dlq.InMemoryDlq;
import dev.rail8.core.flow.Delivery;
import dev.rail8.core.flow.FlowBuilder;
import dev.rail8.core.flow.FlowDefinition;
import dev.rail8.core.queue.InMemoryWorkQueue;
import dev.rail8.core.queue.WorkQueue;
import dev.rail8.core.record.InMemoryMessageStore;
import dev.rail8.core.record.Meter;
import dev.rail8.steps.xslt.SaxonXml;
import dev.rail8.testkit.FakeRuntime;
import io.vertx.core.buffer.Buffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The key extractor of {@code partitionBy}, an xpath expression built through the real flow builder, holds to the lists of
 * the xslt module: a function off the list does not build, a permitted function taken as an item answers what its call
 * answers, and a request to read at a message fails the message with a fixed sentence and opens nothing.
 */
@Timeout(30)
class XPathPartitionKeyTest {

    static final String SECRET = "SECRET-OUTSIDE";
    static final String INVOICE = "<Invoice><Id>4711</Id></Invoice>";
    static final String SERIALIZATION = "http://www.w3.org/2010/xslt-xquery-serialization";

    @TempDir Path tmp;
    final FakeRuntime rt = FakeRuntime.create();
    final SaxonXml xml = new SaxonXml();
    final InMemoryWorkQueue queue = new InMemoryWorkQueue(rt.clock());
    Path dir;
    ServerSocket socket;
    final AtomicInteger connections = new AtomicInteger();

    @BeforeEach
    void files() throws IOException {
        dir = Files.createDirectories(tmp.resolve("flow"));
        Files.writeString(tmp.resolve("outside.xml"), "<secret>" + SECRET + "</secret>");
        Files.writeString(tmp.resolve("outside-params.xml"), "<serialization-parameters xmlns='" + SERIALIZATION + "'><method value='text'/></serialization-parameters>");
        socket = new ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress());
        Thread.ofVirtual().start(() -> {
            while (!socket.isClosed()) {
                try (Socket s = socket.accept()) {
                    connections.incrementAndGet();
                } catch (IOException closed) {
                    return;
                }
            }
        });
    }

    @AfterEach
    void close() throws IOException { socket.close(); }

    String socketUrl(String file) { return "http://127.0.0.1:" + socket.getLocalPort() + "/" + file; }

    static FlowDefinition keyed(String expression) {
        Map<String, Object> doc = new HashMap<>();
        doc.put("schemaVersion", 1);
        doc.put("kind", "flow");
        doc.put("id", "orders");
        doc.put("version", "0.1.0");
        doc.put("from", Map.of("endpoint", "in"));
        doc.put("delivery", Map.of("mode", "at-least-once"));
        doc.put("limits", Map.of("maxBodyBytes", 65_536, "maxInFlight", 4));
        doc.put("partitionBy", "invoice");
        doc.put("steps", List.of(Map.of("type", "extractKey", "id", "a00001", "name", "key", "language", "xpath", "key", "invoice", "xpath", expression)));
        return FlowDefinition.from(doc);
    }

    Delivery delivery(String expression) {
        return new FlowBuilder(rt.runtime(), xml.steps(), xml.languages(), Map.of()).recording(new InMemoryMessageStore(), Meter.system())
                .queue(queue).dlq(new InMemoryDlq()).delivery(keyed(expression), dir);
    }

    Envelope message(String value) {
        return rt.ingress("orders", Headers.empty(), Buffer.buffer("<Invoice><Id>4711</Id><Target>" + value + "</Target></Invoice>"));
    }

    @Test
    void aFunctionOffTheListDoesNotBuildAsAKeyExtractor() {
        String outside = tmp.resolve("outside.xml").toUri().toString();
        List<String> wrong = new ArrayList<>();
        Map<String, String> refused = new java.util.LinkedHashMap<>();
        refused.put("string(doc('" + outside + "'))", "doc#1");
        refused.put("string(doc#1('" + socketUrl("outside.xml") + "'))", "doc#1");
        refused.put("unparsed-text('" + outside + "')", "unparsed-text#1");
        refused.put("'" + outside + "' => unparsed-text()", "unparsed-text#1");
        refused.put("string(count(collection('" + tmp.toUri() + "')))", "collection#1");
        refused.put("string(Q{http://www.w3.org/2005/xpath-functions}doc('" + outside + "'))", "doc#1");
        refused.put("environment-variable('PATH')", "environment-variable#1");
        refused.put("string(static-base-uri())", "static-base-uri#0");
        refused.put("system-property('user.dir')", "system-property#1");
        for (Map.Entry<String, String> r : refused.entrySet()) {
            try {
                delivery(r.getKey());
                wrong.add(r.getKey() + " -> built");
            } catch (IllegalArgumentException x) {
                if (!x.getMessage().contains("uses the function " + r.getValue() + ", which is not available")) wrong.add(r.getKey() + " -> " + x.getMessage());
            }
        }
        assertTrue(wrong.isEmpty(), wrong.size() + " cases:\n" + String.join("\n", wrong));
        assertEquals(0, connections.get(), "a connection was made to the socket");
    }

    String key(Delivery delivery, Envelope e) {
        assertEquals(new Ack.Accepted(e.id()), delivery.apply(e).await());
        for (WorkQueue.Item i : queue.snapshot()) if (i.messageId().equals(e.id())) return i.partitionKey();
        throw new AssertionError("not queued: " + e.id());
    }

    @Test
    void aPermittedFunctionTakenAsAnItemAnswersWhatItsCallAnswers() {
        assertEquals("a4711", key(delivery("concat('a', /Invoice/Id)"), message("x")));
        assertEquals("a4711", key(delivery("concat#2('a', /Invoice/Id)"), message("x")));
        assertEquals("a4711", key(delivery("let $f := concat#2 return $f('a', /Invoice/Id)"), message("x")));
    }

    static String serializeWithParameterDocument(String target) {
        return "serialize(parse-xml('<a>x</a>'), parse-xml(concat('<s:serialization-parameters xmlns:s=\"" + SERIALIZATION
                + "\"><s:parameter-document value=\"', " + target + ", '\"/></s:serialization-parameters>'))/*)";
    }

    @Test
    void aRequestToReadAtAMessageFailsTheMessageWithAFixedSentenceAndOpensNothing() {
        List<String> wrong = new ArrayList<>();
        for (String target : List.of(tmp.resolve("outside-params.xml").toUri().toString(), socketUrl("params.xml"))) {
            for (String written : List.of("'" + target + "'", "string(/Invoice/Target)")) {
                String expression = serializeWithParameterDocument(written);
                Envelope e = message(target);
                Ack ack = delivery(expression).apply(e).await();
                boolean queued = queue.snapshot().stream().anyMatch(i -> i.messageId().equals(e.id()));
                if (queued) wrong.add(written + " -> queued under " + queue.snapshot());
                if (!(ack instanceof Ack.Nack nack)) {
                    wrong.add(written + " -> " + ack);
                    continue;
                }
                if (!nack.reason().contains("a request to read was refused")) wrong.add(written + " -> not the fixed sentence: " + nack.reason());
                if (nack.reason().contains(target) || nack.reason().contains("params.xml") || nack.reason().contains("parameter-document")
                        || nack.reason().contains("Invoice/Target")) {
                    wrong.add(written + " -> names the target or the expression: " + nack.reason());
                }
            }
        }
        assertTrue(wrong.isEmpty(), wrong.size() + " cases:\n" + String.join("\n", wrong));
        assertEquals(0, connections.get(), "a connection was made to the socket");
    }
}
