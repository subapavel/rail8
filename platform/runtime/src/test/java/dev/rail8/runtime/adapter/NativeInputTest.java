package dev.rail8.runtime.adapter;

import dev.rail8.api.Ack;
import dev.rail8.api.BlobKey;
import dev.rail8.api.Body;
import dev.rail8.api.BodyTooLargeException;
import dev.rail8.api.Envelope;
import dev.rail8.api.Fault;
import dev.rail8.api.Headers;
import dev.rail8.api.Inbound;
import dev.rail8.api.Keys;
import dev.rail8.api.NackException;
import dev.rail8.api.Presented;
import dev.rail8.api.Props;
import dev.rail8.api.Refused;
import dev.rail8.api.adapter.AdapterScope;
import dev.rail8.api.adapter.Arrival;
import dev.rail8.api.adapter.BodyNotTaken;
import dev.rail8.api.adapter.Description;
import dev.rail8.api.adapter.InputScope;
import dev.rail8.api.adapter.Exchange;
import dev.rail8.api.adapter.Mode;
import dev.rail8.api.adapter.Receive;
import dev.rail8.api.adapter.ReceiveSide;
import dev.rail8.api.adapter.Receives;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Field;
import dev.rail8.api.settings.Forms;
import dev.rail8.api.settings.Settings;
import dev.rail8.api.text.Phrase;
import dev.rail8.api.text.PhrasedException;
import dev.rail8.core.record.Stamps;
import dev.rail8.testkit.FakeRuntime;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the node's input does beyond the contract suite: its intake under a lease, a body handed over by reference, the
 * message id minted only when needed, the typed values of its fields, the kind of part a build must give, and every scope
 * method implemented by the node.
 */
@Timeout(30)
@SuppressWarnings("deprecation")   // the node builds an input from the legacy path's values
class NativeInputTest {

    static final Field<String> TOPIC = Field.text("topic", "Topic", "What it hears.").required().in();
    static final Field<Long> DEPTH = Field.integer("depth", "Depth", "How deep.").byDefault(3).in();
    static final Field<String> MAYBE = Field.text("maybe", "Maybe", "Unset by default.").in();
    static final Field<String> OUT = Field.text("target", "Target", "Where to send.").out();
    static final Field<String> PLACE = Field.text("place", "Place", "What it holds.").required().in();

    static Vertx vertx;
    final FakeRuntime rt = FakeRuntime.create();
    final List<Envelope> got = new CopyOnWriteArrayList<>();
    final Function<Envelope, Future<Ack>> flow = e -> {
        got.add(e);
        return Future.succeededFuture(new Ack.Accepted(e.id()));
    };

    @BeforeAll
    static void startVertx() {
        vertx = Vertx.vertx();
    }

    @AfterAll
    static void closeVertx() {
        vertx.close().await();
    }

    /** An adapter of {@code description} whose part is {@code part}. */
    static Receives adapter(Description description, Receive part) {
        return new Receives() {
            @Override public Description describe() { return description; }
            @Override public Receive receive(InputScope input) { return part; }
        };
    }

    static Description listening() {
        return Description.of("hear", "0.5").forms(new Forms(Settings.NONE, Settings.of(TOPIC, DEPTH, MAYBE, OUT),
                Map.of(Direction.IN, Forms.Reach.NO_CONNECTION, Direction.OUT, Forms.Reach.CONNECTION))).receive(ReceiveSide.of(Mode.LISTENS, Exchange.BOTH))
                .send(dev.rail8.api.adapter.SendSide.of(Exchange.ONE_WAY)).build();
    }

    static Description connecting() {
        return Description.of("hold", "0.5").forms(new Forms(Settings.NONE, Settings.of(PLACE), Map.of(Direction.IN, Forms.Reach.NO_CONNECTION)))
                .receive(ReceiveSide.of(Mode.CONNECTION, Exchange.ONE_WAY).place(PLACE)).build();
    }

    NativeConsumer consumer(Description description, Receive part, Map<String, Object> values) {
        return consumer(description, part, values, flow);
    }

