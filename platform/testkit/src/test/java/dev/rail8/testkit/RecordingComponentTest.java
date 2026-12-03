package dev.rail8.testkit;

import dev.rail8.api.Component;
import dev.rail8.api.Outbound;
import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.Health;
import dev.rail8.api.Inbound;
import dev.rail8.api.Producer;
import io.vertx.core.Future;
import io.vertx.core.buffer.Buffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The recording mock passes the component contract and records, replies and fails as configured. */
class RecordingComponentTest extends ComponentContract {

    final RecordingComponent http = new RecordingComponent("http");
    final Outbound partner = RecordingComponent.outbound("partner");
    final Outbound other = RecordingComponent.outbound("other");
    final FakeRuntime rt = FakeRuntime.create();

    @Override protected Component component() { return new RecordingComponent("http"); }

    /** P2-15b (assumed API): a recording component whose sends are cut on {@code timer} when their deadline runs out. */
    @Override protected Component component(dev.rail8.api.Timer timer) { return new RecordingComponent("http", timer); }

    @Override protected Inbound inbound() { return RecordingComponent.inbound("partner"); }

    @Test
    void aConsumerOrAProducerWithoutAConnectionIsRefusedNamingTheDirection() {
        IllegalArgumentException in = assertThrows(IllegalArgumentException.class,
                () -> http.consumer(new Inbound("f", java.util.Optional.empty(), java.util.Map.of(), 1), e -> null));
        assertTrue(in.getMessage().contains("the in direction"), in.getMessage());
        IllegalArgumentException out = assertThrows(IllegalArgumentException.class, () -> http.producer(new Outbound(java.util.Optional.empty())));
        assertTrue(out.getMessage().contains("the out direction"), out.getMessage());
        assertEquals(0, http.producersBuilt(), "a refused producer is not built");
    }

    @Test
    void aConsumerWithAnEntryDeliversNoProofHeaderAndNoneOfThePlatformsCookies() {
        FakeEntry fake = new FakeEntry();
        RecordingComponent reading = new RecordingComponent("http").reading(dev.rail8.api.plugin.HttpIngress.READS);
        dev.rail8.api.Consumer consumer = reading.consumer(RecordingComponent.inbound("partner"), fake.entry("test", e -> Future.succeededFuture(new dev.rail8.api.Ack.Accepted(e.id()))));
        consumer.start().await();
        Producer p = reading.producer(partner);
        Headers sent = Headers.empty().with("Authorization", "Bearer tok-1").with("x-api-key", "key-1").with("Rail8-Sender", "erp")
                .with("cookie", "rail8-session=s; theme=dark; __Host-rail8-device=d").with("x-order", "42");
        p.send(rt.ingress("f", sent, Buffer.buffer("a")), RecordingComponent.CALL).await();
        assertEquals(new dev.rail8.api.Presented.Bearer("tok-1", new dev.rail8.api.Presented.Via("", true, false, java.util.Optional.of("erp"))),
                fake.presented().getFirst(), "read before it is removed, with the sender choice");
        Headers delivered = fake.delivered().getFirst().headers();
        assertEquals("42", delivered.get("x-order"));
        assertEquals("theme=dark", delivered.get("cookie"));
        for (String name : delivered.asMap().keySet()) {
            assertFalse(dev.rail8.api.plugin.HttpIngress.PROOF_HEADERS.contains(name.toLowerCase(java.util.Locale.ROOT)), "delivered " + name + ": " + delivered);
        }
        p.close().await();
        consumer.stop().await();
    }

    @Test
    void aConsumerWithAHandlerOnTheNodesPortDeliversNoProofHeaderAndJoinsRepeatedCookies() {
        RecordingComponent reading = new RecordingComponent("http").reading(dev.rail8.api.plugin.HttpIngress.READS);
        List<Envelope> got = new java.util.concurrent.CopyOnWriteArrayList<>();
        dev.rail8.api.Consumer consumer = reading.consumer(RecordingComponent.inbound("partner"), e -> {
            got.add(e);
            return Future.succeededFuture(new dev.rail8.api.Ack.Accepted(e.id()));
        });
        consumer.start().await();
        Producer p = reading.producer(partner);
        Headers sent = Headers.empty().with("Authorization", "Bearer tok-1").with("authorization", "Bearer tok-2").with("X-Forwarded-Client-Cert", "c")
                .with("cookie", "theme=dark").with("Cookie", "rail8-session=s; lang=cs; \u001crail8-session=v").with("x-order", "42");
        p.send(rt.ingress("f", sent, Buffer.buffer("a")), RecordingComponent.CALL).await();
        assertEquals(java.util.Map.of("x-order", "42", "cookie", "lang=cs; \u001crail8-session=v; theme=dark", Envelope.H_MESSAGE_ID, "m-1"), got.getFirst().headers().asMap());
        p.close().await();
        consumer.stop().await();
    }

