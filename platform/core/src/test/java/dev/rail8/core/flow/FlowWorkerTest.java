package dev.rail8.core.flow;

import dev.rail8.api.Ack;
import dev.rail8.api.BlobKey;
import dev.rail8.api.Body;
import dev.rail8.api.BodyTooLargeException;
import dev.rail8.api.EndpointConfig;
import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.NackException;
import dev.rail8.api.Runtime;
import dev.rail8.api.Stage;
import dev.rail8.api.StepFactory;
import dev.rail8.api.Timer;
import dev.rail8.core.dlq.InMemoryDlq;
import dev.rail8.core.dlq.Parked;
import dev.rail8.core.queue.InMemoryWorkQueue;
import dev.rail8.core.queue.WorkQueue;
import dev.rail8.core.record.InMemoryMessageStore;
import dev.rail8.core.record.Meter;
import dev.rail8.core.record.Page;
import dev.rail8.core.record.Snapshot;
import dev.rail8.testkit.FakeRuntime;
import dev.rail8.testkit.FakeTimer;
import dev.rail8.testkit.InMemoryBlobStore;
import dev.rail8.testkit.RecordingComponent;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.buffer.Buffer;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.Tuple;
import net.jqwik.api.constraints.IntRange;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;
import java.util.regex.Pattern;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * P1-08b, D-055: the worker's driver, its lease and its attempts bound. A {@link FlowWorker} over the in-memory store, a
 * {@link RecordingWorkQueue} (the store boundary, recording every claim, renew, hold and complete), a DLQ that can be taken
 * down, a {@link RecordingComponent} partner and a {@link RunGate} step that holds each run until the test lets it go. The
 * fake clock and the fake timer drive leases, renewals and ticks; nothing waits on wall time but the failure bounds of the
 * waits. Every case and every try of a property builds its own {@link World}.
 */
@Timeout(30)
class FlowWorkerTest {

    static final Path NO_FILES = Path.of("");
    static final Buffer ORDER = Buffer.buffer("<order id=\"1\"/>");
    static final Duration LEASE = Duration.ofSeconds(30);
    static final Duration TICK = Duration.ofSeconds(1);
    static final Map<String, Object> TO_PARTNER = DeliveryTest.TO_PARTNER;
    /** A step that throws an {@link Error}: no parking catches it, so the item is left to its lease (D-049 c). */
    static final Map<String, Object> CRASH = Map.of("type", "crash", "id", TestIds.named("crash"));
    /** A step that hands on a new body written into {@link World#stepBodies}, a store the test makes refuse persists (P1-09j). */
    static final Map<String, Object> REWRITE = Map.of("type", "rewrite", "id", TestIds.named("rewrite"));
    /** A step that is not deterministic: each run hands on a body of its own bytes ({@code <run n='k'/>}), written into {@link World#stepBodies} (FIX-35). */
    static final Map<String, Object> STAMP = Map.of("type", "stamp", "id", TestIds.named("stamp"));
    /**
     * A step that is not deterministic and hands on a body stored by the testkit's {@code FakeRuntime.store} — under the key the
     * envelope it is given names for the next step (D-066) — each run with bytes of its own ({@code <store n='k'/>}); the key of
     * every body it wrote in {@link World#storedKeys}, the attempt prop each run saw in {@link World#seenAttempts} (P1-09k1).
     */
    static final Map<String, Object> STORE = Map.of("type", "store", "id", TestIds.named("store"));

    World w;
    Logs logs;

    @BeforeEach
    void setUp() {
        w = new World();
        logs = Logs.attach();
    }

    @AfterEach
    void tearDown() {
        logs.detach();
        w.close();
    }

    // --- fixtures

    /** The WARNINGs of a settle's first failed try: it is sent again under the same attempt. */
    List<String> resendWarnings() {
        return logs.at(Level.WARNING, "sent again under the same attempt");
    }

    /** Moves the clock a second at a time past a settle's window of two leases, firing every try sent again in it. */
    void passWindow() {
        for (long s = 0; s <= LEASE.multipliedBy(2).toSeconds(); s++) w.rt.clock().advance(Duration.ofSeconds(1));
    }

    /** What a crashed step throws: an {@link Error}, past every RuntimeException handler of the pipeline. */
    static final class Crash extends Error {
        Crash(String message) { super(message); }
    }

    /**
     * A worker's policy with the bound of {@code maxAttempts} hand-outs: since CORE-14a (D-135 draft) the bound is the flow's schedule
     * of retries, count = maxAttempts − 1 ({@link FlowBuilder#retries}), its interval {@link #RETRY_INTERVAL}.
     */
    record Policy(WorkerPolicy policy, int maxAttempts) {

        /** {@code b}'s worker {@code id} of {@code def} under this policy, {@code b} given the bound as its retries. */
        FlowWorker worker(FlowBuilder b, FlowDefinition def, String id) {
            return b.retries(new RetryPolicy(maxAttempts - 1, RETRY_INTERVAL, RETRY_INTERVAL, 1.0)).worker(def, NO_FILES, id, policy);
        }
    }

    /** The wait before each retry of a {@link #policy} bound: an hour, past every lease a case runs through. */
    static final Duration RETRY_INTERVAL = Duration.ofHours(1);

    static Policy policy(Duration lease, int maxAttempts) {
        return new Policy(new WorkerPolicy(lease, TICK), maxAttempts);
    }

    /** An at-least-once flow {@code orders} with these steps and this in-flight request limit (the worker's max). */
    static Map<String, Object> flow(int maxInFlight, List<Map<String, Object>> steps) {
        Map<String, Object> doc = DeliveryTest.flow("at-least-once", steps);
        // runs are held across several leases on the fake clock: since P2-15b (D-113) a send past the run's deadline is not
        // started, so the message's time is longer than any case holds a run (the default 30 s is less than one hold here)
        doc.put("delivery", Map.of("mode", "at-least-once", "timeout", "1h"));
        doc.put("limits", Map.of("maxBodyBytes", 65_536, "maxInFlight", maxInFlight));
        return doc;
    }

    static List<Long> seqs(List<WorkQueue.Item> items) {
        return items.stream().map(WorkQueue.Item::seq).toList();
    }

    /** A timer whose tasks stop running once {@link #kill()}ed: the timer of a worker that crashed. */
    static final class KillableTimer implements Timer {
        private final Timer inner;
        private volatile boolean dead;

        KillableTimer(Timer inner) { this.inner = inner; }

        @Override public Cancellable schedule(Duration delay, Runnable task) {
            return inner.schedule(delay, () -> { if (!dead) task.run(); });
        }

        void kill() { dead = true; }
    }

