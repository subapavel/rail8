package dev.rail8.runtime.flow;

import dev.rail8.core.flow.EndpointUse;
import dev.rail8.api.Ack;
import dev.rail8.api.Component;
import dev.rail8.api.Consumer;
import dev.rail8.api.EndpointConfig;
import dev.rail8.api.Envelope;
import dev.rail8.api.Health;
import dev.rail8.api.Pipeline;
import dev.rail8.api.Producer;
import dev.rail8.api.plugin.HttpIngress;
import dev.rail8.components.http.HttpAdapter;
import dev.rail8.runtime.adapter.AdapterComponent;
import dev.rail8.api.plugin.ComponentContext;
import dev.rail8.ingress.SharedHttpPort;
import dev.rail8.runtime.time.VertxTimer;
import dev.rail8.core.flow.FlowBuilder;
import dev.rail8.core.flow.FlowDefinition;
import dev.rail8.core.record.InMemoryMessageStore;
import dev.rail8.core.record.MessageStore;
import dev.rail8.core.record.Meter;
import dev.rail8.core.record.Page;
import dev.rail8.core.record.Snapshot;
import dev.rail8.schemas.Documents;
import dev.rail8.steps.validate.XsdValidate;
import dev.rail8.steps.xslt.SaxonXml;
import dev.rail8.testkit.FakeRuntime;
import dev.rail8.testkit.OneContext;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClientAgent;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * GATE check 3 end to end on real sockets: HTTP → validate → extractKey → route → XSLT → HTTP partner → 200 carrying the
 * partner's reply. The demo flow, the real http component on both ends (its consumer at {@code /in}, its producer to a
 * partner served by Vert.x on the loopback interface), the pipeline run by the consumer's handler on the message's virtual
 * thread, snapshots in the in-memory store.
 *
 * <p>The partner step is {@code retryable}: a failed send parks the message thread in the retry's pause on the
 * {@link FakeRuntime} timer, which this test never advances (FIX-21). So every wait here is bounded by {@link #BOUND_SECONDS},
 * a recorded partner-send failure fails the request's wait at once with that failure's message, and the teardown interrupts
 * a message thread still running (the pause gives up and the request is answered) before it stops the consumer.
 */
@Timeout(60)
class InvoiceSyncHttpTest {

    /** The foreign partner's password, in its url's user info: recognizable wherever it would leak. */
    static final String PASSWORD = "leaky-pw-4711";
    static final String USER_INFO = "rail8:" + PASSWORD;

    static final Path DEMO = Path.of("../../examples/demo");
    /** Every wait in this test: well under the class timeout, so a stuck wait fails with what it waited for. */
    static final long BOUND_SECONDS = 10;
    static Vertx vertx;
    static SharedHttpPort httpPort;
    static HttpClientAgent caller;
    static Context callerContext;   // every call of caller starts on it
    static Buffer invoice;
    static Buffer ack;
    static JsonObject flowDoc;

    final FakeRuntime rt = FakeRuntime.create();
    final AdapterComponent http = AdapterComponent.begun(new HttpAdapter(), new ComponentContext(vertx, rt.blobs(), rt.ids(), new VertxTimer(vertx), rt.clock(), httpPort));
    final InMemoryMessageStore store = new InMemoryMessageStore();
    final List<String> partnerSaw = new CopyOnWriteArrayList<>();
    /** The headers of every request the partner got, names lower-cased, as {@code name: value}. */
    final List<String> partnerHeaders = new CopyOnWriteArrayList<>();
    /** Every failed partner send, in order, and the first one as soon as it is recorded. */
    final List<Throwable> sendFailures = new CopyOnWriteArrayList<>();
    final CompletableFuture<Throwable> firstSendFailure = new CompletableFuture<>();
    /** The message threads inside the consumer's handler right now. */
    final Set<Thread> running = ConcurrentHashMap.newKeySet();
    HttpServer partner;
    Consumer in;
    int port;

    @BeforeAll
    static void start() throws IOException {
        vertx = Vertx.vertx();
        caller = vertx.createHttpClient();
        callerContext = vertx.getOrCreateContext();
        httpPort = SharedHttpPort.loopback(vertx, Map.of("http", HttpAdapter.PREFIX)).await();
        invoice = Buffer.buffer(Files.readAllBytes(DEMO.resolve("fixtures/sample-invoice.xml")));
        ack = Buffer.buffer(Files.readAllBytes(DEMO.resolve("fixtures/partner-ack.xml")));
        flowDoc = Documents.read(DEMO.resolve("flows/invoice-sync.yaml"));
        // the flow also names the cookie and every header that carries a caller's proof, so a test can show none is forwarded
        List<String> forward = new ArrayList<>(flowDoc.getJsonArray("forwardHeaders").stream().map(String::valueOf).toList());
        forward.add("cookie");
        forward.addAll(HttpIngress.PROOF_HEADERS.stream().sorted().toList());
        flowDoc.put("forwardHeaders", forward);
    }

    @AfterAll
    static void stop() {
        within(caller.close(), "the caller's close");
        within(httpPort.close(), "the HTTP port's close");
        within(vertx.close(), "Vert.x's close");
    }

    /** {@code f}'s result within {@link #BOUND_SECONDS}; a failed future throws its cause, a pending one fails naming {@code what}. */
    static <T> T within(Future<T> f, String what) {
        try {
            return f.await(BOUND_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException stuck) {
            return fail(what + " did not complete within " + BOUND_SECONDS + " s");
        }
    }

    /** The http adapter as the node runs it, except that each failed producer send is recorded before the pipeline sees it. */
    Component recordingSendFailures(AdapterComponent real) {
        return new Component() {
            @Override public String scheme() { return real.scheme(); }
            @Override public dev.rail8.api.settings.Forms forms() { return real.forms(); }
            @Override public Consumer consumer(dev.rail8.api.Inbound in, Function<Envelope, Future<Ack>> handler) { return real.consumer(in, handler); }
            @Override public Future<Health> health() { return real.health(); }
            @Override public Optional<String> target(dev.rail8.api.Outbound out) { return real.target(out); }
            @Override public Producer producer(dev.rail8.api.Outbound out) {
                Producer p = real.producer(out);
                return new Producer() {
                    @Override public Future<Envelope> send(Envelope e, dev.rail8.api.Call call) {
                        return p.send(e, call).onFailure(failure -> {
                            sendFailures.add(failure);
                            firstSendFailure.complete(failure);
                        });
                    }
                    @Override public Future<Void> close() { return p.close(); }
                };
            }
        };
    }

    /** Where each message thread still in the handler sits: its stack. */
    String where() {
        StringBuilder b = new StringBuilder();
        for (Thread t : running) {
            b.append("\n  ").append(t);
            for (StackTraceElement frame : t.getStackTrace()) b.append("\n    at ").append(frame);
        }
        return running.isEmpty() ? "none in the handler" : b.toString();
    }

    @BeforeEach
    void wire() {
        partner = within(vertx.createHttpServer().requestHandler(req -> req.body().onSuccess(b -> {
            partnerSaw.add(req.path() + " " + req.getHeader("content-type") + " " + b);
            req.headers().forEach((name, value) -> partnerHeaders.add(name.toLowerCase(Locale.ROOT) + ": " + value));
            req.response().putHeader("content-type", "application/xml").end(ack);
        })).listen(0, "127.0.0.1"), "the partner's listen");
        rt.withComponent(recordingSendFailures(http));
        String base = "http://127.0.0.1:" + partner.actualPort();
        Map<String, EndpointConfig> endpoints = Map.of(
                "partner-domestic", new EndpointConfig("partner-domestic", URI.create(base + "/echo"), Map.of("url", base + "/echo", "maxBodyBytes", 1_048_576)),
                "partner-foreign", new EndpointConfig("partner-foreign", URI.create(base + "/echo-foreign"),
                        Map.of("url", base.replace("://", "://" + USER_INFO + "@") + "/echo-foreign", "maxBodyBytes", 1_048_576)));
        FlowDefinition def = FlowDefinition.from(flowDoc.getMap());
        SaxonXml xml = new SaxonXml();
        Pipeline pipeline = new FlowBuilder(rt.runtime(), Stream.concat(new XsdValidate().steps().stream(), xml.steps().stream()).toList(), xml.languages(), endpoints).recording(store, Meter.system()).build(def, DEMO);
        // the consumer's handler: the sync flow's reply is the ACK (ARCHITECTURE §4); the delivery-mode wrapper proper is P1-08
        EndpointConfig httpIn = new EndpointConfig("http-in", URI.create("http://127.0.0.1:0/in"), Map.of("address", "/in"));
        Consumer consumer = http.consumer(EndpointUse.inbound(http.forms(), httpIn, def.id(), def.maxBodyBytes()), e -> {
            running.add(Thread.currentThread());
            try {
                return Future.succeededFuture(new Ack.Reply(pipeline.apply(e)));
            } catch (Exception failure) {   // an interrupted await (the teardown's) throws InterruptedException, sneakily
                return Future.failedFuture(failure);
            } finally {
                running.remove(Thread.currentThread());
            }
        });
        within(consumer.start(), "the consumer's start");
        in = consumer;
        port = httpPort.port();
    }

    @AfterEach
    void down() {
        // a message parked in the retry's pause on the fake timer gives up when interrupted: its request is answered
        running.forEach(Thread::interrupt);
        if (in != null) {
            try {
                in.stop().await(BOUND_SECONDS, TimeUnit.SECONDS);
            } catch (TimeoutException stuck) {
                fail("the consumer did not stop within " + BOUND_SECONDS + " s; message threads: " + where());
            }
        }
        if (partner != null) within(partner.close(), "the partner's close");
    }

    record Answer(int status, String contentType, String body, String messageId) {}

    /**
     * Posts {@code body} to the flow and returns the answer; fails at once when a partner send failed first (its retry would
     * wait on the fake timer for good), naming that failure, and fails naming where the message threads sit when there is
     * no answer within {@link #BOUND_SECONDS}. The request also carries {@code headers}, names and values in turn.
     */
    Answer post(Buffer body, String... headers) {
        CompletableFuture<Answer> answer = OneContext.call(callerContext, () -> caller.request(new RequestOptions().setMethod(HttpMethod.POST).setAbsoluteURI("http://127.0.0.1:" + port + "/http/in"))
                .compose(req -> {
                    req.putHeader("content-type", "application/xml");
                    req.putHeader("x-request-id", "r-42");
                    for (int i = 0; i < headers.length; i += 2) req.headers().add(headers[i], headers[i + 1]);
                    return req.send(body);
                })
                .compose(res -> res.body().map(b -> new Answer(res.statusCode(), res.getHeader("content-type"), b.toString(), res.getHeader("x-message-id")))))
                .toCompletionStage().toCompletableFuture();
        Throwable requestFailed = null;
        try {
            CompletableFuture.anyOf(answer, firstSendFailure).get(BOUND_SECONDS, TimeUnit.SECONDS);
        } catch (ExecutionException failed) {
            requestFailed = failed.getCause();
        } catch (TimeoutException stuck) {
            return fail("no answer within " + BOUND_SECONDS + " s; partner-send failures " + sendFailures + "; message threads: " + where());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return fail("interrupted while waiting for the answer", interrupted);
        }
        if (firstSendFailure.isDone()) {
            Throwable first = firstSendFailure.join();
            return fail("the partner send failed: " + first + " (all: " + sendFailures + "); the retry would wait on the fake timer", first);
        }
        if (requestFailed != null) return fail("the request to /in failed: " + requestFailed, requestFailed);
        return answer.join();
    }

    @Test
    void theInvoiceGoesInOverHttpAndThePartnersReplyComesBackAs200() {
        Answer a = post(invoice);
        assertEquals(200, a.status());
        assertEquals(ack.toString(), a.body(), "the partner's reply is the HTTP reply");
        assertEquals("application/xml", a.contentType());
        assertEquals(1, partnerSaw.size());
        assertTrue(partnerSaw.get(0).startsWith("/echo application/xml"), partnerSaw.get(0));
        assertTrue(partnerSaw.get(0).contains("<PartnerInvoice number=\"4711\" currency=\"CZK\">") && partnerSaw.get(0).contains("<Total>550.5</Total>"), "the mapped invoice reached the partner: " + partnerSaw.get(0));
        List<String> ids = within(store.findByKey("invoiceId", "4711", Optional.empty(), Page.MAX_LIMIT), "the key search").items().stream()
                .map(MessageStore.Found::id).toList();
        assertEquals(1, ids.size(), "the message is on record by its business key");
        List<Snapshot> t = within(store.timeline(ids.get(0)), "the timeline read");
        assertEquals(List.of("", "a00001", "a00002", "b00001", "a00004", "a00005"), t.stream().map(Snapshot::stepPath).toList(),
                "the router's row is written under the path of the branch it took, Domestic");
        assertEquals("r-42", t.get(0).headers().get("x-request-id"), "what arrived is what was recorded");
        assertEquals("200", String.valueOf(t.get(5).props().asMap().get("http.status")), "the partner's status on the reply snapshot");
    }

    @Test
    void anInvoiceWithoutAnIdIsA422WithAFixedTextItsHistoryNamesTheValidateStepAndNothingReachesThePartner() {
        Answer a = post(Buffer.buffer(invoice.toString().replace("<Id>4711</Id>", "")));
        assertEquals(422, a.status(), "an invalid input is the sender's fault, by kind");
        assertEquals("the message is invalid", a.body(), "the caller learns the kind of fault, not the flow's steps");
        List<Snapshot> t = within(store.timeline(a.messageId()), "the timeline read");
        assertEquals("a00001", t.getLast().stepPath(), "the history of the message the answer names: " + t);
        assertTrue(t.getLast().error().orElse("").contains("validation failed at step 'validate'"), "the detail is in the history: " + t.getLast().error());
        assertEquals(List.of(), partnerSaw);
    }

    /**
     * A caller that presents every kind of proof, and the UI's session cookie, while the flow names each of those headers in
     * {@code forwardHeaders}: the flow runs, no step record holds any of them, and the partner gets none of them.
     */
    @Test
    void aCallersProofIsInNoRecordAndIsNeverForwarded() {
        List<String> proof = List.of("Authorization", "Basic " + java.util.Base64.getEncoder().encodeToString("erp:proof-password".getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                "X-API-Key", "proof-key", "apikey", "proof-apikey", "Rail8-Sender", "proof-sender", "Rail8-Proxy-Secret", "proof-proxy-secret",
                "X-Forwarded-Client-Cert", "proof-client-cert", "Proxy-Authorization", "Bearer proof-proxy-token",
                "Cookie", "rail8-session=proof-session; theme=dark");
        Answer a = post(invoice, proof.toArray(String[]::new));
        assertEquals(200, a.status());
        List<String> ids = within(store.findByKey("invoiceId", "4711", Optional.empty(), Page.MAX_LIMIT), "the key search").items().stream()
                .map(MessageStore.Found::id).toList();
        List<Snapshot> t = within(store.timeline(ids.getFirst()), "the timeline read");
        assertEquals("r-42", t.getFirst().headers().get("x-request-id"), "the other headers are recorded");
        assertEquals("theme=dark", t.getFirst().headers().get("cookie"), "other cookies are recorded");
        String history = t.toString() + " " + partnerHeaders + " " + partnerSaw;
        for (String held : List.of("proof-", "erp:", "ZXJwOnByb29mLXBhc3N3b3Jk")) {
            assertFalse(history.contains(held), "a record or the partner holds what the caller presented (" + held + "): " + history);
        }
        for (Snapshot s : t) {
            for (String name : s.headers().asMap().keySet()) {
                assertFalse(HttpIngress.PROOF_HEADERS.contains(name.toLowerCase(Locale.ROOT)), "step " + s.stepPath() + " records the header " + name);
            }
        }
        assertTrue(partnerHeaders.contains("x-request-id: r-42"), "the flow forwards what it names: " + partnerHeaders);
        assertTrue(partnerHeaders.contains("cookie: theme=dark"), "the other cookie is forwarded: " + partnerHeaders);
        for (String line : partnerHeaders) {
            assertFalse(HttpIngress.PROOF_HEADERS.contains(line.substring(0, line.indexOf(':'))), "the partner got " + line);
        }
    }

    /**
     * The foreign partner's url carries user info, as an endpoint of {@code schemaVersion: 1} may: the flow still builds and
     * sends to it, and the history keeps no trace of the password.
     */
    @Test
    void aForeignInvoiceGoesToTheForeignPartnersUrlWhoseUserInfoStillWorks() {
        Answer a = post(Buffer.buffer(invoice.toString().replace("<Currency>CZK</Currency>", "<Currency>EUR</Currency>")));
        assertEquals(200, a.status());
        assertTrue(partnerSaw.get(0).startsWith("/echo-foreign "), partnerSaw.get(0));
        List<String> ids = within(store.findByKey("invoiceId", "4711", Optional.empty(), Page.MAX_LIMIT), "the key search").items().stream()
                .map(MessageStore.Found::id).toList();
        String history = within(store.timeline(ids.getFirst()), "the timeline read").toString();
        assertFalse(history.contains(PASSWORD), "the history never shows the url's password: " + history);
    }
}