    NativeConsumer consumer(Description description, Receive part, Map<String, Object> values, Function<Envelope, Future<Ack>> flow) {
        AdapterComponent component = new AdapterComponent(adapter(description, part), description,
                new dev.rail8.api.plugin.ComponentContext(vertx, rt.blobs(), rt.ids(), rt.timer(), rt.clock(), dev.rail8.api.plugin.HttpIngress.NONE));
        return (NativeConsumer) component.consumer(new Inbound("pkg/in", Optional.empty(), values, 1024), flow);
    }

    /** A listening input whose install has not opened its flow while {@code opened} answers false. */
    NativeInput shut(Function<Envelope, Future<Ack>> flow, java.util.function.BooleanSupplier opened) {
        Description description = listening();
        AdapterComponent component = new AdapterComponent(adapter(description, (Receive.Listener) Future::succeededFuture), description,
                new dev.rail8.api.plugin.ComponentContext(vertx, rt.blobs(), rt.ids(), rt.timer(), rt.clock(), dev.rail8.api.plugin.HttpIngress.NONE));
        return ((NativeConsumer) component.consumer(new Inbound("pkg/in", Optional.empty(), Map.of("topic", "orders"), 1024), flow, opened)).input();
    }

    static Presented nothing() {
        return new Presented.Nothing(Presented.Via.of("127.0.0.1", true));
    }

    /**
     * A listener's stop runs on a virtual thread of its own, even where the stop was asked while the start ran and the start
     * completed on a Vert.x event loop, where a stop that blocks would stall the loop.
     */
    @Test
    void aListenersStopRunsOnAVirtualThreadWhereverItsStartCompleted() {
        Context loop = vertx.getOrCreateContext();
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Thread> stoppedOn = new AtomicReference<>();
        Receive.Listener part = new Receive.Listener() {
            @Override public Future<Void> start() {
                return loop.executeBlocking(() -> {
                    release.await();
                    return null;
                });
            }

            @Override public Future<Void> stop() {
                stoppedOn.set(Thread.currentThread());
                return Future.succeededFuture();
            }
        };
        NativeConsumer consumer = consumer(listening(), part, Map.of("topic", "orders"));
        Future<Void> started = consumer.start();
        Future<Void> stopped = consumer.stop();
        release.countDown();

        started.await();
        stopped.await();
        assertTrue(stoppedOn.get().isVirtual(), "the stop ran on " + stoppedOn.get());
    }

    /** A part in rounds stops on a virtual thread of its own, even where the drain completed on a Vert.x event loop. */
    @Test
    void aPartInRoundsStopsOnAVirtualThreadWhereverTheDrainCompleted() {
        AtomicReference<Thread> stoppedOn = new AtomicReference<>();
        Receive.Rounds part = new Receive.Rounds() {
            @Override public void round() { }

            @Override public Future<Void> stop() {
                stoppedOn.set(Thread.currentThread());
                return Future.succeededFuture();
            }
        };
        NativeConsumer consumer = consumer(inRounds(), part, Map.of("place", "/in"));
        consumer.start().await();
        Promise<Void> stopped = Promise.promise();
        vertx.getOrCreateContext().runOnContext(v -> consumer.stop().onComplete(stopped));

        stopped.future().await();
        assertTrue(stoppedOn.get().isVirtual(), "the stop ran on " + stoppedOn.get());
    }

    /**
     * The input's stop completes only once the caller of every message handed to the flow has its answer: the answer goes to
     * the caller's context first, then the drain counts the message out.
     */
    @Test
    void theStopCompletesOnlyOnceTheCallerHasTheAnswer() {
        Promise<Ack> flowAnswer = Promise.promise();
        NativeConsumer consumer = consumer(listening(), (Receive.Listener) Future::succeededFuture, Map.of("topic", "orders"), e -> flowAnswer.future());
        consumer.start().await();
        NativeInput input = consumer.input();
        Body body = rt.blobs().write(BlobKey.body("given", 0), Buffer.buffer("order"), 1024).await();
        Promise<Future<Ack>> delivering = Promise.promise();
        vertx.getOrCreateContext().runOnContext(v -> input.arrive(nothing())
                .onSuccess(arrival -> delivering.complete(arrival.deliver(Headers.empty(), Props.empty(), Keys.empty(), body))));
        Future<Ack> answer = delivering.future().await();
        List<String> order = new CopyOnWriteArrayList<>();
        answer.onComplete(a -> order.add("answered"));
        Future<Void> stopped = input.stop();
        stopped.onComplete(s -> order.add("stopped"));

        flowAnswer.complete(new Ack.Accepted("m"));

        stopped.await();
        assertEquals(List.of("answered", "stopped"), order);
    }