    /** Waits (spinning, never sleeping) until {@code condition} holds; fails after a 5 s bound naming what it waited for. */
    static void until(BooleanSupplier condition, Supplier<String> what) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() - deadline > 0) fail("not within 5 s: " + what.get());
            Thread.onSpinWait();
        }
    }

    /** Everything one case, or one try of a property, runs on. */
    static final class World {
        final FakeRuntime rt = FakeRuntime.create();
        /** The runs' time limits, on a timer of their own over the same clock: {@code rt.timer()} holds the worker's renewals and ticks only. */
        final FakeTimer runLimits = new FakeTimer(rt.clock());
        final Runs runs = new Runs(rt.clock(), runLimits, WorkerPolicy.DEFAULT.lease());
        final RecordingComponent partner = new RecordingComponent("mock");
        final HoldingMessageStore store = new HoldingMessageStore(new InMemoryMessageStore());
        final InMemoryDlq parked = new InMemoryDlq();
        final FailingDlq dlq = new FailingDlq(parked);
        final InMemoryWorkQueue rows = new InMemoryWorkQueue(rt.clock(), parked);
        final RecordingWorkQueue queue = new RecordingWorkQueue(rows, rt.clock());
        final RunGate gate = new RunGate();
        final StepFactory crash = ParkingTest.factory("crash", s -> Stage.of(e -> { throw new Crash("crashed at " + s.name()); }));
        /** Where {@code rewrite} steps write the bodies they hand on: not the runtime's store, the ingress stays there. */
        final HoldingBlobStore stepBodies = new HoldingBlobStore(new InMemoryBlobStore(rt.hasher(), FakeRuntime.DEFAULT_TREE_LIMIT));
        final StepFactory rewrite = ParkingTest.rewrite(stepBodies);
        /** The bytes each {@code stamp} run handed on, in run order. */
        final List<Buffer> stamped = new CopyOnWriteArrayList<>();
        final StepFactory stamp = ParkingTest.factory("stamp", s -> Stage.of(e -> {
            Buffer bytes = Buffer.buffer("<run n='" + (stamped.size() + 1) + "'/>");
            stamped.add(bytes);
            return e.next(stepBodies.write(BlobKey.body(e.id(), e.step() + 1), bytes, ParkingTest.MAX).await());
        }));
        /** {@code stamp} under the envelope's next key (D-066): each run's bytes under a key of its own from the second attempt on. */
        final StepFactory stampNext = ParkingTest.factory("stamp-next", s -> Stage.of(e -> {
            Buffer bytes = Buffer.buffer("<run n='" + (stamped.size() + 1) + "'/>");
            stamped.add(bytes);
            return e.next(stepBodies.write(e.nextKey(), bytes, ParkingTest.MAX).await());
        }));
        /** Crashes (an {@link Error}: no park, the item is left to its lease) on a message's first run; a rerun carries its attempt and passes. */
        final StepFactory crashFirst = ParkingTest.factory("crash-first", s -> Stage.of(e -> {
            if (e.get(Envelope.ATTEMPT).isEmpty()) throw new Crash("crashed at " + s.name() + " on the first run");
            return e;
        }));
        /** The key of each body a {@code store} run wrote into the runtime's store, in run order. */
        final List<BlobKey> storedKeys = new CopyOnWriteArrayList<>();
        /** The run's attempt prop ({@link Envelope#ATTEMPT}) each {@code store} run saw, in run order. */
        final List<Optional<Integer>> seenAttempts = new CopyOnWriteArrayList<>();
        final StepFactory storing = ParkingTest.factory("store", s -> Stage.of(e -> {
            seenAttempts.add(e.get(Envelope.ATTEMPT));
            Body body = rt.store(e, Buffer.buffer("<store n='" + (storedKeys.size() + 1) + "'/>"));
            storedKeys.add(body.key());
            return e.next(body);
        }));
        final Map<String, EndpointConfig> endpoints = Map.of("partner", new EndpointConfig("partner", URI.create("mock://partner"), Map.of()));
        final List<FlowWorker> workers = new CopyOnWriteArrayList<>();

        World() {
            rt.withComponent(partner);
        }

        FlowBuilder builder() {
            return builder(rt.runtime());
        }

        FlowBuilder builder(Runtime runtime) {
            return new FlowBuilder(runtime, List.of(gate, crash, rewrite, stamp, storing, stampNext, crashFirst), List.of(BuiltInStepsTest.HEADERS), endpoints)
                    .recording(store, Meter.system()).queue(queue).dlq(dlq).runs(runs);
        }

        /** The runtime with {@code timer} in place of the fake one: a worker built over it schedules there. */
        Runtime runtimeWith(Timer timer) {
            Runtime r = rt.runtime();
            return new Runtime(r.clock(), timer, r.ids(), r.blobs(), r.hasher(), r.components());
        }

        FlowWorker worker(FlowDefinition def, String id, WorkerPolicy policy) {
            return worker(builder(), def, id, policy);
        }

        FlowWorker worker(FlowDefinition def, String id, Policy policy) {
            return worker(builder(), def, id, policy);
        }

        /** {@code b}'s worker bounded to the policy's maxAttempts hand-outs: count maxAttempts − 1 (CORE-14a). */
        FlowWorker worker(FlowBuilder b, FlowDefinition def, String id, Policy policy) {
            FlowWorker worker = policy.worker(b, def, id);
            workers.add(worker);
            return worker;
        }

        FlowWorker worker(FlowBuilder b, FlowDefinition def, String id, WorkerPolicy policy) {
            FlowWorker worker = b.worker(def, NO_FILES, id, policy);
            workers.add(worker);
            return worker;
        }

        Envelope ingress() {
            return rt.ingress("orders", Headers.empty().with(Envelope.H_CONTENT_TYPE, "application/xml"), ORDER);
        }

        /** A fresh message through the flow's at-least-once delivery: saved and queued, nothing run. */
        Envelope accept(Delivery delivery) {
            Envelope in = ingress();
            assertEquals(new Ack.Accepted(in.id()), delivery.apply(in).await());
            return in;
        }

        List<String> sentIds() {
            return partner.sentTo("partner").stream().map(Envelope::id).toList();
        }

        /** Every claim answered (or held by the test) and every item handed out has entered the gate. */
        void settle() {
            until(() -> queue.claimsInFlight() == queue.heldClaims() && gate.entered() == queue.handedOutTotal(),
                    () -> "claims in flight " + queue.claimsInFlight() + " (held " + queue.heldClaims() + "), runs entered " + gate.entered()
                            + " of " + queue.handedOutTotal() + " items handed out; claims " + queue.claims());
        }

        /** Polls {@code worker} until the queue is empty (the gate open). */
        void drain(FlowWorker worker) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (rows.size() > 0) {
                if (System.nanoTime() - deadline > 0) fail("not drained within 5 s: " + rows.snapshot());
                worker.poll().otherwiseEmpty().await(5, SECONDS);
            }
        }

        /** The single DLQ row. */
        Parked parkedRow() {
            List<Parked> all = parked.list(Optional.empty(), Page.MAX_LIMIT).await().items();
            assertEquals(1, all.size(), "one DLQ row: " + all);
            return all.get(0);
        }

        /** The attempts of every item a claim handed out, in claim order. */
        List<Integer> claimedAttempts() {
            return queue.claims().stream().filter(c -> c.items != null).flatMap(c -> c.items.stream()).map(WorkQueue.Item::attempts).toList();
        }

        /**
         * Advances the clock by the lease and waits for what {@code worker}'s own lease-end wake (D-121 A6) claims there: the
         * item it left to its lease is claimed again by the worker itself, not by a poll of the test. Returns once that claim
         * answered and every run it started is settled — completed, held, parked or left to its lease again.
         */
        void wokenAtTheLeaseEnd(FlowWorker worker, String workerId) {
            int before = queue.claimsBy(workerId).size();
            rt.clock().advance(LEASE);
            until(() -> queue.claimsBy(workerId).size() > before && queue.claimsInFlight() == 0 && worker.unsettled() == 0,
                    () -> "the lease-end wake of " + workerId + " claimed and its runs settled: claims " + queue.claims() + ", running " + worker.unsettled());
        }

        /**
         * The one way a claim returns an item its worker still runs: {@code worker} reserves a slot, then its claim asks what to
         * skip — nothing runs yet — and is held; then the flow's one claimable row, leased to {@code workerId} as the intake writes
         * it, runs in the slot. The held claim reads the rows only at {@link RecordingWorkQueue#releaseHeld()}, with that answer,
         * and returns the item once its lease ran out. {@code worker} must know of no backlog: its last claim found nothing to
         * take. Returns the held claim's round.
         */
        Future<Integer> claimBehindAHandOff(FlowWorker worker, String workerId) {
            FlowWorker.Slot slot = worker.reserve().orElseThrow(() -> new AssertionError("fixture: no slot: a backlog known or no room"));
            queue.holdNextAskingNow();
            Future<Integer> claim = worker.poll();
            until(() -> queue.heldClaims() == 1, () -> "fixture: the claim held: " + queue.claims());
            slot.run(rows.claim(workerId, "orders", 1, slot.lease()).await().get(0));
            return claim;
        }

        void close() {
            workers.forEach(FlowWorker::stop);
            queue.claimsOk();
            queue.renewsOk();
            queue.releaseHeld();
            gate.open();
        }
    }

    /** JUL records of everything under {@code dev.rail8.core} (System.Logger resolves to JUL in core's tests). */
    static final class Logs extends Handler {
        private static final Logger CORE = Logger.getLogger("dev.rail8.core");   // a strong reference: JUL holds loggers weakly
        private final List<LogRecord> records = new CopyOnWriteArrayList<>();

        static Logs attach() {
            Logs logs = new Logs();
            logs.setLevel(Level.ALL);
            CORE.addHandler(logs);
            return logs;
        }

        void detach() { CORE.removeHandler(this); }

        @Override public void publish(LogRecord r) { records.add(r); }
        @Override public void flush() { }
        @Override public void close() { }

        /** The text (message and every throwable in its chain) of the records at {@code level} that contain {@code part}. */
        List<String> at(Level level, String part) {
            return records.stream().filter(r -> r.getLevel().equals(level)).map(Logs::text).filter(t -> t.contains(part)).toList();
        }

        List<String> all() { return records.stream().map(r -> r.getLevel() + " " + text(r)).toList(); }

        static String text(LogRecord r) {
            StringBuilder s = new StringBuilder(String.valueOf(new SimpleFormatter().formatMessage(r)));
            chain(s, r.getThrown(), Collections.newSetFromMap(new IdentityHashMap<>()));
            return s.toString();
        }

        private static void chain(StringBuilder s, Throwable t, Set<Throwable> seen) {
            if (t == null || !seen.add(t)) return;
            s.append(" | ").append(t);
            chain(s, t.getCause(), seen);
            for (Throwable suppressed : t.getSuppressed()) chain(s, suppressed, seen);
        }
    }

    // --- the lease, renewed while the item runs

    @Test
    void aSlowMessageKeepsItsLeaseWhileItRuns() throws Exception {
        FlowDefinition def = FlowDefinition.from(flow(4, List.of(RunGate.STEP, TO_PARTNER)));
        FlowBuilder b = w.builder();
        Envelope in = w.accept(b.delivery(def, NO_FILES));
        FlowWorker w1 = w.worker(b, def, "w1", policy(LEASE, 5));
        FlowWorker w2 = w.worker(b, def, "w2", policy(LEASE, 5));

        Future<Integer> round = w1.poll();
        until(() -> w.gate.entered() == 1 && w.rt.timer().pending() == 1, () -> "the run at the gate with its renewal scheduled; pending " + w.rt.timer().pending());
        long seq = w.queue.claimsBy("w1").get(0).items.get(0).seq();
        for (int step = 1; step <= 15; step++) {   // five leases, in renewal steps of a third
            w.rt.clock().advance(LEASE.dividedBy(3));
            int renewals = step;
            until(() -> w.queue.renews().size() == renewals && w.rt.timer().pending() == 1, () -> "renewal " + renewals + ": " + w.queue.renews());
            assertEquals(0, w2.poll().await(5, SECONDS), "a second worker polling " + LEASE.dividedBy(3).multipliedBy(step) + " after the claim claims nothing");
            assertEquals(Optional.of("w1"), w.rows.leaseHolder(seq), "still w1's after " + step + " renewals");
        }
        assertTrue(w.queue.renews().stream().allMatch(r -> Boolean.TRUE.equals(r.answer())), "every renewal extended the lease: " + w.queue.renews());
        assertEquals(List.of(), w.partner.sent(), "the run is still held");

        w.gate.runs().get(0).release();
        assertEquals(1, round.await(5, SECONDS));
        assertEquals(List.of(in.id()), w.sentIds(), "sent once, after five leases");
        assertEquals(0, w.rows.size(), "and the item completed");
        assertEquals(1, w.gate.entered(), "one run in all");
        assertTrue(w.queue.claimsBy("w2").stream().allMatch(c -> c.items != null && c.items.isEmpty()), "w2 never got the item: " + w.queue.claimsBy("w2"));
    }

    @Test
    void aLeaseNobodyRenewsExpiresAfterOneLease() throws Exception {
        FlowDefinition def = FlowDefinition.from(flow(4, List.of(RunGate.STEP, TO_PARTNER)));
        FlowBuilder b = w.builder();
        w.accept(b.delivery(def, NO_FILES));
        KillableTimer crashing = new KillableTimer(w.rt.timer());
        FlowWorker w1 = w.worker(w.builder(w.runtimeWith(crashing)), def, "w1", policy(LEASE, 5));
        FlowWorker w2 = w.worker(b, def, "w2", policy(LEASE, 5));

        w1.poll();
        until(() -> w.gate.entered() == 1 && w.rt.timer().pending() == 1, () -> "w1's run at the gate with its renewal scheduled");
        long seq = w.queue.claimsBy("w1").get(0).items.get(0).seq();
        for (int r = 1; r <= 2; r++) {   // renewed at +10 s and +20 s: leased until +50 s
            w.rt.clock().advance(LEASE.dividedBy(3));
            int renewals = r;
            until(() -> w.queue.renews().size() == renewals && w.rt.timer().pending() == 1, () -> "renewal " + renewals);
        }
        crashing.kill();   // w1 is gone: its run never ends, its timer never fires again

        w.rt.clock().advance(LEASE.minusMillis(1));
        assertEquals(2, w.queue.renews().size(), "nobody renews for a crashed worker");
        assertEquals(0, w2.poll().await(5, SECONDS), "1 ms short of one lease after the last renewal the item is still leased");
        assertEquals(Optional.of("w1"), w.rows.leaseHolder(seq));

        w.rt.clock().advance(Duration.ofMillis(1));
        w2.poll();
        until(() -> w.queue.claimsBy("w2").size() == 2 && w.queue.claimsInFlight() == 0, () -> "w2's second claim: " + w.queue.claimsBy("w2"));
        List<WorkQueue.Item> got = w.queue.claimsBy("w2").get(1).items;
        assertEquals(List.of(seq), seqs(got), "one lease after the last renewal another worker takes the item over");
        assertEquals(2, got.get(0).attempts(), "the crashed worker's claim counted as an attempt");
        assertEquals(Optional.of("w2"), w.rows.leaseHolder(seq));
    }

    @Test
    void renewalRunsAtAThirdOfTheLease() throws Exception {
        Duration lease = Duration.ofMillis(1_500);   // a third is 500 ms: not a whole number of seconds
        FlowDefinition def = FlowDefinition.from(flow(4, List.of(RunGate.STEP, TO_PARTNER)));
        FlowBuilder b = w.builder();
        w.accept(b.delivery(def, NO_FILES));
        FlowWorker w1 = w.worker(b, def, "w1", policy(lease, 5));

        Future<Integer> round = w1.poll();
        until(() -> w.gate.entered() == 1 && w.rt.timer().pending() == 1, () -> "the run at the gate with its renewal scheduled");
        RecordingWorkQueue.ClaimCall claim = w.queue.claimsBy("w1").get(0);
        assertEquals(lease, claim.lease, "the claim leases for the policy's lease");
        WorkQueue.Item item = claim.items.get(0);
        assertEquals(Duration.ofMillis(500), w.rt.timer().nextDelay(), "the first renewal is due a third of the lease after the claim");

        w.rt.clock().advance(Duration.ofMillis(499));
        assertEquals(List.of(), w.queue.renews(), "not before a third of the lease");
        w.rt.clock().advance(Duration.ofMillis(1));
        until(() -> w.queue.renews().size() == 1 && w.rt.timer().pending() == 1, () -> "the first renewal, rescheduled");
        assertEquals(new RecordingWorkQueue.RenewCall(item.seq(), 1, lease, FakeRuntime.T0.plusMillis(500), true), w.queue.renews().get(0),
                "renewed with the claim's seq and attempts, for a whole lease");
        assertEquals(Duration.ofMillis(500), w.rt.timer().nextDelay(), "and again a third of the lease later");
        w.rt.clock().advance(Duration.ofMillis(500));
        until(() -> w.queue.renews().size() == 2 && w.rt.timer().pending() == 1, () -> "the second renewal");
        assertEquals(FakeRuntime.T0.plusMillis(1_000), w.queue.renews().get(1).at());

        w.gate.runs().get(0).release();
        assertEquals(1, round.await(5, SECONDS));
        w.gate.joinPassed();
        assertEquals(0, w.rt.timer().pending(), "the renewal is cancelled when the run ends");
        w.rt.clock().advance(lease.multipliedBy(3));
        assertEquals(2, w.queue.renews().size(), "no renewal after the run ended");
    }

    @Test
    void aRenewalThatFailsIsRetriedAtTheNextInterval() throws Exception {
        FlowDefinition def = FlowDefinition.from(flow(4, List.of(RunGate.STEP, TO_PARTNER)));
        FlowBuilder b = w.builder();
        Envelope in = w.accept(b.delivery(def, NO_FILES));
        FlowWorker w1 = w.worker(b, def, "w1", policy(LEASE, 5));
        w1.poll();
        until(() -> w.gate.entered() == 1 && w.rt.timer().pending() == 1, () -> "the run at the gate with its renewal scheduled");

        w.queue.failRenews(new IllegalStateException("pg away"));
        w.rt.clock().advance(LEASE.dividedBy(3));
        until(() -> w.queue.renews().size() == 1 && w.rt.timer().pending() == 1, () -> "the failed renewal, rescheduled");
        assertNull(w.queue.renews().get(0).answer(), "the renewal failed");
        assertEquals(LEASE.dividedBy(3), w.rt.timer().nextDelay(), "a failed renewal is tried again a third of the lease later");
        assertFalse(logs.at(Level.WARNING, in.id()).isEmpty(), "a failed renewal is a WARNING naming the message: " + logs.all());

        w.queue.renewsOk();
        w.rt.clock().advance(LEASE.dividedBy(3));
        until(() -> w.queue.renews().size() == 2 && w.rt.timer().pending() == 1, () -> "the renewal after the failed one");
        assertEquals(Boolean.TRUE, w.queue.renews().get(1).answer(), "renewing goes on after a failure and extends the lease");
    }

    // --- the driver

    @Test
    void theSameWorkerNeverRunsAnItemTwiceAtOnce() throws Exception {
        FlowDefinition def = FlowDefinition.from(flow(4, List.of(RunGate.STEP, TO_PARTNER)));
        FlowBuilder b = w.builder();
        Envelope in = w.accept(b.delivery(def, NO_FILES));
        FlowWorker w1 = w.worker(b, def, "w1", policy(LEASE, 5));

        Future<Integer> first = w1.poll();
        until(() -> w.gate.entered() == 1 && w.rt.timer().pending() == 1, () -> "the run at the gate with its renewal scheduled");
        long seq = w.queue.claimsBy("w1").get(0).items.get(0).seq();
        w.queue.answerRenews(false);   // somebody else's lease now, as far as the queue is concerned
        w.rt.clock().advance(LEASE.dividedBy(3));
        until(() -> w.queue.renews().size() == 1, () -> "the renewal");
        assertEquals(0, w.rt.timer().pending(), "a lost lease is not renewed again");
        assertFalse(logs.at(Level.WARNING, in.id()).isEmpty(), "the lost lease is a WARNING naming the message: " + logs.all());
        w.queue.renewsOk();

        w.rt.clock().advance(LEASE);   // the claim's lease ran out long ago
        Future<Integer> again = w1.poll();
        until(() -> w.queue.claimsBy("w1").size() == 2 && w.queue.claimsInFlight() == 0, () -> "the re-claim: " + w.queue.claims());
        assertEquals(List.of(), w.queue.claimsBy("w1").get(1).items, "the worker's own claim skips the item it still runs, its lease run out or not");

        w.gate.runs().get(0).release();
        assertEquals(1, first.await(5, SECONDS));
        w.gate.open();   // a second run, had one started, passes now and its round waits for it
        again.otherwiseEmpty().await(5, SECONDS);
        w.gate.joinPassed();
        assertEquals(List.of(), w.gate.overlaps(), "never two runs of the message at once");
        assertEquals(1, w.gate.entered(), "the re-claim started no run");
        assertEquals(List.of(in.id()), w.sentIds(), "sent once");
        assertEquals(List.of(new RecordingWorkQueue.CompleteCall(seq, 1, true)), w.queue.completeCalls(), "completed under the token it ran with");
        assertEquals(0, w.rows.size());
        assertEquals(0, w1.reclaims(), "no claim returned the running item");
    }

    @Test
    void aPollRequestedWhileAClaimIsInFlightRunsOnceAfterIt() throws Exception {
        FlowDefinition def = FlowDefinition.from(flow(4, List.of(RunGate.STEP, TO_PARTNER)));
        FlowWorker w1 = w.worker(def, "w1", policy(LEASE, 5));
        w.queue.holdNext();

        Future<Integer> first = w1.poll();
        until(() -> w.queue.heldClaims() == 1, () -> "the first claim, held open");
        Future<Integer> second = w1.poll();
        Future<Integer> third = w1.poll();
        assertEquals(1, w.queue.claims().size(), "no claim while one is in flight");
        assertFalse(second.isComplete(), "a poll requested meanwhile waits for the round after the claim");
        assertFalse(third.isComplete());

        w.queue.releaseHeld();
        assertEquals(0, first.await(5, SECONDS));
        assertEquals(0, second.await(5, SECONDS));
        assertEquals(0, third.await(5, SECONDS));
        assertEquals(2, w.queue.claims().size(), "the two polls requested during the claim share one follow-up round: " + w.queue.claims());
        assertEquals(1, w.queue.peakClaimsInFlight(), "never two claims in flight");
    }

    @Test
    void aFailedClaimStillRunsTheSharedFollowUpRound() throws Exception {
        FlowDefinition def = FlowDefinition.from(flow(4, List.of(RunGate.STEP, TO_PARTNER)));
        FlowBuilder b = w.builder();
        Envelope in = w.accept(b.delivery(def, NO_FILES));
        FlowWorker w1 = w.worker(b, def, "w1", policy(LEASE, 5));
        w.gate.open();
        w.queue.holdNext();

        Future<Integer> first = w1.poll();
        until(() -> w.queue.heldClaims() == 1, () -> "the first claim, held open");
        Future<Integer> second = w1.poll();
        Future<Integer> third = w1.poll();
        assertEquals(1, w.queue.claims().size(), "no claim while one is in flight");
        IllegalStateException cause = new IllegalStateException("pg away");
        w.queue.failNextClaim(cause);
        w.queue.releaseHeld();

        until(first::isComplete, () -> "the round of the failed claim ends");
        assertTrue(first.failed(), "the round of the failed claim fails");
        assertSame(cause, first.cause());
        assertEquals(1, second.await(5, SECONDS), "the follow-up round runs although the claim before it failed, and claims the backlog");
        assertEquals(1, third.await(5, SECONDS), "the same round, shared");
        w.gate.joinPassed();
        until(() -> w.queue.claimsInFlight() == 0, () -> "claims answered");
        assertEquals(List.of(in.id()), w.sentIds());
        List<RecordingWorkQueue.ClaimCall> claims = w.queue.claims();
        assertEquals(2, claims.size(), "the failed claim and exactly one follow-up round; it asked 4 and got 1, so the finished item's chain end "
                + "claims nothing (D-121 A6): " + claims);
        assertSame(cause, claims.get(0).failure);
        assertEquals(List.of(in.id()), claims.get(1).items.stream().map(WorkQueue.Item::messageId).toList(), "the follow-up round claimed the item");
        assertEquals(1, w.queue.peakClaimsInFlight(), "never two claims in flight");
        assertEquals(0, w.rows.size());
    }

    @Test
    void aClaimThatThrowsDoesNotWedgeTheWorker() throws Exception {
        FlowDefinition def = FlowDefinition.from(flow(4, List.of(RunGate.STEP, TO_PARTNER)));
        FlowBuilder b = w.builder();
        Envelope in = w.accept(b.delivery(def, NO_FILES));
        FlowWorker w1 = w.worker(b, def, "w1", policy(LEASE, 5));
        w.gate.open();
        IllegalStateException thrown = new IllegalStateException("claim threw");
        w.queue.throwOnNextClaim(thrown);

        Future<Integer> failed = assertDoesNotThrow(() -> w1.poll(), "a claim that throws fails the poll's future, never its caller");
        until(failed::isComplete, () -> "the round of the throwing claim ends");
        assertTrue(failed.failed(), "the round of the throwing claim fails");
        assertSame(thrown, failed.cause());

        assertEquals(1, w1.poll().await(5, SECONDS), "the next poll claims: the worker is not left claiming forever");
        w.gate.joinPassed();
        until(() -> w.queue.claimsInFlight() == 0, () -> "claims answered");
        assertEquals(List.of(in.id()), w.sentIds());
        assertEquals(List.of(in.id()), w.queue.claims().get(1).items.stream().map(WorkQueue.Item::messageId).toList(), "the second claim took the item");
        assertEquals(0, w.rows.size());
    }

    /**
     * P2-16b B5 (rewritten from the 1.5 s tick: the first tick is now offset by the flow's hash): the reconciliation comes every
     * interval, the first an interval plus {@code floorMod("orders".hashCode(), 30 000) = 9 669} ms after the start (worked
     * example; a 30 s interval, so the offset is the spec's {@code floorMod(hash(flow), 30 s)}).
     */
    @Test
    void theTimerPollsOnItsInterval() {
        Duration every = Duration.ofSeconds(30);
        FlowDefinition def = FlowDefinition.from(flow(4, List.of(RunGate.STEP, TO_PARTNER)));
        FlowWorker w1 = w.worker(def, "w1", new WorkerPolicy(LEASE, every));
        w1.start();
        until(() -> w.queue.claimsInFlight() == 0, () -> "start settled");
        int c0 = w.queue.claims().size();
        assertEquals(every.plusMillis(9_669), w.rt.timer().nextDelay(), "the first tick is due one interval plus the flow's offset after start");

        w.rt.clock().advance(every.plusMillis(9_669));
        until(() -> w.queue.claims().size() == c0 + 1 && w.queue.claimsInFlight() == 0, () -> "the first tick's claim: " + w.queue.claims());
        assertEquals(every, w.rt.timer().nextDelay(), "the next tick an interval later");
        w.rt.clock().advance(every);
        until(() -> w.queue.claims().size() == c0 + 2 && w.queue.claimsInFlight() == 0, () -> "the second tick's claim");

        w.queue.failClaims(new IllegalStateException("claims down"));
        assertDoesNotThrow(() -> w.rt.clock().advance(every), "a tick's failure is never thrown into the timer");
        until(() -> w.queue.claims().size() == c0 + 3 && w.queue.claimsInFlight() == 0, () -> "the failing tick's claim");
        until(() -> !logs.at(Level.WARNING, "claims down").isEmpty() || !logs.at(Level.SEVERE, "claims down").isEmpty(),
                () -> "the tick's failure logged: " + logs.all());
        w.queue.claimsOk();
        w.rt.clock().advance(every);
        until(() -> w.queue.claims().size() == c0 + 4 && w.queue.claimsInFlight() == 0, () -> "a tick after the failure: the ticks go on");
        assertNotNull(w.queue.claims().get(c0 + 3).items);
    }

    @Test
    void aStoppedWorkerPollsNoMore() {
        FlowDefinition def = FlowDefinition.from(flow(4, List.of(RunGate.STEP, TO_PARTNER)));
        FlowBuilder b = w.builder();
        Delivery delivery = b.delivery(def, NO_FILES);
        Envelope first = w.accept(delivery);
        FlowWorker w1 = w.worker(b, def, "w1", policy(LEASE, 5));
        w1.start();
        w.rt.clock().advance(TICK);
        until(() -> w.gate.entered() == 1 && w.queue.claimsInFlight() == 0, () -> "the ticked claim's run at the gate");

        w1.stop();
        int claims = w.queue.claims().size();
        Envelope second = w.accept(delivery);
        assertEquals(1, w.rt.timer().pending(), "the tick is cancelled; the running item's renewal is not");
        for (int i = 0; i < 3; i++) w.rt.clock().advance(TICK);
        assertEquals(claims, w.queue.claims().size(), "no tick after stop");

        w.rt.clock().advance(w.rt.timer().nextDelay());
        until(() -> w.queue.renews().size() == 1, () -> "the running item's renewal after stop");
        assertEquals(Boolean.TRUE, w.queue.renews().get(0).answer());

        RunGate.Run run = w.gate.runs().get(0);
        run.release();
        run.joined();
        assertEquals(List.of(first.id()), w.sentIds(), "the running item finished");
        assertEquals(claims, w.queue.claims().size(), "and started no new round on a stopped worker");
        assertEquals(List.of(second.id()), w.rows.snapshot().stream().map(WorkQueue.Item::messageId).toList(), "the second message waits for a started worker");
        assertEquals(0, w.rt.timer().pending(), "nothing scheduled any more");
    }

    /**
     * D-121 A6 (P2-16a): the accept poll is gone — an accepted delivery through an intake without a hand-off (the builder's default)
     * issues no claim; its item waits for a claim of the started worker, here its tick (until P2-16a: {@code pollingAfterAccept}).
     */
    @Test
    void anAcceptedDeliveryClaimsNothing() throws Exception {
        FlowDefinition def = FlowDefinition.from(flow(4, List.of(RunGate.STEP, TO_PARTNER)));
        FlowBuilder b = w.builder();
        Delivery delivery = b.delivery(def, NO_FILES);
        FlowWorker w1 = w.worker(b, def, "w1", policy(LEASE, 5));
        w1.start();
        until(() -> w.queue.claims().size() == 1 && w.queue.claimsInFlight() == 0, () -> "the start claim");
        w.gate.open();

        Envelope in = w.accept(delivery);
        assertEquals(1, w.queue.claims().size(), "the accept claims nothing: " + w.queue.claims());
        assertEquals(List.of(), w.sentIds(), "and runs nothing");
        // P2-16b B5: the worker's reconciliation, an interval plus the flow's offset after its start, claims it
        for (int s = 0; s < 31 && w.queue.claims().size() == 1; s++) w.rt.clock().advance(TICK);
        w.partner.awaitSent(1);
        assertEquals(List.of(in.id()), w.sentIds(), "the tick's claim runs it");
        until(() -> w.rows.size() == 0, () -> "the item completed");
        w.gate.joinPassed();
        until(() -> w.queue.claimsInFlight() == 0, () -> "claims answered");
        assertEquals(List.of(in.id()), w.queue.claims().get(1).items.stream().map(WorkQueue.Item::messageId).toList(), "claimed by the tick");
    }

    @Test
    void aFinishedItemPollsForTheBacklog() throws Exception {
        FlowDefinition def = FlowDefinition.from(flow(1, List.of(RunGate.STEP, TO_PARTNER)));
        FlowBuilder b = w.builder();
        Delivery delivery = b.delivery(def, NO_FILES);
        List<String> ids = List.of(w.accept(delivery).id(), w.accept(delivery).id(), w.accept(delivery).id());
        FlowWorker w1 = w.worker(b, def, "w1", policy(LEASE, 5));
        w.gate.open();

        assertEquals(1, w1.poll().await(5, SECONDS), "one poll claims one item: max 1");
        w.partner.awaitSent(3);
        until(() -> w.rows.size() == 0 && w.gate.exited() == 3, () -> "the backlog drained: " + w.rows.snapshot());
        w.gate.joinPassed();
        until(() -> w.queue.claimsInFlight() == 0, () -> "claims answered");
        assertEquals(ids, w.sentIds(), "all three ran, in order, without a tick");
        assertEquals(4, w.queue.claims().size(), "one poll, then one per finished item; the last finds nothing: " + w.queue.claims());
        assertTrue(w.queue.claims().stream().allMatch(c -> c.max == 1), "each asks for max − running = 1: " + w.queue.claims());
        assertEquals(0, w.rt.timer().pending(), "the worker was never started: no tick");
    }

    @Test
    void aFailedCompleteFailsTheRoundAndFreesItsSlot() throws Exception {
        FlowDefinition def = FlowDefinition.from(flow(1, List.of(RunGate.STEP, TO_PARTNER)));
        FlowBuilder b = w.builder();
        Delivery delivery = b.delivery(def, NO_FILES);
        Envelope first = w.accept(delivery);
        FlowWorker w1 = w.worker(b, def, "w1", policy(LEASE, 5));
        w.gate.open();
        IllegalStateException cause = new IllegalStateException("pg away");
        w.queue.failCompletes(9, cause);   // every try of its window fails

        Future<Integer> round = w1.poll();
        until(() -> !resendWarnings().isEmpty(), () -> "the first try failed: " + logs.all());
        assertFalse(round.isComplete(), "the round waits while the complete is sent again");
        passWindow();
        until(round::isComplete, () -> "the round ends");
        assertTrue(round.failed(), "a completion that fails through its window fails the round");
        assertSame(cause, round.cause());
        long firstSeq = w.queue.claims().get(0).items.get(0).seq();

        // its lease ran out with the window: the worker's lease-end wake claims it again, into the slot the failed completion freed
        until(() -> w.rows.size() == 0 && w.queue.claimsInFlight() == 0 && w1.unsettled() == 0, () -> "the item claimed again and completed: " + w.queue.claims());
        w.gate.joinPassed();
        assertEquals(List.of(first.id(), first.id()), w.sentIds(), "the item ran, and ran again once its lease ran out");
        assertEquals(java.util.Collections.nCopies(10, firstSeq), w.queue.completes(), "nine tries in the window, then the second run's completion");
        RecordingWorkQueue.ClaimCall took = w.queue.claims().stream()
                .filter(c -> c.items != null && c.items.stream().anyMatch(i -> i.attempts() == 2)).findFirst().orElseThrow();
        assertEquals(1, took.max, "it asked for the full room, max 1 − nothing running: " + w.queue.claims());
    }

    // --- Q-1 (D-074): the worker settles under the attempts it holds

    /**
     * w1 runs the item at attempt 3; its lease is found lost (the renewal answered false), runs out, and w2 claims the item again
     * (attempt 4). When w1's run ends its complete, fenced by attempt 3, answers false: the row stays w2's as w2 was handed it; one
     * WARNING names the message, the flow, the work item, the attempt and the worker; {@code staleSettles} counts it; the round
     * succeeds and the complete is never tried again.
     */
    @Test
    void aStaleCompleteIsAWarningAndLeavesTheRowToItsNewHolder() throws Exception {
        FlowDefinition def = FlowDefinition.from(flow(4, List.of(RunGate.STEP, TO_PARTNER)));
        FlowBuilder b = w.builder();
        for (int i = 1; i <= 6; i++) w.rows.enqueue("pad-" + i, "elsewhere", 1, null).await();   // the item's seq is 7: only the work item says 7
        Envelope in = w.accept(b.delivery(def, NO_FILES));
        for (int k = 1; k <= 2; k++) {   // two workers claimed it and died: w1's claim is the third attempt
            assertEquals(k, w.rows.claim("crashed-" + k, "orders", 1, LEASE).await().get(0).attempts(), "fixture");
            w.rt.clock().advance(LEASE);
        }
        FlowWorker w1 = w.worker(b, def, "w1", policy(LEASE, 5));

        Future<Integer> round = w1.poll();
        until(() -> w.gate.entered() == 1 && w.rt.timer().pending() == 1, () -> "the run at the gate with its renewal scheduled");
        WorkQueue.Item mine = w.queue.claimsBy("w1").get(0).items.get(0);
        assertEquals(7, mine.seq(), "fixture");
        assertEquals(3, mine.attempts(), "fixture");
        w.queue.answerRenews(false);
        w.rt.clock().advance(LEASE.dividedBy(3));
        until(() -> w.queue.renews().size() == 1, () -> "the renewal, answered false");
        w.queue.renewsOk();
        w.rt.clock().advance(LEASE);   // w1's lease ran out
        WorkQueue.Item theirs = w.rows.claim("w2", "orders", 1, LEASE).await().get(0);
        assertEquals(new WorkQueue.Item(mine.seq(), in.id(), "orders", 1, null, 4), theirs, "fixture: w2 claims the item w1 still runs");

        w.gate.runs().get(0).release();
        assertEquals(1, round.await(5, SECONDS), "the round succeeds: a stale complete is no failure");
        w.gate.joinPassed();
        until(() -> w.queue.claimsInFlight() == 0, () -> "the finished item's poll answered");
        assertEquals(List.of(in.id()), w.sentIds(), "the run itself went through");
        assertEquals(List.of(new RecordingWorkQueue.CompleteCall(mine.seq(), 3, false)), w.queue.completeCalls(),
                "one complete, fenced by w1's attempt 3, answered false, never tried again");
        assertEquals(List.of(theirs), w.rows.snapshot().stream().filter(i -> i.flow().equals("orders")).toList(), "the row stays as w2 was handed it");
        assertEquals(Optional.of("w2"), w.rows.leaseHolder(mine.seq()), "leased to its new holder");

        List<String> stale = logs.at(Level.WARNING, "left to its holder");
        assertEquals(1, stale.size(), "one WARNING: " + logs.all());
        String line = stale.get(0);
        assertTrue(line.contains(in.id()), "names the message: " + line);
        assertTrue(line.contains("orders"), "names the flow: " + line);
        assertTrue(Pattern.compile("work item\\W*7\\b").matcher(line).find(), "names the work item: " + line);
        assertTrue(Pattern.compile("attempt\\W*3\\b").matcher(line).find(), "names the attempt: " + line);
        assertTrue(line.contains("w1"), "names the worker: " + line);
        assertTrue(line.contains("claimed again, held or completed meanwhile"), "says what became of it: " + line);
        assertEquals(1, w1.staleSettles(), "counted");
        assertEquals(List.of(), logs.at(Level.SEVERE, in.id()), "no ERROR: " + logs.all());

        assertEquals(0, w1.poll().await(5, SECONDS), "w2's lease runs: nothing to claim");
        assertEquals(1, w.queue.completeCalls().size(), "still one complete: " + w.queue.completeCalls());
        assertEquals(1, w1.staleSettles());
    }

    /**
     * Past the bound and unparkable, w1 holds the item fenced by its attempt 2 — but its lease ran out and w2 claimed the item
     * again (attempt 3) just before the hold arrived: the hold answers false, nothing is held, the row stays w2's; the ERROR says
     * the item was not held, and {@code staleSettles} counts the hold.
     */
    @Test
    void aStaleHoldIsCounted() throws Exception {
        FlowDefinition def = FlowDefinition.from(flow(4, List.of(RunGate.STEP, TO_PARTNER)));
        FlowBuilder b = w.builder();
        Envelope in = w.accept(b.delivery(def, NO_FILES));
        assertEquals(1, w.rows.claim("crashed", "orders", 1, LEASE).await().get(0).attempts(), "a worker claimed it and died at once");
        w.rt.clock().advance(LEASE);
        w.dlq.failParks(new IllegalStateException("dlq down"));
        long seq = w.rows.snapshot().get(0).seq();
        List<WorkQueue.Item> theirs = new CopyOnWriteArrayList<>();
        w.queue.onHold(s -> {   // between the failed park and the hold: w1's lease runs out and w2 claims the item again
            w.rt.clock().advance(LEASE);
            theirs.addAll(w.rows.claim("w2", "orders", 1, LEASE).await());
        });
        FlowWorker w1 = w.worker(b, def, "w1", policy(LEASE, 1));

        assertEquals(1, w1.poll().await(5, SECONDS), "the round succeeds: the hold answered");
        assertEquals(List.of(new WorkQueue.Item(seq, in.id(), "orders", 1, null, 3)), theirs, "fixture: w2 claimed it before the hold arrived");
        assertEquals(List.of(new RecordingWorkQueue.HoldCall(seq, 2, false)), w.queue.holds(), "the hold, fenced by w1's attempt 2, answered false");
        assertEquals(List.of(), w.rows.held(Optional.empty(), Page.MAX_LIMIT).await().items(), "nothing held");
        assertEquals(Optional.of("w2"), w.rows.leaseHolder(seq), "the row stays w2's");
        List<String> errors = logs.at(Level.SEVERE, in.id());
        assertEquals(1, errors.size(), "one ERROR naming the message: " + logs.all());
        assertTrue(errors.get(0).contains("not held:"), "says the item was not held: " + errors.get(0));
        assertFalse(errors.get(0).contains("held for a human"), "never that it was held: " + errors.get(0));
        assertTrue(errors.get(0).contains("dlq down"), "names the park failure: " + errors.get(0));
        assertEquals(1, w1.staleSettles(), "a stale hold counts");
    }

    /**
     * A claim of w1 returns the item w1 still runs: it asked what to skip before the item entered its slot and read the rows once
     * the item's lease, found lost, ran out — the only way into the adoption, since a claim skips what its node holds. No second
     * run: the claim is counted, logged at WARNING and adopted — the renewal, stopped when the lease was found lost, resumes a
     * third of the lease later fenced by attempt 2 and extends the lease; the run's end completes the item under attempt 2, and
     * nothing is stale.
     */
    @Test
    void aReclaimedRunRenewsAndCompletesUnderItsNewAttempts() throws Exception {
        FlowDefinition def = FlowDefinition.from(flow(4, List.of(RunGate.STEP, TO_PARTNER)));
        FlowBuilder b = w.builder();
        FlowWorker w1 = w.worker(b, def, "w1", policy(LEASE, 5));
        assertEquals(0, w1.poll().await(5, SECONDS), "fixture: nothing to claim, no backlog known");
        Envelope in = w.accept(b.delivery(def, NO_FILES));

        Future<Integer> again = w.claimBehindAHandOff(w1, "w1");
        until(() -> w.gate.entered() == 1 && w.rt.timer().pending() == 1, () -> "the run at the gate with its renewal scheduled");
        long seq = w.rows.snapshot().get(0).seq();
        w.queue.answerRenews(false);
        w.rt.clock().advance(LEASE.dividedBy(3));
        until(() -> w.queue.renews().size() == 1, () -> "the renewal, answered false");
        assertEquals(0, w.rt.timer().pending(), "fixture: the lease found lost, nothing scheduled");
        w.queue.renewsOk();
        w.rt.clock().advance(LEASE);   // the hand-out's lease ran out

        w.queue.releaseHeld();
        until(() -> w.queue.claimsInFlight() == 0, () -> "the held claim answered: " + w.queue.claims());
        assertEquals(List.of(new WorkQueue.Item(seq, in.id(), "orders", 1, null, 2)), w.queue.claimsBy("w1").get(1).items,
                "fixture: the claim returns the item w1 still runs");
        assertEquals(1, w1.reclaims(), "the claim of a running item is counted");
        List<String> reclaimed = logs.at(Level.WARNING, "was claimed again by worker w1 while it still ran there");
        assertEquals(1, reclaimed.size(), "and logged once at WARNING: " + logs.all());
        assertTrue(reclaimed.get(0).contains(in.id()) && reclaimed.get(0).contains("work item " + seq) && reclaimed.get(0).contains("attempt 2"),
                "naming the message, the work item and the attempts: " + reclaimed.get(0));
        until(() -> w.rt.timer().pending() == 1, () -> "the renewal resumed under the adopted claim; renewals " + w.queue.renews());
        assertEquals(LEASE.dividedBy(3), w.rt.timer().nextDelay(), "a third of the lease after the re-claim");
        w.rt.clock().advance(LEASE.dividedBy(3));
        until(() -> w.queue.renews().size() == 2 && w.rt.timer().pending() == 1, () -> "the renewal under attempt 2: " + w.queue.renews());
        RecordingWorkQueue.RenewCall renewed = w.queue.renews().get(1);
        assertEquals(List.of(seq, 2L), List.of(renewed.seq(), (long) renewed.attempts()), "fenced by the adopted attempt 2: " + renewed);
        assertEquals(Boolean.TRUE, renewed.answer(), "and extends the lease");

        w.gate.runs().get(0).release();
        assertEquals(1, again.await(5, SECONDS));
        w.gate.open();   // a second run, had one started, passes now
        w.gate.joinPassed();
        until(() -> w.queue.claimsInFlight() == 0 && w1.unsettled() == 0, () -> "claims answered, the item settled");
        assertEquals(List.of(new RecordingWorkQueue.CompleteCall(seq, 2, true)), w.queue.completeCalls(), "completed under the adopted attempt 2");
        assertEquals(0, w.rows.size());
        assertEquals(0, w1.staleSettles(), "nothing stale");
        assertEquals(List.of(), logs.at(Level.WARNING, "left to its holder"), logs.all().toString());
        assertEquals(List.of(), w.gate.overlaps(), "never two runs of the message at once");
        assertEquals(1, w.gate.entered(), "one run: the claim started none");
        assertEquals(List.of(in.id()), w.sentIds());
    }

    /**
     * w1's renewals fail (the store is away), so its lease is never found lost, yet it runs out while the next renewal is
     * scheduled. w1's own claim skips the item it still runs; the scheduled renewal fires fenced by attempt 1, the token the row
     * still has, and extends the lease again. The run's end completes the item under attempt 1.
     */
    @Test
    void aLeaseThatRanOutWhileItsRenewalsFailedIsRenewedAgainUnderTheSameAttempts() throws Exception {
        FlowDefinition def = FlowDefinition.from(flow(4, List.of(RunGate.STEP, TO_PARTNER)));
        FlowBuilder b = w.builder();
        Envelope in = w.accept(b.delivery(def, NO_FILES));
        FlowWorker w1 = w.worker(b, def, "w1", policy(LEASE, 5));

        Future<Integer> first = w1.poll();
        until(() -> w.gate.entered() == 1 && w.rt.timer().pending() == 1, () -> "the run at the gate with its renewal scheduled");
        long seq = w.queue.claimsBy("w1").get(0).items.get(0).seq();
        w.queue.failRenews(new IllegalStateException("pg away"));
        for (int r = 1; r <= 3; r++) {   // the renewals at +10 s, +20 s and +30 s fail: the claim's lease runs out at +30 s
            w.rt.clock().advance(LEASE.dividedBy(3));
            int renewals = r;
            until(() -> w.queue.renews().size() == renewals && w.rt.timer().pending() == 1, () -> "failed renewal " + renewals + ": " + w.queue.renews());
        }
        w.queue.renewsOk();

        w1.poll();
        until(() -> w.queue.claimsBy("w1").size() == 2 && w.queue.claimsInFlight() == 0, () -> "the second claim: " + w.queue.claims());
        assertEquals(List.of(), w.queue.claimsBy("w1").get(1).items, "w1's own claim skips the item it still runs");
        assertEquals(1, w.rt.timer().pending(), "one renewal scheduled");
        w.rt.clock().advance(LEASE.dividedBy(3));
        until(() -> w.queue.renews().size() == 4 && w.rt.timer().pending() == 1, () -> "the scheduled renewal: " + w.queue.renews());
        RecordingWorkQueue.RenewCall renewed = w.queue.renews().get(3);
        assertEquals(List.of(seq, 1L), List.of(renewed.seq(), (long) renewed.attempts()), "fenced by attempt 1: " + renewed);
        assertEquals(Boolean.TRUE, renewed.answer(), "and extends the lease that ran out");

        w.gate.runs().get(0).release();
        assertEquals(1, first.await(5, SECONDS));
        w.gate.joinPassed();
        until(() -> w.queue.claimsInFlight() == 0, () -> "claims answered");
        assertEquals(List.of(new RecordingWorkQueue.CompleteCall(seq, 1, true)), w.queue.completeCalls(), "completed under attempt 1");
        assertEquals(0, w1.staleSettles());
        assertEquals(0, w1.reclaims());
        assertEquals(List.of(in.id()), w.sentIds(), "sent once");
    }

    /**
     * The other branch of the adoption: w1's renewals fail (the store is away), so its lease is never found lost, yet it runs out
     * while the next renewal is scheduled. A claim that asked what to skip before the item entered its slot returns it (attempt 2)
     * and w1 adopts it without a second renewal: the one already scheduled fires fenced by attempt 2 — the token is read when it
     * fires, not when it was scheduled.
     */
    @Test
    void aReclaimWhileARenewalIsScheduledKeepsOneRenewalUnderTheNewAttempts() throws Exception {
        FlowDefinition def = FlowDefinition.from(flow(4, List.of(RunGate.STEP, TO_PARTNER)));
        var history = new StepVisitsTest.History();
        FlowBuilder b = w.builder().visits(history, history.ids);
        FlowWorker w1 = w.worker(b, def, "w1", policy(LEASE, 5));
        assertEquals(0, w1.poll().await(5, SECONDS), "fixture: nothing to claim, no backlog known");
        Envelope in = w.accept(b.delivery(def, NO_FILES));

        Future<Integer> again = w.claimBehindAHandOff(w1, "w1");
        until(() -> w.gate.entered() == 1 && w.rt.timer().pending() == 1, () -> "the run at the gate with its renewal scheduled");
        long seq = w.rows.snapshot().get(0).seq();
        w.queue.failRenews(new IllegalStateException("pg away"));
        for (int r = 1; r <= 3; r++) {   // the renewals at +10 s, +20 s and +30 s fail: the hand-out's lease runs out at +30 s
            w.rt.clock().advance(LEASE.dividedBy(3));
            int renewals = r;
            until(() -> w.queue.renews().size() == renewals && w.rt.timer().pending() == 1, () -> "failed renewal " + renewals + ": " + w.queue.renews());
        }
        w.queue.renewsOk();

        w.queue.releaseHeld();
        until(() -> w.queue.claimsInFlight() == 0, () -> "the held claim answered: " + w.queue.claims());
        assertEquals(List.of(new WorkQueue.Item(seq, in.id(), "orders", 1, null, 2)), w.queue.claimsBy("w1").get(1).items,
                "fixture: the claim returns the item w1 still runs");
        assertEquals(1, w.rt.timer().pending(), "one renewal scheduled: the adoption adds none");
        w.rt.clock().advance(LEASE.dividedBy(3));
        until(() -> w.queue.renews().size() == 4 && w.rt.timer().pending() == 1, () -> "the scheduled renewal: " + w.queue.renews());
        RecordingWorkQueue.RenewCall renewed = w.queue.renews().get(3);
        assertEquals(List.of(seq, 2L), List.of(renewed.seq(), (long) renewed.attempts()), "fenced by the adopted attempt 2: " + renewed);
        assertEquals(Boolean.TRUE, renewed.answer(), "and extends the lease");

        w.gate.runs().get(0).release();
        assertEquals(1, again.await(5, SECONDS));
        w.gate.joinPassed();
        until(() -> w.queue.claimsInFlight() == 0 && w1.unsettled() == 0, () -> "claims answered, the item settled");
        assertEquals(List.of(new RecordingWorkQueue.CompleteCall(seq, 2, true)), w.queue.completeCalls(), "completed under the adopted attempt 2");
        assertEquals(1, history.arrivals.size());
        assertEquals(List.of(1), history.starts.stream().map(start -> start.attempt()).toList());
        assertEquals(1, history.terminals.size());
        assertEquals("reconstructed-input", history.visits.getFirst().type());
        assertEquals(0, w1.staleSettles());
        assertEquals(1, w1.reclaims());
    }

    /**
     * A lease resumed by an adoption renews as any other. w1's lease is found lost and runs out, and a claim
     * that asked what to skip before the item entered its slot returns it (attempt 2): the renewal resumes. Then the store is away,
     * the renewals fail and the lease runs out once more; w1's own claim now skips the item, and the one renewal scheduled fires
     * fenced by attempt 2 and extends the lease. The run's end completes the item under attempt 2.
     */
    @Test
    void aLeaseResumedByAnAdoptionRenewsAsAnyOther() throws Exception {
        FlowDefinition def = FlowDefinition.from(flow(4, List.of(RunGate.STEP, TO_PARTNER)));
        FlowBuilder b = w.builder();
        FlowWorker w1 = w.worker(b, def, "w1", policy(LEASE, 5));
        assertEquals(0, w1.poll().await(5, SECONDS), "fixture: nothing to claim, no backlog known");
        Envelope in = w.accept(b.delivery(def, NO_FILES));

        Future<Integer> again = w.claimBehindAHandOff(w1, "w1");
        until(() -> w.gate.entered() == 1 && w.rt.timer().pending() == 1, () -> "the run at the gate with its renewal scheduled");
        long seq = w.rows.snapshot().get(0).seq();
        w.queue.answerRenews(false);
        w.rt.clock().advance(LEASE.dividedBy(3));
        until(() -> w.queue.renews().size() == 1, () -> "the renewal, answered false");
        assertEquals(0, w.rt.timer().pending(), "fixture: the lease found lost, nothing scheduled");
        w.queue.renewsOk();
        w.rt.clock().advance(LEASE);   // the hand-out's lease ran out

        w.queue.releaseHeld();
        until(() -> w.queue.claimsInFlight() == 0, () -> "the held claim answered: " + w.queue.claims());
        assertEquals(2, w.queue.claimsBy("w1").get(1).items.get(0).attempts(), "fixture: attempt 2");
        until(() -> w.rt.timer().pending() == 1, () -> "fixture: the renewal resumed");
        w.queue.failRenews(new IllegalStateException("pg away"));
        for (int r = 2; r <= 4; r++) {   // the renewals 10 s, 20 s and 30 s after the adoption fail: its lease runs out at 30 s
            w.rt.clock().advance(LEASE.dividedBy(3));
            int renewals = r;
            until(() -> w.queue.renews().size() == renewals && w.rt.timer().pending() == 1, () -> "failed renewal " + renewals + ": " + w.queue.renews());
        }
        w.queue.renewsOk();

        w1.poll();
        until(() -> w.queue.claimsBy("w1").size() == 3 && w.queue.claimsInFlight() == 0, () -> "the third claim: " + w.queue.claims());
        assertEquals(List.of(), w.queue.claimsBy("w1").get(2).items, "w1's own claim skips the item it still runs");
        assertEquals(1, w.rt.timer().pending(), "one renewal scheduled");
        w.rt.clock().advance(LEASE.dividedBy(3));
        until(() -> w.queue.renews().size() == 5 && w.rt.timer().pending() == 1, () -> "the scheduled renewal: " + w.queue.renews());
        RecordingWorkQueue.RenewCall renewed = w.queue.renews().get(4);
        assertEquals(List.of(seq, 2L), List.of(renewed.seq(), (long) renewed.attempts()), "fenced by the adopted attempt 2: " + renewed);
        assertEquals(Boolean.TRUE, renewed.answer(), "and extends the lease");

        w.gate.runs().get(0).release();
        assertEquals(1, again.await(5, SECONDS));
        w.gate.joinPassed();
        until(() -> w.queue.claimsInFlight() == 0 && w1.unsettled() == 0, () -> "claims answered, the item settled");
        assertEquals(List.of(new RecordingWorkQueue.CompleteCall(seq, 2, true)), w.queue.completeCalls(), "completed under attempt 2");
        assertEquals(0, w1.staleSettles());
        assertEquals(1, w.gate.entered(), "one run");
    }

    /**
     * The hold is fenced by the lease's token too. w1's slot runs an item past the bound (attempt 2 of
     * maxAttempts 1) and its park waits on the DLQ; meanwhile its lease is found lost and runs out, and a claim that asked what to
     * skip before the item entered the slot returns it (attempt 3): w1 adopts it. The park then fails: the item is held under
     * attempt 3 — w1 is its current holder — and nothing is stale.
     */
    @Test
    void anAdoptedClaimIsHeldUnderItsAttempts() throws Exception {
        List<Promise<Void>> parks = new CopyOnWriteArrayList<>();
        dev.rail8.core.dlq.Dlq waiting = new dev.rail8.core.dlq.Dlq() {
            @Override public Future<Void> park(Parked p) {
                Promise<Void> answer = Promise.promise();
                parks.add(answer);
                return answer.future();
            }
            @Override public Future<Page<Parked>> list(Optional<String> after, int limit) { return w.parked.list(after, limit); }
            @Override public Future<Optional<Parked>> get(String messageId) { return w.parked.get(messageId); }
            @Override public Future<Void> remove(String messageId) { return w.parked.remove(messageId); }
        };
        FlowDefinition def = FlowDefinition.from(flow(4, List.of(RunGate.STEP, TO_PARTNER)));
        FlowBuilder b = new FlowBuilder(w.rt.runtime(), List.of(w.gate), List.of(BuiltInStepsTest.HEADERS), w.endpoints)
                .recording(w.store, Meter.system()).queue(w.queue).dlq(waiting);
        Envelope in = w.accept(b.delivery(def, NO_FILES));
        assertEquals(1, w.rows.claim("crashed", "orders", 1, LEASE).await().get(0).attempts(), "a worker claimed it and died at once");
        FlowWorker w1 = w.worker(b, def, "w1", policy(LEASE, 1));
        assertEquals(0, w1.poll().await(5, SECONDS), "fixture: the row leased to the dead worker, nothing to claim, no backlog known");
        w.rt.clock().advance(LEASE);

        Future<Integer> round = w.claimBehindAHandOff(w1, "w1");
        until(() -> parks.size() == 1 && w.rt.timer().pending() == 1, () -> "the park of attempt 2 waiting, its renewal scheduled");
        long seq = w.rows.snapshot().get(0).seq();
        assertEquals(1, w.queue.renews().size(), "the ask for the item's mark before its park, an unkeyed one: " + w.queue.renews());
        w.queue.answerRenews(false);
        w.rt.clock().advance(LEASE.dividedBy(3));
        until(() -> w.queue.renews().size() == 2 && w.rt.timer().pending() == 0, () -> "the lease found lost");
        w.queue.renewsOk();
        w.rt.clock().advance(LEASE);   // the hand-out's lease ran out
        w.queue.releaseHeld();
        until(() -> w.queue.claimsInFlight() == 0, () -> "the held claim answered: " + w.queue.claims());
        assertEquals(List.of(new WorkQueue.Item(seq, in.id(), "orders", 1, null, 3)), w.queue.claimsBy("w1").get(1).items, "fixture: attempt 3, adopted");
        assertEquals(1, round.await(5, SECONDS));

        parks.get(0).fail(new IllegalStateException("dlq down"));
        until(() -> w.queue.holds().size() == 1 && w1.unsettled() == 0, () -> "the hold answered: " + w.queue.holds());
        assertEquals(List.of(new RecordingWorkQueue.HoldCall(seq, 3, true)), w.queue.holds(), "held under the adopted attempt 3");
        assertEquals(List.of(new WorkQueue.Item(seq, in.id(), "orders", 1, null, 3)),
                w.rows.held(Optional.empty(), Page.MAX_LIMIT).await().items().stream().map(WorkQueue.Held::item).toList(), "the item is held");
        assertEquals(0, w1.staleSettles(), "nothing stale");
        List<String> errors = logs.at(Level.SEVERE, in.id());
        assertEquals(1, errors.size(), logs.all().toString());
        assertTrue(errors.get(0).contains("held for a human"), errors.get(0));
        assertEquals(0, w.gate.entered(), "past the bound: no run");
    }

    // --- the attempts bound

    @Test
    void anItemPastMaxAttemptsIsParkedWithoutRunning() throws Exception {
        int maxAttempts = 3;
        FlowDefinition def = FlowDefinition.from(flow(4, List.of(RunGate.STEP, TO_PARTNER, CRASH)));
        FlowBuilder b = w.builder();
        Envelope in = w.accept(b.delivery(def, NO_FILES));
        FlowWorker w1 = w.worker(b, def, "w1", policy(LEASE, maxAttempts));
        w.gate.open();

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            if (attempt == 1) {
                assertEquals(1, w1.poll().await(5, SECONDS), "attempt 1: the round claimed the item and ended without failing");
            } else {
                w.wokenAtTheLeaseEnd(w1, "w1");   // attempt n > 1: claimed by the lease-end wake of the run before (D-121 A6)
            }
            w.gate.joinPassed();
            until(() -> w.queue.claimsInFlight() == 0, () -> "claims answered");
            assertEquals(attempt, w.partner.sentTo("partner").size(), "attempt " + attempt + " ran and crashed unparked");
            assertEquals(1, w.rows.size(), "an Error leaves the item to its lease");
            String counted = "attempt " + attempt + " of " + maxAttempts;
            List<String> warned = logs.at(Level.WARNING, in.id()).stream().filter(t -> t.contains(counted)).toList();
            assertEquals(1, warned.size(), "one WARNING naming the message and '" + counted + "': " + logs.all());
            assertTrue(warned.get(0).contains("crashed at crash"), "names the failure: " + warned.get(0));
        }
        w.wokenAtTheLeaseEnd(w1, "w1");   // the claim past the bound, the lease-end wake's
        w.gate.joinPassed();
        until(() -> w.queue.claimsInFlight() == 0, () -> "claims answered");

        assertEquals(maxAttempts, w.partner.sentTo("partner").size(), "sent exactly maxAttempts times: the claim past the bound does not run");
        assertEquals(maxAttempts, w.gate.entered());
        assertEquals(List.of(1, 2, 3, 4), w.claimedAttempts(), "every claim of the item counted");
        Parked p = w.parkedRow();
        assertEquals(in.id(), p.messageId());
        assertEquals(1, p.step(), "parked at step 1");
        assertEquals("gate", TestIds.names(p));
        assertTrue(p.error().contains("AttemptsExhaustedException"), p.error());
        assertEquals(in.body().key(), p.bodyKey(), "the ingress envelope, rebuilt, by reference");
        assertEquals(Map.of("flow", "orders@0.1.0"), p.versions(), "parked under the flow's versions");
        assertEquals(w.rt.clock().instant(), p.parkedAt(), "parked at the runtime clock's instant");
        assertEquals(0, w.rows.size(), "parked: the item is completed");
        assertEquals(List.of(), w.queue.holds());
        assertEquals(List.of(), logs.at(Level.WARNING, "attempt " + (maxAttempts + 1) + " of"), "the claim past the bound is no failed attempt");
    }

    /**
     * A keyed item parked past maxAttempts stops its key: its row stays, held, and the key's next item waits behind it, never run.
     * A stop that fails through its window within the bound leaves the item to its lease, unparked; the claim past the bound parks
     * and stops it unsent.
     */
    @Test
    void aKeyedItemParkedPastMaxAttemptsStopsItsKey() throws Exception {
        int maxAttempts = 1;
        FlowDefinition def = keyed();
        FlowBuilder b = w.builder();
        List<String> ids = acceptTwoOfOneKey(b, def);
        String first = ids.get(0);
        FlowWorker w1 = w.worker(b, def, "w1", policy(LEASE, maxAttempts));
        w.partner.failNext(1, () -> new NackException("order refused", false));
        w.queue.failStops(9, new IllegalStateException("dlq down"));   // attempt 1's stop fails through its window: not parked in its run

        Future<Integer> round = w1.poll();
        until(() -> !resendWarnings().isEmpty(), () -> "attempt 1's stop failed once: " + logs.all());
        passWindow();
        round.otherwiseEmpty().await(5, SECONDS);
        until(() -> w.queue.claimsInFlight() == 0 && w1.unsettled() == 0, () -> "attempt 1 settled: claims " + w.queue.claims());
        assertEquals(List.of(first), w.sentIds(), "attempt 1 of the key's first item ran and failed; the key's next item waits behind it");
        assertEquals(List.of(), w.parked.list(Optional.empty(), Page.MAX_LIMIT).await().items(), "fixture: nothing parked yet");

        w.wokenAtTheLeaseEnd(w1, "w1");   // the claim past the bound: parked without a run, and stopped
        until(() -> w.queue.claimsInFlight() == 0 && w1.unsettled() == 0, () -> "every run settled: claims " + w.queue.claims());
        long seq = w.rows.snapshot().get(0).seq();
        List<RecordingWorkQueue.StopCall> stops = new java.util.ArrayList<>(java.util.Collections.nCopies(9, new RecordingWorkQueue.StopCall(seq, 1, null)));
        stops.add(new RecordingWorkQueue.StopCall(seq, 2, true));
        assertEquals(stops, w.queue.stops(), "attempt 1's stop failed nine times; the claim past the bound stopped the item");
        Parked p = w.parkedRow();
        assertEquals(first, p.messageId(), "the key's first item is parked");
        assertTrue(p.error().contains("AttemptsExhaustedException"), "parked past maxAttempts: " + p.error());
        assertEquals(ids, w.rows.snapshot().stream().map(WorkQueue.Item::messageId).toList(), "both items stay");
        assertEquals(List.of(), w.queue.holds(), "a stop, not a hold");
        assertEquals(1, w.rows.stopped(Optional.empty(), 10).await().items().get(0).blocks(), "the key's next item waits behind it");

        w.rt.clock().advance(LEASE.multipliedBy(4));
        assertEquals(0, w1.poll().await(5, SECONDS), "nothing of the key is claimed while it is stopped");
        assertEquals(List.of(first), w.sentIds(), "nothing sent after the park");
    }

    /**
     * A stop that fails past the bound through its window holds the item, sent once: its key waits behind the held row until an
     * operator releases it.
     */
    @Test
    void aStopThatFailsPastTheBoundHoldsTheItem() throws Exception {
        FlowDefinition def = keyed();
        FlowBuilder b = w.builder();
        List<String> ids = acceptTwoOfOneKey(b, def);
        FlowWorker w1 = w.worker(b, def, "w1", policy(LEASE, 1));
        w.partner.failNext(1, () -> new NackException("order refused", false));
        w.queue.failStops(18, new IllegalStateException("dlq down"));   // both attempts' stops fail through their windows

        Future<Integer> round = w1.poll();
        until(() -> resendWarnings().size() == 1, () -> "attempt 1's stop failed once: " + logs.all());
        passWindow();
        round.otherwiseEmpty().await(5, SECONDS);
        until(() -> w.queue.claimsInFlight() == 0 && w1.unsettled() == 0, () -> "attempt 1 settled: claims " + w.queue.claims());
        int before = w.queue.claimsBy("w1").size();
        w.rt.clock().advance(LEASE);   // the lease-end wake claims it past the bound
        until(() -> resendWarnings().size() == 2, () -> "attempt 2's stop failed once: " + logs.all());
        passWindow();
        until(() -> w.queue.claimsBy("w1").size() > before && w.queue.claimsInFlight() == 0 && !w.queue.holds().isEmpty() && w1.unsettled() == 0,
                () -> "the item past the bound held: " + w.queue.stops());

        long seq = w.rows.snapshot().get(0).seq();
        assertEquals(18, w.queue.stops().size(), "each attempt's stop tried nine times: " + w.queue.stops());
        assertEquals(List.of(new RecordingWorkQueue.HoldCall(seq, 2, true)), w.queue.holds(), "held past the bound, sent once");
        assertEquals(List.of(), w.parked.list(Optional.empty(), Page.MAX_LIMIT).await().items(), "nothing parked");
        assertEquals(ids, w.rows.snapshot().stream().map(WorkQueue.Item::messageId).toList(), "both items stay");
        assertEquals(List.of(ids.get(0)), w.sentIds(), "sent once");
    }

    /** A flow keyed by the {@code x-customer} header, delivered to the partner. */
    FlowDefinition keyed() {
        Map<String, Object> doc = flow(4, List.of(
                Map.of("type", "extractKey", "id", TestIds.named("key"), "name", "key", "language", "header", "key", "customer", "xpath", "x-customer"), TO_PARTNER));
        doc.put("partitionBy", "customer");
        return FlowDefinition.from(doc);
    }

    /** Two orders of customer c1 accepted; their ids in order. */
    List<String> acceptTwoOfOneKey(FlowBuilder b, FlowDefinition def) {
        Delivery delivery = b.delivery(def, NO_FILES);
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            Envelope in = w.rt.ingress("orders", Headers.empty().with(Envelope.H_CONTENT_TYPE, "application/xml").with("x-customer", "c1"), ORDER);
            assertEquals(new Ack.Accepted(in.id()), delivery.apply(in).await(), "fixture: accepted");
            ids.add(in.id());
        }
        assertEquals(List.of("c1", "c1"), w.rows.snapshot().stream().map(WorkQueue.Item::partitionKey).toList(), "fixture: both items of one key");
        return ids;
    }

    @Test
    void aCrashLoopCountsAsAttempts() throws Exception {
        int maxAttempts = 2;
        FlowDefinition def = FlowDefinition.from(flow(4, List.of(RunGate.STEP, TO_PARTNER)));
        FlowBuilder b = w.builder();
        Envelope in = w.accept(b.delivery(def, NO_FILES));
        Timer dead = (delay, task) -> () -> true;   // a killed worker's timer: nothing it scheduled ever fires
        FlowBuilder killed = w.builder(w.runtimeWith(dead));
        for (int k = 1; k <= maxAttempts; k++) {
            w.worker(killed, def, "k" + k, policy(LEASE, maxAttempts)).poll();   // claimed; the run never ends: killed mid-run
            int entered = k;
            until(() -> w.gate.entered() == entered && w.queue.claimsInFlight() == 0, () -> "killed run " + entered + " at the gate");
            w.rt.clock().advance(LEASE);
        }

        FlowWorker healthy = w.worker(b, def, "h", policy(LEASE, maxAttempts));
        healthy.poll().otherwiseEmpty().await(5, SECONDS);   // a run, had one started, would hang at the gate and this would time out
        assertEquals(maxAttempts, w.gate.entered(), "past the bound the item is parked without a run");
        assertEquals(List.of(), w.partner.sent());
        assertEquals(List.of(1, 2, 3), w.claimedAttempts(), "claims whose runs never finished counted");
        assertEquals(List.of(3), w.queue.claimsBy("h").get(0).items.stream().map(WorkQueue.Item::attempts).toList());
        Parked p = w.parkedRow();
        assertEquals(in.id(), p.messageId());
        assertEquals(1, p.step());
        assertTrue(p.error().contains("AttemptsExhaustedException"), p.error());
        assertEquals(0, w.rows.size());
    }

    @Test
    void anItemThatCannotBeParkedIsHeldAndAlerted() throws Exception {
        int maxAttempts = 2;
        FlowDefinition def = FlowDefinition.from(flow(4, List.of(RunGate.STEP, TO_PARTNER)));
        FlowBuilder b = w.builder();
        Envelope in = w.accept(b.delivery(def, NO_FILES));
        FlowWorker w1 = w.worker(b, def, "w1", policy(LEASE, maxAttempts));
        w.gate.open();
        w.partner.failNext(100, () -> new NackException("order refused", false));
        w.dlq.failParks(new IllegalStateException("dlq down"));

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            if (attempt == 1) w1.poll().otherwiseEmpty().await(5, SECONDS);
            else w.wokenAtTheLeaseEnd(w1, "w1");   // attempt n > 1: claimed by the lease-end wake of the run before (D-121 A6)
            w.gate.joinPassed();
            until(() -> w.queue.claimsInFlight() == 0, () -> "claims answered");
            assertEquals(attempt, w.partner.sent().size(), "attempt " + attempt + " ran; the DLQ refused the park");
        }
        w.wokenAtTheLeaseEnd(w1, "w1");   // the claim past the bound, the lease-end wake's
        until(() -> w.queue.claimsInFlight() == 0, () -> "claims answered");
        long seq = w.rows.snapshot().get(0).seq();
        assertEquals(List.of(new RecordingWorkQueue.HoldCall(seq, maxAttempts + 1, true)), w.queue.holds(),
                "past the bound and unparkable: held, fenced by the claim's attempts");
        assertEquals(1, w.rows.size(), "the row stays: the sender holds a 202 for it");
        List<String> errors = logs.at(Level.SEVERE, in.id());
        assertEquals(1, errors.size(), "one ERROR naming the message: " + logs.all());
        String alert = errors.get(0);
        assertTrue(alert.contains("orders"), "names the flow: " + alert);
        assertTrue(Pattern.compile("\\b" + (maxAttempts + 1) + "\\b").matcher(alert).find(), "names the attempts (" + (maxAttempts + 1) + "): " + alert);
        assertTrue(alert.contains("dlq down"), "names the cause: " + alert);

        for (int lease = 1; lease <= 10; lease++) {
            w.rt.clock().advance(LEASE);
            assertEquals(0, w1.poll().await(5, SECONDS), "a held row is never claimed again (lease " + lease + ")");
        }
        assertEquals(maxAttempts, w.partner.sent().size(), "no endless send");
        assertEquals(1, logs.at(Level.SEVERE, in.id()).size(), "one alert, not one per lease");
        assertEquals(List.of(), w.parked.list(Optional.empty(), Page.MAX_LIMIT).await().items());
        assertEquals(1, w.queue.holds().size());
        assertEquals(1, w.rows.size());
        assertEquals(0, w1.staleSettles(), "Q-1: a hold that answered true is no stale settle");
    }

    /**
     * P1-09c1 (D-067): a release keeps the row's attempts, so an item held past the bound (its park refused) is, once the DLQ is
     * back and a human released it, parked at step 1 on its very next claim — no clock advance: the release cleared the lease as
     * well as the hold — without another run, and completed; nothing is sent again, nothing held again, no second alert.
     */
    @Test
    void aReleasedExhaustedItemIsParkedAtStepOneOnItsNextClaim() throws Exception {
        int maxAttempts = 2;
        FlowDefinition def = FlowDefinition.from(flow(4, List.of(RunGate.STEP, TO_PARTNER)));
        FlowBuilder b = w.builder();
        Envelope in = w.accept(b.delivery(def, NO_FILES));
        FlowWorker w1 = w.worker(b, def, "w1", policy(LEASE, maxAttempts));
        w.gate.open();
        w.partner.failNext(100, () -> new NackException("order refused", false));
        w.dlq.failParks(new IllegalStateException("dlq down"));
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            if (attempt == 1) w1.poll().otherwiseEmpty().await(5, SECONDS);
            else w.wokenAtTheLeaseEnd(w1, "w1");   // attempt n > 1: claimed by the lease-end wake of the run before (D-121 A6)
            w.gate.joinPassed();
            until(() -> w.queue.claimsInFlight() == 0, () -> "claims answered");
        }
        w.wokenAtTheLeaseEnd(w1, "w1");   // fixture: the claim past the bound, the lease-end wake's
        assertEquals(List.of(1, 2, 3), w.claimedAttempts(), "fixture: the claim past the bound");
        long seq = w.rows.snapshot().get(0).seq();
        assertEquals(List.of(new RecordingWorkQueue.HoldCall(seq, maxAttempts + 1, true)), w.queue.holds(), "fixture: past the bound and unparkable, held");
        assertEquals(1, logs.at(Level.SEVERE, in.id()).size(), "fixture: one alert");
        w.dlq.parksOk();
        assertEquals(0, w1.poll().await(5, SECONDS), "fixture: held, not claimed with the DLQ back either");
        assertEquals(maxAttempts, w.partner.sent().size(), "fixture: two runs, both refused by the partner");

        assertTrue(w.queue.release(seq).await(), "a human releases the held item");
        assertEquals(1, w1.poll().await(5, SECONDS), "claimed on the next poll, the clock where the hold left it: the release cleared the lease too");

        assertEquals(List.of(1, 2, 3, 4), w.claimedAttempts(), "the release kept the attempts: the claim after it is the fourth");
        assertEquals(maxAttempts, w.gate.entered(), "past the bound: parked without a run");
        assertEquals(maxAttempts, w.partner.sent().size(), "nothing sent again");
        Parked p = w.parkedRow();
        assertEquals(in.id(), p.messageId());
        assertEquals(1, p.step(), "parked at step 1");
        assertEquals("gate", TestIds.names(p));
        assertTrue(p.error().contains("AttemptsExhaustedException") && p.error().contains("claimed " + (maxAttempts + 2) + " times"),
                "exhausted, counting the attempts kept through the release: " + p.error());
        assertEquals(in.body().key(), p.bodyKey(), "the ingress envelope, rebuilt, by reference");
        assertEquals(0, w.rows.size(), "parked: the item is completed");
        assertEquals(1, w.queue.holds().size(), "not held again");
        assertEquals(1, logs.at(Level.SEVERE, in.id()).size(), "no second alert: " + logs.all());
    }

    @Test
    void anItemWhoseTimelineCannotBeReadAtTheBoundIsHeld() throws Exception {
        FlowDefinition def = FlowDefinition.from(flow(4, List.of(RunGate.STEP, TO_PARTNER)));
        FlowBuilder b = w.builder();
        Envelope in = w.accept(b.delivery(def, NO_FILES));
        assertEquals(1, w.rows.claim("crashed", "orders", 1, LEASE).await().get(0).attempts(), "a worker claimed it and died at once");
        w.rt.clock().advance(LEASE);
        w.store.failReads(new IllegalStateException("pg away"));

        FlowWorker w1 = w.worker(b, def, "w1", policy(LEASE, 1));
        w1.poll().otherwiseEmpty().await(5, SECONDS);
        until(() -> w.queue.claimsInFlight() == 0, () -> "claims answered");
        long seq = w.rows.snapshot().get(0).seq();
        assertEquals(List.of(new RecordingWorkQueue.HoldCall(seq, 2, true)), w.queue.holds(), "past the bound, the timeline unreadable: held");
        List<String> errors = logs.at(Level.SEVERE, in.id());
        assertEquals(1, errors.size(), "one ERROR naming the message: " + logs.all());
        assertTrue(errors.get(0).contains("orders") && errors.get(0).contains("pg away"), errors.get(0));
        assertEquals(0, w.gate.entered());
        assertEquals(List.of(), w.parked.list(Optional.empty(), Page.MAX_LIMIT).await().items());

        w.store.readsOk();
        w.rt.clock().advance(LEASE);
        assertEquals(0, w1.poll().await(5, SECONDS), "held: not claimed once the store is back either");
        assertEquals(1, w.rows.size());
    }

    @Test
    void anUnparkableItemIsAlertedWhateverTheHoldAnswers() throws Exception {
        FlowDefinition def = FlowDefinition.from(flow(4, List.of(RunGate.STEP, TO_PARTNER)));
        FlowBuilder b = w.builder();
        Envelope in = w.accept(b.delivery(def, NO_FILES));
        assertEquals(1, w.rows.claim("crashed", "orders", 1, LEASE).await().get(0).attempts(), "a worker claimed it and died at once");
        w.rt.clock().advance(LEASE);
        w.dlq.failParks(new IllegalStateException("dlq down"));
        long seq = w.rows.snapshot().get(0).seq();
        FlowWorker w1 = w.worker(b, def, "w1", policy(LEASE, 1));

        // the hold answers false (its fence lost): nothing is held, the alert is raised all the same
        w.queue.answerHolds(false);
        w1.poll().otherwiseEmpty().await(5, SECONDS);
        until(() -> w.queue.claimsInFlight() == 0, () -> "claims answered");
        assertEquals(List.of(new RecordingWorkQueue.HoldCall(seq, 2, false)), w.queue.holds(), "past the bound and unparkable: a hold was tried");
        List<String> errors = logs.at(Level.SEVERE, in.id());
        assertEquals(1, errors.size(), "one ERROR naming the message although the hold answered false: " + logs.all());
        String refused = errors.get(0);
        assertTrue(refused.contains("orders"), "names the flow: " + refused);
        assertTrue(Pattern.compile("\\b2\\b").matcher(refused).find(), "names the attempts (2): " + refused);
        assertTrue(refused.contains("dlq down"), "names the park failure: " + refused);

        // the hold itself fails: nothing is held, nothing answered — the alert is raised all the same, naming both failures
        w.queue.answerHolds(null);
        w.queue.failHolds(9, new IllegalStateException("pg away"));   // every try of its window fails
        w.rt.clock().advance(LEASE);
        Future<Integer> round = w1.poll();
        until(() -> !resendWarnings().isEmpty(), () -> "the hold failed once: " + logs.all());
        passWindow();
        round.otherwiseEmpty().await(5, SECONDS);
        until(() -> w.queue.claimsInFlight() == 0 && w1.unsettled() == 0, () -> "claims answered");
        List<RecordingWorkQueue.HoldCall> holds = new java.util.ArrayList<>(List.of(new RecordingWorkQueue.HoldCall(seq, 2, false)));
        holds.addAll(java.util.Collections.nCopies(9, new RecordingWorkQueue.HoldCall(seq, 3, null)));
        assertEquals(holds, w.queue.holds(), "claimed again past the bound, unparkable again: a hold was tried through its window and failed");
        List<String> later = logs.at(Level.SEVERE, in.id()).stream().filter(t -> !t.equals(refused)).toList();
        assertTrue(later.stream().anyMatch(t -> t.contains("dlq down") && t.contains("pg away")),
                "an ERROR naming the message, the park failure and the hold failure: " + logs.all());
    }

    @Test
    void aGhostItemIsCompletedWithAWarning() throws Exception {
        FlowDefinition def = FlowDefinition.from(flow(4, List.of(RunGate.STEP, TO_PARTNER)));
        FlowWorker w1 = w.worker(def, "w1", policy(LEASE, 5));
        w.queue.enqueue("ghost", "orders", 1, null).await();   // no ingress snapshot: nothing to rebuild it from

        assertEquals(1, w1.poll().await(5, SECONDS));
        assertEquals(0, w.rows.size(), "completed, never a poison loop");
        assertFalse(logs.at(Level.WARNING, "ghost").isEmpty(), "a WARNING naming the message: " + logs.all());
        assertEquals(List.of(), logs.at(Level.SEVERE, "ghost"));
        assertEquals(0, w.gate.entered());
        assertEquals(List.of(), w.parked.list(Optional.empty(), Page.MAX_LIMIT).await().items());
    }

    @Test
    void aGhostPastTheBoundIsCompletedNotHeld() throws Exception {
        FlowDefinition def = FlowDefinition.from(flow(4, List.of(RunGate.STEP, TO_PARTNER)));
        w.queue.enqueue("ghost", "orders", 1, null).await();
        assertEquals(1, w.rows.claim("crashed", "orders", 1, LEASE).await().get(0).attempts(), "a worker claimed it and died at once");
        w.rt.clock().advance(LEASE);

        FlowWorker w1 = w.worker(def, "w1", policy(LEASE, 1));
        w1.poll().otherwiseEmpty().await(5, SECONDS);
        until(() -> w.queue.claimsInFlight() == 0, () -> "claims answered");
        assertEquals(List.of(2), w.claimedAttempts(), "claimed past the bound");
        assertEquals(0, w.rows.size(), "a ghost past the bound is completed like any ghost");
        assertEquals(List.of(), w.queue.holds(), "not held: there is nothing a human could retry");
        assertFalse(logs.at(Level.WARNING, "ghost").isEmpty(), "a WARNING naming the message: " + logs.all());
        assertEquals(List.of(), w.parked.list(Optional.empty(), Page.MAX_LIMIT).await().items());
    }

    /**
     * P1-09j (D-062) under CORE-14a P6: the worker parks the ingress — durable since its delivery (D-058) — never a step body, so
     * a step body that cannot be made durable keeps nothing from the park: the final failure parks the message at step 1 at once
     * and the item completes; only the run's trail asked to persist the step body.
     */
    @Test
    void aStepBodyThatCannotPersistKeepsNoFinalFailureFromItsPark() throws Exception {
        FlowDefinition def = FlowDefinition.from(flow(4, List.of(REWRITE, TO_PARTNER)));
        FlowBuilder b = w.builder();
        Envelope in = w.accept(b.delivery(def, NO_FILES));
        FlowWorker w1 = w.worker(b, def, "w1", policy(LEASE, 3));
        BlobKey stepBody = BlobKey.body(in.id(), 1);
        w.stepBodies.refuse(new BodyTooLargeException(stepBody, 70_000, 65_536));
        w.partner.failNext(100, () -> new NackException("order refused", false));

        assertEquals(1, w1.poll().await(5, SECONDS), "the round claimed the item and ended without failing");
        until(() -> w.queue.claimsInFlight() == 0, () -> "claims answered");
        assertEquals(1, w.partner.sent().size(), "fixture: the run reached the partner, which refused for good");
        assertEquals(List.of(stepBody), w.stepBodies.persists(), "only the run's trail asked to persist the rewritten body");
        Parked p = w.parkedRow();
        assertEquals(1, p.step(), "parked at step 1");
        assertEquals(in.body().key(), p.bodyKey(), "by the ingress");
        assertEquals(Optional.of(1), p.props().get(Envelope.ATTEMPT), "at once: attempt 1");
        assertTrue(p.error().contains("order refused"), "the step's failure is the row's error: " + p.error());
        assertTrue(w.rt.blobs().persisted(in.body().key()), "the ingress body is durable");
        assertEquals(0, w.rows.size(), "parked: the item is completed");
        assertEquals(List.of(), w.queue.holds());
        assertEquals(List.of(), logs.at(Level.SEVERE, in.id()));
    }

    /**
     * P1-09j (D-062) under CORE-14a: a retryable failure of a message whose step body can never be made durable is deferred like
     * any other — the step body is no park's — and the last hand-out its bound allows, claimed by the worker's own retry wake at
     * its due, parks the ingress at step 1, durable since its delivery (D-058); each run's trail asked to persist the step body.
     */
    @Test
    void anUnpersistableStepBodyIsRetriedAndItsLastRunParksTheIngressAtTheFirstStep() throws Exception {
        int maxAttempts = 2;
        FlowDefinition def = FlowDefinition.from(flow(4, List.of(REWRITE, TO_PARTNER)));
        FlowBuilder b = w.builder();
        Envelope in = w.accept(b.delivery(def, NO_FILES));
        FlowWorker w1 = w.worker(b, def, "w1", policy(LEASE, maxAttempts));
        BlobKey stepBody = BlobKey.body(in.id(), 1);
        w.stepBodies.refuse(new BodyTooLargeException(stepBody, 70_000, 65_536));
        w.partner.failNext(100, () -> new NackException("order refused", true));

        assertEquals(1, w1.poll().await(5, SECONDS), "attempt 1");
        until(() -> w.queue.claimsInFlight() == 0 && w1.unsettled() == 0, () -> "attempt 1 settled");
        assertEquals(1, w.partner.sent().size(), "attempt 1 ran");
        assertEquals(List.of(), w.parked.list(Optional.empty(), Page.MAX_LIMIT).await().items(), "attempt 1: deferred, not parked");
        assertEquals(List.of(RETRY_INTERVAL), w.queue.deferCalls().stream().map(RecordingWorkQueue.DeferCall::delay).toList(), "by the interval");
        assertEquals(1, w.rows.size(), "its row waits");

        w.rt.clock().advance(RETRY_INTERVAL);   // the worker's own retry wake claims it at its due
        until(() -> w.rows.size() == 0 && w.queue.claimsInFlight() == 0 && w1.unsettled() == 0, () -> "the retry parked it; claims " + w.queue.claims());

        assertEquals(maxAttempts, w.partner.sent().size(), "the retry ran");
        assertEquals(List.of(1, 2), w.claimedAttempts());
        Parked p = w.parkedRow();
        assertEquals(in.id(), p.messageId());
        assertEquals(1, p.step(), "parked at step 1");
        assertEquals("rewrite", TestIds.names(p));
        assertEquals(in.body().key(), p.bodyKey(), "the ingress, by reference");
        assertEquals(Optional.of(maxAttempts), p.props().get(Envelope.ATTEMPT), "after its last attempt");
        assertTrue(w.rt.blobs().persisted(in.body().key()), "the ingress body is durable");
        assertEquals(List.of(stepBody, stepBody), w.stepBodies.persists(), "each run's trail tried the step body, the park never");
        assertEquals(List.of(), w.queue.holds());
        assertEquals(List.of(), logs.at(Level.SEVERE, in.id()), "no alert: the park succeeded");
    }

    /**
     * FIX-35 (D-061 amended) under CORE-14a P6: a key's durable bytes never change, and a DLQ row never describes a step body.
     * Attempt 1 fails for good: its trail made its step body durable, then the DLQ refuses the ingress park, so the item is left
     * to its lease. The rerun's step is not deterministic and writes other bytes under the same key, which its trail cannot make
     * durable; its final failure parks the ingress at step 1 with attempt 2 and the item completes.
     */
    @Test
    void aRerunWhoseStepBodyDiffersFromItsDurableBytesParksTheIngress() throws Exception {
        int maxAttempts = 2;
        FlowDefinition def = FlowDefinition.from(flow(4, List.of(STAMP, TO_PARTNER)));
        FlowBuilder b = w.builder();
        Envelope in = w.accept(b.delivery(def, NO_FILES));
        FlowWorker w1 = w.worker(b, def, "w1", policy(LEASE, maxAttempts));
        BlobKey stepBody = BlobKey.body(in.id(), 1);
        w.partner.failNext(100, () -> new NackException("order refused", false));
        w.dlq.failParks(new IllegalStateException("dlq down"));

        assertEquals(1, w1.poll().await(5, SECONDS), "attempt 1");
        until(() -> w.queue.claimsInFlight() == 0, () -> "claims answered");
        assertEquals(1, w.partner.sent().size(), "fixture: attempt 1 ran and the partner refused");
        assertEquals(List.of(stepBody), w.stepBodies.persists(), "fixture: attempt 1's trail persisted its step body");
        assertTrue(w.stepBodies.persisted(stepBody), "fixture: attempt 1's step body is durable");
        assertEquals(List.of(), w.parked.list(Optional.empty(), Page.MAX_LIMIT).await().items(), "fixture: the DLQ refused the row");
        assertEquals(1, w.rows.size(), "fixture: left to its lease");
        String counted = "attempt 1 of " + maxAttempts;
        List<String> warned = logs.at(Level.WARNING, in.id()).stream().filter(t -> t.contains(counted)).toList();
        assertEquals(1, warned.size(), "one WARNING naming the message and '" + counted + "': " + logs.all());
        assertTrue(warned.get(0).contains("left to its lease"), warned.get(0));
        assertTrue(warned.get(0).contains("order refused") && warned.get(0).contains("dlq down"), "names the failure and the park's: " + warned.get(0));
        w.dlq.parksOk();

        w.wokenAtTheLeaseEnd(w1, "w1");   // attempt 2, claimed by the lease-end wake (D-121 A6)
        until(() -> w.queue.claimsInFlight() == 0 && w.rows.size() == 0, () -> "attempt 2 parked; claims " + w.queue.claims());
        assertEquals(List.of(1, 2), w.claimedAttempts(), "attempt 2");
        assertEquals(2, w.partner.sent().size(), "attempt 2 ran and the partner refused");
        assertEquals(2, w.stamped.size(), "fixture: stamp ran twice");
        assertFalse(w.stamped.get(0).equals(w.stamped.get(1)), "fixture: the rerun wrote other bytes: " + w.stamped);
        assertEquals(List.of(stepBody, stepBody), w.stepBodies.persists(), "attempt 2's trail asked to persist the step body too");
        Parked p = w.parkedRow();
        assertEquals(in.id(), p.messageId());
        assertEquals(1, p.step(), "parked at step 1");
        assertEquals("stamp", TestIds.names(p));
        assertEquals(in.body().key(), p.bodyKey(), "the ingress, by reference: never the step body whose durable bytes are attempt 1's");
        assertEquals(Optional.of(2), p.props().get(Envelope.ATTEMPT));
        assertTrue(w.rt.blobs().persisted(in.body().key()), "the ingress body is durable");
        assertEquals(List.of(), w.queue.holds());
        assertEquals(List.of(), logs.at(Level.SEVERE, in.id()), "no alert: the park succeeded");
    }

    /**
     * P1-09k1 (D-066): the worker runs the n-th claim of an item as attempt n. A step that writes the body it hands on under the
     * envelope's next key writes the first attempt's under the plain key, as before, and each later attempt's under a key of
     * its own ({@code body~n}), so a step that is not deterministic leaves every run's bytes where that run put them: the
     * step's recorded row (the first run's, one row per step) still reads the bytes it describes after two reruns.
     */
    @Test
    void aSecondAttemptWritesItsStepBodiesUnderItsAttempt() throws Exception {
        int maxAttempts = 3;
        FlowDefinition def = FlowDefinition.from(flow(4, List.of(STORE, CRASH)));
        FlowBuilder b = w.builder();
        Envelope in = w.accept(b.delivery(def, NO_FILES));
        FlowWorker w1 = w.worker(b, def, "w1", policy(LEASE, maxAttempts));

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            if (attempt == 1) assertEquals(1, w1.poll().await(5, SECONDS), "attempt 1");
            else w.wokenAtTheLeaseEnd(w1, "w1");   // attempt n > 1: claimed by the lease-end wake of the run before (D-121 A6)
            until(() -> w.queue.claimsInFlight() == 0, () -> "claims answered");
            assertEquals(attempt, w.storedKeys.size(), "attempt " + attempt + " ran the store step");
            assertEquals(1, w.rows.size(), "attempt " + attempt + ": the crash leaves the item to its lease");
        }
        assertEquals(List.of(1, 2, 3), w.claimedAttempts(), "fixture: the item's three claims are attempts 1, 2 and 3");
        assertEquals(List.of(Optional.empty(), Optional.of(2), Optional.of(3)), w.seenAttempts,
                "the first claim runs as no attempt in particular, every later one carries the claim's attempt");
        List<Snapshot> rows = w.store.timeline(in.id()).await().stream().filter(s -> "store".equals(TestIds.names(s))).toList();
        // FIX-175 (P2) changed this expectation: each attempt keeps its own row of the step (one row per (id, step, attempt))
        assertEquals(List.of(1, 2, 3), rows.stream().map(Snapshot::attempt).toList(), "fixture: one row per step and attempt: " + rows);
        BlobKey rowKey = rows.get(0).bodyKey().orElseThrow();
        assertEquals(BlobKey.body(in.id(), 1), rowKey, "the first attempt's row refers to the step's plain key, as before D-066");

        assertEquals(List.of(BlobKey.body(in.id(), 1), new BlobKey(in.id(), 1, "body~2"), new BlobKey(in.id(), 1, "body~3")), w.storedKeys,
                "attempts 2 and 3 write the step's body under keys of their own");
        for (int run = 1; run <= maxAttempts; run++) {
            assertEquals("<store n='" + run + "'/>", w.rt.blobs().read(w.storedKeys.get(run - 1)).await().toString(), "run " + run + "'s bytes stay under its key");
            Snapshot row = rows.get(run - 1);
            assertEquals(Optional.of(w.storedKeys.get(run - 1)), row.bodyKey(), "attempt " + run + "'s row refers to its own key");
            assertEquals(row.bodyHash(), w.rt.hasher().hashOf(w.rt.blobs().read(row.bodyKey().orElseThrow()).await()), "attempt " + run + "'s row reads the bytes it describes");
        }
    }

    // --- P1-09k2 (D-064, D-066, F-10): the run trail

    /** {@code t} ended, or parked waiting (never a transient state): where a run that may wait for its trail has got to. */
    static boolean endedOrWaiting(Thread t) {
        Thread.State st = t.getState();
        return st == Thread.State.TERMINATED || st == Thread.State.WAITING || st == Thread.State.TIMED_WAITING;
    }

    /** The step names of {@code messageId}'s rows in the store, in step order. */
    List<String> rowNames(String messageId) {
        return w.store.timeline(messageId).await().stream().map(TestIds::names).toList();
    }

    /**
     * The worker completes an item only once its run's trail closed: the run's step body persisted, then the rows written. At
     * the {@code complete} call the step body is durable and every row of the run is in the store. The ingress — the run's
     * seed, made durable by the delivery (D-058) — is not persisted again although the gate's row shows it.
     */
    @Test
    void anItemCompletesOnlyAfterItsRunsBodiesPersisted() throws Exception {
        FlowDefinition def = FlowDefinition.from(flow(4, List.of(RunGate.STEP, REWRITE, TO_PARTNER)));
        FlowBuilder b = w.builder();
        String id = w.rt.ids().next();
        Envelope in = Envelope.ingress(id, "orders", Headers.empty().with(Envelope.H_CONTENT_TYPE, "application/xml"),
                w.stepBodies.write(BlobKey.body(id, 0), ORDER, ParkingTest.MAX).await());
        assertEquals(new Ack.Accepted(id), b.delivery(def, NO_FILES).apply(in).await());
        assertEquals(List.of(in.body().key()), w.stepBodies.persists(), "fixture: the delivery made the ingress durable in its own store");
        FlowWorker w1 = w.worker(b, def, "w1", policy(LEASE, 3));
        BlobKey stepBody = BlobKey.body(id, 2);   // rewrite is step 2 (after the gate): it writes under (id, 2)
        List<String> atComplete = new CopyOnWriteArrayList<>();
        w.queue.onComplete(seq -> atComplete.add("step body durable " + w.stepBodies.persisted(stepBody) + ", rows " + rowNames(id)));
        w.gate.open();
        w.stepBodies.hold();

        Future<Integer> polled = w1.poll();
        until(() -> w.gate.entered() == 1, () -> "the run entered the gate");
        Thread run = w.gate.runs().get(0).thread;
        until(() -> w.stepBodies.held() == 1 && (!atComplete.isEmpty() || (w.gate.runs().get(0).exited && endedOrWaiting(run))),
                () -> "the trail's persist asked and the run waiting or done: held " + w.stepBodies.held() + ", " + run.getState() + ", completes " + atComplete);
        assertEquals(List.of(), atComplete, "no complete while the run's step body is not durable");
        assertEquals(List.of("ingress"), rowNames(id), "the run's rows wait for their body: only the delivery's ingress row so far");
        assertFalse(polled.isComplete(), "the round waits for its item: " + polled);

        w.stepBodies.release();
        assertEquals(1, polled.await(5, SECONDS));
        assertEquals(List.of("step body durable true, rows [ingress, gate, rewrite, partner]"), atComplete,
                "completed once, after the step body was durable and the run's rows were written");
        assertEquals(List.of(in.body().key(), stepBody), w.stepBodies.persists(), "the step body once; the seed never again");
        assertEquals(0, w.rows.size());
    }

    /**
     * Recording is monitoring: a run whose trail cannot persist its step body nor write its rows — a row write that throws,
     * the others failing — still went through, so its item completes; it is neither left to its lease nor parked.
     */
    @Test
    void aRecordingFailureNeitherLeavesNorParksTheItem() throws Exception {
        FlowDefinition def = FlowDefinition.from(flow(4, List.of(REWRITE, TO_PARTNER)));
        FlowBuilder b = w.builder();
        Envelope in = w.accept(b.delivery(def, NO_FILES));
        FlowWorker w1 = w.worker(b, def, "w1", policy(LEASE, 3));
        w.stepBodies.refuse(new IllegalStateException("bodies down"));
        w.store.throwNext(new IllegalStateException("store threw"));
        w.store.hold();

        Future<Integer> polled = w1.poll();
        until(() -> w.store.recorded("rewrite") + w.store.recorded("partner") == 2 && w.store.held() == 1,
                () -> "the run's two rows handed to the store: rewrite " + w.store.recorded("rewrite") + ", partner " + w.store.recorded("partner") + ", held " + w.store.held());
        w.store.fail(new IllegalStateException("store down"));
        assertEquals(1, polled.await(5, SECONDS));
        until(() -> w.queue.claimsInFlight() == 0, () -> "claims answered");

        assertEquals(1, w.partner.sent().size(), "fixture: the run went through to the partner");
        assertEquals(1, w.queue.completes().size(), "the item is completed: a recording failure does not change the verdict");
        assertEquals(0, w.rows.size(), "not left to its lease");
        assertEquals(List.of(), w.queue.holds());
        assertEquals(List.of(), w.parked.list(Optional.empty(), Page.MAX_LIMIT).await().items(), "not parked");
        assertEquals(List.of(), logs.at(Level.WARNING, in.id()).stream().filter(t -> t.contains("left to its lease")).toList());
        assertEquals(List.of(), logs.at(Level.SEVERE, in.id()));
    }

    /**
     * D-066 with the trail (F-8's FIX-35 note) under CORE-14a P6: the first run of a message stamps its step body and crashes, so
     * its trail made the first run's bytes durable under the plain key. The rerun stamps other bytes under a key of its own
     * ({@code body~2}), which its trail persists without meeting the first run's durable bytes; its final failure parks the
     * ingress at step 1 with attempt 2, and the stamp row (the first run's) still describes durable bytes.
     */
    @Test
    void aRerunOfAStampingNextKeyStepKeepsItsBodyUnderItsOwnKeyAndParksTheIngress() throws Exception {
        int maxAttempts = 2;
        Map<String, Object> stampNext = Map.of("type", "stamp-next", "id", TestIds.named("stamp"), "name", "stamp");
        Map<String, Object> crashFirst = Map.of("type", "crash-first", "id", "a00007");
        FlowDefinition def = FlowDefinition.from(flow(4, List.of(stampNext, crashFirst, TO_PARTNER)));
        FlowBuilder b = w.builder();
        Envelope in = w.accept(b.delivery(def, NO_FILES));
        FlowWorker w1 = w.worker(b, def, "w1", policy(LEASE, maxAttempts));
        BlobKey first = BlobKey.body(in.id(), 1);
        BlobKey rerun = new BlobKey(in.id(), 1, "body~2");
        w.partner.failNext(100, () -> new NackException("order refused", false));

        assertEquals(1, w1.poll().await(5, SECONDS), "attempt 1");
        until(() -> w.queue.claimsInFlight() == 0, () -> "claims answered");
        assertEquals(1, w.rows.size(), "fixture: attempt 1 crashed, its item is left to its lease");
        assertTrue(w.stepBodies.persisted(first), "attempt 1's trail made its stamp body durable");

        w.wokenAtTheLeaseEnd(w1, "w1");   // attempt 2, claimed by the lease-end wake (D-121 A6)
        until(() -> w.queue.claimsInFlight() == 0, () -> "claims answered");
        assertEquals(2, w.stamped.size(), "fixture: stamp ran twice");
        assertNotEquals(w.stamped.get(0), w.stamped.get(1), "fixture: the rerun stamped other bytes");
        Parked p = w.parkedRow();
        assertEquals(1, p.step(), "parked at step 1, by the ingress (CORE-14a P6)");
        assertEquals("stamp", TestIds.names(p));
        assertEquals(in.body().key(), p.bodyKey());
        assertEquals(Optional.of(2), p.props().get(Envelope.ATTEMPT), "with the attempt it failed at");
        assertTrue(w.stepBodies.persisted(rerun), "the rerun's trail made its body durable under its attempt's key");
        assertEquals(w.stamped.get(1), w.stepBodies.read(rerun).await());
        assertEquals(0, w.rows.size(), "parked: the item is completed");
        assertEquals(List.of(1, 2), w.claimedAttempts());
        Snapshot stampRow = w.store.timeline(in.id()).await().stream().filter(s -> "stamp".equals(TestIds.names(s))).findFirst().orElseThrow();
        assertEquals(Optional.of(first), stampRow.bodyKey(), "the stamp row is the first run's");
        assertEquals(w.rt.hasher().hashOf(w.stamped.get(0)), stampRow.bodyHash(), "fixture: it describes the first run's bytes");
        assertTrue(w.stepBodies.persisted(first), "and they are durable");
        assertEquals(w.stamped.get(0), w.stepBodies.read(first).await(), "the plain key still holds the first run's bytes");
        assertEquals(List.of(), logs.at(Level.SEVERE, in.id()));
    }

    /**
     * FIX-107: a partner whose send fails with a checked exception — the http producer's refused connection is netty's
     * {@code AnnotatedConnectException}, a {@link java.net.ConnectException}, which {@code Future.await()} rethrows as is — is
     * a step failure like a Nack: the retryable {@code to} step is retried by the flow's policy on the runtime's timer, then —
     * count 0 (CORE-14a: no scheduled retry) — the message is parked by its ingress at step 1 (P6); the item is completed by the
     * one claim that ran it, nothing is left to its lease and nothing logged at WARNING.
     */
    @Test
    void aPartnerFailingWithACheckedExceptionIsRetriedThenParksTheIngress() throws Exception {
        int retries = 2;
        Map<String, Object> doc = flow(4, List.of(STAMP, Map.of("type", "to", "id", TestIds.named("partner"), "name", "partner", "endpoint", "partner", "retryable", true)));
        doc.put("retry", Map.of("attempts", retries, "initial", "100ms", "max", "2s"));
        FlowDefinition def = FlowDefinition.from(doc);
        List<Duration> retryWaits = new CopyOnWriteArrayList<>();
        Timer timer = (delay, task) -> {
            Timer.Cancellable pending = w.rt.timer().schedule(delay, task);
            // a wait the run schedules on its own thread (rail8-worker-<worker>-<seq>) is a retry's; recorded once pending
            if (Thread.currentThread().getName().startsWith("rail8-worker-")) retryWaits.add(delay);
            return pending;
        };
        FlowBuilder b = w.builder(w.runtimeWith(timer));
        Envelope in = w.accept(b.delivery(def, NO_FILES));
        FlowWorker w1 = w.worker(b, def, "w1", policy(LEASE, 1));
        w.partner.failNext(100, () -> new java.net.ConnectException("Connection refused"));

        Future<Integer> round = w1.poll();
        for (int fired = 0; ; fired++) {
            int done = fired;
            until(() -> round.isComplete() || retryWaits.size() > done, () -> "the run ends or waits for retry " + (done + 1) + "; " + logs.all());
            if (retryWaits.size() == fired) break;
            assertTrue(fired < retries, "no more retries than the policy's " + retries + ": " + retryWaits);
            assertEquals(retryWaits.get(fired), w.rt.timer().nextDelay(), "fixture: the retry's wait is the earliest task");
            w.rt.clock().advance(retryWaits.get(fired));
        }
        assertEquals(1, round.await(5, SECONDS), "one claim ran it");
        until(() -> w.queue.claimsInFlight() == 0, () -> "claims answered");

        List<Parked> rows = w.parked.list(Optional.empty(), Page.MAX_LIMIT).await().items();
        assertEquals(1, rows.size(), "one DLQ row after the retries: " + rows + "; sends " + w.partner.sent().size() + "; logs " + logs.all());
        Parked p = rows.get(0);
        assertEquals(1, p.step(), "parked at step 1 (CORE-14a P6)");
        assertEquals("stamp", TestIds.names(p), "the first step's name");
        assertEquals(in.body().key(), p.bodyKey(), "by the ingress");
        assertEquals(Optional.of(1), p.props().get(Envelope.ATTEMPT), "with the attempt it failed at");
        assertTrue(p.error().contains("ConnectException"), "the partner's failure is the row's error: " + p.error());
        assertEquals(1 + retries, w.partner.sent().size(), "the partner was tried once and retried " + retries + " times");
        assertEquals(List.of(def.retry().delayBefore(1), def.retry().delayBefore(2)), retryWaits, "the retries waited the policy's delays");
        assertEquals(1, w.stamped.size(), "stamp ran once: the retries re-ran only the to step");
        assertEquals(0, w.rows.size(), "parked: the item is completed");
        assertEquals(List.of(1), w.claimedAttempts(), "by the one claim that ran it");
        assertEquals(List.of(), logs.at(Level.WARNING, in.id()), "nothing left to its lease: " + logs.all());
    }

    /**
     * FIX-107: a step's {@link InterruptedException} — a send whose future failed with it, rethrown as is by {@code await()} —
     * is a cancelled run, not the step's failure: through the worker the retryable {@code to} step is not retried (no backoff
     * on the run's thread, one send), not parked (no DLQ row, the item not completed), the run fails and the item is left to
     * its lease with the worker's WARNING — written on the thread that ran the step, whose interrupt flag is set again by then.
     */
    @Test
    void anInterruptedExceptionFromARetryableStepIsNeitherRetriedNorParkedAndTheRunsThreadKeepsTheInterrupt() throws Exception {
        Map<String, Object> doc = flow(4, List.of(Map.of("type", "to", "id", TestIds.named("partner"), "name", "partner", "endpoint", "partner", "retryable", true)));
        doc.put("retry", Map.of("attempts", 2, "initial", "100ms", "max", "2s"));
        FlowDefinition def = FlowDefinition.from(doc);
        List<Duration> retryWaits = new CopyOnWriteArrayList<>();
        Timer timer = (delay, task) -> {
            Timer.Cancellable pending = w.rt.timer().schedule(delay, task);
            // a wait shorter than the lease that the run schedules on its own thread (rail8-worker-<worker>-<seq>) is a
            // retry's (the policy's waits are 100 ms to 2 s); the item's lease-end wake (D-121 A6) waits the lease
            if (Thread.currentThread().getName().startsWith("rail8-worker-") && delay.compareTo(LEASE) < 0) retryWaits.add(delay);
            return pending;
        };
        FlowBuilder b = w.builder(w.runtimeWith(timer));
        Envelope in = w.accept(b.delivery(def, NO_FILES));
        FlowWorker w1 = w.worker(b, def, "w1", policy(LEASE, 5));
        w.partner.failNext(1, () -> new InterruptedException("cancelled"));
        List<String> atTheWarning = new CopyOnWriteArrayList<>();   // "<thread> interrupted=<flag>" of each WARNING naming the message
        Logger jul = Logger.getLogger(FlowWorker.class.getName());
        Handler onTheRunsThread = new Handler() {
            @Override public void publish(LogRecord r) {   // runs synchronously on the thread that logs
                if (r.getLevel().equals(Level.WARNING) && String.valueOf(r.getMessage()).contains(in.id())) {
                    atTheWarning.add(Thread.currentThread().getName() + " interrupted=" + Thread.currentThread().isInterrupted());
                }
            }
            @Override public void flush() { }
            @Override public void close() { }
        };
        onTheRunsThread.setLevel(Level.ALL);
        jul.addHandler(onTheRunsThread);
        try {
            Future<Integer> round = w1.poll();
            until(() -> round.isComplete() || !retryWaits.isEmpty(), () -> "the run ends or waits for a retry; " + logs.all());
            assertEquals(List.of(), retryWaits, "no backoff: an interrupt is never retried");
            assertEquals(1, round.await(5, SECONDS), "one claim ran it");
            until(() -> w.queue.claimsInFlight() == 0, () -> "claims answered");
        } finally {
            jul.removeHandler(onTheRunsThread);
        }
        assertEquals(1, w.partner.sent().size(), "one send, no retry");
        assertEquals(List.of(), w.parked.list(Optional.empty(), Page.MAX_LIMIT).await().items(), "a cancelled run is never parked");
        assertEquals(1, w.rows.size(), "not parked, not completed: the item is left to its lease");
        assertEquals(List.of(1), w.claimedAttempts());
        List<String> warnings = logs.at(Level.WARNING, in.id());
        assertEquals(1, warnings.size(), logs.all().toString());
        assertTrue(warnings.get(0).contains("left to its lease") && warnings.get(0).contains("java.lang.InterruptedException: cancelled"),
                "the run failed with the InterruptedException itself: " + warnings.get(0));
        String runThread = "rail8-worker-w1-" + w.queue.claims().stream().filter(c -> c.items != null).flatMap(c -> c.items.stream()).findFirst().orElseThrow().seq();
        assertEquals(List.of(runThread + " interrupted=true"), atTheWarning, "the interrupt flag is set again on the thread that ran the step");
    }

    /**
     * The worker's trail is seeded with the ingress key (P1-09k2 r1b): the delivery made the ingress durable (D-058), so a
     * row that shows it — the gate's, which hands the ingress on — keeps the key and the trail never persists it again. The
     * worker rebuilds the ingress in the runtime's store, here the recording one, where the same trail persists the
     * rewritten step body: a persist of the ingress would be seen.
     */
    @Test
    void theWorkersTrailNeverPersistsTheDeliveredIngressAgain() throws Exception {
        dev.rail8.api.Runtime r = w.rt.runtime();
        FlowBuilder b = w.builder(new dev.rail8.api.Runtime(r.clock(), r.timer(), r.ids(), w.stepBodies, r.hasher(), r.components()));
        FlowDefinition def = FlowDefinition.from(flow(4, List.of(RunGate.STEP, REWRITE, TO_PARTNER)));
        String id = w.rt.ids().next();
        Envelope in = Envelope.ingress(id, "orders", Headers.empty().with(Envelope.H_CONTENT_TYPE, "application/xml"),
                w.stepBodies.write(BlobKey.body(id, 0), ORDER, ParkingTest.MAX).await());
        assertEquals(new Ack.Accepted(id), b.delivery(def, NO_FILES).apply(in).await());
        assertEquals(List.of(in.body().key()), w.stepBodies.persists(), "fixture: the delivery made the ingress durable in the runtime's store");
        FlowWorker w1 = w.worker(b, def, "w1", policy(LEASE, 3));
        w.gate.open();

        assertEquals(1, w1.poll().await(5, SECONDS));
        until(() -> w.queue.completes().size() == 1, () -> "the item completed");
        BlobKey stepBody = BlobKey.body(id, 2);   // rewrite is step 2, after the gate
        assertEquals(List.of(in.body().key(), stepBody), w.stepBodies.persists(), "the trail persisted the step body in the same store, never the ingress");
        Snapshot gateRow = w.store.timeline(id).await().stream().filter(s -> "gate".equals(TestIds.names(s))).findFirst().orElseThrow();
        assertEquals(Optional.of(in.body().key()), gateRow.bodyKey(), "the gate's row shows the ingress and keeps its key: it is durable");
    }

    /**
     * D-066 under CORE-14a P6: the worker's pipeline parks nothing, so a run that fails for good first closes its trail — the
     * persist of its step body, held here until the run waits on it, answered from the test thread — and only then parks its
     * ingress at step 1, a key durable since its delivery: no DLQ row while the trail's persist is held, the rewritten body
     * persisted once in total (by the trail), and the rows keep it.
     */
    @Test
    void aFinalFailureParksTheIngressOnlyOnceTheRunsTrailPersistedItsStepBody() throws Exception {
        FlowDefinition def = FlowDefinition.from(flow(4, List.of(RunGate.STEP, REWRITE, TO_PARTNER)));
        FlowBuilder b = w.builder();
        Envelope in = w.accept(b.delivery(def, NO_FILES));
        FlowWorker w1 = w.worker(b, def, "w1", policy(LEASE, 3));
        BlobKey stepBody = BlobKey.body(in.id(), 2);   // rewrite is step 2 (after the gate); the partner, step 3, refuses for good
        w.partner.failNext(100, () -> new NackException("order refused", false));
        w.gate.open();
        w.stepBodies.hold();
        try {
            Future<Integer> polled = w1.poll();
            until(() -> w.gate.entered() == 1, () -> "the run entered the gate");
            Thread run = w.gate.runs().get(0).thread;
            until(() -> w.stepBodies.held() == 1 && run.getState() == Thread.State.WAITING,
                    () -> "the trail's persist held and the run waiting on it: held " + w.stepBodies.held() + ", " + run.getState());
            assertEquals(List.of(stepBody), w.stepBodies.persists(), "fixture: the trail asked to persist the rewritten body");
            assertEquals(List.of(), w.parked.list(Optional.empty(), Page.MAX_LIMIT).await().items(), "no DLQ row while the trail's persist is held");
            assertFalse(polled.isComplete(), "the round waits for its item: " + polled);

            w.stepBodies.release();   // the persist answers here, on the test thread
            assertEquals(1, polled.await(5, SECONDS));
            until(() -> w.queue.claimsInFlight() == 0, () -> "claims answered");
        } finally {
            w.stepBodies.release();
        }
        assertEquals(1, w.partner.sent().size(), "fixture: the run reached the partner, which refused");
        Parked p = w.parkedRow();
        assertEquals(1, p.step(), "parked at step 1 (CORE-14a P6)");
        assertEquals(in.body().key(), p.bodyKey(), "by the ingress");
        assertEquals(Optional.of(1), p.props().get(Envelope.ATTEMPT), "with the attempt it failed at");
        assertEquals(0, w.rows.size(), "parked: the item is completed");
        assertEquals(List.of(stepBody), w.stepBodies.persists(), "the rewritten body persisted once in total, by the trail");
        Snapshot rewriteRow = w.store.timeline(in.id()).await().stream().filter(s -> "rewrite".equals(TestIds.names(s))).findFirst().orElseThrow();
        assertEquals(Optional.of(stepBody), rewriteRow.bodyKey(), "the rewrite row keeps its key: it is durable");
        assertEquals(List.of(), logs.at(Level.WARNING, in.id()), "no persist failed, no row went metadata-only");
    }

    // --- the policy

    @Test
    void workerPolicyRefusesNonPositiveValues() {
        Duration second = Duration.ofSeconds(1);
        for (Duration bad : List.of(Duration.ZERO, Duration.ofNanos(-1))) {
            String lease = assertThrows(IllegalArgumentException.class, () -> new WorkerPolicy(bad, second), "lease " + bad).getMessage();
            assertTrue(lease.contains("lease"), lease);
            String interval = assertThrows(IllegalArgumentException.class, () -> new WorkerPolicy(second, bad), "pollInterval " + bad).getMessage();
            assertTrue(interval.contains("pollInterval"), interval);
        }
        WorkerPolicy smallest = new WorkerPolicy(Duration.ofNanos(1), Duration.ofNanos(1));
        assertEquals(Duration.ofNanos(1), smallest.lease(), "the smallest positive values are a policy");
        assertEquals(new WorkerPolicy(Duration.ofSeconds(30), Duration.ofSeconds(30)), WorkerPolicy.DEFAULT, "P2-16b B5: a 30 s reconciliation");
    }

    @Test
    void theThreeArgumentWorkerUsesTheDefaultPolicy() {
        FlowDefinition def = FlowDefinition.from(flow(4, List.of(RunGate.STEP, TO_PARTNER)));
        FlowBuilder b = w.builder();
        w.accept(b.delivery(def, NO_FILES));
        FlowWorker w1 = b.worker(def, NO_FILES, "w1");
        w.workers.add(w1);

        w1.poll();
        until(() -> w.gate.entered() == 1 && w.rt.timer().pending() == 1, () -> "the run at the gate with its renewal scheduled");
        assertEquals(WorkerPolicy.DEFAULT.lease(), w.queue.claims().get(0).lease, "leased for the default lease");
        assertEquals(WorkerPolicy.DEFAULT.lease().dividedBy(3), w.rt.timer().nextDelay(), "renewed at a third of the default lease");
        w1.start();
        until(() -> w.queue.claimsInFlight() == 0, () -> "start settled");
        w.gate.open();   // P2-16b B5: the run ends and its renewal is cancelled, so the one pending task is the reconciliation
        until(() -> w1.unsettled() == 0 && w.rt.timer().pending() == 1, () -> "the run settled, its renewal cancelled");
        assertEquals(WorkerPolicy.DEFAULT.pollInterval().plusMillis(9_669), w.rt.timer().nextDelay(),
                "reconciles at the default interval plus floorMod(\"orders\".hashCode(), 30 000) = 9 669 ms");
    }

    @Test
    void theFixedLeaseConstantIsGone() {
        assertThrows(NoSuchFieldException.class, () -> FlowWorker.class.getDeclaredField("LEASE"), "D-055: the lease is the policy's, renewed while the item runs");
    }

    // --- properties (jqwik): every try builds its own World; nothing lives on the instance

    sealed interface Move permits Advance, PollBy, Finish {}

    /** The clock moves {@code sixths} × lease / 6 — at most half a lease, while a renewal is due every third. */
    record Advance(int sixths) implements Move {}

    record PollBy(int worker) implements Move {}

    record Finish(int pick) implements Move {}

    @Provide
    Arbitrary<List<Move>> moves() {
        Arbitrary<Move> advance = Arbitraries.integers().between(1, 3).map(Advance::new);
        Arbitrary<Move> poll = Arbitraries.integers().between(0, 1).map(PollBy::new);
        Arbitrary<Move> finish = Arbitraries.integers().between(0, 7).map(Finish::new);
        return Arbitraries.frequencyOf(Tuple.of(3, advance), Tuple.of(3, poll), Tuple.of(2, finish)).list().ofMinSize(1).ofMaxSize(25);
    }

    @Property(tries = 60)
    void oneHolderPerItemUnderAnyInterleaving(@ForAll @IntRange(min = 1, max = 4) int messages, @ForAll("moves") List<Move> moves) throws Exception {
        World world = new World();
        try {
            FlowDefinition def = FlowDefinition.from(flow(2, List.of(RunGate.STEP, TO_PARTNER)));
            FlowBuilder b = world.builder();
            Delivery delivery = b.delivery(def, NO_FILES);
            List<String> ids = new ArrayList<>();
            for (int i = 0; i < messages; i++) ids.add(world.accept(delivery).id());
            List<FlowWorker> workers = List.of(world.worker(b, def, "w1", policy(LEASE, 101)), world.worker(b, def, "w2", policy(LEASE, 101)));

            for (Move m : moves) {
                switch (m) {
                    case Advance a -> world.rt.clock().advance(LEASE.multipliedBy(a.sixths()).dividedBy(6));
                    case PollBy p -> workers.get(p.worker()).poll();
                    case Finish f -> {
                        List<RunGate.Run> held = world.gate.held();
                        if (!held.isEmpty()) {
                            RunGate.Run run = held.get(f.pick() % held.size());
                            run.release();
                            run.joined();
                        }
                    }
                }
                world.settle();
                assertEquals(List.of(), world.gate.overlaps(), "two holders of one item after " + m);
            }
            world.gate.open();
            world.gate.joinPassed();
            world.drain(workers.get(0));
            world.gate.joinPassed();
            assertEquals(List.of(), world.gate.overlaps(), "two holders of one item while draining");
            assertEquals(0, world.rows.size(), "every item completed");
            for (String id : ids) assertTrue(world.sentIds().contains(id), id + " was sent: " + world.sentIds());
        } finally {
            world.close();
        }
    }

    sealed interface Trigger permits Tick, AcceptOne, ReleaseOne, SlowClaim, ClaimReturns {}

    /** One poll interval passes: the started worker's tick. */
    record Tick() implements Trigger {}

    /** A delivery accepted: handed off when the worker has a slot (D-121 A1), else a plain row and the backlog flag (P2-16a). */
    record AcceptOne() implements Trigger {}

    /** One held run ends: its item finished, it polls once. */
    record ReleaseOne(int pick) implements Trigger {}

    /** The next claim stays in flight until {@link ClaimReturns}. */
    record SlowClaim() implements Trigger {}

    record ClaimReturns() implements Trigger {}

    @Provide
    Arbitrary<List<Trigger>> triggers() {
        Arbitrary<Trigger> tick = Arbitraries.just(new Tick());
        Arbitrary<Trigger> accept = Arbitraries.just(new AcceptOne());
        Arbitrary<Trigger> release = Arbitraries.integers().between(0, 7).map(ReleaseOne::new);
        Arbitrary<Trigger> slow = Arbitraries.just(new SlowClaim());
        Arbitrary<Trigger> returns = Arbitraries.just(new ClaimReturns());
        return Arbitraries.frequencyOf(Tuple.of(3, tick), Tuple.of(3, accept), Tuple.of(3, release), Tuple.of(1, slow), Tuple.of(1, returns))
                .list().ofMinSize(1).ofMaxSize(30);
    }

    @Property(tries = 60)
    void runningItemsNeverExceedTheInFlightLimit(@ForAll @IntRange(min = 1, max = 3) int max, @ForAll("triggers") List<Trigger> triggers) throws Exception {
        World world = new World();
        try {
            FlowDefinition def = FlowDefinition.from(flow(max, List.of(RunGate.STEP, TO_PARTNER)));
            Workers workers = new Workers();   // P2-16a: deliveries hand off to the worker's slots instead of polling after the accept
            FlowBuilder b = world.builder().workers(workers).intake(new SequentialIntake(world.store, world.queue, workers, "w1"));
            FlowWorker worker = world.worker(b, def, "w1", new WorkerPolicy(LEASE, TICK));
            Function<Envelope, Future<Ack>> accepting = b.delivery(def, NO_FILES);
            // running, as seen from outside: handed out to the worker and not yet past the gate (a released run is joined first)
            world.queue.probeRunning(() -> world.queue.handedOutTo("w1") - world.gate.exited());
            worker.start();
            world.settle();
            int accepted = 0;
            for (Trigger t : triggers) {
                switch (t) {
                    case Tick k -> world.rt.clock().advance(TICK);
                    case AcceptOne a -> {
                        if (accepted < 8) {
                            accepted++;
                            Envelope in = world.ingress();
                            assertEquals(new Ack.Accepted(in.id()), accepting.apply(in).await(5, SECONDS));
                        }
                    }
                    case ReleaseOne r -> {
                        List<RunGate.Run> held = world.gate.held();
                        if (!held.isEmpty()) {
                            RunGate.Run run = held.get(r.pick() % held.size());
                            run.release();
                            run.joined();
                        }
                    }
                    case SlowClaim s -> world.queue.holdNext();
                    case ClaimReturns c -> world.queue.releaseHeld();
                }
                world.settle();
                assertTrue(world.gate.peakActive() <= max, "running " + world.gate.peakActive() + " > max " + max + " after " + t);
            }
            for (RecordingWorkQueue.ClaimCall c : world.queue.claims()) {
                assertEquals(0, c.inFlightBefore, "a claim was issued while another was in flight: " + c);
                assertEquals(max - c.runningAtCall, c.max, "each claim asks for max − running: " + c);
            }
            assertTrue(world.queue.peakClaimsInFlight() <= 1, "claims in flight at once: " + world.queue.peakClaimsInFlight());
        } finally {
            world.close();
        }
    }
}
