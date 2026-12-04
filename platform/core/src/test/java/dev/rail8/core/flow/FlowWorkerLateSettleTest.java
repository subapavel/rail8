package dev.rail8.core.flow;

import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.NackException;
import dev.rail8.api.Stage;
import dev.rail8.api.StepFactory;
import dev.rail8.core.audit.Actor;
import dev.rail8.core.dlq.FailedMessages;
import dev.rail8.core.dlq.InMemoryDlq;
import dev.rail8.core.dlq.Parked;
import dev.rail8.core.queue.InMemoryFailedMessages;
import dev.rail8.core.queue.InMemoryWorkQueue;
import dev.rail8.core.queue.WorkQueue;
import dev.rail8.core.record.InMemoryMessageStore;
import dev.rail8.core.record.Meter;
import dev.rail8.core.record.Page;
import dev.rail8.core.record.Recorder;
import dev.rail8.core.record.RecordingPolicy;
import dev.rail8.testkit.FakeRuntime;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.buffer.Buffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.logging.Level;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Settles that answer after the item's lease ran out. The worker stops renewing an item's lease when its run ends, before the
 * settle answers; a claim of the same node that comes meanwhile skips the row, so the settle lands under the token it read and
 * the message runs once.
 *
 * <p>The queue is an in-memory one behind {@link Gates}, a decorator at the store boundary that can hold the next call of an
 * entry point open until the test lets it reach the rows, or fail it. The fake clock drives leases and the worker's tick.
 */
@Timeout(30)
class FlowWorkerLateSettleTest {

    static final Buffer ORDER = Buffer.buffer("<order id=\"1\"/>");
    static final Duration LEASE = Duration.ofSeconds(30);
    static final Duration TICK = Duration.ofSeconds(1);
    static final Duration RETRY = Duration.ofMinutes(1);
    static final String NODE = "n-a";
    /** Fails, retryable, on a message's first run; a rerun passes. */
    static final Map<String, Object> FAIL_FIRST = Map.of("type", "fail-first", "name", "fail-first");
    /** Fails for good on every run. */
    static final Map<String, Object> REFUSE = Map.of("type", "refuse", "name", "refuse");
    static final Actor BOB = new Actor("bob", OptionalLong.empty(), "local", Optional.empty(), "::1");

    final FakeRuntime rt = FakeRuntime.create();
    final InMemoryMessageStore store = new InMemoryMessageStore();
    final InMemoryDlq dlq = new InMemoryDlq();
    final InMemoryWorkQueue rows = new InMemoryWorkQueue(rt.clock(), dlq);
    final RunGate gate = new RunGate();
    final Gates queue = new Gates(rows);
    final Workers workers = new Workers();
    final StepFactory failFirst = ParkingTest.factory("fail-first", s -> Stage.of(e -> {
        if (e.get(Envelope.ATTEMPT).isEmpty()) throw new IllegalStateException("the partner refused, try again");
        return e;
    }));
    final StepFactory refuse = ParkingTest.factory("refuse", s -> Stage.of(e -> {
        throw new NackException("refused for good", false);
    }));
    final List<FlowWorker> built = new CopyOnWriteArrayList<>();
    FlowWorkerTest.Logs logs;

    @BeforeEach
    void setUp() {
        logs = FlowWorkerTest.Logs.attach();
    }

    @AfterEach
    void tearDown() {
        logs.detach();
        built.forEach(FlowWorker::stop);
        queue.releaseAll();
        gate.open();
    }

    /**
     * Passes every call to the rows; the next call of an entry point {@linkplain #hold held} waits until {@link #release} and
     * reaches the rows only then; the next one {@linkplain #failNext failed} answers its failure without reaching them. A held
     * claim asks what to skip at its call and reads the rows at its release with that answer. Records what every claim and fast
     * path handed out.
     */
    static final class Gates implements WorkQueue {
        final InMemoryWorkQueue rows;
        final AtomicInteger claimsAnswered = new AtomicInteger();
        final Map<String, Boolean> armed = new ConcurrentHashMap<>();
        final Map<String, Throwable> failing = new ConcurrentHashMap<>();
        final Map<String, Runnable> waiting = new ConcurrentHashMap<>();
        final List<String> calls = new CopyOnWriteArrayList<>();
        final List<Item> handedOut = new CopyOnWriteArrayList<>();

        Gates(InMemoryWorkQueue rows) { this.rows = rows; }

        /** The next call of {@code entry} waits for {@link #release}. */
        void hold(String entry) { armed.put(entry, true); }