    @Test
    void anInputThatConnectsTakesAMessageOnlyWhileItsGateIsOpen() {
        NativeConsumer consumer = consumer(connecting(), (Receive.Listener) Future::succeededFuture, Map.of("place", "/in"));
        NativeInput input = consumer.input();
        assertEquals(Refused.Reason.BUSY, assertInstanceOf(Refused.class, input.arrive(nothing()).cause()).reason(), "closed until the node sets it");
        java.util.concurrent.atomic.AtomicBoolean open = new java.util.concurrent.atomic.AtomicBoolean(true);
        consumer.gate(open::get);
        assertTrue(input.arrive(nothing()).succeeded(), "open");
        open.set(false);
        assertInstanceOf(Refused.class, input.arrive(nothing()).cause(), "closed again");
    }

    @Test
    void aGateClosedAfterTheArrivalHandsNoBodyToTheFlow() {
        NativeConsumer consumer = consumer(connecting(), (Receive.Listener) Future::succeededFuture, Map.of("place", "/in"));
        java.util.concurrent.atomic.AtomicBoolean open = new java.util.concurrent.atomic.AtomicBoolean(true);
        consumer.gate(open::get);
        Arrival arrival = consumer.input().arrive(nothing()).await();
        Body body = rt.blobs().write(BlobKey.body("elsewhere", 0), Buffer.buffer("x"), 10).await();
        open.set(false);
        Future<Ack> delivered = arrival.deliver(Headers.empty(), Props.empty(), Keys.empty(), body);
        delivered.otherwiseEmpty().await();
        assertEquals(Refused.Reason.BUSY, assertInstanceOf(Refused.class, delivered.cause()).reason());
        assertTrue(got.isEmpty());
    }

    @Test
    void aGateClosedWhileTheBodyIsStoredHandsItNotToTheFlow() {
        NativeConsumer consumer = consumer(connecting(), (Receive.Listener) Future::succeededFuture, Map.of("place", "/in"));
        java.util.concurrent.atomic.AtomicInteger asked = new java.util.concurrent.atomic.AtomicInteger();
        consumer.gate(() -> asked.incrementAndGet() <= 2);   // open at the arrival and before the body is stored, closed after
        Arrival arrival = consumer.input().arrive(nothing()).await();
        Body stored = rt.blobs().write(BlobKey.body("source", 0), Buffer.buffer("x"), 10).await();
        Future<Ack> delivered = arrival.deliver(Headers.empty(), Props.empty(), stored.open());
        delivered.otherwiseEmpty().await();
        assertEquals(Refused.Reason.BUSY, assertInstanceOf(Refused.class, delivered.cause()).reason());
        assertTrue(got.isEmpty());
        assertEquals(3, asked.get(), "asked at the arrival, before the body is stored, and before the flow");
    }

    @Test
    void anInputThatListensIsNotGated() {
        NativeInput input = consumer(listening(), (Receive.Listener) Future::succeededFuture, Map.of("topic", "t")).input();
        assertTrue(input.arrive(nothing()).succeeded(), "open without a gate");
    }

    @Test
    void aBodyByReferenceIsHandedOnAsItIsAndRefusedAboveTheLimit() {
        NativeInput input = consumer(listening(), (Receive.Listener) Future::succeededFuture, Map.of("topic", "t")).input();
        Body held = rt.blobs().write(BlobKey.body("caller", 2), Buffer.buffer("by reference"), 1024).await();
        Keys keys = Keys.empty().with("order", "7");
        int stored = rt.blobs().objects();
        Ack ack = input.arrive(nothing()).await().deliver(Headers.empty(), Props.empty(), keys, held).await();
        assertSame(held, got.getFirst().body(), "the body is the caller's, not a copy");
        assertEquals(keys, got.getFirst().keys());
        assertEquals(new Ack.Accepted(got.getFirst().id()), ack);
        assertEquals(stored, rt.blobs().objects(), "nothing was written");

        Body large = rt.blobs().write(BlobKey.body("caller", 3), Buffer.buffer(new byte[1025]), 2048).await();
        Throwable refused = input.arrive(nothing()).await().deliver(Headers.empty(), Props.empty(), Keys.empty(), large).cause();
        assertInstanceOf(BodyTooLargeException.class, assertInstanceOf(BodyNotTaken.class, refused).getCause());
        assertEquals(1, got.size());
    }

