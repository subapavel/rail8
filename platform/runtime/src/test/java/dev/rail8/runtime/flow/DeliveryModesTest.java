package dev.rail8.runtime.flow;

import dev.rail8.core.flow.EndpointUse;
import dev.rail8.api.Ack;
import dev.rail8.api.Consumer;
import dev.rail8.api.EndpointConfig;
import dev.rail8.api.Fault;
import dev.rail8.api.Envelope;
import dev.rail8.api.NackException;
import dev.rail8.components.http.HttpAdapter;
import dev.rail8.runtime.adapter.AdapterComponent;
import dev.rail8.api.plugin.ComponentContext;
import dev.rail8.ingress.SharedHttpPort;
import dev.rail8.runtime.time.VertxTimer;
import dev.rail8.core.dlq.InMemoryDlq;
import dev.rail8.core.flow.Delivery;
import dev.rail8.core.flow.FlowBuilder;
import dev.rail8.core.flow.FlowDefinition;
import dev.rail8.core.flow.FlowWorker;
import dev.rail8.core.queue.InMemoryWorkQueue;
import dev.rail8.core.record.InMemoryMessageStore;
import dev.rail8.core.record.MessageStore;
import dev.rail8.core.record.Meter;
import dev.rail8.core.record.Page;
import dev.rail8.core.record.Snapshot;
import dev.rail8.steps.validate.XsdValidate;
import dev.rail8.steps.xslt.SaxonXml;
import dev.rail8.testkit.FakeRuntime;
import dev.rail8.testkit.NoBlockedPlatformThreads;
import dev.rail8.testkit.RecordingComponent;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.MultiMap;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClientAgent;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * P1-08 delivery modes as the sender sees them over http (ARCHITECTURE §4 lifecycle table, admission, D-049): the flow's
 * delivery handler behind the real http consumer (bound to port 0), a {@link RecordingComponent} as the partner, the
 * in-memory store / queue / DLQ and the fake clock. Sync answers with the partner's reply or the failure's status by kind;
 * at-least-once answers 202 and the {@link FlowWorker} runs the pipeline afterwards; at-most-once answers 202 before
 * anything runs; admission answers 503 + retry-after. The Ack-level cases live in core's {@code DeliveryTest}.
 */
@Timeout(10)
@ExtendWith(NoBlockedPlatformThreads.class)
class DeliveryModesTest {

    /** The demo package's root: every step file reference is a path from it (D-078). */
    static final Path DEMO = Path.of("../../examples/demo");
    static final Buffer ORDER = Buffer.buffer("<order id=\"1\"/>");
    static final Map<String, Object> TO_PARTNER = Map.of("type", "to", "id", "b00101", "name", "partner", "endpoint", "partner");
    static final Map<String, Object> VALIDATE = Map.of("type", "xsd", "id", "b00102", "name", "validate", "schema", "flows/invoice.xsd");
    static final Map<String, Object> MAP_FOR_PARTNER = Map.of("type", "xslt", "id", "b00103", "name", "toPartner", "stylesheet", "flows/invoice-to-partner.xsl");

    static Vertx vertx;
    static SharedHttpPort httpPort;
    static HttpClientAgent caller;
    static Context callerContext;
    static Buffer invoice;

    final FakeRuntime rt = FakeRuntime.create();
    final AdapterComponent http = AdapterComponent.begun(new HttpAdapter(), new ComponentContext(vertx, rt.blobs(), rt.ids(), new VertxTimer(vertx), rt.clock(), httpPort));
    final RecordingComponent partner = new RecordingComponent("mock");
    final InMemoryMessageStore store = new InMemoryMessageStore();
    final InMemoryWorkQueue queue = new InMemoryWorkQueue(rt.clock());
    final InMemoryDlq dlq = new InMemoryDlq();
    final Map<String, EndpointConfig> endpoints = Map.of("partner", new EndpointConfig("partner", URI.create("mock://partner"), Map.of()));
    final List<Consumer> started = new CopyOnWriteArrayList<>();
    final List<CountDownLatch> holds = new CopyOnWriteArrayList<>();
    int port;

