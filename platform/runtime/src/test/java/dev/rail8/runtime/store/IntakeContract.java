package dev.rail8.runtime.store;

import dev.rail8.api.BlobKey;
import dev.rail8.api.BlobStore;
import dev.rail8.api.Body;
import dev.rail8.api.BodyTooLargeException;
import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.Pipeline;
import dev.rail8.api.Stage;
import dev.rail8.api.StepConfig;
import dev.rail8.api.StepFactory;
import dev.rail8.api.StepResources;
import dev.rail8.core.dlq.InMemoryDlq;
import dev.rail8.core.flow.FlowBuilder;
import dev.rail8.core.flow.FlowDefinition;
import dev.rail8.core.flow.FlowWorker;
import dev.rail8.core.flow.Intake;
import dev.rail8.core.flow.WorkerPolicy;
import dev.rail8.core.flow.Workers;
import dev.rail8.core.queue.WorkQueue;
import dev.rail8.core.record.MessageStore;
import dev.rail8.core.record.Page;
import dev.rail8.testkit.FakeRuntime;
import dev.rail8.core.record.InMemoryMessageStore;
import dev.rail8.core.record.Meter;
import dev.rail8.core.record.Recorder;
import dev.rail8.core.record.RecordingPolicy;
import dev.rail8.core.record.Snapshot;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.buffer.Buffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * P2-08a (D-082): what every {@link Intake} guarantees for an at-least-once ingress — a save that succeeds has the body durable,
 * the ingress snapshot recorded and the item queued for step 1 under the partition key it was given; a save that fails queues
 * nothing: a body above its store's durable bound, a key whose durable bytes are other bytes (FIX-35), a save found abandoned
 (its {@code abandoned} answer complete). A save that was abandoned leaves nothing that stops the sender's retry. Run by
 * {@code SequentialIntakeContractTest} (core's SequentialIntake over the in-memory store and queue) and
 * {@code PgIntakeContractIT} (runtime's PgIntake over Postgres).
 *
 * <p>The shape assumed: core {@code dev.rail8.core.flow.Intake} with {@code Future<String> save(Envelope arrived, Snapshot ingress,
 * String flow, String partitionKey, boolean keepInput, Future<?> abandoned)}: the id the answer names is the arrival's own.
 */
@Timeout(60)
public abstract class IntakeContract {

    static final String FLOW = "orders";
    /** The durable bound of every case's body store: a body of {@code BOUND + 1} bytes cannot be made durable. */
    protected static final long BOUND = 1000;
    /** The flow's max body size: a write above the durable bound is accepted. */
    protected static final long FLOW_MAX = 4 * BOUND;
    static final Instant AT = Instant.parse("2026-10-29T10:00:00.123456Z");

    /** An item as the case's queue holds it. */
    protected record Queued(String messageId, String flow, int step, String partitionKey) {}

    /** One case's intake and what a case reads back through it. */
    protected interface World {
        /** The intake under test. */
        Intake intake();

        /** The store {@link #arrive} writes ingress bodies to: the intake's body store. */
        BlobStore bodies();

        /** The bytes made durable under {@code key}, as the durable tier holds them; empty when none are. */
        Optional<Buffer> durable(BlobKey key);

        /** The snapshots recorded for {@code messageId}, in step order. */
        List<Snapshot> recorded(String messageId);

        /** Every queued item, in queue order. */
        List<Queued> queued();

        /** The node's worker registry the intake reserves its slots in (P2-16a, D-121 A1): no worker registered until a case starts one. */
        Workers workers();

        /** The store the intake records into: the case's worker reads its timelines there. */
        MessageStore messages();

        /** The queue the intake enqueues into: the case's worker claims and settles there. */
        WorkQueue queue();

        /** Moves the queue's own clock on by {@code by}, where the queue keeps time on a fake clock; Postgres keeps its own. */
        default void advance(Duration by) {}

        /** The DLQ the case's worker parks an unkeyed message in. */
        dev.rail8.core.dlq.Dlq dlq();

        /** The node the intake leases its hand-offs to: its worker id (D-101). */
        String node();

        /** The worker holding a live lease on the item of {@code messageId}, if any. */
        Optional<String> leaseHolder(String messageId);

        /** The attempts the queue counted for the item of {@code messageId} (0: never handed out); fails when it has none. */
        int attempts(String messageId);
    }

    /** The case's world: an empty store, an empty queue, an empty body store with the durable bound {@link #BOUND}. */
    protected abstract World emptyWorld();

    protected World world;

    @BeforeEach
    void openTheWorld() {
        world = emptyWorld();
    }

    // --- fixture

    /** {@code size} bytes of a position-dependent pattern: other seeds are other bytes. */
    protected static Buffer bytes(int size, int seed) {
        byte[] b = new byte[size];
        for (int i = 0; i < size; i++) b[i] = (byte) (i * 31 + seed);
        return Buffer.buffer(b);
    }

    /** A stage-0 envelope {@code id} of {@link #FLOW}, {@code bytes} written under {@code body(id, 0)} in the world's body store. */
    protected Envelope arrive(String id, Buffer bytes) {
        Future<Body> written = settled(world.bodies().write(BlobKey.body(id, 0), bytes, FLOW_MAX));
        assertTrue(written.succeeded(), "fixture: the body is written: " + written.cause());
        return Envelope.ingress(id, FLOW, Headers.empty().with(Envelope.H_CONTENT_TYPE, "application/xml"), written.result());
    }

    /** The ingress snapshot an at-least-once delivery hands its intake: the payload kept. */
    protected static Snapshot ingress(Envelope e) {
        return new Recorder(new InMemoryMessageStore(), Clock.fixed(AT, ZoneOffset.UTC), Meter.system(), Map.of())
                .startSnapshot(e, Recorder.INGRESS, RecordingPolicy.DEFAULT);
    }


    /** A save of {@code e} under {@code partitionKey}, its input kept. */
    protected Future<String> save(Envelope e, String partitionKey, Future<?> abandoned) {
        return settled(world.intake().save(e, ingress(e), FLOW, partitionKey, true, abandoned));   // the default policy keeps its input (CORE-4c2)
    }

    /** {@code f} once complete, either way; still pending after 20 s fails the case. */
    protected static <T> Future<T> settled(Future<T> f) {
        try {
            f.otherwiseEmpty().await(20, TimeUnit.SECONDS);
        } catch (TimeoutException pending) {
            fail("still pending after 20 s: " + f);
        }
        return f;
    }

    /** The cause chain of {@code failure}, outermost first. */
    protected static List<Throwable> causes(Throwable failure) {
        List<Throwable> chain = new ArrayList<>();
        for (Throwable t = failure; t != null && !chain.contains(t); t = t.getCause()) chain.add(t);
        return chain;
    }

    static List<String> stepNames(List<Snapshot> rows) {
        return rows.stream().map(Snapshot::stepPath).toList();
    }

    // --- cases

    @Test
    void savedIsRecordedQueuedAndDurable() {
        Buffer keyedBytes = bytes(300, 1);
        Envelope keyed = arrive("m-keyed", keyedBytes);
        Future<String> saved = save(keyed, "K-1", Promise.promise().future());
        assertTrue(saved.succeeded(), "saved: " + saved.cause());
        assertEquals("m-keyed", saved.result(), "a save answers the arrival's own id");

        List<Snapshot> rows = world.recorded("m-keyed");
        assertEquals(List.of(Recorder.INGRESS), stepNames(rows), "the ingress snapshot is recorded");
        assertEquals(FLOW, rows.get(0).flow());
        assertEquals(0, rows.get(0).step());
        assertEquals(Optional.of(keyed.body().key()), rows.get(0).bodyKey(), "with its payload's key");
        assertEquals(List.of(new Queued("m-keyed", FLOW, 1, "K-1")), world.queued(), "the item is queued for step 1 under its key");
        assertEquals(Optional.of(keyedBytes), world.durable(keyed.body().key()), "the body is durable");
        assertEquals(keyedBytes, settled(world.bodies().read(keyed.body().key())).result(), "and reads back as it arrived");

        Buffer unkeyedBytes = bytes(200, 2);
        Envelope unkeyed = arrive("m-unkeyed", unkeyedBytes);
        Future<String> unkeyedSave = save(unkeyed, null, Promise.promise().future());
        assertTrue(unkeyedSave.succeeded(), "a save without a partition key");
        assertEquals("m-unkeyed", unkeyedSave.result());
        assertEquals(List.of(new Queued("m-keyed", FLOW, 1, "K-1"), new Queued("m-unkeyed", FLOW, 1, null)), world.queued(),
                "no key: an unordered item, queued after the first");
        assertEquals(List.of(Recorder.INGRESS), stepNames(world.recorded("m-unkeyed")));
        assertEquals(Optional.of(unkeyedBytes), world.durable(unkeyed.body().key()));
    }

    @Test
    void aBodyAboveTheBoundQueuesNothing() {
        Buffer above = bytes((int) BOUND + 1, 3);
        Envelope big = arrive("m-big", above);
        Future<String> saved = save(big, "K-1", Promise.promise().future());
        assertTrue(saved.failed(), "a body that cannot be made durable is no save");
        assertTrue(causes(saved.cause()).stream().anyMatch(BodyTooLargeException.class::isInstance), "it is too large: " + causes(saved.cause()));
        assertEquals(List.of(), world.queued(), "nothing queued");
        assertEquals(Optional.empty(), world.durable(big.body().key()), "nothing durable");
        assertEquals(above, settled(world.bodies().read(big.body().key())).result(), "the body stays readable where it was");
    }

    @Test
    void aKeyWithOtherDurableBytesQueuesNothing() {
        Buffer first = bytes(300, 4);
        Buffer other = bytes(300, 5);
        Envelope earlier = arrive("m-twice", first);
        assertTrue(settled(earlier.body().store().persist(earlier.body().key())).succeeded(), "fixture: the key's first bytes are durable");
        Envelope again = arrive("m-twice", other);   // the key written again, with other bytes of the same size

        Future<String> saved = save(again, "K-1", Promise.promise().future());
        assertTrue(saved.failed(), "a key's durable bytes never change (FIX-35): no save over other bytes");
        assertTrue(causes(saved.cause()).stream().anyMatch(t -> t instanceof IllegalStateException && String.valueOf(t.getMessage()).contains("other bytes")),
                "refused as other bytes under a durable key: " + causes(saved.cause()));
        assertEquals(List.of(), world.queued(), "nothing queued");
        assertEquals(Optional.of(first), world.durable(again.body().key()), "the durable bytes stay the first");
        assertEquals(other, settled(world.bodies().read(again.body().key())).result(), "the body stays as written");
    }

    @Test
    void anAbandonedSaveQueuesNothing() {
        Envelope in = arrive("m-abandoned", bytes(300, 6));
        Future<String> saved = save(in, "K-1", Future.succeededFuture());   // the answer decided before the save gets to its last write
        assertTrue(saved.failed(), "an abandoned save fails");
        assertEquals(List.of(), world.queued(), "nothing queued");

        Future<String> retry = save(in, "K-1", Promise.promise().future());
        assertTrue(retry.succeeded(), "the sender's retry saves: the abandoned save left nothing in its way: " + retry.cause());
        assertEquals(List.of(new Queued("m-abandoned", FLOW, 1, "K-1")), world.queued(), "one item: the retry's");
        assertEquals(List.of(Recorder.INGRESS), stepNames(world.recorded("m-abandoned")));
    }

    // --- P2-16a: the local hand-off (D-121 A1, A2, A4)

    /** Counts the claims of the case's worker, every other call straight to the world's queue (a decorator at the store boundary). */
    static final class CountedClaims implements WorkQueue {
        final WorkQueue inner;
        final AtomicInteger claims = new AtomicInteger();

        CountedClaims(WorkQueue inner) { this.inner = inner; }

        @Override public Future<Void> enqueue(String messageId, String flow, int step, String partitionKey) { return inner.enqueue(messageId, flow, step, partitionKey); }
        @Override public Future<Optional<Item>> enqueueLeased(String messageId, String flow, int step, String partitionKey, String workerId, Duration lease) {
            return inner.enqueueLeased(messageId, flow, step, partitionKey, workerId, lease);
        }
        @Override public Future<List<Item>> claim(String workerId, String flow, int max, Duration lease, Supplier<Set<Long>> holding) {
            claims.incrementAndGet();
            return inner.claim(workerId, flow, max, lease, holding);
        }
        @Override public Future<Boolean> complete(long seq, int attempts) { return inner.complete(seq, attempts); }
        @Override public Future<Completion> completeAndTakeNext(long seq, String flow, String partitionKey, int attempts, String workerId, Duration lease) {
            return inner.completeAndTakeNext(seq, flow, partitionKey, attempts, workerId, lease);
        }
        @Override public Future<Boolean> renew(long seq, int attempts, Duration lease) { return inner.renew(seq, attempts, lease); }
        @Override public Future<Boolean> defer(long seq, int attempts, Duration delay) { return inner.defer(seq, attempts, delay); }
        @Override public Future<Boolean> stop(long seq, int attempts, dev.rail8.core.dlq.Parked failure) { return inner.stop(seq, attempts, failure); }
        @Override public Future<dev.rail8.core.record.Page<Stopped>> stopped(Optional<String> after, int limit) { return inner.stopped(after, limit); }
        @Override public Future<Boolean> hold(long seq, int attempts) { return inner.hold(seq, attempts); }
        @Override public Future<Page<Held>> held(Optional<String> after, int limit) { return inner.held(after, limit); }
        @Override public Future<Boolean> release(long seq) { return inner.release(seq); }
        @Override public Future<Boolean> hasItems(String flow) { return inner.hasItems(flow); }
    }

    /** A step ({@code type: hold}) holding each run until its message is released; the run threads by message id. */
    static final class HoldStep implements StepFactory {
        final Map<String, List<Thread>> runs = new ConcurrentHashMap<>();
        final CountDownLatch release = new CountDownLatch(1);

        @Override public String type() { return "hold"; }
        @Override public String configSchema() { return "{}"; }
        @Override public Stage create(StepConfig step, StepResources resources) { return this::pass; }

        private Envelope pass(Envelope e, Pipeline rest) {
            runs.computeIfAbsent(e.id(), id -> new CopyOnWriteArrayList<>()).add(Thread.currentThread());
            try {
                if (!release.await(30, TimeUnit.SECONDS)) throw new IllegalStateException("hold: the run of " + e.id() + " was never released");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("hold: interrupted", interrupted);
            }
            return rest.apply(e);
        }

        int runsOf(String id) { return runs.getOrDefault(id, List.of()).size(); }
    }

    static void until(java.util.function.BooleanSupplier condition, java.util.function.Supplier<String> what) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() - deadline > 0) fail("not within 20 s: " + what.get());
            Thread.onSpinWait();
        }
    }

    /**
     * P2-16a (D-121 A1, A2, A4): with the flow's worker started on the node, a saved item is written leased to the node with attempts
     * 1 in the save itself and run once by that worker after the save — no claim but the worker's one start claim (A6).
     */
    @Test
    void aSavedItemIsHandedOffOnceLeasedToTheNode() throws Exception {
        FakeRuntime rt = FakeRuntime.create();
        dev.rail8.api.Runtime runtime = new dev.rail8.api.Runtime(rt.clock(), rt.timer(), rt.ids(), world.bodies(), rt.hasher(), Map.of());
        HoldStep hold = new HoldStep();
        CountedClaims queue = new CountedClaims(world.queue());
        Map<String, Object> doc = new HashMap<>();
        doc.put("schemaVersion", 1);
        doc.put("kind", "flow");
        doc.put("id", FLOW);
        doc.put("version", "0.1.0");
        doc.put("from", Map.of("endpoint", "in"));
        doc.put("delivery", Map.of("mode", "at-least-once", "timeout", "1h"));
        doc.put("limits", Map.of("maxBodyBytes", FLOW_MAX, "maxInFlight", 2));
        doc.put("steps", List.of(Map.of("type", "hold", "id", "a00001")));
        FlowDefinition def = FlowDefinition.from(doc);
        FlowWorker worker = new FlowBuilder(runtime, List.of(hold), List.of(), Map.of())
                .recording(world.messages(), dev.rail8.core.record.Meter.system()).queue(queue).dlq(new InMemoryDlq()).workers(world.workers())
                .worker(def, java.nio.file.Path.of(""), world.node(), new WorkerPolicy(Duration.ofSeconds(30), Duration.ofMinutes(10)));
        try {
            worker.start();
            assertEquals(1, queue.claims.get(), "the worker's start claim");
            // the worker has taken in its answer once a slot of its room can be reserved (and is given straight back): until then
            // it reserves nothing, and the save would not hand the item off; the queue answering is not enough, the worker reads after it
            until(() -> {
                Optional<FlowWorker.Slot> slot = world.workers().reserve(FLOW);
                slot.ifPresent(s -> s.cancel(false));
                return slot.isPresent();
            }, () -> "the worker took in its start claim's answer");

            Envelope in = arrive("m-handoff", bytes(300, 7));
            Future<String> saved = save(in, "K-1", Promise.promise().future());
            assertTrue(saved.succeeded(), "saved: " + saved.cause());
            assertEquals(Optional.of(world.node()), world.leaseHolder("m-handoff"), "written leased to the node by the save itself");
            assertEquals(1, world.attempts("m-handoff"), "its first hand-out: attempts 1");
            assertEquals(List.of(new Queued("m-handoff", FLOW, 1, "K-1")), world.queued(), "one item, under its key");

            until(() -> hold.runsOf("m-handoff") == 1, () -> "the worker runs the saved item; runs " + hold.runs + ", claims " + queue.claims);
            assertEquals(1, queue.claims.get(), "run with no claim but the start claim");
            hold.release.countDown();
            for (Thread t : hold.runs.get("m-handoff")) t.join(Duration.ofSeconds(20));
            until(() -> worker.unsettled() == 0 && world.queued().isEmpty(), () -> "the item completed; queued " + world.queued());
            assertEquals(1, hold.runsOf("m-handoff"), "run once");
            assertEquals(1, queue.claims.get(), "and no claim at its chain end: no backlog known");
        } finally {
            worker.stop();
            hold.release.countDown();
        }
    }

    // --- a router with branches: its message saved by the intake and run by the flow's worker over the intake's stores

    /** How often the condition {@code again} of {@link #conditions} was evaluated. */
    final AtomicInteger evaluated = new AtomicInteger();

    /** Conditions of language {@code h}: {@code name=value} holds when the message's header {@code name} is {@code value}; {@code again} from its second evaluation on. */
    final dev.rail8.api.Expressions conditions = new dev.rail8.api.Expressions() {
        @Override public String language() { return "h"; }
        @Override public java.util.function.Predicate<Envelope> predicate(String expression, StepResources resources) {
            if (expression.equals("again")) return e -> evaluated.getAndIncrement() > 0;
            int eq = expression.indexOf('=');
            return e -> expression.substring(eq + 1).equals(e.headers().get(expression.substring(0, eq)));
        }
        @Override public java.util.function.Function<Envelope, Optional<String>> value(String expression, StepResources resources) { return e -> e.header(expression); }
        @Override public dev.rail8.api.BodyKind bodyKind() { return dev.rail8.api.BodyKind.STREAM; }
    };

    /** A step of {@code type} that runs {@code stage}. */
    static StepFactory stepType(String type, Stage stage) {
        return new StepFactory() {
            @Override public String type() { return type; }
            @Override public String configSchema() { return "{}"; }
            @Override public Stage create(StepConfig step, StepResources resources) { return stage; }
        };
    }

    /**
     * Steps {@code pass} (hands the message on), {@code write} (takes 1 ms on {@code clock} and writes a body of its own under
     * the key of its number) and {@code boom} (fails).
     */
    List<StepFactory> wayStepTypes(dev.rail8.testkit.FakeClock clock) {
        return List.of(stepType("pass", Stage.of(e -> e)),
                stepType("write", Stage.of(e -> {
                    clock.advance(Duration.ofMillis(1));
                    return e.next(world.bodies().write(e.nextKey(), Buffer.buffer("at " + (e.step() + 1)), FLOW_MAX).await());
                })),
                stepType("boom", Stage.of(e -> { throw new IllegalStateException("boom"); })));
    }

    static Map<String, Object> wayStep(String id, String type) {
        Map<String, Object> s = new java.util.LinkedHashMap<>();
        s.put("type", type);
        s.put("id", id);
        return s;
    }

    static Map<String, Object> way(String id, String name, String when, Object... steps) {
        Map<String, Object> w = new java.util.LinkedHashMap<>();
        w.put("id", id);
        w.put("name", name);
        if (when != null) w.put("when", when);
        w.put("steps", List.of(steps));
        return w;
    }

    /** A router {@code R} in language {@code h} with {@code ways} and {@code otherwise} (null: none). */
    static Map<String, Object> router(List<?> ways, Map<String, Object> otherwise) {
        Map<String, Object> r = wayStep("r00001", "route");
        r.put("name", "R");
        r.put("language", "h");
        r.put("routes", ways);
        if (otherwise != null) r.put("otherwise", otherwise);
        return r;
    }

    /** An at-least-once flow {@link #FLOW} of {@code steps}, recorded at {@code level}. */
    static FlowDefinition wayFlow(String level, List<?> steps) {
        Map<String, Object> doc = new HashMap<>();
        doc.put("schemaVersion", 1);
        doc.put("kind", "flow");
        doc.put("id", FLOW);
        doc.put("version", "0.1.0");
        doc.put("from", Map.of("endpoint", "in"));
        doc.put("delivery", Map.of("mode", "at-least-once", "timeout", "1h"));
        doc.put("limits", Map.of("maxBodyBytes", FLOW_MAX, "maxInFlight", 2));
        doc.put("recording", Map.of("level", level));
        doc.put("steps", steps);
        return FlowDefinition.from(doc);
    }

    /**
     * pass a00001, router R with way A (cur=CZK: write a00002, write a00003), way B (cur=EUR, empty) and otherwise O (boom
     * b00001), then write a00004: numbered a00001 1, R 2, a00002 3, a00003 4, b00001 5, a00004 6.
     */
    static final List<Map<String, Object>> CURRENCY = List.of(wayStep("a00001", "pass"),
            router(List.of(way("w00001", "A", "cur=CZK", wayStep("a00002", "write"), wayStep("a00003", "write")), way("w00002", "B", "cur=EUR")),
                    way("w00003", "O", null, wayStep("b00001", "boom"))),
            wayStep("a00004", "write"));

    /** The rows of {@code id}, each as {@code <attempt> <step> <path> <outcome>}, in the store's order. */
    List<String> rowsOf(String id) {
        return world.recorded(id).stream().map(s -> s.attempt() + " " + s.step() + " " + s.stepPath() + " " + s.outcome()).toList();
    }

    /** A message {@code id} of {@link #FLOW} with the header {@code cur} set to {@code currency}, its body written in the world's body store. */
    Envelope arriveIn(String id, String currency) {
        Envelope e = arrive(id, bytes(100, 8));
        return Envelope.ingress(id, FLOW, e.headers().with("cur", currency), e.body());
    }

    /**
     * {@code messages} saved without a key and run by {@code flow}'s worker on the node, each until its item is settled, on a
     * fake clock that starts at the arrival's {@link #AT}. A failed run is retried once, 1 s later, then parked: while the worker
     * runs nothing the clock is moved on 1 s, at most every 100 ms, so its retry wake and reconciliation fire; its lease of
     * 10 min does not run out while it does.
     */
    void runThrough(FlowDefinition flow, Envelope... messages) {
        FakeRuntime rt = FakeRuntime.create().withClockAt(AT);
        dev.rail8.api.Runtime runtime = new dev.rail8.api.Runtime(rt.clock(), rt.timer(), rt.ids(), world.bodies(), rt.hasher(), Map.of());
        FlowWorker worker = new FlowBuilder(runtime, wayStepTypes(rt.clock()), List.of(conditions), Map.of())
                .recording(world.messages(), dev.rail8.core.record.Meter.system()).queue(world.queue()).dlq(world.dlq()).workers(world.workers())
                .retries(new dev.rail8.core.flow.RetryPolicy(1, Duration.ofSeconds(1), Duration.ofSeconds(1), 1.0))
                .worker(flow, java.nio.file.Path.of(""), world.node(), new WorkerPolicy(Duration.ofMinutes(10), Duration.ofSeconds(1)));
        try {
            worker.start();
            for (Envelope e : messages) assertTrue(save(e, null, Promise.promise().future()).succeeded(), "saved " + e.id());
            long[] moved = {System.nanoTime()};
            until(() -> {
                if (worker.unsettled() == 0 && System.nanoTime() - moved[0] > TimeUnit.MILLISECONDS.toNanos(100)) {
                    rt.clock().advance(Duration.ofSeconds(1));
                    world.advance(Duration.ofSeconds(1));
                    moved[0] = System.nanoTime();
                }
                return worker.unsettled() == 0 && world.queued().isEmpty();
            }, () -> "every item settled; queued " + world.queued());
        } finally {
            worker.stop();
        }
    }

    /**
     * A router with branches writes one row, under the path of the way it took, at its own number; each step of the way and
     * the step after the router are recorded at their numbers, and a step writes its body under the key of its own number.
     */
    @Test
    void aRouterRecordsOneRowUnderTheWayItTookAndEachBodyUnderItsStepsNumber() {
        runThrough(wayFlow("all", CURRENCY), arriveIn("m-czk", "CZK"), arriveIn("m-eur", "EUR"));

        assertEquals(List.of("1 0  OK", "1 1 a00001 OK", "1 2 w00001 OK", "1 3 a00002 OK", "1 4 a00003 OK", "1 6 a00004 OK"), rowsOf("m-czk"));
        assertEquals(List.of("1 0  OK", "1 1 a00001 OK", "1 2 w00002 OK", "1 6 a00004 OK"), rowsOf("m-eur"), "an empty way goes on after the router");
        for (Snapshot row : world.recorded("m-czk")) {
            if (row.step() >= 3) assertEquals(row.step(), row.bodyKey().orElseThrow().step(), "the body of " + row.stepPath());
        }
    }

    /**
     * A failure in a way is that step's own row; the router's row stays one, ok, in each attempt. The worker parks the message
     * once, from its arrival, with that step's failure.
     */
    @Test
    void aFailureInAWayIsParkedOnceAtItsStepAndTheRoutersRowStaysOneOk() {
        runThrough(wayFlow("all", CURRENCY), arriveIn("m-usd", "USD"));

        assertEquals(List.of("1 0  OK", "1 1 a00001 OK", "1 2 w00003 OK", "1 5 b00001 FAILED", "2 1 a00001 OK", "2 2 w00003 OK", "2 5 b00001 FAILED"),
                rowsOf("m-usd"), "each attempt: one router row, ok, and the failed step's own row");
        dev.rail8.core.dlq.Parked parked = settled(world.dlq().get("m-usd")).result().orElseThrow();
        assertTrue(parked.error().contains("boom"), "parked with the failure of the step that failed: " + parked.error());
        assertEquals(1, settled(world.dlq().list(Optional.empty(), 10)).result().items().size(), "parked once");
    }

    /**
     * At {@code ends} a router's decision is recorded beside the arrival and the last step, so the history says which way the
     * message took; the way's last step stays the message's last row. A router last in the flow whose taken way is empty
     * ends the run at its decision.
     */
    @Test
    void atEndsTheDecisionIsRecordedAndTheWaysLastStepIsTheLastRow() {
        runThrough(wayFlow("ends", CURRENCY), arriveIn("m-ends", "CZK"));
        assertEquals(List.of("1 0  OK", "1 2 w00001 OK", "1 6 a00004 OK"), rowsOf("m-ends"));

        List<Map<String, Object>> last = List.of(wayStep("a00001", "pass"),
                router(List.of(way("w00001", "A", "cur=CZK", wayStep("a00002", "write")), way("w00002", "B", "cur=EUR")), null));
        runThrough(wayFlow("ends", last), arriveIn("m-last-czk", "CZK"), arriveIn("m-last-eur", "EUR"));
        assertEquals(List.of("1 0  OK", "1 2 w00001 OK", "1 3 a00002 OK"), rowsOf("m-last-czk"), "the way's last step ends the run");
        assertEquals(List.of("1 0  OK", "1 2 w00002 OK"), rowsOf("m-last-eur"), "an empty way of a router last in the flow: the decision is the last row");
    }

    /** A decision is recorded at {@code errors} only when it fails, and never at {@code off}; the router's own {@code recording} lowers it. */
    @Test
    void aDecisionIsRecordedAtErrorsOnlyWhenItFailsAndNeverAtOff() {
        List<Map<String, Object>> noOtherwise = List.of(router(List.of(way("w00001", "A", "cur=CZK", wayStep("a00001", "pass"))), null));
        runThrough(wayFlow("errors", noOtherwise), arriveIn("m-errors-ok", "CZK"), arriveIn("m-errors-failed", "USD"));
        assertEquals(List.of("1 0  OK"), rowsOf("m-errors-ok"), "an at-least-once flow records its arrival always, and no decision that went well at errors");
        assertEquals(List.of("1 0  OK", "1 1 r00001 FAILED", "2 1 r00001 FAILED"), rowsOf("m-errors-failed"), "a failed decision under the router's own path");

        runThrough(wayFlow("off", noOtherwise), arriveIn("m-off", "USD"));
        assertEquals(List.of("1 0  OK"), rowsOf("m-off"), "no decision at off, not even a failed one");

        Map<String, Object> lowered = router(List.of(way("w00001", "A", "cur=CZK", wayStep("a00001", "pass"))), null);
        lowered.put("recording", Map.of("level", "errors"));
        runThrough(wayFlow("ends", List.of(lowered)), arriveIn("m-lowered", "CZK"));
        assertEquals(List.of("1 0  OK", "1 2 a00001 OK"), rowsOf("m-lowered"), "the router's own recording lowers its decision");
    }

    /** An attempt that fails at the router and one that takes a way are two attempts of one step, under two paths. */
    @Test
    void anAttemptFailingAtTheRouterAndOneTakingAWayAreTwoAttemptsOfOneStep() {
        runThrough(wayFlow("all", List.of(router(List.of(way("w00001", "A", "again", wayStep("a00001", "pass"))), null))), arriveIn("m-retried", "CZK"));
        assertEquals(List.of("1 0  OK", "1 1 r00001 FAILED", "2 1 w00001 OK", "2 2 a00001 OK"), rowsOf("m-retried"));
    }
}