        /** The next call of {@code entry} fails with {@code cause}, the rows untouched. */
        void failNext(String entry, Throwable cause) { failing.put(entry, cause); }

        boolean holding(String entry) { return waiting.containsKey(entry); }

        /** The held call of {@code entry} reaches the rows now and answers. */
        void release(String entry) {
            Runnable r = waiting.remove(entry);
            if (r == null) fail("no call of " + entry + " is held: " + calls);
            r.run();
        }

        void releaseAll() { List.copyOf(waiting.keySet()).forEach(this::release); }

        private <T> Future<T> gated(String entry, Supplier<Future<T>> call) {
            calls.add(entry);
            Throwable cause = failing.remove(entry);
            if (cause != null) return Future.failedFuture(cause);
            return armed.remove(entry) == null ? call.get() : held(entry, call);
        }

        private <T> Future<T> held(String entry, Supplier<Future<T>> call) {
            Promise<T> answer = Promise.promise();
            waiting.put(entry, () -> call.get().onComplete(answer));
            return answer.future();
        }

        @Override public Future<Void> enqueue(String messageId, String flow, int step, String partitionKey) {
            return rows.enqueue(messageId, flow, step, partitionKey);
        }
        @Override public Future<List<Item>> claim(String workerId, String flow, int max, Duration lease, Supplier<Set<Long>> holding) {
            calls.add("claim");
            Future<List<Item>> answer;
            if (armed.remove("claim") == null) {
                answer = rows.claim(workerId, flow, max, lease, holding);
            } else {
                Set<Long> asked = holding.get();
                answer = held("claim", () -> rows.claim(workerId, flow, max, lease, () -> asked));
            }
            return answer.onSuccess(handedOut::addAll).onComplete(answered -> claimsAnswered.incrementAndGet());
        }
        @Override public Future<Boolean> complete(long seq, int attempts) { return gated("complete", () -> rows.complete(seq, attempts)); }
        @Override public Future<Completion> completeRow(long seq, int attempts) { return gated("row", () -> rows.completeRow(seq, attempts)); }
        @Override public Future<Completion> completeUnkeyed(long seq, int attempts) { return gated("unkeyed", () -> rows.completeUnkeyed(seq, attempts)); }
        @Override public Future<Completion> completeAndTakeNext(long seq, int attempts, String workerId, Duration lease) {
            return gated("take", () -> rows.completeAndTakeNext(seq, attempts, workerId, lease)).onSuccess(c -> c.next().ifPresent(handedOut::add));
        }
        @Override public Future<Boolean> renew(long seq, int attempts, Duration lease) { return rows.renew(seq, attempts, lease); }
        @Override public Future<Renewal> renewRow(long seq, int attempts, Duration lease) { return rows.renewRow(seq, attempts, lease); }
        @Override public Future<Boolean> defer(long seq, int attempts, Duration delay) { return gated("defer", () -> rows.defer(seq, attempts, delay)); }
        @Override public Future<Boolean> stop(long seq, int attempts, Parked failure) { return gated("stop", () -> rows.stop(seq, attempts, failure)); }
        @Override public Future<Page<Stopped>> stopped(Optional<String> after, int limit) { return rows.stopped(after, limit); }
        @Override public Future<Boolean> hold(long seq, int attempts) { return rows.hold(seq, attempts); }
        @Override public Future<Page<Held>> held(Optional<String> after, int limit) { return rows.held(after, limit); }
        @Override public Future<Boolean> release(long seq) { return rows.release(seq); }
        @Override public Future<Boolean> hasItems(String flow) { return rows.hasItems(flow); }
    }