    @BeforeAll
    static void start() throws IOException {
        vertx = Vertx.vertx();
        caller = vertx.createHttpClient();
        httpPort = SharedHttpPort.loopback(vertx, Map.of("http", HttpAdapter.PREFIX)).await();
        callerContext = vertx.getOrCreateContext();
        invoice = Buffer.buffer(Files.readAllBytes(Path.of("../../examples/demo/fixtures/sample-invoice.xml")));
    }

    @AfterAll
    static void stop() {
        caller.close().await();
        httpPort.close().await();
        vertx.close().await();
    }

    /** What the http component logs during a case: each record's message and its failure. */
    final List<String> logged = new CopyOnWriteArrayList<>();
    final java.util.logging.Handler capture = new java.util.logging.Handler() {
        @Override public void publish(java.util.logging.LogRecord r) { logged.add(r.getMessage() + (r.getThrown() == null ? "" : " | " + r.getThrown())); }
        @Override public void flush() {}
        @Override public void close() {}
    };

    @BeforeEach
    void wire() {
        rt.withComponent(partner);
        java.util.logging.Logger.getLogger(HttpAdapter.class.getName()).addHandler(capture);
    }

    @AfterEach
    void down() {
        java.util.logging.Logger.getLogger(HttpAdapter.class.getName()).removeHandler(capture);
        holds.forEach(CountDownLatch::countDown);   // no send stays parked past its test
        for (Consumer c : started) c.stop().await();
    }

    /** The answer {@code a} names its message, and the log holds {@code detail} for it; the body is never the detail. */
    void assertDetailLogged(Answer a, String detail) {
        String id = a.headers().get("x-message-id");
        assertTrue(id != null && !id.isBlank(), "the answer names its message: " + a.headers());
        assertTrue(logged.stream().anyMatch(line -> line.contains("message " + id + " ") && line.contains(detail)), "the log holds " + detail + ": " + logged);
    }

    // --- fixtures

    /** A flow file as core reads it: id {@code orders}, from {@code http-in}, a 64 KiB body limit, the given steps. */
    static Map<String, Object> flow(String mode, List<Map<String, Object>> steps) {
        Map<String, Object> doc = new HashMap<>();
        doc.put("schemaVersion", 1);
        doc.put("kind", "flow");
        doc.put("id", "orders");
        doc.put("version", "0.1.0");
        doc.put("from", Map.of("endpoint", "http-in"));
        doc.put("delivery", Map.of("mode", mode));
        doc.put("limits", Map.of("maxBodyBytes", 65_536));
        doc.put("steps", steps);
        return doc;
    }

    FlowBuilder builder() {
        return builder(store);
    }

    /** {@link #builder()} recording into {@code recordInto} (a decorator of {@link #store}). */
    FlowBuilder builder(MessageStore recordInto) {
        SaxonXml xml = new SaxonXml();
        return new FlowBuilder(rt.runtime(), Stream.concat(new XsdValidate().steps().stream(), xml.steps().stream()).toList(), xml.languages(), endpoints)
                .recording(recordInto, Meter.system()).queue(queue).dlq(dlq);
    }

    /**
     * {@link #store} whose next {@code record} — an at-least-once flow's durable save of the ingress snapshot — is held until
     * the test completes the gate {@link #holdNext()} returned; {@link #awaitHeld()} returns once that save has begun.
     */
    static final class HeldSave implements MessageStore {
        private final MessageStore inner;
        private final AtomicReference<Promise<Void>> next = new AtomicReference<>();
        private final CountDownLatch began = new CountDownLatch(1);   // taken before any save can signal it

        HeldSave(MessageStore inner) { this.inner = inner; }

        Promise<Void> holdNext() {
            Promise<Void> gate = Promise.promise();
            next.set(gate);
            return gate;
        }

        void awaitHeld() {
            try {
                if (!began.await(5, TimeUnit.SECONDS)) fail("the held save never began");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                fail("interrupted waiting for the held save");
            }
        }

        @Override public Future<Void> record(Snapshot snapshot) {
            Promise<Void> gate = next.getAndSet(null);
            if (gate == null) return inner.record(snapshot);
            began.countDown();
            return gate.future().compose(open -> inner.record(snapshot));
        }

        @Override public Future<List<Snapshot>> timeline(String messageId) { return inner.timeline(messageId); }