    @Test
    void aConsumerOfAnotherTransportHandsTheHeadersOnAsTheyAre() {
        List<Envelope> got = new java.util.concurrent.CopyOnWriteArrayList<>();
        dev.rail8.api.Consumer consumer = http.consumer(RecordingComponent.inbound("partner"), e -> {
            got.add(e);
            return Future.succeededFuture(new dev.rail8.api.Ack.Accepted(e.id()));
        });
        consumer.start().await();
        Producer p = http.producer(partner);
        Headers sent = Headers.empty().with("authorization", "Bearer tok-1").with("cookie", "rail8-session=s");
        p.send(rt.ingress("f", sent, Buffer.buffer("a")), RecordingComponent.CALL).await();
        assertEquals(sent.with(Envelope.H_MESSAGE_ID, "m-1").asMap(), got.getFirst().headers().asMap());
        p.close().await();
        consumer.stop().await();
    }

    @Test
    void recordsPerEndpointAndRepliesWithTheConfiguredFunctionWhenNoConsumerRuns() {
        http.replyWith(e -> e.withHeader("ack", "ok"));
        Producer p1 = http.producer(partner);
        Producer p2 = http.producer(other);
        Envelope a = rt.ingress("f", Headers.empty(), Buffer.buffer("a"));
        Envelope b = rt.ingress("f", Headers.empty(), Buffer.buffer("b"));
        assertEquals("ok", p1.send(a, RecordingComponent.CALL).await().header("ack").orElseThrow());
        p2.send(b, RecordingComponent.CALL).await();
        assertEquals(List.of(a, b), http.sent());
        assertEquals(List.of(a), http.sentTo("partner"));
        assertEquals(List.of(b), http.sentTo("other"));
        assertEquals(List.of(), http.sentTo("nobody"));
        assertEquals(2, http.producersBuilt());
        assertEquals(Health.Status.DOWN, http.health().await().status(), "no consumer runs");
        p1.close().await();
    }

    @Test
    void queuedFailuresAreUsedInOrderBeforeAnyReplyAndEachIsAFreshException() {
        http.failNext(2, () -> new IllegalStateException("503"));
        assertEquals(2, http.failuresLeft());
        Producer p = http.producer(partner);
        Envelope e = rt.ingress("f", Headers.empty(), Buffer.buffer("a"));
        Throwable first = p.send(e, RecordingComponent.CALL).cause();
        Throwable second = p.send(e, RecordingComponent.CALL).cause();
        assertTrue(first instanceof IllegalStateException && second instanceof IllegalStateException);
        assertTrue(first != second, "a fresh exception per failure: suppressed lists do not tangle");
        assertSame(e, p.send(e, RecordingComponent.CALL).await(), "then the identity reply");
        assertEquals(3, http.sentTo("partner").size(), "failed sends are recorded too: the retries are visible");
        assertEquals(0, http.failuresLeft());
        assertThrows(IllegalArgumentException.class, () -> http.failNext(-1, () -> new RuntimeException()));
        assertThrows(NullPointerException.class, () -> http.replyWith(null));
        assertThrows(NullPointerException.class, () -> new RecordingComponent(null));
    }

    @Test
    void aRunningConsumersHandlerAnswersAndANonReplyAckEchoesTheEnvelope() throws ExecutionException, InterruptedException {
        var consumer = http.consumer(RecordingComponent.inbound("partner"), e -> io.vertx.core.Future.succeededFuture(new dev.rail8.api.Ack.Accepted(e.id())));
        consumer.start().await();
        Envelope e = rt.ingress("f", Headers.empty(), Buffer.buffer("a"));
        assertSame(e, http.producer(partner).send(e, RecordingComponent.CALL).await(), "Accepted is not a reply: the envelope itself comes back");
        assertEquals("ok", http.replyWith(x -> x.withHeader("ack", "ok")).producer(other).send(e, RecordingComponent.CALL).await().header("ack").orElseThrow(), "another endpoint keeps the configured reply: the consumer answers its own endpoint only");
        assertEquals(Health.Status.UP, http.health().await().status());
        consumer.stop().await();
        var nacking = http.consumer(RecordingComponent.inbound("partner"), x -> io.vertx.core.Future.succeededFuture(new dev.rail8.api.Ack.Nack("no room", true)));
        nacking.start().await();
        io.vertx.core.Future<Envelope> refused = http.producer(partner).send(e, RecordingComponent.CALL);
        refused.otherwiseEmpty().await();
        assertTrue(refused.cause() instanceof dev.rail8.api.NackException n && n.retryable() && n.reason().equals("no room"), String.valueOf(refused.cause()));
        nacking.stop().await();
        assertEquals(Health.Status.DOWN, http.health().await().status());
    }

