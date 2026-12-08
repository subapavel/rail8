package dev.rail8.core.flow;

import dev.rail8.api.Ack;
import dev.rail8.api.Call;
import dev.rail8.api.Component;
import dev.rail8.api.Consumer;
import dev.rail8.api.EndpointConfig;
import dev.rail8.api.Envelope;
import dev.rail8.api.Fault;
import dev.rail8.api.Headers;
import dev.rail8.api.Health;
import dev.rail8.api.Inbound;
import dev.rail8.api.Key;
import dev.rail8.api.NackException;
import dev.rail8.api.Outbound;
import dev.rail8.api.Pipeline;
import dev.rail8.api.Producer;
import dev.rail8.api.Stage;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Forms;
import dev.rail8.api.settings.Settings;
import dev.rail8.core.admission.Targets;
import dev.rail8.core.dlq.InMemoryDlq;
import dev.rail8.core.dlq.Parked;
import dev.rail8.core.dlq.ParkedException;
import dev.rail8.core.scope.MessageContext;
import dev.rail8.testkit.FakeRuntime;
import dev.rail8.testkit.FakeTimer;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.buffer.Buffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static dev.rail8.core.flow.DeliveryTest.until;
import static dev.rail8.core.flow.FlowBuilderTest.NO_FILES;
import static dev.rail8.core.flow.FlowBuilderTest.factory;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@code to} step's send under the per-target limit (D-099): the builder resolves each producer's limit at build time from
 * {@link Component#target} — the {@link Targets}' limit of that key, or an unshared one with the defaults when the component
 * names none — and wraps only the producer's send, inside Retry (no permit across a backoff) and inside Recorder; a delivery runs
 * the same stage. A permit not granted within maxWait on the Runtime's timer is a retryable NackException. The partner is a
 * component at the SPI boundary that counts the sends it has not answered yet.
 */
class FlowBuilderTargetTest {

    static final String SHARED = "partner://shared:1";
    static final Duration WAIT = Duration.ofSeconds(5);

    final FakeRuntime rt = FakeRuntime.create();
    final CountingPartner partner = new CountingPartner("partner", true);
    final CountingPartner plain = new CountingPartner("plain", false);

    @AfterEach
    void answerEverythingHeld() {
        partner.releaseAll();
        plain.releaseAll();
    }

    /**
     * A partner component: {@link #target} is {@code scheme://authority} of its connection's {@code url} (or none when built without), every
     * send recorded; the next {@link #holdNext} sends stay unanswered until the test releases them, the next {@link #failNext}
     * fail at once, the rest are answered at once. In flight = sent and not yet answered, with its peak.
     */
    static final class CountingPartner implements Component {
        final String scheme;
        final boolean answersTarget;
        final List<Envelope> sent = new CopyOnWriteArrayList<>();
        final List<Promise<Envelope>> held = new CopyOnWriteArrayList<>();
        final AtomicInteger holds = new AtomicInteger();
        final AtomicInteger failures = new AtomicInteger();
        final AtomicInteger inFlight = new AtomicInteger();
        final AtomicInteger peak = new AtomicInteger();

        CountingPartner(String scheme, boolean answersTarget) { this.scheme = scheme; this.answersTarget = answersTarget; }

        CountingPartner holdNext(int n) { holds.addAndGet(n); return this; }
        CountingPartner failNext(int n) { failures.addAndGet(n); return this; }

        /** Answers the {@code i}-th held send (in the order they arrived). */
        void release(int i) { held.get(i).tryComplete(null); }
        void releaseAll() { held.forEach(p -> p.tryComplete(null)); }

        List<String> sentIds() { return sent.stream().map(Envelope::id).toList(); }

        @Override public String scheme() { return scheme; }
        @Override public Forms forms() { return new Forms(Settings.NONE, Settings.NONE, Map.of(Direction.OUT, Forms.Reach.CONNECTION)); }
        @Override public Consumer consumer(Inbound in, Function<Envelope, Future<Ack>> handler) { throw new UnsupportedOperationException(); }
        @Override public Future<Health> health() { return Future.succeededFuture(Health.up()); }

        @Override public Optional<String> target(Outbound out) {
            URI url = URI.create((String) out.connection().orElseThrow().values().get("url"));
            return answersTarget ? Optional.of(url.getScheme() + "://" + url.getAuthority()) : Optional.empty();
        }

        @Override public Producer producer(Outbound out) {
            String connection = out.connection().orElseThrow().key();
            return new Producer() {
                // what a test waits on (sent, inFlight) is published last: a held send is in `held` before it is seen (FIX-115:
                // `until(sent.size() == n)` then `releaseAll()` missed a send whose promise was not yet added, under load)
                @Override public Future<Envelope> send(Envelope e, Call call) {
                    if (failures.getAndUpdate(n -> n > 0 ? n - 1 : 0) > 0) {
                        sent.add(e);
                        return Future.failedFuture(new IllegalStateException("partner refused " + e.id()));
                    }
                    Envelope reply = e.withHeader("replied-by", connection);
                    if (holds.getAndUpdate(n -> n > 0 ? n - 1 : 0) == 0) {
                        peak.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
                        inFlight.decrementAndGet();
                        sent.add(e);
                        return Future.succeededFuture(reply);
                    }
                    Promise<Envelope> answer = Promise.promise();
                    Future<Envelope> replied = answer.future().map(ignored -> reply);
                    held.add(answer);
                    peak.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
                    replied.onComplete(done -> inFlight.decrementAndGet());
                    sent.add(e);
                    return replied;
                }
                @Override public Future<Void> close() { return Future.succeededFuture(); }
            };
        }
    }

    static EndpointConfig endpoint(String name, String uri) {
        return new EndpointConfig(name, URI.create(uri), Map.of("url", uri));
    }

    /** Endpoints a, b on the shared target (two paths of one partner), fast on another target, p on a component without one. */
    static final Map<String, EndpointConfig> ENDPOINTS = Map.of(
            "a", endpoint("a", SHARED + "/a"),
            "b", endpoint("b", SHARED + "/b?x=1"),
            "slow", endpoint("slow", "partner://slow:1/s"),
            "fast", endpoint("fast", "partner://fast:1/f"),
            "p", endpoint("p", "plain://x/p"));

    /** The builder's runs, their time limits on a timer of their own over the clock: the Runtime's timer holds the maxWaits only. */
    FlowBuilder builder() {
        return new FlowBuilder(rt.withComponent(partner).withComponent(plain).runtime(),
                List.of(factory("mark", s -> Stage.of(e -> e.withHeader("seen-" + s.name(), "yes"))),
                        factory("choose", s -> Stage.of(e -> e.with(new Key<>("partner"), "shared"))),
                        factory("tick", s -> Stage.of(e -> { rt.clock().advance(TICK); return e; })),
                        factory("hop", s -> FlowBuilderTargetTest.this::hop)),
                List.of(), ENDPOINTS).runs(new Runs(rt.clock(), new FakeTimer(rt.clock()), Duration.ofSeconds(30)));
    }

    /** What {@code tick} takes of the message's time: the clock moves on by this inside the step. */
    static final Duration TICK = Duration.ofMillis(500);

    /** Whether {@link MessageContext} was bound where {@code hop} ran: "before" on the message's thread, "after" on the hop's. */
    final List<String> hopSaw = new CopyOnWriteArrayList<>();

    /**
     * {@code hop}: runs the rest of the pipeline on a plain virtual thread of its own and waits for it — a plain thread inherits
     * no ScopedValue, so the rest runs with no message context bound.
     */
    Envelope hop(Envelope e, Pipeline rest) {
        hopSaw.add("before " + MessageContext.isBound());
        CompletableFuture<Envelope> out = new CompletableFuture<>();
        Thread.ofVirtual().name("hopped").start(() -> {
            hopSaw.add("after " + MessageContext.isBound());
            try {
                out.complete(rest.apply(e));
            } catch (Throwable t) {
                out.completeExceptionally(t);
            }
        });
        try {
            return out.get();
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof RuntimeException r) throw r;
            throw new IllegalStateException(failed.getCause());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }

    static Map<String, Object> sendStep(String endpoint, boolean retryable) {
        return Map.of("type", "to", "id", TestIds.named("send"), "name", "send", "endpoint", endpoint, "retryable", retryable);
    }

    /** A flow {@code id} in {@code mode} with the given steps; retry 1 attempt after 1 s; room for 32 messages in flight. */
    static FlowDefinition flow(String id, String mode, List<Map<String, Object>> steps) {
        return flow(id, mode, Map.of("mode", mode), steps);
    }

    /** {@link #flow(String, String, List)} whose {@code delivery.timeout} is {@code timeout}. */
    static FlowDefinition flow(String id, String mode, String timeout, List<Map<String, Object>> steps) {
        return flow(id, mode, Map.of("mode", mode, "timeout", timeout), steps);
    }

    private static FlowDefinition flow(String id, String mode, Map<String, Object> delivery, List<Map<String, Object>> steps) {
        Map<String, Object> doc = new HashMap<>(Map.of("schemaVersion", 1, "kind", "flow", "id", id, "version", "1.0.0", "from", Map.of("endpoint", "in"),
                "delivery", delivery, "limits", Map.of("maxBodyBytes", 4096, "maxInFlight", 32, "maxInFlightBytes", 32 * 4096),
                "retry", Map.of("attempts", 1, "initial", "1s", "max", "1s"), "steps", steps));
        return FlowDefinition.from(doc);
    }

    static Targets targets(FakeRuntime rt, int maxCalls) {
        return new Targets(new Targets.Limit(maxCalls, WAIT), Map.of(), rt.timer());
    }

    Envelope message(String flow) {
        return rt.ingress(flow, Headers.empty(), Buffer.buffer("<x/>"));
    }

    static <T> CompletableFuture<T> onVirtualThread(Callable<T> work) {
        CompletableFuture<T> done = new CompletableFuture<>();
        Thread.ofVirtual().name("message").start(() -> {
            try {
                done.complete(work.call());
            } catch (Throwable t) {
                done.completeExceptionally(t);
            }
        });
        return done;
    }

    static CompletableFuture<Envelope> run(Pipeline p, Envelope in) {
        return onVirtualThread(() -> p.apply(in));
    }

    static Throwable failureOf(CompletableFuture<?> f) throws Exception {
        try {
            Object value = f.get(5, TimeUnit.SECONDS);
            throw new AssertionError("expected a failure, got " + value);
        } catch (ExecutionException e) {
            return e.getCause();
        }
    }

    /** Runs whose time limits never fire: a case about what a send itself waits, with no run's stop in the way. */
    final Runs HELD_BACK = new Runs(rt.clock(), (delay, task) -> () -> true, Duration.ofSeconds(30));

    static NackException busy(Throwable failure) {
        NackException busy = assertInstanceOf(NackException.class, failure, "busy past maxWait is a NackException: " + failure);
        assertTrue(busy.retryable(), "busy is retryable: " + busy.reason());
        assertTrue(busy.reason().contains("busy"), busy.reason());
        return busy;
    }

    /**
     * Red today: two flows naming one target each run two messages; with a limit of 2 for that target at most 2 sends are out
     * at the partner at once (today 4). The two others wait and are sent as the first ones are answered; one gauge is listed.
     */
    @Test
    void twoFlowsNamingOneTargetShareItsLimit() throws Exception {
        Targets targets = targets(rt, 2);
        FlowBuilder b = builder().targets(targets);
        Pipeline one = b.build(flow("one", "sync", List.of(sendStep("a", false))), NO_FILES);
        Pipeline two = b.build(flow("two", "sync", List.of(sendStep("b", false))), NO_FILES);
        partner.holdNext(4);

        List<CompletableFuture<Envelope>> runs = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            runs.add(run(one, message("one")));
            runs.add(run(two, message("two")));
        }
        until(() -> partner.sent.size() + targets.of(SHARED).gauge().waiting() == 4,
                () -> "every message sent or waiting: sent " + partner.sentIds() + ", " + targets.of(SHARED).gauge());

        assertEquals(2, partner.peak.get(), "sends in flight to the one target across both flows");
        assertEquals(2, partner.sent.size(), "two sent, two waiting");
        partner.release(0);
        partner.release(1);
        until(() -> partner.sent.size() == 4, () -> "the waiting two were sent once the first two were answered: " + partner.sentIds());
        partner.releaseAll();
        for (CompletableFuture<Envelope> r : runs) assertTrue(r.get(5, TimeUnit.SECONDS).header("replied-by").isPresent());
        assertEquals(2, partner.peak.get(), "never more than the limit in flight");
        assertEquals(List.of(SHARED), targets.gauges().stream().map(g -> g.target()).toList(), "one limit for the key both endpoints name");
        assertEquals(0, targets.gauges().get(0).inFlight());
    }

    /**
     * A sync flow whose target is busy past maxWait (the Runtime's timer, not the wall clock) answers a failed future with a
     * retryable downstream NackException naming the target; nothing of it reached the partner.
     */
    @Test
    void busyTargetInSyncFlowFailsRetryableDownstream() throws Exception {
        Targets targets = targets(rt, 1);
        FlowBuilder b = builder().targets(targets);
        Pipeline holder = b.build(flow("holder", "sync", List.of(sendStep("a", false))), NO_FILES);
        Delivery sync = b.delivery(flow("sync", "sync", List.of(sendStep("b", false))), NO_FILES);
        partner.holdNext(1);
        CompletableFuture<Envelope> holding = run(holder, message("holder"));
        until(() -> partner.inFlight.get() == 1, () -> "the holder's send is out: " + partner.sentIds());

        Envelope in = message("sync");
        CompletableFuture<Future<Ack>> answered = DeliveryTest.applyOnVirtualThread(sync, in);
        until(() -> targets.of(SHARED).gauge().waiting() == 1 && rt.timer().pending() > 0,
                () -> "the sync message waits for the target, its maxWait armed: " + targets.of(SHARED).gauge() + ", pending " + rt.timer().pending());
        rt.clock().advance(WAIT.minusMillis(1));
        // a due refusal runs on this thread, inside advance: checked synchronously, not through the message's thread
        assertEquals(0, targets.of(SHARED).gauge().refused(), "not refused before maxWait");
        assertEquals(1, targets.of(SHARED).gauge().waiting(), "still waiting at maxWait - 1 ms");
        rt.clock().advance(Duration.ofMillis(1));
        assertEquals(1, targets.of(SHARED).gauge().refused(), "refused at exactly maxWait");

        Future<Ack> answer = answered.get(5, TimeUnit.SECONDS);
        assertTrue(answer.failed(), "a sync flow's failed step fails the answer: " + answer);
        NackException busy = busy(answer.cause());
        assertEquals(Fault.Kind.DOWNSTREAM, busy.kind());
        assertTrue(busy.reason().startsWith("target " + SHARED + " busy: 1 calls in flight, waited "), busy.reason());
        assertTrue(busy.reason().endsWith("waited PT5S"), busy.reason());
        assertFalse(partner.sentIds().contains(in.id()), "nothing of the refused message was sent");
        assertEquals(1, targets.of(SHARED).gauge().refused());
        partner.releaseAll();
        assertTrue(holding.get(5, TimeUnit.SECONDS).header("replied-by").isPresent());
    }

    /**
     * At-least-once: busy past maxWait is a failed attempt of the retryable {@code to} — retried after the backoff, during which
     * the message waits for nothing — and once the retries are spent the message is parked at {@code to} with the busy Nack.
     */
    @Test
    void busyTargetAtLeastOnceRetriedThenParkedAtTo() throws Exception {
        Targets targets = targets(rt, 1);
        InMemoryDlq dlq = new InMemoryDlq();
        FlowBuilder b = builder().targets(targets).dlq(dlq);
        Pipeline holder = b.build(flow("holder", "sync", List.of(sendStep("a", false))), NO_FILES);
        Pipeline queued = b.build(flow("queued", "at-least-once", List.of(Map.of("type", "mark", "id", "a00002", "name", "m"), sendStep("b", true))), NO_FILES);
        partner.holdNext(1);
        CompletableFuture<Envelope> holding = run(holder, message("holder"));
        until(() -> partner.inFlight.get() == 1, () -> "the holder's send is out: " + partner.sentIds());

        Envelope in = message("queued");
        CompletableFuture<Envelope> running = run(queued, in);
        var gauge = (java.util.function.Supplier<String>) () -> targets.of(SHARED).gauge().toString();
        until(() -> targets.of(SHARED).gauge().waiting() == 1 && rt.timer().pending() > 0, () -> "attempt 1 waits, its maxWait armed: " + gauge.get());
        rt.clock().advance(WAIT);
        until(() -> targets.of(SHARED).gauge().refused() == 1 && rt.timer().pending() > 0 && rt.timer().nextDelay().equals(Duration.ofSeconds(1)),
                () -> "attempt 1 refused, the retry's backoff scheduled: " + gauge.get());
        assertEquals(0, targets.of(SHARED).gauge().waiting(), "the backoff waits for no permit");
        assertFalse(running.isDone(), "one retry left: not parked yet");
        assertEquals(0, dlq.size());

        rt.clock().advance(Duration.ofSeconds(1));
        until(() -> targets.of(SHARED).gauge().waiting() == 1 && rt.timer().pending() > 0, () -> "attempt 2 waits, its maxWait armed: " + gauge.get());
        rt.clock().advance(WAIT);

        assertInstanceOf(ParkedException.class, failureOf(running), "retries spent: parked");
        Parked parked = dlq.get(in.id()).await().orElseThrow(() -> new AssertionError("no DLQ row for " + in.id()));
        assertEquals("send", TestIds.names(parked), "parked at the to step");
        assertEquals(2, parked.step());
        assertTrue(parked.error().contains(NackException.class.getName()) && parked.error().contains("busy"), parked.error());
        assertEquals(2, targets.of(SHARED).gauge().refused(), "both attempts refused");
        assertFalse(partner.sentIds().contains(in.id()), "nothing of the parked message was sent");
        partner.releaseAll();
        holding.get(5, TimeUnit.SECONDS);
    }

    /**
     * The limit wraps the send inside Retry: a send that failed gives its permit back before the backoff, so another flow's send
     * to the same target (limit 1) goes through while the first message waits for its retry.
     */
    @Test
    void backoffHoldsNoPermit() throws Exception {
        Targets targets = targets(rt, 1);
        FlowBuilder b = builder().targets(targets);
        Pipeline retrying = b.build(flow("retrying", "sync", List.of(sendStep("a", true))), NO_FILES);
        Pipeline other = b.build(flow("other", "sync", List.of(sendStep("b", false))), NO_FILES);
        partner.failNext(1);

        Envelope first = message("retrying");
        CompletableFuture<Envelope> retried = run(retrying, first);
        until(() -> partner.sent.size() == 1 && rt.timer().pending() > 0 && rt.timer().nextDelay().equals(Duration.ofSeconds(1)),
                () -> "the first send failed and the retry's backoff is scheduled: " + partner.sentIds() + ", pending " + rt.timer().pending());
        assertEquals(0, targets.of(SHARED).gauge().inFlight(), "no permit is held across the backoff");

        Envelope meanwhile = message("other");
        assertEquals("b", run(other, meanwhile).get(5, TimeUnit.SECONDS).header("replied-by").orElseThrow(),
                "the other flow's send went through during the backoff, without the clock moving");

        rt.clock().advance(Duration.ofSeconds(1));
        assertEquals("a", retried.get(5, TimeUnit.SECONDS).header("replied-by").orElseThrow(), "the retry succeeded");
        assertEquals(List.of(first.id(), meanwhile.id(), first.id()), partner.sentIds());
    }

    /**
     * A target saturated by a slow partner (its one send held, one more waiting) leaves a flow to another target alone: that
     * flow's send is answered at once.
     */
    @Test
    void slowTargetLeavesAnotherTargetsFlowUnaffected() throws Exception {
        Targets targets = targets(rt, 1);
        FlowBuilder b = builder().targets(targets);
        Pipeline slow = b.build(flow("slow", "sync", List.of(sendStep("slow", false))), NO_FILES);
        Pipeline fast = b.build(flow("fast", "sync", List.of(sendStep("fast", false))), NO_FILES);
        partner.holdNext(1);
        CompletableFuture<Envelope> held = run(slow, message("slow"));
        until(() -> partner.inFlight.get() == 1, () -> "the slow send is out: " + partner.sentIds());
        CompletableFuture<Envelope> queuedBehind = run(slow, message("slow"));
        until(() -> targets.of("partner://slow:1").gauge().waiting() == 1, () -> "a second slow message waits: " + targets.of("partner://slow:1").gauge());

        Envelope in = message("fast");
        assertEquals("fast", run(fast, in).get(5, TimeUnit.SECONDS).header("replied-by").orElseThrow(), "the other target's flow is answered at once");
        assertEquals(0, targets.of("partner://fast:1").gauge().waiting());
        assertEquals(1, targets.of("partner://slow:1").gauge().waiting(), "the slow target is still saturated");
        partner.releaseAll();
        held.get(5, TimeUnit.SECONDS);
        partner.releaseAll();
        queuedBehind.get(5, TimeUnit.SECONDS);
    }

    /**
     * A component that names no target: each {@code to} on it gets a limit of its own with the defaults — not shared with
     * another flow's {@code to} on the same endpoint, but finite (the second message waits and is refused past maxWait) —
     * and not listed among the gauges.
     */
    @Test
    void componentWithoutTargetGetsOwnFiniteLimit() throws Exception {
        Targets targets = targets(rt, 1);
        FlowBuilder b = builder().targets(targets);
        Pipeline p = b.build(flow("p", "sync", List.of(sendStep("p", false))), NO_FILES);
        Pipeline q = b.build(flow("q", "sync", List.of(sendStep("p", false))), NO_FILES);
        plain.holdNext(1);
        CompletableFuture<Envelope> held = run(p, message("p"));
        until(() -> plain.inFlight.get() == 1, () -> "p's send is out: " + plain.sentIds());

        Envelope other = message("q");
        assertEquals("p", run(q, other).get(5, TimeUnit.SECONDS).header("replied-by").orElseThrow(), "q's to has a limit of its own: answered at once");

        Envelope second = message("p");
        CompletableFuture<Envelope> waiting = run(p, second);
        until(() -> rt.timer().pending() > 0, () -> "p's second message waits on its own limit's maxWait: sent " + plain.sentIds());
        rt.clock().advance(WAIT);
        busy(failureOf(waiting));
        assertFalse(plain.sentIds().contains(second.id()), "the refused message was not sent");
        assertEquals(List.of(), targets.gauges(), "unshared limits are not listed");
        plain.releaseAll();
        held.get(5, TimeUnit.SECONDS);
    }

    /** Without {@code targets(...)} the builder limits a target to the defaults: 16 sends in flight, the 17th refused after 5 s on the Runtime's timer. */
    @Test
    void withoutTargetsTheBuilderAllowsSixteenAndWaitsFiveSecondsOnTheRuntimeTimer() throws Exception {
        Pipeline p = builder().build(flow("many", "sync", List.of(sendStep("a", false))), NO_FILES);
        partner.holdNext(17);
        List<CompletableFuture<Envelope>> runs = new ArrayList<>();
        for (int i = 0; i < 17; i++) runs.add(run(p, message("many")));
        until(() -> partner.sent.size() == 16 && rt.timer().pending() > 0, () -> "16 sent, the 17th waits: " + partner.sent.size() + " sent, pending " + rt.timer().pending());
        assertEquals(1, rt.timer().pending(), "fixture: only the 17th's maxWait is armed");
        rt.clock().advance(Duration.ofSeconds(5).minusMillis(1));
        // the timer runs a due refusal on this thread, inside advance: a maxWait shorter than 5 s has fired by now
        assertEquals(1, rt.timer().pending(), "the 17th's maxWait is still armed at 5 s - 1 ms: not refused early");
        assertEquals(16, partner.sent.size());
        rt.clock().advance(Duration.ofMillis(1));
        assertEquals(0, rt.timer().pending(), "the 17th's maxWait fired at exactly 5 s");
        until(() -> runs.stream().anyMatch(CompletableFuture::isDone), () -> "the 17th refused at 5 s");
        CompletableFuture<Envelope> refused = runs.stream().filter(CompletableFuture::isDone).findFirst().orElseThrow();
        NackException busy = busy(failureOf(refused));
        assertTrue(busy.reason().contains(" 16 calls in flight"), busy.reason());
        assertTrue(busy.reason().endsWith("waited PT5S"), "the default maxWait is 5 s: " + busy.reason());
        assertEquals(16, partner.peak.get());
        partner.releaseAll();
        for (CompletableFuture<Envelope> r : runs) if (r != refused) r.get(5, TimeUnit.SECONDS);
    }

    /** A {@code to} by prop resolves the limit of each endpoint it may pick: the chosen endpoint's target bounds the send. */
    @Test
    void toByPropSendsUnderTheChosenEndpointsTarget() throws Exception {
        Targets targets = targets(rt, 1);
        FlowBuilder b = builder().targets(targets);
        Pipeline holder = b.build(flow("holder", "sync", List.of(sendStep("a", false))), NO_FILES);
        Pipeline routed = b.build(flow("routed", "sync", List.of(Map.of("type", "choose", "id", "a00003", "name", "c"),
                Map.of("type", "to", "id", "a00004", "name", "send", "byProp", "partner", "endpoints", Map.of("shared", "b", "fast", "fast")))), NO_FILES);
        partner.holdNext(1);
        CompletableFuture<Envelope> holding = run(holder, message("holder"));
        until(() -> partner.inFlight.get() == 1, () -> "the holder's send is out: " + partner.sentIds());

        Envelope in = message("routed");
        CompletableFuture<Envelope> waiting = run(routed, in);
        until(() -> targets.of(SHARED).gauge().waiting() == 1, () -> "the routed message waits for the shared target: " + targets.of(SHARED).gauge());
        assertFalse(partner.sentIds().contains(in.id()));
        partner.release(0);
        assertEquals("b", waiting.get(5, TimeUnit.SECONDS).header("replied-by").orElseThrow());
        holding.get(5, TimeUnit.SECONDS);
    }

    /**
     * FIX-264 (the delivery side of the replay's target case): a consumer's delivery runs the flow's {@code to} under the same
     * per-target limit: while another flow holds the target's one permit the delivered message waits and sends nothing, and its
     * caller has no answer yet; once that send is answered the message is sent and the delivery replies with the partner's reply.
     */
    @Test
    void aDeliveryWaitsForTheTargetPermitAnotherFlowHoldsAndIsSentOnceItIsFree() throws Exception {
        Targets targets = targets(rt, 1);
        FlowBuilder b = builder().targets(targets);
        Delivery delivery = b.delivery(flow("d", "sync", List.of(Map.of("type", "mark", "id", "a00005", "name", "m"), sendStep("b", false))), NO_FILES);
        Pipeline holder = b.build(flow("holder", "sync", List.of(sendStep("a", false))), NO_FILES);
        partner.holdNext(1);
        Envelope held = message("holder");
        CompletableFuture<Envelope> holding = run(holder, held);
        until(() -> partner.inFlight.get() == 1, () -> "the holder's send is out: " + partner.sentIds());

        Envelope in = message("d");
        CompletableFuture<Future<Ack>> answered = DeliveryTest.applyOnVirtualThread(delivery, in);
        until(() -> targets.of(SHARED).gauge().waiting() == 1, () -> "the delivered message waits for the target: " + targets.of(SHARED).gauge());
        assertFalse(partner.sentIds().contains(in.id()), "nothing of the delivered message is sent while the target is busy");
        assertFalse(answered.isDone(), "its caller has no answer while it waits: " + answered);

        partner.release(0);
        Ack.Reply reply = assertInstanceOf(Ack.Reply.class, answered.get(5, TimeUnit.SECONDS).await(5, TimeUnit.SECONDS));
        assertEquals("b", reply.reply().header("replied-by").orElseThrow(), "the partner's reply is the delivery's answer");
        assertEquals(List.of(held.id(), in.id()), partner.sentIds(), "the delivered message was sent once the permit was free");
        holding.get(5, TimeUnit.SECONDS);
        assertEquals(1, partner.peak.get(), "never more than the limit in flight");
    }

    // ---- FIX-115 (D-100): the send waits min(maxWait, the time left until the message's deadline) --------------------------

    /**
     * A sync message whose flow gives it 2 s ({@code delivery.timeout}), 500 ms of which a step before the {@code to} took, waits
     * for a busy target (maxWait 5 s) only the 1.5 s left: refused at the message's deadline, not at maxWait, with a retryable
     * downstream Nack that names the wait and the deadline; nothing of it reached the partner.
     */
    @Test
    void aSyncSendToABusyTargetIsRefusedAtTheMessageDeadline() throws Exception {
        Targets targets = targets(rt, 1);
        FlowBuilder b = builder().targets(targets).runs(HELD_BACK);   // the target's own refusal at the deadline, not the run's stop
        Pipeline holder = b.build(flow("holder", "sync", List.of(sendStep("a", false))), NO_FILES);
        Delivery sync = b.delivery(flow("deadline", "sync", "2s", List.of(Map.of("type", "tick", "id", "a00006", "name", "slow"), sendStep("b", false))), NO_FILES);
        partner.holdNext(1);
        CompletableFuture<Envelope> holding = run(holder, message("holder"));
        until(() -> partner.inFlight.get() == 1, () -> "the holder's send is out: " + partner.sentIds());

        Envelope in = message("deadline");
        CompletableFuture<Future<Ack>> answered = DeliveryTest.applyOnVirtualThread(sync, in);
        until(() -> targets.of(SHARED).gauge().waiting() == 1 && rt.timer().pending() > 0,
                () -> "the sync message waits for the target, its bound armed: " + targets.of(SHARED).gauge() + ", pending " + rt.timer().pending());
        rt.clock().advance(Duration.ofMillis(1499));
        // a due refusal runs on this thread, inside advance: checked synchronously, not through the message's thread
        assertEquals(0, targets.of(SHARED).gauge().refused(), "not refused before the message's deadline");
        assertEquals(1, targets.of(SHARED).gauge().waiting(), "still waiting 1 ms before the deadline");
        rt.clock().advance(Duration.ofMillis(1));
        assertEquals(1, targets.of(SHARED).gauge().refused(), "refused at the message's deadline (2 s after its start), 3.5 s before maxWait");

        Future<Ack> answer = answered.get(5, TimeUnit.SECONDS);
        assertTrue(answer.failed(), "a sync flow's failed step fails the answer: " + answer);
        NackException busy = busy(answer.cause());
        assertEquals(Fault.Kind.DOWNSTREAM, busy.kind());
        assertTrue(busy.reason().startsWith("target " + SHARED + " busy: 1 calls in flight, waited "), busy.reason());
        assertTrue(busy.reason().endsWith("waited PT1.5S until the message's deadline"), busy.reason());
        assertFalse(partner.sentIds().contains(in.id()), "nothing of the refused message was sent");
        partner.releaseAll();
        assertTrue(holding.get(5, TimeUnit.SECONDS).header("replied-by").isPresent());
    }

    /**
     * A sync message waiting for a busy target when its run's time limit (2 s) passes: the run stops, its request for a permit
     * leaves the target's queue, nothing of it reaches the partner, and its caller gets a retryable Nack that names the time
     * limit; the holder's send goes on. The run's time limit is on the Runtime's timer, armed before the request's own bound at
     * the same instant, so it fires first; that bound may still refuse the request before the stopped run withdraws it.
     */
    @Test
    void aSyncSendWaitingForABusyTargetIsWithdrawnAtItsTimeLimit() throws Exception {
        Targets targets = targets(rt, 1);
        FlowBuilder b = builder().targets(targets).runs(new Runs(rt.clock(), rt.timer(), Duration.ofSeconds(30)));
        Pipeline holder = b.build(flow("holder", "sync", List.of(sendStep("a", false))), NO_FILES);
        Delivery sync = b.delivery(flow("deadline", "sync", "2s", List.of(sendStep("b", false))), NO_FILES);
        partner.holdNext(1);
        CompletableFuture<Envelope> holding = run(holder, message("holder"));
        until(() -> partner.inFlight.get() == 1, () -> "the holder's send is out: " + partner.sentIds());

        Envelope in = message("deadline");
        CompletableFuture<Future<Ack>> answered = DeliveryTest.applyOnVirtualThread(sync, in);
        until(() -> targets.of(SHARED).gauge().waiting() == 1, () -> "the sync message waits for the target: " + targets.of(SHARED).gauge());
        rt.clock().advance(Duration.ofSeconds(2));

        Ack.Nack nack = assertInstanceOf(Ack.Nack.class, answered.get(5, TimeUnit.SECONDS).await(5, TimeUnit.SECONDS), "the caller is answered");
        assertTrue(nack.retryable(), "a rerun gets fresh time: " + nack);
        assertTrue(nack.reason().endsWith("stopped: its time limit of PT2S passed"), nack.reason());
        until(() -> targets.of(SHARED).gauge().waiting() == 0, () -> "the request left the queue: " + targets.of(SHARED).gauge());
        assertFalse(partner.sentIds().contains(in.id()), "nothing of the stopped message was sent");
        partner.releaseAll();
        assertTrue(holding.get(5, TimeUnit.SECONDS).header("replied-by").isPresent(), "the holder's send went on");
        until(() -> targets.of(SHARED).gauge().inFlight() == 0, () -> "no permit kept: " + targets.of(SHARED).gauge());
    }

    /**
     * A send that runs where no message context is bound — a step handed the rest of the pipeline to a plain thread of its own —
     * waits the target's maxWait (5 s), not the flow's 2 s: still waiting past the 2 s, refused at exactly 5 s with the maxWait
     * wording. The pipeline itself had its context bound (the hop saw it before handing over, and not after).
     */
    @Test
    void anUnboundPipelineStillWaitsMaxWait() throws Exception {
        Targets targets = targets(rt, 1);
        FlowBuilder b = builder().targets(targets);
        Pipeline holder = b.build(flow("holder", "sync", List.of(sendStep("a", false))), NO_FILES);
        // the run's time limit held back: what is tested is the hopped send's own wait
        Pipeline hopping = b.runs(HELD_BACK).build(flow("hopping", "sync", "2s", List.of(Map.of("type", "hop", "id", "a00007", "name", "fork"), sendStep("b", false))), NO_FILES);
        partner.holdNext(1);
        CompletableFuture<Envelope> holding = run(holder, message("holder"));
        until(() -> partner.inFlight.get() == 1, () -> "the holder's send is out: " + partner.sentIds());

        Envelope in = message("hopping");
        CompletableFuture<Envelope> running = run(hopping, in);
        until(() -> targets.of(SHARED).gauge().waiting() == 1 && rt.timer().pending() > 0,
                () -> "the hopped send waits for the target, its bound armed: " + targets.of(SHARED).gauge() + ", pending " + rt.timer().pending());
        assertEquals(List.of("before true", "after false"), hopSaw, "the pipeline had its context bound; the hopped rest has none");

        rt.clock().advance(Duration.ofSeconds(2));
        assertEquals(0, targets.of(SHARED).gauge().refused(), "past the flow's 2 s the unbound send still waits");
        rt.clock().advance(WAIT.minus(Duration.ofSeconds(2)).minusMillis(1));
        assertEquals(1, targets.of(SHARED).gauge().waiting(), "still waiting at maxWait - 1 ms");
        rt.clock().advance(Duration.ofMillis(1));
        assertEquals(1, targets.of(SHARED).gauge().refused(), "refused at exactly maxWait");

        NackException busy = busy(failureOf(running));
        assertTrue(busy.reason().endsWith("waited PT5S"), "the maxWait wording: " + busy.reason());
        assertFalse(partner.sentIds().contains(in.id()), "nothing of the refused message was sent");
        partner.releaseAll();
        holding.get(5, TimeUnit.SECONDS);
    }

    /**
     * A send where no message context is bound (the {@code hop} ran the rest on a plain thread) to a free target goes out under
     * the target's permit and its reply comes back to the pipeline; the permit is given back once the send settled.
     */
    @Test
    void anUnboundPipelineSendsToAFreeTargetAndGetsTheReply() throws Exception {
        Targets targets = targets(rt, 1);
        FlowBuilder b = builder().targets(targets);
        Pipeline hopping = b.build(flow("hopping", "sync", "2s", List.of(Map.of("type", "hop", "id", "a00008", "name", "fork"), sendStep("b", false))), NO_FILES);
        Envelope in = message("hopping");

        Envelope out = run(hopping, in).get(5, TimeUnit.SECONDS);

        assertEquals(List.of("before true", "after false"), hopSaw, "fixture: the send ran where no context is bound");
        assertTrue(out != null, "the pipeline got the send's reply, not nothing");
        assertEquals(in.id(), out.id());
        assertEquals("b", out.header("replied-by").orElseThrow(), "the partner's reply came back");
        assertEquals(List.of(in.id()), partner.sentIds(), "sent once");
        assertEquals(0, targets.of(SHARED).gauge().inFlight(), "the permit was given back");
        assertEquals(0, targets.of(SHARED).gauge().waiting());
        assertEquals(0, targets.of(SHARED).gauge().refused());
    }
}