    @Test
    void aBodyByReferenceOutsideTheNodesStoreIsNotTaken() {
        NativeInput input = consumer(listening(), (Receive.Listener) Future::succeededFuture, Map.of("topic", "t")).input();
        Body elsewhere = FakeRuntime.create().blobs().write(BlobKey.body("caller", 4), Buffer.buffer("not ours"), 1024).await();

        Future<Ack> delivered = input.arrive(nothing()).await().deliver(Headers.empty(), Props.empty(), Keys.empty(), elsewhere);
        delivered.otherwiseEmpty().await();

        assertInstanceOf(BodyNotTaken.class, delivered.cause(), "a body of another store is not the node's");
        assertTrue(got.isEmpty(), "the flow never sees it");
    }

    @Test
    void afterStopABodyByReferenceIsRefusedBusyWhateverItsSize() {
        NativeConsumer consumer = consumer(listening(), (Receive.Listener) Future::succeededFuture, Map.of("topic", "t"));
        consumer.start().await();
        Arrival arrival = consumer.input().arrive(nothing()).await();
        Body large = rt.blobs().write(BlobKey.body("caller", 5), Buffer.buffer(new byte[1025]), 2048).await();
        consumer.stop().await();

        Future<Ack> delivered = arrival.deliver(Headers.empty(), Props.empty(), Keys.empty(), large);
        delivered.otherwiseEmpty().await();

        assertEquals(Refused.Reason.BUSY, assertInstanceOf(Refused.class, delivered.cause()).reason());
    }

    @Test
    void theMessageIdIsMintedOnlyWhenItIsNeeded() {
        NativeInput input = consumer(listening(), (Receive.Listener) Future::succeededFuture, Map.of("topic", "t")).input();
        long before = rt.ids().issued();
        Arrival arrival = input.arrive(nothing()).await();
        assertEquals(before, rt.ids().issued(), "an arrival costs no id");
        String id = arrival.messageId();
        assertEquals(id, arrival.messageId());
        assertEquals(before + 1, rt.ids().issued());
    }

    @Test
    void theInputReadsTypedValuesWithTheirDefaults() {
        NativeInput input = consumer(listening(), (Receive.Listener) Future::succeededFuture, Map.of("topic", "orders")).input();
        assertEquals("orders", input.get(TOPIC));
        assertEquals(3L, input.get(DEPTH), "the default, a whole number as a Long");
        assertEquals(null, input.find(MAYBE));
        assertThrows(IllegalStateException.class, () -> input.get(MAYBE), "a field that may be unset is read with find");
        assertThrows(IllegalStateException.class, () -> input.find(OUT), "a field that does not serve in");
        NativeInput numbered = consumer(listening(), (Receive.Listener) Future::succeededFuture, Map.of("topic", "t", "depth", 9)).input();
        assertEquals(9L, numbered.get(DEPTH));
    }

    @Test
    void aListeningSideNamesWhereItListensAndAConnectionSideItsPlace() {
        Field<String> host = Field.text("host", "Host", "Where it listens.").byDefault("0.0.0.0").in();
        Field<Long> port = Field.integer("port", "Port", "Which port.").required().in();
        Description listens = Description.of("hear", "0.5").forms(new Forms(Settings.NONE, Settings.of(host, port), Map.of(Direction.IN, Forms.Reach.NO_CONNECTION)))
                .receive(ReceiveSide.of(Mode.LISTENS, Exchange.ONE_WAY).listensOn(host, port)).build();
        AdapterComponent hear = component(listens, (Receive.Listener) Future::succeededFuture, dev.rail8.api.plugin.HttpIngress.NONE);
        Inbound on = new Inbound("pkg/in", Optional.empty(), Map.of("port", 8080), 1024);
        assertEquals(Optional.of(java.net.InetSocketAddress.createUnresolved("0.0.0.0", 8080)), hear.listensOn(on), "the default host, the port as set");
        assertEquals(Optional.empty(), hear.polledPlace(on), "a listener holds no place");

        AdapterComponent hold = component(connecting(), (Receive.Listener) Future::succeededFuture, dev.rail8.api.plugin.HttpIngress.NONE);
        Inbound at = new Inbound("pkg/in", Optional.empty(), Map.of("place", "orders"), 1024);
        assertEquals(Optional.empty(), hold.listensOn(at));
        assertEquals(Optional.of("place=orders"), hold.polledPlace(at), "a connection has a place, so the node runs it under the flow's lease");
    }

