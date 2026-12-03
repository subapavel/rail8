package dev.rail8.testkit;

import dev.rail8.api.Ack;
import dev.rail8.api.BodyTooLargeException;
import dev.rail8.api.CredentialKind;
import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.Presented;
import dev.rail8.api.Props;
import dev.rail8.api.Refused;
import dev.rail8.api.adapter.Arrival;
import dev.rail8.api.adapter.BodyNotTaken;
import dev.rail8.api.adapter.Description;
import dev.rail8.api.adapter.EndpointScope;
import dev.rail8.api.adapter.Receive;
import dev.rail8.api.adapter.ReceiveSide;
import dev.rail8.api.adapter.Receives;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.streams.ReadStream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The cases every adapter that receives passes, real or mock, over the scopes it is given: {@link TestScopes} by default, the
 * node's own when the node's tests run it. A test extends this class and supplies the adapter, the values of its endpoint and
 * its partner: what sends one message to a started receive part in the adapter's protocol ({@link #send}).
 *
 * <p>The cases: a build opens nothing and takes no message before its start; each message of the partner reaches the flow
 * once, with its body intact, and the partner gets the flow's {@link Ack}; each kind of credential the receive side presents
 * is received, and an endpoint fails a kind it does not present; an arrival delivers once, also under two calls at once; a
 * body over the limit is not taken ({@link BodyNotTaken}) while the flow's own failure reaches the adapter as the flow's; a
 * body above the store's tree limit streams in; once stop began a caller is refused {@link Refused} {@code BUSY} and nothing
 * is stored; an arrival never delivered does not hold the stop; a body still streaming in when stop began is not handed to the
 * flow; an {@code Ack} not yet given holds the stop; a break is reported once and never during a stop; and a fresh part works
 * once the last one stopped.
 *
 * @since 0.5
 */
@Timeout(60)
public abstract class AdapterContract {

    /** The flow every case's endpoint belongs to. */
    protected static final String FLOW = "contract/in";

    /** The body limit of every case's endpoint. */
    protected static final long MAX_BYTES = 8L * 1024 * 1024;

    private static Vertx vertx;

    private final BiFunction<FakeRuntime, Vertx, Scopes> scopesOf;
    /** The case's runtime: its clock, timer, ids and blob store. */
    protected FakeRuntime rt;
    /** The case's scopes. */
    protected Scopes scopes;

    /** The suite over {@link TestScopes}. */
    protected AdapterContract() {
        this(TestScopes::new);
    }

    /** The suite over the scopes {@code scopes} builds for each case from its runtime and Vert.x. */
    protected AdapterContract(BiFunction<FakeRuntime, Vertx, Scopes> scopes) {
        this.scopesOf = scopes;
    }

    /** A fresh adapter under test, which receives; called once per case. */
    protected abstract Receives adapter();

    /** The values of the fields of both forms that serve in, for the endpoint of every case. */
    protected abstract Map<String, Object> values();

    /**
     * The partner: sends one message whose caller presented {@code presented}, its body {@code body}, to the receive part of
     * {@code started} in {@code adapter}'s protocol, and completes as the adapter answered it: with the {@link Ack} it gave its
     * caller, or failed with the cause it answered.
     */
    protected abstract Future<Ack> send(Receives adapter, ReceiveRun started, Presented presented, ReadStream<Buffer> body);

    /** How long a case waits for an asynchronous outcome before it fails. */
    protected Duration patience() {
        return Duration.ofSeconds(10);
    }

    @BeforeAll
    static void startVertx() {
        vertx = Vertx.vertx();
    }

    @AfterAll
    static void closeVertx() {
        vertx.close().await();
    }

    @BeforeEach
    void freshScopes() {
        rt = FakeRuntime.create();
        scopes = scopesOf.apply(rt, vertx);
    }

    @Test
    public void aBuildOpensNothingAndTakesNoMessageBeforeItsStart() {
        Receives adapter = begun();
        Flow flow = new Flow();
        ReceiveRun run = receive(adapter, flow);
        assertTrue(settled(send(adapter, run, nothing(), body("early"))).failed(), "nothing takes a message before the start");
        assertEquals(0, rt.blobs().objects(), "nothing is stored");
        started(run);
        assertEquals(Ack.Accepted.class, settled(send(adapter, run, nothing(), body("on time"))).result().getClass());
        assertEquals(1, flow.got.size());
        stopped(run);
    }

