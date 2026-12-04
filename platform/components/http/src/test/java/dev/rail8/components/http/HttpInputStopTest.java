package dev.rail8.components.http;

import dev.rail8.api.Ack;
import dev.rail8.api.BlobKey;
import dev.rail8.api.BlobStore;
import dev.rail8.api.Body;
import dev.rail8.api.Envelope;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Settings;
import dev.rail8.ingress.SharedHttpPort;
import dev.rail8.testkit.FakeRuntime;
import dev.rail8.testkit.OneContext;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.MultiMap;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClientAgent;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.streams.ReadStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The http input stopped mid-delivery: a request whose body completes after the stop began is answered 503 +
 * {@code retry-after} and never reaches the flow, the deliveries in flight answer, and the input's mount on the node's HTTP
 * port closes, whose drain deadline is the backstop for a delivery that never answers. The contract cases (the stop waits,
 * a caller refused once the stop began) run in {@link HttpAdapterContractTest}.
 */
@Timeout(30)
class HttpInputStopTest {

    /** How long a case waits for an answer or a stop before it fails (a bound, never a timing). */
    static final long BOUND_SECONDS = 10;

    static Vertx vertx;
    static HttpClientAgent raw;
    static Context rawContext;   // every call of raw starts on it
    static SharedHttpPort port;
    final FakeRuntime rt = FakeRuntime.create();
    final GatedBlobs blobs = new GatedBlobs(rt.blobs());
    final Parts parts = new Parts(vertx, blobs, rt.ids(), rt.timer(), port);
    Parts.Input input;

    /**
     * The runtime's blob store with one twist: after {@link #holdNextWrite()} the next streaming write stores its bytes as
     * usual but its future completes only when the returned gate does — a request body that completes when the test says.
     */
    static final class GatedBlobs implements BlobStore {
        private final BlobStore delegate;
        private volatile Promise<Void> gate;
        final CountDownLatch gatedWriteBegan = new CountDownLatch(1);

        GatedBlobs(BlobStore delegate) { this.delegate = delegate; }

        Promise<Void> holdNextWrite() {
            Promise<Void> g = Promise.promise();
            gate = g;
            return g;
        }

        @Override public long treeLimit() { return delegate.treeLimit(); }
        @Override public Future<Body> write(BlobKey key, Buffer whole, long maxSize) { return delegate.write(key, whole, maxSize); }
        @Override public Future<Body> write(BlobKey key, ReadStream<Buffer> in, long maxSize) {
            Promise<Void> g = gate;   // taken before the write is signalled as begun
            gate = null;
            Future<Body> written = delegate.write(key, in, maxSize);
            if (g == null) return written;
            gatedWriteBegan.countDown();
            return written.compose(body -> g.future().map(body));
        }
        @Override public ReadStream<Buffer> open(BlobKey key) { return delegate.open(key); }
        @Override public Future<Buffer> read(BlobKey key) { return delegate.read(key); }
        @Override public Future<Void> persist(BlobKey key) { return delegate.persist(key); }
    }

    @BeforeAll
    static void start() {
        vertx = Vertx.vertx();
        raw = vertx.createHttpClient();
        rawContext = vertx.getOrCreateContext();
        port = SharedHttpPort.loopback(vertx, Map.of("http", HttpAdapter.PREFIX)).await();
    }

    @AfterAll
    static void stop() {
        raw.close().await();
        port.close().await();
        vertx.close().await();
    }

    @AfterEach
    void down() throws Exception {
        if (input != null) input.stop().otherwiseEmpty().await(BOUND_SECONDS, TimeUnit.SECONDS);
    }

    Parts.Input listen(Function<Envelope, Future<Ack>> handler) {
        return listen(parts, handler);
    }

    Parts.Input listen(Parts on, Function<Envelope, Future<Ack>> handler) {
        input = on.input("orders", "/in", 1024, handler);
        input.start().await();
        return input;
    }

    record Answer(int status, MultiMap headers, String body) {}

    Future<Answer> send(String body) {
        return sendTo(input.url().orElseThrow().toString(), body);
    }

    Future<Answer> sendTo(String url, String body) {
        return OneContext.call(rawContext, () -> raw.request(new RequestOptions().setMethod(HttpMethod.POST).setAbsoluteURI(url))
                .compose(req -> req.send(Buffer.buffer(body)))
                .compose(res -> res.body().map(b -> new Answer(res.statusCode(), res.headers(), b.toString()))));
    }