    @Test
    void anInputOnTheNodePortMountsItsAddressUnderTheAdaptersType() {
        List<Object> mounted = new CopyOnWriteArrayList<>();
        dev.rail8.api.plugin.HttpIngress port = (scheme, in, requests) -> {
            mounted.add(scheme);
            mounted.add(in);
            return Future.failedFuture("recorded");
        };
        Description web = Description.of("web", "0.5").forms(new Forms(Settings.NONE, Settings.of(dev.rail8.api.plugin.HttpIngress.ADDRESS),
                Map.of(Direction.IN, Forms.Reach.NO_CONNECTION))).receive(ReceiveSide.of(Mode.LISTENS, Exchange.ONE_WAY).onNodePort()).build();
        AdapterComponent component = component(web, (Receive.Listener) Future::succeededFuture, port);
        NativeInput input = ((NativeConsumer) component.consumer(new Inbound("pkg/in", Optional.empty(), Map.of("address", "/orders"), 1024), flow))
                .input();

        input.adapter().http().mount(input, req -> {}).otherwiseEmpty().await();

        assertEquals(List.of("web", new Inbound("pkg/in", Optional.empty(), Map.of("address", "/orders"), 1024)), mounted);
        assertEquals(Optional.of("/web"), component.httpPrefix());
    }

    @Test
    @SuppressWarnings("deprecation")   // the port's mount by scheme, which an adapter still reaches
    void theMountByNameTakesOnlyTheAdaptersOwnType() {
        List<Object> mounted = new CopyOnWriteArrayList<>();
        dev.rail8.api.plugin.HttpIngress port = (scheme, in, requests) -> {
            mounted.add(scheme);
            return Future.failedFuture("recorded");
        };
        Description web = Description.of("web", "0.5").forms(new Forms(Settings.NONE, Settings.of(dev.rail8.api.plugin.HttpIngress.ADDRESS),
                Map.of(Direction.IN, Forms.Reach.NO_CONNECTION))).receive(ReceiveSide.of(Mode.LISTENS, Exchange.ONE_WAY).onNodePort()).build();
        AdapterComponent component = component(web, (Receive.Listener) Future::succeededFuture, port);
        dev.rail8.api.plugin.HttpIngress seen = ((NativeConsumer) component.consumer(new Inbound("pkg/in", Optional.empty(), Map.of("address", "/orders"), 1024), flow))
                .input().adapter().http();
        Inbound in = new Inbound("pkg/in", Optional.empty(), Map.of("address", "/orders"), 1024);

        Future<?> other = seen.mount("hook", in, req -> {});
        seen.mount("web", in, req -> {}).otherwiseEmpty().await();

        assertInstanceOf(IllegalArgumentException.class, other.cause(), "another type's name is refused");
        assertEquals(List.of("web"), mounted, "only its own type reaches the port");
    }

    AdapterComponent component(Description description, Receive part, dev.rail8.api.plugin.HttpIngress port) {
        return new AdapterComponent(adapter(description, part), description,
                new dev.rail8.api.plugin.ComponentContext(vertx, rt.blobs(), rt.ids(), rt.timer(), rt.clock(), port));
    }

    /** A body that streams until the test ends it. */
    static final class FeedStream implements io.vertx.core.streams.ReadStream<Buffer> {
        private volatile io.vertx.core.Handler<Buffer> data;
        private volatile io.vertx.core.Handler<Void> ended;