    @Test
    public void eachMessageOfThePartnerReachesTheFlowOnceWithItsBody() {
        Receives adapter = begun();
        Flow flow = new Flow();
        ReceiveRun run = started(receive(adapter, flow));
        for (String text : List.of("one", "two", "three")) {
            Ack ack = settled(send(adapter, run, nothing(), body(text))).result();
            Envelope in = flow.got.getLast();
            assertEquals(new Ack.Accepted(in.id()), ack, "the partner gets the flow's Ack");
            assertEquals(FLOW, in.flow());
            assertEquals(0, in.step());
            assertEquals(text, settled(rt.blobs().read(in.body().key())).result().toString(), "the body is intact");
        }
        assertEquals(3, flow.got.size(), "one delivery per message");
        assertEquals(3, flow.got.stream().map(Envelope::id).distinct().count(), "each with an id of its own");
        stopped(run);
    }

    @Test
    public void eachPresentedKindIsReceivedAndAnEndpointFailsAKindItDoesNotPresent() {
        Receives adapter = begun();
        Set<CredentialKind> declared = side(adapter).presentedKinds();
        Flow flow = new Flow();
        ReceiveRun run = started(receive(adapter, flow));
        for (CredentialKind kind : declared) {
            assertTrue(settled(send(adapter, run, presented(kind), body(kind.name()))).succeeded(), kind + " is received");
        }
        assertTrue(settled(run.endpoint().arrive(nothing())).succeeded(), "a caller who presented nothing arrives");
        for (CredentialKind kind : EnumSet.complementOf(enumSet(declared))) {
            assertInstanceOf(IllegalStateException.class, settled(run.endpoint().arrive(presented(kind))).cause(), kind + " is not presented");
        }
        assertEquals(declared.size(), flow.got.size());
        stopped(run);
    }

    @Test
    public void anArrivalDeliversOnceAlsoUnderTwoCallsAtOnce() {
        Receives adapter = begun();
        Flow flow = new Flow();
        ReceiveRun run = started(receive(adapter, flow));
        Arrival arrival = settled(run.endpoint().arrive(nothing())).result();
        Future<Ack> first = arrival.deliver(Headers.empty(), Props.empty(), body("first"));
        Future<Ack> second = arrival.deliver(Headers.empty(), Props.empty(), body("second"));
        settled(first);
        settled(second);
        assertTrue(first.succeeded() != second.succeeded(), "one of the two hands the message on");
        assertInstanceOf(IllegalStateException.class, (first.failed() ? first : second).cause());
        Future<Ack> third = arrival.deliver(Headers.empty(), Props.empty(), body("third"));
        assertInstanceOf(IllegalStateException.class, settled(third).cause());
        assertEquals(1, flow.got.size(), "one message reached the flow");
        stopped(run);
    }

    @Test
    public void aBodyOverTheLimitIsNotTakenWhileTheFlowsOwnFailureIsTheFlows() {
        Receives adapter = begun();
        BodyTooLargeException flowsOwn = new BodyTooLargeException(dev.rail8.api.BlobKey.body("elsewhere", 1), 10, 5);
        Flow flow = new Flow();
        ReceiveRun run = started(receive(adapter, flow));
        Throwable store = settled(send(adapter, run, nothing(), new GeneratedReadStream(MAX_BYTES + 1, 64 * 1024))).cause();
        assertInstanceOf(BodyNotTaken.class, store, "the input store's limit: the body was not taken");
        assertInstanceOf(BodyTooLargeException.class, store.getCause());
        assertTrue(flow.got.isEmpty(), "nothing reached the flow");
        flow.failing = flowsOwn;
        Throwable flows = settled(send(adapter, run, nothing(), body("small"))).cause();
        assertSame(flowsOwn, flows, "the flow's own failure reaches the adapter as the flow's");
        stopped(run);
    }

    @Test
    public void aBodyAboveTheTreeLimitStreamsIn() {
        Receives adapter = begun();
        Flow flow = new Flow();
        ReceiveRun run = started(receive(adapter, flow));
        long size = rt.blobs().treeLimit() * 3 + 17;
        assertTrue(settled(send(adapter, run, nothing(), new GeneratedReadStream(size, 64 * 1024))).succeeded());
        assertEquals(size, flow.got.getFirst().body().size());
        stopped(run);
    }

    @Test
    public void onceStopBeganACallerIsRefusedBusyAndNothingIsStored() {
        Receives adapter = begun();
        Flow flow = new Flow();
        ReceiveRun run = started(receive(adapter, flow));
        stopped(run);
        Refused refused = assertInstanceOf(Refused.class, settled(run.endpoint().arrive(nothing())).cause());
        assertEquals(Refused.Reason.BUSY, refused.reason());
        assertEquals(0, rt.blobs().objects());
        assertTrue(flow.got.isEmpty());
    }

    @Test
    public void anArrivalNeverDeliveredDoesNotHoldTheStop() {
        Receives adapter = begun();
        ReceiveRun run = started(receive(adapter, new Flow()));
        settled(run.endpoint().arrive(nothing())).result();
        stopped(run);
    }