        @Override public Future<Page<MessageStore.Found>> findByKey(String name, String value, Optional<String> after, int limit) { return inner.findByKey(name, value, after, limit); }
        @Override public Future<Page<MessageStore.Found>> findByStep(String flow, String step, Optional<String> after, int limit) { return inner.findByStep(flow, step, after, limit); }
    }

    /** The http consumer at {@code /http/in} on a shared port with {@code handler}; {@link #port} is that port. */
    void listen(FlowDefinition def, Function<Envelope, Future<Ack>> handler) {
        EndpointConfig in = new EndpointConfig("http-in", URI.create("http://127.0.0.1:0/in"),
                Map.of("address", "/in", "flow", def.id(), "maxBodyBytes", def.maxBodyBytes()));
        Consumer c = http.consumer(EndpointUse.inbound(http.forms(), in, def.id(), def.maxBodyBytes()), handler);
        c.start().await();
        started.add(c);
        port = httpPort.port();
    }

    /** Builds the flow's delivery handler and listens with it. */
    FlowDefinition listen(Map<String, Object> doc) {
        FlowDefinition def = FlowDefinition.from(doc);
        listen(def, builder().delivery(def, DEMO));
        return def;
    }

    CountDownLatch holdAtPartner() {
        CountDownLatch release = partner.holdNext(1);
        holds.add(release);
        return release;
    }

    record Answer(int status, MultiMap headers, String body) {}

    /**
     * Posts {@code body} with {@code headers} to the flow's listener and gives the answer. Every call runs on one
     * Vert.x context: a request started on a thread outside Vert.x gets a context of its own, and when its pooled
     * connection's events arrive on another event loop the response's body can be dropped before the body handler
     * is set, so the answer would come back with an empty body.
     */
    Future<Answer> send(Buffer body, Map<String, String> headers) {
        Promise<Answer> answer = Promise.promise();
        callerContext.runOnContext(v -> caller.request(new RequestOptions().setMethod(HttpMethod.POST).setAbsoluteURI("http://127.0.0.1:" + port + "/http/in"))
                .compose(req -> { headers.forEach(req::putHeader); return req.send(body); })
                .compose(res -> res.body().map(b -> new Answer(res.statusCode(), res.headers(), b.toString())))
                .onComplete(answer));
        return answer.future();
    }

    Answer post(Buffer body) {
        return send(body, Map.of("content-type", "application/xml")).await();
    }

    List<String> stepNames(String messageId) {
        return store.timeline(messageId).await().stream().map(Snapshot::stepPath).toList();
    }

    static void assertTextPlain(Answer a) {
        String contentType = a.headers().get("content-type");
        assertTrue(contentType != null && contentType.startsWith("text/plain"), "content-type " + contentType);
    }

    // --- sync

    @Test
    void aSyncFlowAnswersThePartnersReplyAs200() {
        partner.replyWith(e -> e.next(rt.store(e, Buffer.buffer("<ack/>"))).withHeader(Envelope.H_CONTENT_TYPE, "application/xml"));
        listen(flow("sync", List.of(TO_PARTNER)));
        Answer a = post(ORDER);
        assertEquals(200, a.status(), a.body());
        assertEquals("<ack/>", a.body(), "the partner's reply is the answer");
        List<Envelope> got = partner.sentTo("partner");
        assertEquals(1, got.size());
        assertEquals(ORDER.toString(), got.get(0).body().whole().toString());
    }

    @Test
    void aSyncFlowMapsAnInvalidInputTo422AndLogsTheStep() {
        listen(flow("sync", List.of(VALIDATE, TO_PARTNER)));
        Answer a = post(Buffer.buffer(invoice.toString().replace("<Id>4711</Id>", "")));
        assertEquals(422, a.status(), a.body());
        assertEquals("the message is invalid", a.body());
        assertDetailLogged(a, "validation failed at step 'validate'");
        assertTextPlain(a);
        assertEquals(List.of(), partner.sent());
    }

    @Test
    void aSyncFlowMapsAMalformedInputTo400() {
        listen(flow("sync", List.of(MAP_FOR_PARTNER, TO_PARTNER)));
        Answer a = post(Buffer.buffer("not xml"));
        assertEquals(400, a.status(), a.body());
        assertEquals("the message cannot be read", a.body());
        assertDetailLogged(a, "not well-formed");
        assertTextPlain(a);
        assertEquals(List.of(), partner.sent());
    }