    static void until(BooleanSupplier condition, Supplier<String> what) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() - deadline > 0) fail("not within 5 s: " + what.get());
            Thread.onSpinWait();
        }
    }

    /** A message recorded, its row not yet written. */
    Envelope recorded() {
        Envelope in = rt.ingress("orders", Headers.empty().with(Envelope.H_CONTENT_TYPE, "application/xml"), ORDER);
        store.record(new Recorder(store, rt.clock(), Meter.system(), Map.of()).startSnapshot(in, Recorder.INGRESS, RecordingPolicy.DEFAULT)).await();
        return in;
    }

    /** A message recorded and queued under {@code key} (null: none). */
    String queued(String key) {
        Envelope in = recorded();
        rows.enqueue(in.id(), "orders", 1, key).await();
        return in.id();
    }

    /**
     * A worker of node {@link #NODE} over {@link #queue}, registered in {@link #workers} once started: max in flight 2, a claim every
     * {@link #TICK}, chain bound {@code maxChain}, {@code retries} retries {@link #RETRY} apart, running {@code steps}; not started.
     */
    FlowWorker worker(int maxChain, int retries, List<Map<String, Object>> steps) {
        Map<String, Object> doc = FlowWorkerTest.flow(2, steps);
        doc.put("id", "orders");
        FlowWorker w = new FlowBuilder(rt.runtime(), List.of(gate, failFirst, refuse), List.of(BuiltInStepsTest.HEADERS), Map.of())
                .recording(store, Meter.system()).queue(queue).dlq(dlq).workers(workers).retries(new RetryPolicy(retries, RETRY, RETRY, 1.0))
                .worker(FlowDefinition.from(doc), Path.of(""), NODE, new WorkerPolicy(LEASE, TICK, maxChain));
        built.add(w);
        return w;
    }

    /** {@link #worker(int, int, List)} running the gate only, the gate open. */
    FlowWorker worker(int maxChain) {
        gate.open();
        return worker(maxChain, 3, List.of(RunGate.STEP));
    }

    /** Moves the clock past {@code times} leases, one lease at a time, each followed by a claim of the worker's tick. */
    void passLeases(int times) {
        for (int i = 0; i < times; i++) {
            int before = queue.claimsAnswered.get();
            rt.clock().advance(LEASE.plus(TICK));
            until(() -> queue.claimsAnswered.get() > before, () -> "the tick's claim answered: " + queue.calls);
        }
    }

    List<String> lateWarnings() {
        return logs.at(Level.WARNING, "after its lease ran out");
    }

    /**
     * An unkeyed item's complete is held while the clock passes its lease and the worker's tick claims. The claim does not hand
     * the row out again: once the complete answers, the step ran once, the queue is empty, nothing was stale or claimed again,
     * and the late complete logged one WARNING.
     */
    @Test
    void aCompleteAnsweredAfterTheLeaseRanOutIsNotRunAgain() {
        String id = queued(null);
        queue.hold("unkeyed");
        FlowWorker w = worker(5);
        w.start();
        until(() -> queue.holding("unkeyed"), () -> "the complete held: " + queue.calls);

        passLeases(1);
        assertEquals(1, queue.handedOut.size(), "the tick's claim took nothing: " + queue.handedOut);

        queue.release("unkeyed");
        until(() -> w.unsettled() == 0, () -> "the item settled: " + queue.calls);
        passLeases(1);   // one more claim: a row handed out again would run now

        assertEquals(1, gate.entered(), "the step ran once");
        assertEquals(0, rows.size(), "the queue is empty");
        assertEquals(0, w.staleSettles(), "the complete landed under the token it read");
        assertEquals(0, w.reclaims(), "no claim returned the running item");
        assertEquals(1, lateWarnings().size(), "the late complete is one WARNING: " + logs.all());
        assertTrue(lateWarnings().get(0).contains(id), lateWarnings().get(0));
    }

    /**
     * A run outlasts three leases while its renewals answer renewed, the clock moving a second at a time. Its complete is not
     * late: no WARNING about the lease, and nothing ran twice.
     */
    @Test
    void aLongRunWhoseRenewalsAnsweredIsNotLate() {
        queued(null);
        FlowWorker w = worker(5, 3, List.of(RunGate.STEP));
        w.start();
        until(() -> gate.entered() == 1, () -> "the run entered the gate: " + queue.calls);

        for (long s = 0; s < LEASE.multipliedBy(3).toSeconds(); s++) rt.clock().advance(Duration.ofSeconds(1));
        gate.runs().get(0).release();
        until(() -> w.unsettled() == 0, () -> "the item settled: " + queue.calls);

        assertEquals(List.of(), lateWarnings(), "the renewals held the lease: " + logs.all());
        assertEquals(1, gate.entered(), "the step ran once");
        assertEquals(0, rows.size(), "the queue is empty");
        assertEquals(0, w.reclaims(), "no claim returned the running item");
    }

    /**
     * A retryable failure at attempt 1 of a bound of 2 is deferred, and the defer is held while several leases pass and the tick
     * claims each time. The defer lands under attempt 1; at its due the retry is handed out with attempt 2, the bound, and runs:
     * not parked as past its attempts.
     */
    @Test
    void aDeferAnsweredAfterSeveralLeasesKeepsItsAttemptsAndTheRetryRuns() {
        queue.hold("defer");
        String id = queued(null);
        FlowWorker w = worker(5, 1, List.of(FAIL_FIRST));
        w.start();
        until(() -> queue.holding("defer"), () -> "the defer held: " + queue.calls);

        passLeases(3);
        assertEquals(1, queue.handedOut.size(), "no claim took the row meanwhile: " + queue.handedOut);
        queue.release("defer");
        until(() -> w.unsettled() == 0, () -> "the defer answered: " + queue.calls);

        rt.clock().advance(RETRY.plus(TICK));   // the retry's due, then a claim
        until(() -> rows.size() == 0 && w.unsettled() == 0, () -> "the retry ran and completed: " + queue.calls);
        assertEquals(List.of(1, 2), queue.handedOut.stream().map(WorkQueue.Item::attempts).toList(), "the retry handed out with attempt 2, the bound");
        assertEquals(List.of(), dlq.list(Optional.empty(), Page.MAX_LIMIT).await().items(), "nothing parked");
        assertEquals(0, w.staleSettles());
        assertEquals(1, logs.at(Level.WARNING, id).stream().filter(t -> t.contains("was deferred") && t.contains("after its lease ran out")).count(),
                "the late defer is one WARNING: " + logs.all());
    }

    /**
     * A keyed item's fast path is held past its lease; the tick's claims meanwhile take nothing of the key. On release the next
     * item of the key is taken and runs; each message runs once.
     */
    @Test
    void aFastPathAnsweredAfterTheLeaseRanOutTakesTheNextItemAndNothingRunsTwice() {
        queued("K");
        queued("K");
        queue.hold("take");
        FlowWorker w = worker(5);
        w.start();
        until(() -> queue.holding("take"), () -> "the fast path held: " + queue.calls);

        passLeases(2);
        assertEquals(1, queue.handedOut.size(), "no claim took anything of the key meanwhile: " + queue.handedOut);
        queue.release("take");
        until(() -> rows.size() == 0 && w.unsettled() == 0, () -> "both items ran and completed: " + queue.calls);

        assertEquals(2, queue.handedOut.size(), "the second item handed out once, by the fast path: " + queue.handedOut);
        assertEquals(List.of(1, 1), queue.handedOut.stream().map(WorkQueue.Item::attempts).toList());
        assertEquals(2, gate.entered(), "each message ran once");
        assertEquals(0, w.staleSettles());
    }

    /**
     * A redeploy: W1 is stopped while its complete is held past the lease; W2, started for the same flow on the same node, claims on
     * its tick and skips W1's row. The complete lands and the message ran once. W1 stays one of the flow's holders until its
     * last chain ended; W2, stopped idle, leaves them at its stop.
     */
    @Test
    void aWorkerStartedLaterSkipsTheRowAStoppedOneStillSettles() {
        queued(null);
        queue.hold("unkeyed");
        FlowWorker w1 = worker(5);
        w1.start();
        until(() -> queue.holding("unkeyed"), () -> "W1's complete held: " + queue.calls);
        w1.stop();
        assertEquals(Set.of(w1), workers.holders("orders"), "a stopped worker that still settles stays a holder");

        FlowWorker w2 = worker(5);
        w2.start();
        assertEquals(Set.of(w1, w2), workers.holders("orders"));
        passLeases(1);
        assertEquals(1, queue.handedOut.size(), "W2's claims skip W1's row: " + queue.handedOut);

        queue.release("unkeyed");
        until(() -> w1.unsettled() == 0, () -> "W1's item settled: " + queue.calls);
        assertEquals(Set.of(w2), workers.holders("orders"), "W1 left the holders at its last chain's end");
        assertEquals(0, rows.size());
        assertEquals(1, gate.entered(), "the message ran once");
        assertEquals(0, w1.staleSettles());

        w2.stop();
        assertEquals(Set.of(), workers.holders("orders"), "a stopped idle worker leaves at its stop");
    }

    /**
     * The one way a claim returns an item its worker still runs, since a claim skips what its node holds: the claim asks what to
     * skip, and only then does a slot's item enter the worker's running items. That item finishes, its complete is held, and its
     * lease runs out; the claim then reads the rows and returns it. It is kept for the run after this one (its settle has read the
     * token), logged at WARNING and counted; the held complete answers stale, and the item runs once more after the chain. This
     * test and {@code FlowWorkerTest}'s cases built on {@code claimBehindAHandOff} are the only ways into the worker's adoption code.
     */
    @Test
    void aClaimThatAskedBeforeAHandOffAndReadsAfterItsLeaseRanOutIsKeptForTheNextRun() throws Exception {
        FlowWorker w = worker(5);
        assertEquals(0, w.poll().await(5, TimeUnit.SECONDS), "fixture: nothing to claim, no backlog known");
        FlowWorker.Slot slot = w.reserve().orElseThrow();
        queue.hold("claim");
        Future<Integer> claim = w.poll();
        until(() -> queue.holding("claim"), () -> "the claim held, having asked what to skip: " + queue.calls);

        Envelope in = recorded();
        queue.hold("unkeyed");
        WorkQueue.Item item = rows.enqueueLeased(in.id(), "orders", 1, null, NODE, slot.lease()).await().orElseThrow();
        slot.run(item);
        until(() -> queue.holding("unkeyed"), () -> "the slot's run finished, its complete held: " + queue.calls);
        rt.clock().advance(LEASE.plus(TICK));

        queue.release("claim");
        assertEquals(1, claim.await(5, TimeUnit.SECONDS), "the claim returned the item the worker still runs");
        assertEquals(2, queue.handedOut.get(0).attempts(), "under attempt 2");
        assertEquals(1, w.reclaims(), "counted");
        List<String> reclaimed = logs.at(Level.WARNING, "was claimed again by worker " + NODE);
        assertEquals(1, reclaimed.size(), "one WARNING: " + logs.all());
        assertTrue(reclaimed.get(0).contains(in.id()) && reclaimed.get(0).contains("work item " + item.seq()) && reclaimed.get(0).contains("attempt 2"),
                reclaimed.get(0));
        assertEquals(1, gate.entered(), "no second run while the first one's chain goes on");

        queue.release("unkeyed");
        until(() -> rows.size() == 0 && w.unsettled() == 0, () -> "the kept claim ran after the chain and completed: " + queue.calls);
        assertEquals(1, w.staleSettles(), "the held complete, fenced by attempt 1, answered stale");
        assertEquals(2, gate.entered(), "the kept claim ran once, after the chain");
        assertEquals(List.of(), gate.overlaps(), "never two runs at once");
    }

    /**
     * A keyed item failed for good; its stop is held past the lease, and an operator marks the message cancelled meanwhile. The
     * stop answers stale (the queue refuses to park a marked row); the next claim hands the row out with its mark, and it ends:
     * completed, not parked.
     */
    @Test
    void aCancelDuringALateStopEndsTheMessageCompletedNotParked() throws Exception {
        queue.hold("stop");
        String id = queued("K");
        FlowWorker w = worker(5, 0, List.of(REFUSE));
        w.start();
        until(() -> queue.holding("stop"), () -> "the stop held: " + queue.calls);
        passLeases(1);
        assertEquals(1, queue.handedOut.size(), "no claim took the row meanwhile: " + queue.handedOut);
        assertInstanceOf(FailedMessages.Stopping.class, new InMemoryFailedMessages(rows).end(id, BOB, Optional.of("not needed")).await());

        queue.release("stop");
        until(() -> w.unsettled() == 0, () -> "the stop answered: " + queue.calls);
        assertEquals(1, w.staleSettles(), "the stop of a marked row is refused: stale");
        passLeases(1);
        until(() -> rows.size() == 0 && w.unsettled() == 0, () -> "the marked row handed out and ended: " + queue.calls);
        assertEquals(2, queue.handedOut.size(), queue.handedOut.toString());
        assertTrue(queue.handedOut.get(1).cancel().isPresent(), "handed out with its mark: " + queue.handedOut.get(1));
        assertEquals(List.of(), dlq.list(Optional.empty(), Page.MAX_LIMIT).await().items(), "not parked");
    }

    /**
     * A complete that fails — not a late answer — leaves the item to its lease, as before: at its lease end the worker claims it
     * again, with attempt 2 and one doubt, and it runs a second time.
     */
    @Test
    void aFailedCompleteLeavesTheItemToItsLeaseAndItRunsAgain() {
        queued(null);
        queue.failNext("unkeyed", new IllegalStateException("the batch statement failed"));
        FlowWorker w = worker(5);
        w.start();
        until(() -> queue.calls.contains("unkeyed") && w.unsettled() == 0, () -> "the complete failed: " + queue.calls);

        passLeases(1);
        until(() -> rows.size() == 0 && w.unsettled() == 0, () -> "the rerun completed: " + queue.calls);
        assertEquals(2, queue.handedOut.size(), queue.handedOut.toString());
        WorkQueue.Item again = queue.handedOut.get(1);
        assertEquals(List.of(2, 1), List.of(again.attempts(), again.doubts()), "attempt 2, one doubt: " + again);
        assertEquals(2, gate.entered(), "it ran again");
    }
}