    @Test
    public void aBodyStillStreamingInWhenStopBeganIsNotHandedToTheFlow() {
        Receives adapter = begun();
        Flow flow = new Flow();
        ReceiveRun run = started(receive(adapter, flow));
        Arrival arrival = settled(run.endpoint().arrive(nothing())).result();
        Trickle body = new Trickle();
        Future<Ack> delivered = arrival.deliver(Headers.empty(), Props.empty(), body);
        body.push(Buffer.buffer("half"));
        Future<Void> stop = run.stop();
        body.push(Buffer.buffer(" and the rest"));
        body.end();
        Refused refused = assertInstanceOf(Refused.class, settled(delivered).cause());
        assertEquals(Refused.Reason.BUSY, refused.reason());
        assertTrue(settled(stop).succeeded());
        assertTrue(flow.got.isEmpty(), "the stored body was not handed to the flow");
    }

    @Test
    public void anAckNotYetGivenHoldsTheStop() {
        Receives adapter = begun();
        Flow flow = new Flow();
        Promise<Ack> later = Promise.promise();
        flow.answer = later.future();
        ReceiveRun run = started(receive(adapter, flow));
        Future<Ack> sent = send(adapter, run, nothing(), body("held"));
        waitFor(() -> flow.got.size() == 1, "the flow got the message");
        Future<Void> stop = run.stop();
        assertFalse(stop.isComplete(), "the stop waits for the Ack");
        later.complete(new Ack.Accepted(flow.got.getFirst().id()));
        assertTrue(settled(stop).succeeded());
        assertTrue(settled(sent).succeeded(), "the partner gets the Ack");
    }

    @Test
    public void aBreakIsReportedOnceAndNeverDuringAStop() {
        Receives adapter = begun();
        ReceiveRun run = started(receive(adapter, new Flow()));
        IllegalStateException first = new IllegalStateException("dropped");
        run.endpoint().broken(first);
        run.endpoint().broken(new IllegalStateException("dropped again"));
        assertSame(first, settled(run.broken()).cause(), "the first break counts");
        stopped(run);
        ReceiveRun next = started(receive(adapter, new Flow()));
        Future<Void> stop = next.stop();
        next.endpoint().broken(new IllegalStateException("while stopping"));
        assertTrue(settled(stop).succeeded());
        assertFalse(next.broken().isComplete(), "a break during the stop changes nothing");
    }

    @Test
    public void aFreshPartWorksOnceTheLastOneStopped() {
        Receives adapter = begun();
        Flow flow = new Flow();
        stopped(started(receive(adapter, flow)));
        ReceiveRun next = started(receive(adapter, flow));
        assertTrue(settled(send(adapter, next, nothing(), body("again"))).succeeded());
        assertEquals(1, flow.got.size());
        stopped(next);
    }

    @Test
    public void aStartThatEndsAfterTheStopWasAskedIsStoppedOnce() {
        Held held = new Held(adapter().describe());
        ReceiveRun run = receive(held, new Flow());
        Future<Void> start = run.start();
        waitFor(() -> held.starting.future().isComplete(), "the part's start was called");
        Future<Void> stop = run.stop();
        assertFalse(stop.isComplete(), "the stop waits for the start to end");
        held.starting.future().result().complete();
        settled(start);
        assertTrue(settled(stop).succeeded(), "the stop completes once the start ended");
        assertEquals(1, held.stops.get(), "and stops the part exactly once");
    }

    @Test
    public void aBreakReportedWhileTheStartRunsIsKept() {
        Held held = new Held(adapter().describe());
        ReceiveRun run = receive(held, new Flow());
        Future<Void> start = run.start();
        waitFor(() -> held.starting.future().isComplete(), "the part's start was called");
        IllegalStateException early = new IllegalStateException("dropped while starting");
        run.endpoint().broken(early);
        held.starting.future().result().complete();
        settled(start);
        assertSame(early, settled(run.broken()).cause(), "a break before the start ended counts");
        stopped(run);
    }

    /** A fresh adapter, begun over the case's scope. */
    private Receives begun() {
        Receives adapter = adapter();
        adapter.begin(scopes.adapter(adapter, adapter.describe()));
        return adapter;
    }

    private ReceiveRun receive(Receives adapter, Flow flow) {
        return scopes.receive(adapter, adapter.describe(), FLOW, values(), MAX_BYTES, flow::deliver);
    }

    private static ReceiveSide side(Receives adapter) {
        Description d = adapter.describe();
        return d.receive().orElseThrow(() -> new AssertionError("adapter '" + d.type() + "' implements Receives without a receive side"));
    }