    // --- holdNext / awaitSent (P1-08): a message held "at the partner" without any thread of the caller waiting

    final List<CountDownLatch> holds = new CopyOnWriteArrayList<>();

    CountDownLatch hold(int times) {
        CountDownLatch release = http.holdNext(times);
        holds.add(release);
        return release;
    }

    @AfterEach
    void releaseHolds() {
        holds.forEach(CountDownLatch::countDown);   // no held send outlives its test
    }

    @Test
    void aHeldSendIsRecordedAtOnceAndAnsweredAfterTheRelease() throws TimeoutException {
        http.replyWith(e -> e.withHeader("ack", "ok"));
        CountDownLatch release = hold(1);
        Producer p = http.producer(partner);
        Envelope a = rt.ingress("f", Headers.empty(), Buffer.buffer("a"));
        Future<Envelope> held = p.send(a, RecordingComponent.CALL);
        assertFalse(held.isComplete(), "held at the partner: no answer before the release");
        assertEquals(List.of(a), http.sent(), "recorded at once, before the release");
        http.awaitSent(1);
        assertFalse(held.isComplete(), "awaitSent sees the send, the answer still waits");
        release.countDown();
        assertEquals("ok", held.await(10, TimeUnit.SECONDS).header("ack").orElseThrow(), "the configured reply, after the release");
        Envelope b = rt.ingress("f", Headers.empty(), Buffer.buffer("b"));
        Future<Envelope> next = p.send(b, RecordingComponent.CALL);
        assertTrue(next.isComplete(), "holdNext(1) holds one send only");
        assertEquals("ok", next.result().header("ack").orElseThrow());
    }

    @Test
    void aQueuedFailureAppliesAfterTheRelease() throws TimeoutException {
        http.failNext(1, () -> new IllegalStateException("partner down"));
        CountDownLatch release = hold(1);
        Future<Envelope> held = http.producer(partner).send(rt.ingress("f", Headers.empty(), Buffer.buffer("a")), RecordingComponent.CALL);
        assertFalse(held.isComplete(), "the failure waits for the release like a reply would");
        assertEquals(1, http.failuresLeft(), "not used before the release");
        release.countDown();
        held.otherwiseEmpty().await(10, TimeUnit.SECONDS);
        assertTrue(held.failed(), "the queued failure, after the release");
        assertTrue(held.cause() instanceof IllegalStateException ise && ise.getMessage().equals("partner down"), String.valueOf(held.cause()));
        assertEquals(0, http.failuresLeft());
    }