    @Test
    void aSyncFlowMapsAFinalDownstreamNackTo502AndARetryableOneTo503() {
        Map<String, Object> doc = flow("sync", List.of(TO_PARTNER));
        doc.put("retry", Map.of("attempts", 1, "initial", "100ms", "max", "100ms"));   // the step is not retryable: one attempt per request
        listen(doc);
        partner.failNext(1, () -> new NackException("order refused", false));
        Answer refused = post(ORDER);
        assertEquals(502, refused.status(), refused.body());
        assertEquals("the receiver refused the message", refused.body());
        assertDetailLogged(refused, "order refused");
        assertNull(refused.headers().get("retry-after"));
        partner.failNext(1, () -> new NackException("partner busy", true));
        Answer busy = post(ORDER);
        assertEquals(503, busy.status(), busy.body());
        assertEquals("the receiver cannot be reached now", busy.body());
        assertDetailLogged(busy, "partner busy");
        assertEquals("1", busy.headers().get("retry-after"));
        assertTextPlain(busy);
    }

    @Test
    void aSyncFlowMapsAnUnexpectedStepFailureTo500() {
        listen(flow("sync", List.of(TO_PARTNER)));
        partner.failNext(1, () -> new IllegalStateException("boom"));
        Answer a = post(ORDER);
        assertEquals(500, a.status(), a.body());
        assertEquals("the flow failed", a.body());
        assertDetailLogged(a, "boom");
        assertTextPlain(a);
    }

    // --- admission

    @Test
    void aFlowOverItsInFlightRequestLimitAnswers503UntilAMessageFinishes() {
        Map<String, Object> doc = flow("sync", List.of(TO_PARTNER));
        doc.put("limits", Map.of("maxBodyBytes", 65_536, "maxInFlight", 1));
        listen(doc);
        CountDownLatch release = holdAtPartner();
        Future<Answer> first = send(ORDER, Map.of("content-type", "application/xml"));
        partner.awaitSent(1);
        Answer refused = post(ORDER);
        assertEquals(503, refused.status(), refused.body());
        assertEquals("1", refused.headers().get("retry-after"));
        assertEquals(1, partner.sent().size(), "a refused message runs nothing");
        release.countDown();
        assertEquals(200, first.await().status());
        assertEquals(200, post(ORDER).status(), "the finished message gave its permit back");
        assertEquals(2, partner.sent().size());
    }

    @Test
    void aFlowOverItsInFlightByteLimitAnswers503() {
        Map<String, Object> doc = flow("sync", List.of(TO_PARTNER));
        doc.put("limits", Map.of("maxBodyBytes", 1000, "maxInFlight", 8, "maxInFlightBytes", 1000));
        listen(doc);
        Buffer body = Buffer.buffer("x".repeat(600));
        CountDownLatch release = holdAtPartner();
        Future<Answer> first = send(body, Map.of());
        partner.awaitSent(1);
        Answer refused = send(body, Map.of()).await();
        assertEquals(503, refused.status(), "600 + 600 bytes exceed 1000 in flight: " + refused.body());
        assertEquals("1", refused.headers().get("retry-after"));
        release.countDown();
        assertEquals(200, first.await().status());
        assertEquals(1, partner.sent().size());
    }

    // --- at-least-once

    @Test
    void anAtLeastOnceMessageIsProcessedByTheWorkerAfterThe202() {
        FlowDefinition def = FlowDefinition.from(flow("at-least-once", List.of(TO_PARTNER)));
        FlowBuilder b = builder();
        listen(def, b.delivery(def, DEMO));
        FlowWorker worker = b.worker(def, DEMO, "w1");
        Answer a = post(ORDER);
        assertEquals(202, a.status(), a.body());
        String id = a.headers().get(HttpAdapter.H_MESSAGE_ID);
        assertNotNull(id);
        assertEquals(List.of(), partner.sent(), "nothing ran before the worker");
        assertEquals(1, queue.size());
        assertEquals(1, worker.poll().await());
        List<Envelope> got = partner.sentTo("partner");
        assertEquals(1, got.size());
        assertEquals(id, got.get(0).id());
        assertEquals(ORDER.toString(), got.get(0).body().whole().toString(), "the body rebuilt from the store by its key");
        assertEquals(0, queue.size(), "the item is completed");
        assertEquals(List.of("ingress", "partner"), stepNames(id));
    }