    private ReceiveRun started(ReceiveRun run) {
        Future<Void> start = settled(run.start());
        if (start.failed()) fail("the receive part did not start", start.cause());
        return run;
    }

    private void stopped(ReceiveRun run) {
        Future<Void> stop = settled(run.stop());
        if (stop.failed()) fail("the receive part did not stop cleanly", stop.cause());
    }

    /** Waits until {@code f} has completed, either way, for at most {@link #patience()}. */
    protected final <T> Future<T> settled(Future<T> f) {
        try {
            f.otherwiseEmpty().await(patience().toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException pending) {
            fail("still pending after " + patience() + ": " + f);
        }
        return f;
    }

    private void waitFor(java.util.function.BooleanSupplier condition, String what) {
        long deadline = System.nanoTime() + patience().toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) fail("not within " + patience() + ": " + what);
            Thread.onSpinWait();
            Thread.yield();
        }
    }

    private static ReadStream<Buffer> body(String text) {
        return new ChunkedReadStream(List.of(text));
    }

    private static Presented nothing() {
        return new Presented.Nothing(Presented.Via.of("127.0.0.1", true));
    }

    private static EnumSet<CredentialKind> enumSet(Set<CredentialKind> kinds) {
        return kinds.isEmpty() ? EnumSet.noneOf(CredentialKind.class) : EnumSet.copyOf(kinds);
    }

    /** A credential of {@code kind}, as a caller presents it. */
    protected static Presented presented(CredentialKind kind) {
        Presented.Via via = Presented.Via.of("127.0.0.1", true);
        return switch (kind) {
            case BASIC -> new Presented.Basic("contract-user", "contract-password", via);
            case API_KEY -> new Presented.ApiKey("contract-key", via);
            case OAUTH2 -> new Presented.Bearer("contract-token", via);
            case CERTIFICATE -> new Presented.Certificate(List.<X509Certificate>of(), via);
        };
    }

    /**
     * An adapter of {@code description} whose part's start ends when the case completes the promise it hands over in
     * {@link #starting}, and which counts the part's stops.
     */
    private static final class Held implements Receives {
        final Description description;
        final Promise<Promise<Void>> starting = Promise.promise();
        final AtomicInteger stops = new AtomicInteger();

        Held(Description description) {
            this.description = description;
        }

        @Override public Description describe() { return description; }

        @Override
        public Receive receive(EndpointScope endpoint) {
            return new Receive.Listener() {
                @Override
                public Future<Void> start() {
                    Promise<Void> ends = Promise.promise();
                    starting.complete(ends);
                    return ends.future();
                }

                @Override
                public Future<Void> stop() {
                    stops.incrementAndGet();
                    return Future.succeededFuture();
                }
            };
        }
    }

    /** The flow of a case: records each envelope and answers it, as it is set to. */
    private static final class Flow {
        final List<Envelope> got = new CopyOnWriteArrayList<>();
        volatile @Nullable Throwable failing;
        volatile @Nullable Future<Ack> answer;

        Future<Ack> deliver(Envelope in) {
            got.add(in);
            Throwable fails = failing;
            if (fails != null) return Future.failedFuture(fails);
            Future<Ack> given = answer;
            return given != null ? given : Future.succeededFuture(new Ack.Accepted(in.id()));
        }
    }

    /** A body that arrives as the case pushes it. */
    private static final class Trickle implements ReadStream<Buffer> {
        private final Queue<Buffer> waiting = new ArrayDeque<>();
        private @Nullable Handler<Buffer> handler;
        private @Nullable Handler<Void> endHandler;
        private boolean paused;
        private boolean ended;

        synchronized void push(Buffer chunk) {
            waiting.add(chunk);
            drain();
        }

        synchronized void end() {
            ended = true;
            drain();
        }

        private void drain() {
            while (!paused && handler != null && !waiting.isEmpty()) handler.handle(waiting.poll());
            if (!paused && ended && waiting.isEmpty() && endHandler != null) {
                Handler<Void> once = endHandler;
                endHandler = null;
                once.handle(null);
            }
        }

        @Override public synchronized Trickle exceptionHandler(@Nullable Handler<Throwable> h) { return this; }

        @Override public synchronized Trickle handler(@Nullable Handler<Buffer> h) {
            handler = h;
            drain();
            return this;
        }

        @Override public synchronized Trickle pause() {
            paused = true;
            return this;
        }

        @Override public synchronized Trickle resume() {
            paused = false;
            drain();
            return this;
        }

        @Override public synchronized Trickle fetch(long amount) {
            return resume();
        }

        @Override public synchronized Trickle endHandler(@Nullable Handler<Void> h) {
            endHandler = h;
            drain();
            return this;
        }
    }
}