    /** {@code f} once it has completed, either way; still pending after {@link #BOUND_SECONDS} fails the case. */
    static <T> Future<T> within(Future<T> f) {
        try {
            f.otherwiseEmpty().await(BOUND_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException pending) {
            fail("still pending after " + BOUND_SECONDS + " s: " + f);
        }
        return f;
    }

    static void reached(CountDownLatch latch, String what) throws InterruptedException {
        assertTrue(latch.await(BOUND_SECONDS, TimeUnit.SECONDS), what + " within " + BOUND_SECONDS + " s");
    }

    @Test
    void aBodyCompletingAfterStopBeganIs503AndTheFlowDoesNotGetIt() throws Exception {
        AtomicInteger handled = new AtomicInteger();
        listen(e -> { handled.incrementAndGet(); return Future.succeededFuture(new Ack.Accepted(e.id())); });
        Answer before = within(send("<before/>")).result();
        assertEquals(202, before.status(), "a body completing while the input runs goes to the flow: " + before.body());
        assertEquals(1, handled.get());

        Promise<Void> bodyComplete = blobs.holdNextWrite();
        Future<Answer> late = send("<late/>");
        reached(blobs.gatedWriteBegan, "the request reached the input and its body is being stored");
        Future<Void> stopped = input.stop();
        bodyComplete.complete();   // the body completes now: after the stop began

        assertTrue(within(late).succeeded(), "the late request is answered, its connection not dropped: " + late.cause());
        Answer a = late.result();
        assertEquals(503, a.status(), "a body completing after stop began is refused: " + a.body());
        assertEquals("1", a.headers().get("retry-after"), "a retryable refusal says when to retry");
        assertEquals(1, handled.get(), "the flow never gets a body that completed after stop began");
        assertTrue(within(stopped).succeeded(), "stop completes once the late request was answered: " + stopped.cause());
    }

    @Test
    void aDeliveryInFlightIsAnsweredAfterStopBeganAndNoNewRequestReachesTheInput() throws Exception {
        CountDownLatch invoked = new CountDownLatch(1);
        AtomicInteger handled = new AtomicInteger();
        Promise<Ack> answer = Promise.promise();
        listen(e -> {
            int n = handled.incrementAndGet();   // the state the test reads after the latch, set before it opens
            invoked.countDown();
            return n == 1 ? answer.future() : Future.succeededFuture(new Ack.Accepted(e.id()));
        });
        String inFlightUrl = input.url().orElseThrow().toString();
        Future<Answer> inFlight = send("<in-flight/>");
        reached(invoked, "the handler was invoked");

        Future<Void> stopped = input.stop();
        Answer late = within(sendTo(inFlightUrl, "<late/>")).result();
        assertEquals(404, late.status(), "a new request after stop began finds no mount (the node answers 503 while the flow is deployed): " + late.body());
        assertEquals(1, handled.get(), "and never reaches the handler");
        assertFalse(inFlight.isComplete(), "the delivery in flight still waits for its answer: " + inFlight);
        assertFalse(stopped.isComplete(), "the stop is under way: a delivery is in flight");
        answer.complete(new Ack.Accepted("m-in-flight"));
        assertTrue(within(inFlight).succeeded(), "the delivery in flight is answered after the stop began: " + inFlight.cause());
        assertEquals(202, inFlight.result().status(), inFlight.result().body());
        assertTrue(within(stopped).succeeded(), "stop completes once the delivery in flight was answered: " + stopped.cause());
    }

    @Test
    void shutdownTimeoutMsIsNoOptionAnyMore() {
        assertEquals(List.of(new Settings.Problem("/shutdownTimeoutMs", Settings.Problem.UNKNOWN, "no such setting")),
                HttpAdapter.FORMS.flow().check(Map.of("address", "/in", "shutdownTimeoutMs", 5_000), Direction.IN),
                "the drain deadline is the node's stop deadline, the same for every endpoint on its HTTP port");
    }

    @Test
    void aStopWhoseDeliveryNeverAnswersEndsAtThePortsDrainDeadline() throws Exception {
        Duration drain = Duration.ofMillis(200);
        SharedHttpPort quick = new SharedHttpPort(vertx, rt.timer(), "127.0.0.1", 0, drain);
        quick.listen(Map.of("http", HttpAdapter.PREFIX), path -> false).await();
        try {
            CountDownLatch invoked = new CountDownLatch(1);
            Promise<Ack> never = Promise.promise();
            Parts onShort = new Parts(vertx, blobs, rt.ids(), rt.timer(), quick);
            listen(onShort, e -> { invoked.countDown(); return never.future(); });
            Future<Answer> inFlight = send("<never-answered/>");
            reached(invoked, "the handler was invoked");

            Future<Void> stopped = input.stop();
            assertFalse(stopped.isComplete(), "the stop waits for the delivery in flight");
            rt.clock().advance(drain);
            assertTrue(within(stopped).succeeded(), "the port's drain deadline ends the stop: " + stopped.cause());
            assertTrue(within(inFlight).failed(), "the request still open at the deadline is reset, not left hanging: " + inFlight);
        } finally {
            quick.close().await();
        }
    }
}