    /** A send the partner refuses as invalid: a {@link Fault} of kind {@code INVALID}, the same message refused again however often. */
    static final class RefusedAsInvalid extends RuntimeException implements Fault {
        private static final long serialVersionUID = 1L;

        RefusedAsInvalid() { super("the partner refused the order as invalid"); }

        @Override public Kind kind() { return Kind.INVALID; }
    }

    /**
     * On a {@code retryable: true} step, a send refused as invalid is tried once by the step's retry and once by the queue's:
     * the step's retry throws it at once, with no pause and no second send, and the worker parks the message at once rather than
     * deferring it, so the partner sees one send in all, however the clock moves.
     */
    @Test
    void aRetryableSendRefusedAsInvalidIsTriedOnceByTheStepsRetryAndOnceByTheQueues() {
        Map<String, Object> doc = flow("at-least-once", List.of(Map.of("type", "to", "id", "a00004", "name", "partner", "endpoint", "partner", "retryable", true)));
        doc.put("retry", Map.of("attempts", 3, "initial", "100ms", "max", "100ms"));
        FlowDefinition def = FlowDefinition.from(doc);
        FlowBuilder b = builder();
        listen(def, b.delivery(def, DEMO));
        FlowWorker worker = b.worker(def, DEMO, "w1");
        partner.failNext(10, RefusedAsInvalid::new);
        assertEquals(202, post(ORDER).status());

        Future<Integer> round = worker.poll();
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (!round.isComplete() && System.nanoTime() < deadline) {
            // a pause of the step's retry (at most 100 ms) is driven, so a second send would come; the run's time limit is not
            Duration due = null;
            synchronized (rt.timer()) {   // one read of the timer: the worker cancels the send's own bound between two
                if (rt.timer().pending() > 0) due = rt.timer().nextDelay();
            }
            if (due != null && due.compareTo(Duration.ofMillis(100)) <= 0) rt.clock().advance(due);
            Thread.onSpinWait();
        }
        assertEquals(1, round.await(), "one claim ran it");
        for (int later = 0; later < 3; later++) {
            rt.clock().advance(Duration.ofMinutes(10));
            assertEquals(0, worker.poll().await(), "nothing is left for the queue to try again");
        }

        assertEquals(1, partner.sent().size(), "the partner saw one send: " + partner.sent());
        assertEquals(9, partner.failuresLeft(), "and refused it");
        assertEquals(0, queue.size(), "the item is not deferred: " + queue.snapshot());
    }

    // --- at-most-once

    @Test
    void anAtMostOnceFlowAnswers202BeforeTheStepsRun() {
        listen(flow("at-most-once", List.of(TO_PARTNER)));
        CountDownLatch release = holdAtPartner();
        Answer a = post(ORDER);
        assertEquals(202, a.status(), "answered while the partner still holds the message: " + a.body());
        String id = a.headers().get(HttpAdapter.H_MESSAGE_ID);
        assertNotNull(id);
        release.countDown();
        partner.awaitSent(1);
        assertEquals(id, partner.sent().get(0).id());
        assertEquals(0, queue.size(), "nothing queued");
    }

    // --- forwardHeaders

    @Test
    void onlyTheAllowListedIngressHeadersReachTheProducer() {
        Map<String, Object> doc = flow("sync", List.of(TO_PARTNER));
        doc.put("forwardHeaders", List.of("Content-Type", "X-Request-Id"));
        listen(doc);
        Answer a = send(ORDER, Map.of("content-type", "application/xml", "x-request-id", "r-42", "x-secret", "s")).await();
        assertEquals(200, a.status(), a.body());
        Envelope got = partner.sentTo("partner").get(0);
        assertEquals("r-42", got.headers().get("x-request-id"));
        assertEquals("application/xml", got.headers().get("content-type"));
        assertNull(got.headers().get("x-secret"), "nothing propagates implicitly: " + got.headers());
    }

    // --- stop (D-056): the consumer drains, core's Delivery owns the deadline and the cancel