        @Override public FeedStream exceptionHandler(io.vertx.core.Handler<Throwable> handler) { return this; }
        @Override public FeedStream handler(io.vertx.core.Handler<Buffer> handler) { data = handler; return this; }
        @Override public FeedStream pause() { return this; }
        @Override public FeedStream resume() { return this; }
        @Override public FeedStream fetch(long amount) { return this; }
        @Override public FeedStream endHandler(io.vertx.core.Handler<Void> handler) { ended = handler; return this; }

        void end(Buffer last) {
            data.handle(last);
            ended.handle(null);
        }
    }

    static Description inRounds() {
        return Description.of("poll", "0.5").forms(new Forms(Settings.NONE, Settings.of(PLACE), Map.of(Direction.IN, Forms.Reach.NO_CONNECTION)))
                .receive(ReceiveSide.of(Mode.ROUNDS, Exchange.ONE_WAY).place(PLACE)).build();
    }

    @Test
    void anInputInRoundsTakesAnArrivalOnlyWhileARoundIsOpenWithItsWindowAndGateOpen() {
        java.util.concurrent.atomic.AtomicInteger rounds = new java.util.concurrent.atomic.AtomicInteger();
        NativeConsumer consumer = consumer(inRounds(), (Receive.Rounds) rounds::incrementAndGet, Map.of("place", "/in"));
        consumer.start().await();   // builds the part, opens nothing
        java.util.concurrent.atomic.AtomicBoolean gate = new java.util.concurrent.atomic.AtomicBoolean(true);
        consumer.gate(gate::get);
        NativeInput input = consumer.input();
        assertEquals(Refused.Reason.BUSY, assertInstanceOf(Refused.class, input.arrive(nothing()).cause()).reason(), "no round runs");
        java.util.concurrent.atomic.AtomicBoolean window = new java.util.concurrent.atomic.AtomicBoolean(true);
        RoundsInput.Round round = consumer.open(window::get);
        assertTrue(input.arrive(nothing()).succeeded(), "a round runs with its window open");
        gate.set(false);
        assertTrue(input.arrive(nothing()).failed(), "the fence closed");
        gate.set(true);
        window.set(false);
        assertTrue(input.arrive(nothing()).failed(), "the window closed");
        assertDoesNotThrow(round::run);
        assertEquals(1, rounds.get(), "the part's round ran on the caller's thread");
        round.close().await();
        window.set(true);
        assertTrue(input.arrive(nothing()).failed(), "the round is closed");
        assertEquals(1, round.found(), "the arrivals it admitted");
        assertEquals(0, round.delivered());
    }

    @Test
    void aBodyStreamingWhenTheWindowClosesReachesTheFlowAndTheRoundClosesAfterItsAck() {
        NativeConsumer consumer = consumer(inRounds(), (Receive.Rounds) () -> {}, Map.of("place", "/in"));
        consumer.start().await();
        consumer.gate(() -> true);
        java.util.concurrent.atomic.AtomicBoolean window = new java.util.concurrent.atomic.AtomicBoolean(true);
        RoundsInput.Round round = consumer.open(window::get);
        Arrival arrival = consumer.input().arrive(nothing()).await();
        FeedStream streaming = new FeedStream();
        Future<Ack> delivered = arrival.deliver(Headers.empty(), Props.empty(), streaming);
        window.set(false);   // the limit or the stop closed the window while the body streams
        Future<Void> closed = round.close();
        assertTrue(!closed.isComplete(), "the round's close waits for the body that streams");
        streaming.end(Buffer.buffer("x"));
        assertInstanceOf(Ack.Accepted.class, delivered.await(), "saved under its holding");
        closed.await();
        assertEquals(1, got.size());
        assertEquals(1, round.found());
        assertEquals(1, round.delivered(), "an Accepted ack");
    }

    @Test
    void anArrivalOfARoundNotDeliveredLapsesOnceTheRoundIsClosed() {
        NativeConsumer consumer = consumer(inRounds(), (Receive.Rounds) () -> {}, Map.of("place", "/in"));
        consumer.start().await();
        consumer.gate(() -> true);
        RoundsInput.Round round = consumer.open(() -> true);
        Arrival arrival = consumer.input().arrive(nothing()).await();
        round.close().await();
        Body body = rt.blobs().write(BlobKey.body("elsewhere", 0), Buffer.buffer("x"), 10).await();
        Future<Ack> delivered = arrival.deliver(Headers.empty(), Props.empty(), Keys.empty(), body);
        delivered.otherwiseEmpty().await();
        assertEquals(Refused.Reason.BUSY, assertInstanceOf(Refused.class, delivered.cause()).reason(), "its holding is released");
        assertTrue(got.isEmpty());
    }