    @Test
    void awaitSentNamesHowManyArrivedWhenTheBoundPasses() {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> http.awaitSent(1, Duration.ofMillis(50)));
        assertTrue(e.getMessage().contains("0 of 1"), e.getMessage());
        assertTrue(e.getMessage().contains(Duration.ofMillis(50).toString()), "names the bound it waited: " + e.getMessage());
        assertEquals(Duration.ofSeconds(10), RecordingComponent.AWAIT_BOUND);
    }

    @Test
    void awaitSentRestoresTheInterruptFlag() {
        Thread.currentThread().interrupt();
        IllegalStateException e;
        try {
            e = assertThrows(IllegalStateException.class, () -> http.awaitSent(1, Duration.ofSeconds(5)));
        } finally {
            assertTrue(Thread.interrupted(), "the interrupt is the caller's: restored, not swallowed (and cleared here for the next test)");
        }
        assertTrue(e.getMessage().contains("interrupted"), e.getMessage());
        assertInstanceOf(InterruptedException.class, e.getCause());
    }

    @Test
    void holdNextRefusesANegativeCount() {
        assertThrows(IllegalArgumentException.class, () -> http.holdNext(-1));
        hold(0);
        Envelope a = rt.ingress("f", Headers.empty(), Buffer.buffer("a"));
        Future<Envelope> sent = http.producer(partner).send(a, RecordingComponent.CALL);
        assertTrue(sent.isComplete(), "holdNext(0) holds nothing");
        assertSame(a, sent.result());
    }

    @Test
    void aSecondStopWithAnAnswerOutstandingDoesNotCompleteEarly() throws Exception {
        io.vertx.core.Promise<dev.rail8.api.Ack> answer = io.vertx.core.Promise.promise();
        List<Envelope> handled = new CopyOnWriteArrayList<>();
        var consumer = http.consumer(RecordingComponent.inbound("partner"), e -> { handled.add(e); return answer.future(); });
        consumer.start().await();
        Envelope in = rt.ingress("f", Headers.empty(), Buffer.buffer("a"));
        Future<Envelope> sent = http.producer(partner).send(in, RecordingComponent.CALL);
        assertTrue(soon(() -> !handled.isEmpty()), "the send reached the running consumer's handler");   // on a thread of its own (D-057)
        assertEquals(List.of(in.withOutboundId()), handled, "the send reached the running consumer's handler, its message id carried (P2-15b)");

        Future<Void> first = consumer.stop();
        Future<Void> again = consumer.stop();
        assertFalse(first.isComplete(), "one answer is outstanding");
        assertFalse(again.isComplete(), "a second stop is not an answer: the drain still waits for the outstanding one");
        answer.complete(new dev.rail8.api.Ack.Accepted(in.id()));
        sent.otherwiseEmpty().await(10, TimeUnit.SECONDS);   // the handler's thread may pass the answer on after it returned
        assertTrue(sent.succeeded(), "the answer reached its sender: " + sent);
        assertTrue(first.succeeded() && again.succeeded(), "both stops complete with the last answer: " + first + ", " + again);
    }

    /**
     * The answer is counted when the send hands it out, before the handler's thread runs (D-056 with D-057): a stop issued
     * right after the send, while that thread is still queued behind held carriers, waits for the answer all the same.
     */
    @Test
    void aStopBeforeTheHandlerWasEnteredStillWaitsForItsAnswer() throws Exception {
        io.vertx.core.Promise<dev.rail8.api.Ack> answer = io.vertx.core.Promise.promise();
        List<Envelope> handled = new CopyOnWriteArrayList<>();
        var consumer = http.consumer(RecordingComponent.inbound("partner"), e -> { handled.add(e); return answer.future(); });
        consumer.start().await();
        Envelope in = rt.ingress("f", Headers.empty(), Buffer.buffer("a"));
        Future<Envelope> sent;
        Future<Void> stopped;
        try (HeldCarriers held = HeldCarriers.hold()) {   // the handler's virtual thread is started by the send but cannot run
            sent = http.producer(partner).send(in, RecordingComponent.CALL);
            stopped = consumer.stop();
            assertEquals(List.of(), handled, "the window is real: the handler has not been entered when stop is called");
            assertFalse(stopped.isComplete(), "the answer the send handed out is outstanding before its handler runs: stop waits for it");
        }
        assertTrue(soon(() -> handled.size() == 1), "the handler runs once the carriers are free");
        assertFalse(stopped.isComplete(), "stop still waits: the handler has not answered");
        answer.complete(new dev.rail8.api.Ack.Accepted(in.id()));
        sent.otherwiseEmpty().await(10, TimeUnit.SECONDS);
        assertTrue(sent.succeeded(), "the answer reached its sender: " + sent);
        stopped.otherwiseEmpty().await(10, TimeUnit.SECONDS);
        assertTrue(stopped.succeeded(), "stop completes with the answer: " + stopped);
    }

    // ---- FIX-53 ---------------------------------------------------------------------------------------------------

    @Test
    void failNextReturnsTheComponentAndZeroTimesQueuesNothing() {
        assertSame(http, http.failNext(0, () -> new IllegalStateException("never used")), "zero failures is no error");
        assertEquals(0, http.failuresLeft());
        assertSame(http, http.failNext(1, () -> new IllegalStateException("503")));
        assertEquals(1, http.failuresLeft());
    }

    @Test
    void awaitSentWaitsForASendThatArrivesWhileItWaits() throws InterruptedException {
        Producer p = http.producer(partner);
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Thread waiter = Thread.ofVirtual().name("await-sent").start(() -> {
            try {
                http.awaitSent(1);
            } catch (Throwable t) {
                failed.set(t);
            }
        });
        // the waiter parks in its bounded latch wait (TIMED_WAITING) — a broken awaitSent returns at once (TERMINATED)
        Thread.State state;
        while ((state = waiter.getState()) != Thread.State.TIMED_WAITING && state != Thread.State.TERMINATED) Thread.onSpinWait();
        assertEquals(Thread.State.TIMED_WAITING, state, "nothing was sent: awaitSent(1) waits");
        p.send(rt.ingress("f", Headers.empty(), Buffer.buffer("a")), RecordingComponent.CALL).await();
        assertTrue(waiter.join(Duration.ofSeconds(5)), "the send released the waiter; it sits at " + Arrays.toString(waiter.getStackTrace()));
        assertNull(failed.get(), "awaitSent returned normally");
    }
}