    @Test
    void aSyncHttpDeliveryCancelledAtTheStopDeadlineAnswers503WithRetryAfter() {
        Map<String, Object> doc = flow("sync", List.of(TO_PARTNER));
        doc.put("retry", Map.of("attempts", 1, "initial", "100ms", "max", "100ms"));   // one attempt: the cancel is not retried into a reply
        FlowDefinition def = FlowDefinition.from(doc);
        Delivery delivery = builder().delivery(def, DEMO);
        listen(def, delivery);
        Consumer consumer = started.get(0);
        holdAtPartner();   // never released by the test: only the stop deadline ends this send
        Future<Answer> inFlight = send(ORDER, Map.of("content-type", "application/xml"));
        partner.awaitSent(1);
        String id = partner.sent().get(0).id();

        Future<Void> deliveryStopped = delivery.stop(Duration.ofSeconds(5));
        Future<Void> consumerStopped = consumer.stop();
        assertFalse(deliveryStopped.isComplete(), "a delivery is in flight until the deadline");
        rt.clock().advance(Duration.ofSeconds(5));   // the deadline: the fake timer interrupts the message's thread on this thread

        Answer a = inFlight.await();
        assertEquals(503, a.status(), "the cancel reaches the sender as a retryable Nack: " + a.body());
        assertEquals("1", a.headers().get("retry-after"));
        assertTrue(a.body().contains("cancelled"), a.body());
        deliveryStopped.await();
        consumerStopped.await();
        started.remove(consumer);   // stopped here; the teardown does not stop it twice
        assertEquals(1, partner.sent().size(), "the cancelled message ran once, nothing after it");
        List<Snapshot> timeline = store.timeline(id).await();
        assertEquals(List.of("ingress", "partner"), timeline.stream().map(Snapshot::stepPath).toList());
        assertEquals(Snapshot.Outcome.FAILED, timeline.get(1).outcome(), "the cancelled step is visible in the record: " + timeline.get(1));
    }

    @Test
    void anAsyncHttpDeliverySavedBeforeStopKeeps202AndItsWorkItem() {
        Map<String, Object> doc = flow("at-least-once", List.of(TO_PARTNER));
        doc.put("delivery", Map.of("mode", "at-least-once", "saveTimeout", "60s"));
        doc.put("limits", Map.of("maxBodyBytes", 65_536, "maxInFlight", 8));
        FlowDefinition def = FlowDefinition.from(doc);
        HeldSave saves = new HeldSave(store);
        FlowBuilder b = builder(saves);
        Delivery delivery = b.delivery(def, DEMO);
        listen(def, delivery);
        Consumer consumer = started.get(0);
        FlowWorker worker = b.worker(def, DEMO, "w1");

        Answer before = post(ORDER);
        assertEquals(202, before.status(), before.body());
        String savedBefore = before.headers().get(HttpAdapter.H_MESSAGE_ID);
        Promise<Void> gate = saves.holdNext();
        Future<Answer> saving = send(ORDER, Map.of("content-type", "application/xml"));
        saves.awaitHeld();

        Future<Void> deliveryStopped = delivery.stop(Duration.ofSeconds(5));
        Future<Void> consumerStopped = consumer.stop();
        assertFalse(deliveryStopped.isComplete(), "the second save is in flight");
        gate.complete();   // the save completes before the deadline

        Answer during = saving.await();
        assertEquals(202, during.status(), "a save done before the deadline keeps its 202: " + during.body());
        String savedDuring = during.headers().get(HttpAdapter.H_MESSAGE_ID);
        assertNotNull(savedDuring);
        deliveryStopped.await();
        consumerStopped.await();
        started.remove(consumer);
        assertEquals(2, queue.size(), "both accepted messages have their work item");
        rt.clock().advance(Duration.ofSeconds(6));   // past the deadline: nothing is cancelled any more
        assertEquals(2, queue.size(), "the deadline takes no accepted item back");
        assertEquals(List.of(), partner.sent(), "nothing ran before the worker");

        assertEquals(2, worker.poll().await());
        assertEquals(Set.of(savedBefore, savedDuring), partner.sentTo("partner").stream().map(Envelope::id).collect(Collectors.toSet()));
        assertEquals(0, queue.size(), "both items are completed");
    }
}