    @Test
    void anArrivalOfARoundIsRefusedWhileTheNextRoundRuns() {
        NativeConsumer consumer = consumer(inRounds(), (Receive.Rounds) () -> {}, Map.of("place", "/in"));
        consumer.start().await();
        consumer.gate(() -> true);
        RoundsInput.Round first = consumer.open(() -> true);
        Arrival late = consumer.input().arrive(nothing()).await();
        first.close().await();
        RoundsInput.Round second = consumer.open(() -> true);
        Arrival now = consumer.input().arrive(nothing()).await();
        Future<Ack> refused = late.deliver(Headers.empty(), Props.empty(), Keys.empty(), rt.blobs().write(BlobKey.body("late", 0), Buffer.buffer("x"), 10).await());
        refused.otherwiseEmpty().await();
        assertEquals(Refused.Reason.BUSY, assertInstanceOf(Refused.class, refused.cause()).reason(), "the round it arrived in was released");
        assertTrue(got.isEmpty(), "nothing of the round before reaches the flow");
        Future<Ack> saved = now.deliver(Headers.empty(), Props.empty(), Keys.empty(), rt.blobs().write(BlobKey.body("now", 0), Buffer.buffer("y"), 10).await());
        assertInstanceOf(Ack.Accepted.class, saved.await(), "an arrival of the round that runs is saved");
        second.close().await();
        assertEquals(1, second.delivered());
    }

    @Test
    void aListenerBuiltForASideInRoundsFailsTheStart() {
        Future<Void> started = consumer(inRounds(), (Receive.Listener) Future::succeededFuture, Map.of("place", "/in")).start();
        started.otherwiseEmpty().await();
        assertInstanceOf(IllegalStateException.class, started.cause());
    }

    @Test
    void aComponentPhraseOutOfTheStartIsStampedWithTheAdaptersSchemeAndOneOutOfTheFlowIsNot() {
        PhrasedException taken = new PhrasedException(Phrase.of("taken", "the port is taken"), Fault.Kind.DOWNSTREAM);
        Future<Void> started = consumer(listening(), (Receive.Listener) () -> Future.failedFuture(taken), Map.of("topic", "t")).start();
        started.otherwiseEmpty().await();
        assertSame(taken, started.cause());
        assertEquals("hear", Stamps.scheme(taken));
        PhrasedException thrown = new PhrasedException(Phrase.of("built", "the part could not be built"), Fault.Kind.INVALID);
        Future<Void> built = consumer(listening(), new Receive.Listener() {
            @Override public Future<Void> start() { throw thrown; }
        }, Map.of("topic", "t")).start();
        built.otherwiseEmpty().await();
        assertEquals("hear", Stamps.scheme(thrown));
        PhrasedException unbuilt = new PhrasedException(Phrase.of("unbuilt", "no receive part"), Fault.Kind.INVALID);
        Receives refusing = new Receives() {
            @Override public Description describe() { return listening(); }
            @Override public Receive receive(InputScope input) { throw unbuilt; }
        };
        Future<Void> notBuilt = ((NativeConsumer) new AdapterComponent(refusing, listening(), new dev.rail8.api.plugin.ComponentContext(vertx, rt.blobs(),
                rt.ids(), rt.timer(), rt.clock(), dev.rail8.api.plugin.HttpIngress.NONE)).consumer(new Inbound("pkg/in", Optional.empty(), Map.of("topic", "t"), 1024), flow)).start();
        notBuilt.otherwiseEmpty().await();
        assertSame(unbuilt, notBuilt.cause());
        assertEquals("hear", Stamps.scheme(unbuilt));

        NackException refused = new NackException(Phrase.of("refused", "the flow refused it"), false);
        NativeConsumer consumer = consumer(listening(), (Receive.Listener) Future::succeededFuture, Map.of("topic", "t"), e -> Future.failedFuture(refused));
        consumer.start().await();
        Arrival arrival = consumer.input().arrive(nothing()).await();
        Body body = rt.blobs().write(BlobKey.body("elsewhere", 0), Buffer.buffer("x"), 10).await();
        arrival.deliver(Headers.empty(), Props.empty(), Keys.empty(), body).otherwiseEmpty().await();
        assertEquals(null, Stamps.scheme(refused), "the flow's failure passes the adapter but did not come out of it");
    }

    @Test
    void aPartOfTheWrongKindFailsTheStart() {
        Receive rounds = (Receive.Rounds) () -> {};
        Future<Void> started = consumer(listening(), rounds, Map.of("topic", "t")).start();
        started.otherwiseEmpty().await();
        assertInstanceOf(IllegalStateException.class, started.cause());
    }

    @Test
    void theNodeImplementsEveryMethodOfEachScope() {
        NativeInput input = consumer(listening(), (Receive.Listener) Future::succeededFuture, Map.of("topic", "t")).input();
        Arrival arrival = input.arrive(nothing()).await();
        assertEquals(List.of(), inherited(input.adapter().getClass(), AdapterScope.class));
        assertEquals(List.of(), inherited(input.getClass(), InputScope.class));
        assertEquals(List.of(), inherited(arrival.getClass(), Arrival.class));
        assertEquals(List.of(), inherited(AdapterPort.class, dev.rail8.api.plugin.HttpIngress.class), "the port an adapter sees passes everything on");
    }

    /** The methods of {@code scope} that {@code type} does not implement itself. */
    static List<String> inherited(Class<?> type, Class<?> scope) {
        List<String> missing = new ArrayList<>();
        for (Method m : scope.getMethods()) {
            if (Modifier.isStatic(m.getModifiers())) continue;
            try {
                if (type.getMethod(m.getName(), m.getParameterTypes()).getDeclaringClass().isInterface()) missing.add(m.getName());
            } catch (NoSuchMethodException none) {
                missing.add(m.getName());
            }
        }
        return missing;
    }

    /**
     * An input an install builds before it opens its flow is shut: an arrival is refused {@code BUSY}, as while stopping, and
     * nothing reaches the flow. Once the opening answers true the next arrival is admitted, with nothing pushed into the input,
     * and the opening is not asked again.
     */
    @Test
    void aShutInputRefusesBusyUntilItsOpeningAnswersTrueThenAdmitsWithoutAskingAgain() {
        java.util.concurrent.atomic.AtomicBoolean open = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicInteger asked = new java.util.concurrent.atomic.AtomicInteger();
        NativeInput input = shut(flow, () -> {
            asked.incrementAndGet();
            return open.get();
        });

        Refused refused = assertInstanceOf(Refused.class, input.arrive(nothing()).cause(), "shut: refused");
        assertEquals(Refused.Reason.BUSY, refused.reason());
        assertEquals(1, asked.get(), "a shut input asks its opening");

        open.set(true);
        assertTrue(input.arrive(nothing()).succeeded(), "open: admitted");
        int then = asked.get();
        assertTrue(input.arrive(nothing()).succeeded());
        assertEquals(then, asked.get(), "once open, the opening is not read again");
        assertEquals(List.of(), got, "nothing was delivered");
    }

    /** A stop of a shut input never opens it: once stopped, an opening that answers true admits nothing. */
    @Test
    void aStopOfAShutInputNeverOpensIt() {
        java.util.concurrent.atomic.AtomicBoolean open = new java.util.concurrent.atomic.AtomicBoolean();
        NativeInput input = shut(flow, open::get);

        Future<Void> stopped = input.stop();
        open.set(true);

        assertTrue(stopped.succeeded(), "nothing in flight: the stop completes at once");
        assertInstanceOf(Refused.class, input.arrive(nothing()).cause(), "stopped stays refused");
    }

    /** A break while shut is reported: the node restarts a listener that breaks before its flow opened. */
    @Test
    void aBreakWhileShutReachesBroken() {
        NativeInput input = shut(flow, () -> false);

        input.broken(new IllegalStateException("socket lost"));

        assertTrue(input.breaks().failed(), "the break is reported");
        assertEquals("socket lost", input.breaks().cause().getMessage());
    }
}
