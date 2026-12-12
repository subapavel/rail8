package dev.rail8.core.flow;

import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.NackException;
import dev.rail8.api.Runtime;
import dev.rail8.api.Stage;
import dev.rail8.api.StepFactory;
import dev.rail8.api.Timer;
import dev.rail8.core.audit.Actor;
import dev.rail8.core.batch.OverloadedException;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.logging.Level;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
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
    static final Map<String, Object> FAIL_FIRST = Map.of("type", "fail-first", "id", TestIds.named("fail-first"));
    /** Fails for good on every run. */
    static final Map<String, Object> REFUSE = Map.of("type", "refuse", "id", TestIds.named("refuse"));
    static final Actor BOB = new Actor("bob", OptionalLong.empty(), "local", Optional.empty(), "::1");

    final FakeRuntime rt = FakeRuntime.create();
    final InMemoryMessageStore store = new InMemoryMessageStore();
    final InMemoryDlq dlq = new InMemoryDlq();
    final InMemoryWorkQueue rows = new InMemoryWorkQueue(rt.clock(), dlq);
    final RunGate gate = new RunGate();
    final Gates queue = new Gates(rows);
    final Refusing timer = new Refusing(rt.timer());
    final AtomicBoolean fence = new AtomicBoolean(true);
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
        final Map<String, Boolean> answeringLater = new ConcurrentHashMap<>();
        final Map<String, Throwable> failing = new ConcurrentHashMap<>();
        final Map<String, Throwable> failingAll = new ConcurrentHashMap<>();
        final Map<String, Throwable> losing = new ConcurrentHashMap<>();
        final Map<String, RuntimeException> throwing = new ConcurrentHashMap<>();
        final Map<String, Runnable> waiting = new ConcurrentHashMap<>();
        final List<String> calls = new CopyOnWriteArrayList<>();
        final List<Item> handedOut = new CopyOnWriteArrayList<>();

        Gates(InMemoryWorkQueue rows) { this.rows = rows; }

        /** The next call of {@code entry} waits for {@link #release}. */
        void hold(String entry) { armed.put(entry, true); }

        /** The next call of {@code entry} reaches the rows now; its answer waits for {@link #release}. */
        void answerLater(String entry) { answeringLater.put(entry, true); }

        /** The next call of {@code entry} fails with {@code cause}, the rows untouched. */
        void failNext(String entry, Throwable cause) { failing.put(entry, cause); }

        /** Every call of {@code entry} fails with {@code cause}, the rows untouched, until {@link #stopFailing}. */
        void failAll(String entry, Throwable cause) { failingAll.put(entry, cause); }

        void stopFailing(String entry) { failingAll.remove(entry); }

        /** The next call of {@code entry} reaches the rows, then fails with {@code cause}: its answer is lost. */
        void loseNext(String entry, Throwable cause) { losing.put(entry, cause); }

        /** The next call of {@code entry} throws {@code thrown} instead of answering, the rows untouched. */
        void throwNext(String entry, RuntimeException thrown) { throwing.put(entry, thrown); }

        /** How many calls of {@code entry} were made. */
        long count(String entry) { return calls.stream().filter(entry::equals).count(); }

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
            RuntimeException thrown = throwing.remove(entry);
            if (thrown != null) throw thrown;
            Throwable cause = failing.remove(entry);
            if (cause == null) cause = failingAll.get(entry);
            if (cause != null) return Future.failedFuture(cause);
            Throwable lost = losing.remove(entry);
            if (lost != null) return call.get().transform(reached -> Future.failedFuture(lost));
            if (answeringLater.remove(entry) != null) {
                Future<T> reached = call.get();
                Promise<T> answer = Promise.promise();
                waiting.put(entry, () -> reached.onComplete(answer));
                return answer.future();
            }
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
        @Override public Future<Completion> completeAndTakeNext(long seq, String flow, String partitionKey, int attempts, String workerId, Duration lease) {
            return gated("take", () -> rows.completeAndTakeNext(seq, flow, partitionKey, attempts, workerId, lease)).onSuccess(c -> c.next().ifPresent(handedOut::add));
        }
        @Override public Future<Boolean> renew(long seq, int attempts, Duration lease) { return rows.renew(seq, attempts, lease); }
        @Override public Future<Renewal> renewRow(long seq, int attempts, Duration lease) { return rows.renewRow(seq, attempts, lease); }
        @Override public Future<Boolean> defer(long seq, int attempts, Duration delay) { return gated("defer", () -> rows.defer(seq, attempts, delay)); }
        @Override public Future<Boolean> stop(long seq, int attempts, Parked failure) { return gated("stop", () -> rows.stop(seq, attempts, failure)); }
        @Override public Future<Page<Stopped>> stopped(Optional<String> after, int limit) { return rows.stopped(after, limit); }
        @Override public Future<Boolean> hold(long seq, int attempts) { return gated("hold", () -> rows.hold(seq, attempts)); }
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
        return worker(maxChain, retries, steps, RETRY, TICK);
    }

    /**
     * {@link #worker(int, int, List)} with its retries {@code retry} apart and a claim every {@code tick}, over {@link #timer} and
     * {@link #fence}.
     */
    FlowWorker worker(int maxChain, int retries, List<Map<String, Object>> steps, Duration retry, Duration tick) {
        return worker(maxChain, retries, steps, retry, tick, null);
    }

    FlowWorker worker(int maxChain, int retries, List<Map<String, Object>> steps, Duration retry, Duration tick, StepVisitsTest.History history) {
        Map<String, Object> doc = FlowWorkerTest.flow(2, steps);
        doc.put("id", "orders");
        Runtime runtime = new Runtime(rt.clock(), timer, rt.ids(), rt.blobs(), rt.hasher(), Map.of());
        var builder = new FlowBuilder(runtime, List.of(gate, failFirst, refuse), List.of(BuiltInStepsTest.HEADERS), Map.of());
        if (history != null) builder.visits(history, history.ids);
        FlowWorker w = builder
                .recording(store, Meter.system()).queue(queue).dlq(dlq).workers(workers).fence(fence::get)
                .retries(new RetryPolicy(retries, retry, retry, 1.0))
                .worker(FlowDefinition.from(doc), Path.of(""), NODE, new WorkerPolicy(LEASE, tick, maxChain));
        built.add(w);
        return w;
    }

    /** The fake runtime's timer, refusing each schedule of a delay {@linkplain #refuse given} once, with a throw of its own. */
    static final class Refusing implements Timer {
        final Timer inner;
        final Set<Duration> refusing = ConcurrentHashMap.newKeySet();
        final List<IllegalStateException> refused = new CopyOnWriteArrayList<>();
        final Map<Duration, Runnable> after = new ConcurrentHashMap<>();

        Refusing(Timer inner) { this.inner = inner; }

        void refuse(Duration... delays) { refusing.addAll(List.of(delays)); }

        /** Runs {@code then} once, right after the next schedule of {@code delay} is accepted, on the thread that scheduled it. */
        void afterSchedule(Duration delay, Runnable then) { after.put(delay, then); }

        @Override public Cancellable schedule(Duration delay, Runnable task) {
            if (refusing.remove(delay)) {
                IllegalStateException thrown = new IllegalStateException("the schedule of " + delay + " refused by the test");
                refused.add(thrown);
                throw thrown;
            }
            Cancellable scheduled = inner.schedule(delay, task);
            Runnable then = after.remove(delay);
            if (then != null) then.run();
            return scheduled;
        }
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

    /** The WARNINGs of a settle's first failed or withheld try. */
    List<String> resendWarnings() {
        return logs.at(Level.WARNING, "sent again under the same attempt");
    }

    /** The WARNINGs of a settle given up with its window. */
    List<String> giveUpWarnings() {
        return logs.at(Level.WARNING, "and is left to its lease (" + LEASE + ")");
    }

    /** Moves the clock a second at a time past a settle's window of two leases. */
    void passWindow() {
        for (long s = 0; s <= LEASE.multipliedBy(2).toSeconds(); s++) rt.clock().advance(Duration.ofSeconds(1));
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
     * An unkeyed item's complete fails once (the batch backlog was full) on its only hand-out the bound allows. The worker keeps
     * the item and sends the same complete again under the same token a second later; it lands. Two leases on, the step ran once,
     * the row was handed out once and nothing was parked: the delivered message is neither run again nor parked as past its attempts.
     */
    @Test
    void aFailedCompleteIsSentAgainAndTheDeliveredMessageIsNeitherRunAgainNorParked() {
        queued(null);
        queue.failNext("unkeyed", new OverloadedException(8192));
        FlowWorker w = worker(5, 0, List.of(RunGate.STEP));
        gate.open();
        w.start();
        until(() -> w.unsettled() == 0 || !resendWarnings().isEmpty(), () -> "the complete failed: " + queue.calls);
        assertEquals(1, w.unsettled(), "the item is kept while its complete is sent again: " + logs.all());

        rt.clock().advance(Duration.ofSeconds(1));
        until(() -> rows.size() == 0 && w.unsettled() == 0, () -> "the complete sent again landed: " + queue.calls);
        passLeases(2);

        assertEquals(1, gate.entered(), "the step ran once");
        assertEquals(1, queue.handedOut.size(), "handed out once: " + queue.handedOut);
        assertEquals(List.of(), dlq.list(Optional.empty(), Page.MAX_LIMIT).await().items(), "nothing parked");
        assertEquals(0, w.staleSettles());
        assertEquals(1, w.resentSettles(), "one try sent after the failed one");
    }

    /**
     * A complete that fails on every try for the whole window of two leases is given up: the item is left to its lease, nine tries
     * sent, one WARNING at the first failure and one at the give-up. Its lease ran out long before, so the worker's next claim — here
     * its lease-end wake, the tick being an hour — takes it again, with attempt 2 and one doubt, and it runs a second time.
     */
    @Test
    void aCompleteThatFailsPastItsWindowIsLeftToItsLeaseAndRunsAgain() {
        queued(null);
        queue.failAll("unkeyed", new IllegalStateException("the batch statement failed"));
        var history = new StepVisitsTest.History();
        FlowWorker w = worker(5, 3, List.of(RunGate.STEP), RETRY, Duration.ofHours(1), history);
        gate.open();
        w.start();
        until(() -> resendWarnings().size() == 1, () -> "the complete failed: " + queue.calls);

        passWindow();
        until(() -> w.unsettled() == 0, () -> "given up: " + queue.calls);
        assertEquals(9, queue.count("unkeyed"), "nine tries within two leases of 30 s: " + queue.calls);
        assertEquals(8, w.resentSettles());
        assertEquals(1, resendWarnings().size(), logs.all().toString());
        assertEquals(1, giveUpWarnings().size(), logs.all().toString());
        queue.stopFailing("unkeyed");

        passLeases(1);
        until(() -> rows.size() == 0 && w.unsettled() == 0, () -> "the rerun completed: " + queue.calls);
        assertEquals(2, queue.handedOut.size(), queue.handedOut.toString());
        WorkQueue.Item again = queue.handedOut.get(1);
        assertEquals(List.of(2, 1), List.of(again.attempts(), again.doubts()), "attempt 2, one doubt: " + again);
        assertEquals(2, gate.entered(), "it ran again");
        assertEquals(List.of(1, 2), history.starts.stream().map(start -> start.attempt()).toList());
        assertEquals(2L, history.starts.stream().map(start -> start.id()).distinct().count());
        assertEquals(List.of("returned", "returned"), history.terminals.stream().map(terminal -> terminal.outcome()).toList());
    }

    /**
     * A fast path that fails on every try for its whole window is given up. A try that landed unseen may have leased the key's next
     * row here, so the key goes back to the claim: the chain's end claims at once, the tick being an hour.
     */
    @Test
    void aFastPathGivenUpClaimsAtItsChainsEnd() {
        queued("K");
        queued("K");
        queue.failAll("take", new IllegalStateException("the database is away"));
        FlowWorker w = worker(5, 3, List.of(RunGate.STEP), RETRY, Duration.ofHours(1));
        gate.open();
        w.start();
        until(() -> resendWarnings().size() == 1, () -> "the fast path failed: " + queue.calls);
        long claims = queue.count("claim");

        passWindow();
        until(() -> giveUpWarnings().size() == 1, () -> "given up: " + logs.all());
        until(() -> queue.count("claim") > claims, () -> "the chain's end claims: " + queue.calls);
    }

    /**
     * A complete whose answer is lost after it landed: the try sent again finds the row gone and answers stale, logged at INFO and
     * not counted as a stale settle. The message ran once.
     */
    @Test
    void aCompleteWhoseAnswerWasLostIsSentAgainAndItsStaleAnswerIsNotCounted() {
        String id = queued(null);
        queue.loseNext("unkeyed", new IllegalStateException("the connection was lost before the answer"));
        FlowWorker w = worker(5);
        w.start();
        until(() -> resendWarnings().size() == 1, () -> "the complete's answer was lost: " + queue.calls);
        assertEquals(0, rows.size(), "the lost complete landed");
        assertEquals(1, w.unsettled());

        rt.clock().advance(Duration.ofSeconds(1));
        until(() -> w.unsettled() == 0, () -> "the try sent again answered: " + queue.calls);
        assertEquals(0, w.staleSettles(), "an echo of its own landed send is not stale");
        assertEquals(1, w.resentSettles());
        List<String> echo = logs.at(Level.INFO, "an earlier send may have landed");
        assertEquals(1, echo.size(), logs.all().toString());
        assertTrue(echo.get(0).contains(id), echo.get(0));
        passLeases(1);
        assertEquals(1, gate.entered(), "the message ran once");
        assertEquals(1, queue.handedOut.size(), queue.handedOut.toString());
    }

    /** A keyed item's plain complete (the chain's bound 0) fails once: it is sent again a second later and lands; the message ran once. */
    @Test
    void aFailedKeyedCompleteIsSentAgain() {
        queued("K");
        queue.failNext("row", new IllegalStateException("the statement failed"));
        FlowWorker w = worker(0);
        w.start();
        until(() -> resendWarnings().size() == 1, () -> "the complete failed: " + queue.calls);

        rt.clock().advance(Duration.ofSeconds(1));
        until(() -> rows.size() == 0 && w.unsettled() == 0, () -> "the complete sent again landed: " + queue.calls);
        passLeases(1);
        assertEquals(1, gate.entered(), "the message ran once");
        assertEquals(1, queue.handedOut.size());
        assertEquals(List.of(0L, 1L), List.of(w.staleSettles(), w.resentSettles()));
    }

    /**
     * A fast path that fails once, the rows untouched, is sent again as the same call: it completes the item and takes the key's next
     * one, which runs in the same chain, once.
     */
    @Test
    void aFailedFastPathIsSentAgainAsTheSameCallAndTakesTheKeysNextItem() {
        queued("K");
        queued("K");
        queue.failNext("take", new IllegalStateException("the statement failed"));
        FlowWorker w = worker(5);
        w.start();
        until(() -> resendWarnings().size() == 1, () -> "the fast path failed: " + queue.calls);

        rt.clock().advance(Duration.ofSeconds(1));
        until(() -> rows.size() == 0 && w.unsettled() == 0, () -> "both items ran and completed: " + queue.calls);
        assertEquals(List.of("claim", "take", "take", "take"), queue.calls.subList(0, 4), "sent again as a fast path, which took the next item");
        assertEquals(List.of(1, 1), queue.handedOut.stream().map(WorkQueue.Item::attempts).toList(), "each handed out once: " + queue.handedOut);
        assertEquals(2, gate.entered(), "each message ran once");
        assertEquals(0, w.staleSettles());
    }

    /**
     * A fast path whose answer is lost after it landed: it completed the item and leased the key's next row to this worker unseen.
     * Sent again, it answers that same hand-out, which runs at once at its first attempt: with no retries (a bound of one hand-out)
     * it runs once and is never parked.
     */
    @Test
    void aFastPathWhoseAnswerWasLostRunsTheItemItTookOnceAtABoundOfOne() {
        queued("K");
        String next = queued("K");
        queue.loseNext("take", new IllegalStateException("the connection was lost before the answer"));
        FlowWorker w = worker(5, 0, List.of(RunGate.STEP), RETRY, Duration.ofHours(1));
        gate.open();
        w.start();
        until(() -> resendWarnings().size() == 1, () -> "the fast path's answer was lost: " + queue.calls);
        assertEquals(1, rows.size(), "the lost fast path completed the first item and leased the next");

        rt.clock().advance(Duration.ofSeconds(1));
        until(() -> rows.size() == 0 && w.unsettled() == 0, () -> "the next item ran in the chain: " + queue.calls);
        assertEquals(List.of("claim", "take", "take", "take"), queue.calls.subList(0, 4), "the same call sent again; then the next item's own fast path");
        assertEquals(2, gate.entered(), "each message ran once");
        WorkQueue.Item taken = queue.handedOut.getLast();
        assertEquals(List.of(next, 1, 0), List.of(taken.messageId(), taken.attempts(), taken.doubts()), "its first hand-out, not counted again: " + taken);
        assertEquals(Optional.empty(), dlq.get(next).await(), "never parked");
        assertEquals(List.of(0L, 1L), List.of(w.staleSettles(), w.resentSettles()));
    }

    /**
     * A fast path whose answer is lost after it landed, and whose next item is held before the call is sent again: that call answers
     * stale, logged at INFO and not counted. The key goes back to the claim at the chain's end, and the lease-end wake claims once
     * more, for an earlier send may have leased a row to this worker unseen.
     */
    @Test
    void aStaleAnswerToAFastPathSentAgainIsNotCounted() {
        queued("K");
        queued("K");
        queue.loseNext("take", new IllegalStateException("the connection was lost before the answer"));
        FlowWorker w = worker(5, 3, List.of(RunGate.STEP), RETRY, Duration.ofHours(1));
        gate.open();
        w.start();
        until(() -> resendWarnings().size() == 1, () -> "the fast path's answer was lost: " + queue.calls);
        WorkQueue.Item leased = rows.snapshot().getFirst();
        assertTrue(rows.hold(leased.seq(), leased.attempts()).await(), "fixture: the next item held before the call is sent again");

        rt.clock().advance(Duration.ofSeconds(1));
        until(() -> w.unsettled() == 0, () -> "the call sent again answered: " + queue.calls);
        assertEquals(2, queue.count("take"), queue.calls.toString());
        assertEquals(List.of(0L, 1L), List.of(w.staleSettles(), w.resentSettles()), "the stale answer to a call sent again is not counted");
        assertEquals(1, logs.at(Level.INFO, "an earlier send may have landed").size(), logs.all().toString());
        assertEquals(1, gate.entered(), "the held item did not run");
        until(() -> queue.count("claim") == 2, () -> "the chain's end claims, the key back with the claim: " + queue.calls);

        rt.clock().advance(LEASE);
        until(() -> queue.count("claim") == 3, () -> "the lease-end wake claims, an earlier send may have leased a row here: " + queue.calls);
    }

    /**
     * The item a fast path sent again takes is leased from that call's send: its answer, withheld while the clock passes a lease,
     * hands out an item whose lease has run out, and its completion is logged as late.
     */
    @Test
    void anItemTakenByAFastPathSentAgainIsLeasedFromThatCallsSend() {
        queued("K");
        String next = queued("K");
        queue.loseNext("take", new IllegalStateException("the connection was lost before the answer"));
        FlowWorker w = worker(5, 3, List.of(RunGate.STEP), RETRY, Duration.ofHours(1));
        gate.open();
        w.start();
        until(() -> resendWarnings().size() == 1, () -> "the fast path's answer was lost: " + queue.calls);
        queue.answerLater("take");
        rt.clock().advance(Duration.ofSeconds(1));
        until(() -> queue.holding("take"), () -> "the call sent again reached the rows: " + queue.calls);

        rt.clock().advance(LEASE.plusSeconds(1));
        queue.release("take");
        until(() -> rows.size() == 0 && w.unsettled() == 0, () -> "the next item ran in the chain: " + queue.calls);
        assertEquals(2, gate.entered(), "each message ran once");
        assertEquals(1, lateWarnings().stream().filter(l -> l.contains("message " + next + " ")).count(), "the taken item was late: " + logs.all());
    }

    /**
     * A redeploy between a lost fast-path answer and the call sent again: W1 is stopped, and W2, started for the same flow on the same
     * node, claims on every tick while the item W1's fast path leased runs out its lease; those claims skip it. Once the call sent
     * again gets through, the stopped W1 runs that item, at its first attempt, completes it plainly and ends its chain.
     */
    @Test
    void aWorkerStoppedBeforeItsFastPathIsSentAgainRunsTheItemItTookWhileANewWorkerSkipsIt() {
        queued("K");
        String next = queued("K");
        queue.loseNext("take", new IllegalStateException("the connection was lost before the answer"));
        FlowWorker w1 = worker(5);
        w1.start();
        until(() -> resendWarnings().size() == 1, () -> "the fast path's answer was lost: " + queue.calls);
        queue.failAll("take", new IllegalStateException("the database is away"));
        w1.stop();
        FlowWorker w2 = worker(5);
        w2.start();

        for (int s = 0; s <= LEASE.toSeconds() + 1; s++) rt.clock().advance(Duration.ofSeconds(1));   // past the next item's lease, a claim each second
        until(() -> queue.count("claim") > LEASE.toSeconds(), () -> "W2's claims: " + queue.calls);
        assertEquals(1, queue.handedOut.size(), "W2's claims skip the item W1's fast path took: " + queue.handedOut);

        queue.stopFailing("take");
        for (int s = 0; s < LEASE.dividedBy(3).toSeconds() && w1.unsettled() > 0; s++) rt.clock().advance(Duration.ofSeconds(1));
        until(() -> rows.size() == 0 && w1.unsettled() == 0, () -> "W1 ran the item its fast path took: " + queue.calls);
        assertEquals(2, gate.entered(), "each message ran once");
        WorkQueue.Item taken = queue.handedOut.getLast();
        assertEquals(List.of(next, 1), List.of(taken.messageId(), taken.attempts()), "its first hand-out: " + taken);
        List<String> after = queue.calls.subList(queue.calls.lastIndexOf("take") + 1, queue.calls.size());
        assertEquals(List.of("row"), after.stream().filter(c -> !c.equals("claim")).toList(), "the stopped worker completes it plainly, taking nothing: " + queue.calls);
        assertEquals(0, w1.staleSettles());
    }

    /**
     * A defer whose answer is lost after it landed, with a retry delay no longer than the wait before the try sent again: that try
     * answers false (the row has no holder now), logged at INFO and not counted. Once the settle ended, the worker claims the due
     * retry itself, with no tick and no clock move, and it runs once.
     */
    @Test
    void aDeferWhoseAnswerWasLostIsClaimedAtTheChainsEndAndRunsOnce() {
        queued(null);
        queue.loseNext("defer", new IllegalStateException("the connection was lost before the answer"));
        FlowWorker w = worker(5, 1, List.of(FAIL_FIRST), Duration.ofSeconds(1), Duration.ofHours(1));
        w.start();
        until(() -> resendWarnings().size() == 1, () -> "the defer's answer was lost: " + queue.calls);

        rt.clock().advance(Duration.ofSeconds(1));
        until(() -> rows.size() == 0 && w.unsettled() == 0, () -> "the retry was claimed and ran: " + queue.calls);
        assertEquals(List.of(1, 2), queue.handedOut.stream().map(WorkQueue.Item::attempts).toList(), queue.handedOut.toString());
        assertEquals(2, queue.count("defer"), "the defer sent twice: " + queue.calls);
        assertEquals(0, w.staleSettles());
        assertEquals(1, logs.at(Level.INFO, "an earlier send may have landed").size(), logs.all().toString());
    }

    /**
     * A defer whose answer is lost after it landed, with a retry delay longer than the wait before the try sent again: that try
     * answers false, and the claim at the chain's end finds the row not yet due. The lost try's due — its failure plus the delay —
     * is kept for the retry wake, so the worker claims the row when it is due, with no tick, and it runs once more.
     */
    @Test
    void aDeferWhoseAnswerWasLostIsClaimedAtItsDueByTheRetryWake() {
        queued(null);
        queue.loseNext("defer", new IllegalStateException("the connection was lost before the answer"));
        FlowWorker w = worker(5, 1, List.of(FAIL_FIRST), Duration.ofSeconds(5), Duration.ofHours(1));
        w.start();
        until(() -> resendWarnings().size() == 1, () -> "the defer's answer was lost: " + queue.calls);

        rt.clock().advance(Duration.ofSeconds(1));
        until(() -> queue.count("defer") == 2 && w.unsettled() == 0, () -> "the defer sent again answered: " + queue.calls);
        assertEquals(1, queue.handedOut.size(), "not due yet: " + queue.handedOut);
        assertEquals(1, rows.size());

        rt.clock().advance(Duration.ofSeconds(4));
        until(() -> rows.size() == 0 && w.unsettled() == 0, () -> "the retry wake claimed it at its due: " + queue.calls);
        assertEquals(List.of(1, 2), queue.handedOut.stream().map(WorkQueue.Item::attempts).toList(), queue.handedOut.toString());
        assertEquals(0, w.staleSettles());
    }

    /**
     * A defer lands at once, but its answer reaches the worker only after the item's lease ran out. The tick's claims skipped the
     * row, which the worker still held, though it was due. Once the chain lets go of the item, the worker claims at once, with no
     * clock move, and the retry runs.
     */
    @Test
    void aDeferAnsweredAfterTheLeaseRanOutIsClaimedAgainWhenTheChainLetsGo() {
        queued(null);
        queue.answerLater("defer");
        FlowWorker w = worker(5, 1, List.of(FAIL_FIRST), Duration.ofSeconds(1), TICK);
        w.start();
        until(() -> queue.holding("defer"), () -> "the defer landed, its answer held: " + queue.calls);

        passLeases(1);   // the tick claims past the lease's end: the row is due, but the worker holds it
        assertEquals(1, queue.handedOut.size(), "the held row skipped: " + queue.handedOut);

        queue.release("defer");
        until(() -> rows.size() == 0 && w.unsettled() == 0, () -> "claimed when the chain let go, and ran: " + queue.calls);
        assertEquals(List.of(1, 2), queue.handedOut.stream().map(WorkQueue.Item::attempts).toList(), queue.handedOut.toString());
    }

    /**
     * A defer's retry wake fires while the chain still holds the item: the clock reaches the due right after the wake is armed.
     * The wake's claim skips the held row and its due is gone. Once the chain lets go of the item, the worker claims at once,
     * and the retry runs.
     */
    @Test
    void aRetryWakeThatFiresBeforeTheChainLetsGoIsNotLost() {
        queued(null);
        Duration retry = Duration.ofSeconds(5);
        // The clock passes the retry wake's due as soon as the wake is armed, so the wake fires inside that schedule call,
        // before the chain lets go.
        timer.afterSchedule(retry, () -> rt.clock().advance(retry));
        FlowWorker w = worker(5, 1, List.of(FAIL_FIRST), retry, Duration.ofHours(1));
        w.start();
        until(() -> rows.size() == 0 && w.unsettled() == 0, () -> "claimed when the chain let go, and ran: " + queue.calls);
        assertEquals(List.of(1, 2), queue.handedOut.stream().map(WorkQueue.Item::attempts).toList(), queue.handedOut.toString());
    }

    /**
     * A keyed message fails for good; its stop's answer is lost after it parked the message and stopped the key. The stop sent again
     * answers false (the row is held): one DLQ row, nothing counted stale.
     */
    @Test
    void aStopWhoseAnswerWasLostParksOnce() {
        String id = queued("K");
        queue.loseNext("stop", new IllegalStateException("the connection was lost before the answer"));
        FlowWorker w = worker(5, 0, List.of(REFUSE));
        w.start();
        until(() -> resendWarnings().size() == 1, () -> "the stop's answer was lost: " + queue.calls);

        rt.clock().advance(Duration.ofSeconds(1));
        until(() -> w.unsettled() == 0, () -> "the stop sent again answered: " + queue.calls);
        List<Parked> parked = dlq.list(Optional.empty(), Page.MAX_LIMIT).await().items();
        assertEquals(1, parked.size(), parked.toString());
        assertEquals(id, parked.get(0).messageId());
        assertEquals(1, rows.stopped(Optional.empty(), 10).await().items().size(), "the key stopped");
        assertEquals(List.of(0L, 1L), List.of(w.staleSettles(), w.resentSettles()));
    }

    /**
     * The node's fence closes as the run ends: the complete is withheld, nothing sent while it stays closed. It reopens within the
     * window; the next try lands and the message ran once.
     */
    @Test
    void aCompleteWithheldByAClosedFenceIsSentOnceTheFenceReopens() {
        queued(null);
        FlowWorker w = worker(5, 3, List.of(RunGate.STEP));
        w.start();
        until(() -> gate.entered() == 1, () -> "the run entered the gate: " + queue.calls);
        fence.set(false);
        gate.runs().get(0).release();
        until(() -> resendWarnings().size() == 1, () -> "the complete withheld: " + queue.calls);

        for (int s = 0; s < 20; s++) rt.clock().advance(Duration.ofSeconds(1));
        assertEquals(0, queue.count("unkeyed"), "nothing sent under the closed fence: " + queue.calls);
        assertEquals(1, w.unsettled());

        fence.set(true);
        for (int s = 0; s < 10 && w.unsettled() > 0; s++) rt.clock().advance(Duration.ofSeconds(1));
        until(() -> rows.size() == 0 && w.unsettled() == 0, () -> "the complete landed: " + queue.calls);
        assertEquals(1, queue.count("unkeyed"), queue.calls.toString());
        assertEquals(1, w.resentSettles());
        assertEquals(1, gate.entered(), "the message ran once");
    }

    /**
     * The node closes past its drain before the complete fails: the settle is given up at once, with no try armed after it — the
     * timer would refuse one. The item leaves the running ones, the round fails with the complete's failure, and nothing was sent
     * again.
     */
    @Test
    void aCompleteThatFailsOnceTheNodeClosesIsGivenUpAtOnce() {
        queued(null);
        IllegalStateException failed = new IllegalStateException("the batch statement failed");
        queue.failNext("unkeyed", failed);
        timer.refuse(Duration.ofSeconds(1));   // a try armed after the failed one would end the round with the timer's throw
        FlowWorker w = worker(5, 3, List.of(RunGate.STEP), RETRY, Duration.ofHours(1));
        workers.closing();
        gate.open();

        Future<Integer> round = w.poll();
        until(round::isComplete, () -> "the round ended: " + queue.calls);
        assertTrue(round.failed());
        assertSame(failed, round.cause());
        assertEquals(0, w.unsettled());
        assertEquals(List.of(), resendWarnings(), "no try armed: " + logs.all());

        rt.clock().advance(Duration.ofSeconds(1));
        assertEquals(1, queue.count("unkeyed"), "sent once: " + queue.calls);
        assertEquals(0, w.resentSettles());
    }

    /**
     * The complete fails and its next try is armed; the node then closes past its drain. The armed try is dropped and the settle given
     * up with the complete's failure, as at its window's end: the item leaves the running ones with the give-up's WARNING, and when the
     * try's second comes nothing is sent.
     */
    @Test
    void aTryArmedWhenTheNodeClosesIsDroppedAndTheSettleGivenUp() {
        queued(null);
        queue.failNext("unkeyed", new IllegalStateException("the batch statement failed"));
        FlowWorker w = worker(5, 3, List.of(RunGate.STEP), RETRY, Duration.ofHours(1));
        gate.open();
        w.start();
        until(() -> resendWarnings().size() == 1, () -> "the complete failed: " + queue.calls);
        assertEquals(1, w.unsettled(), "the item is kept while its next try is armed");
        assertEquals(List.of(), giveUpWarnings());

        workers.closing();
        until(() -> w.unsettled() == 0, () -> "given up: " + queue.calls);
        List<String> gaveUp = giveUpWarnings();
        assertEquals(1, gaveUp.size(), logs.all().toString());
        assertTrue(gaveUp.get(0).contains("the batch statement failed"), gaveUp.get(0));

        rt.clock().advance(Duration.ofSeconds(1));
        assertEquals(1, queue.count("unkeyed"), "the armed try was not sent: " + queue.calls);
        assertEquals(0, w.resentSettles());
    }

    /**
     * The complete fails and the timer refuses to arm the try after it: the settle is given up at once. The item leaves the running
     * ones, the round fails with the timer's throw, and the item is claimed again at its lease end.
     */
    @Test
    void aTimerThatRefusesTheNextTryGivesTheSettleUp() throws Exception {
        queued(null);
        IllegalStateException failed = new IllegalStateException("the batch statement failed");
        queue.failNext("unkeyed", failed);
        timer.refuse(Duration.ofSeconds(1));
        FlowWorker w = worker(5, 3, List.of(RunGate.STEP), RETRY, Duration.ofHours(1));
        gate.open();

        Future<Integer> round = w.poll();
        until(round::isComplete, () -> "the round ended: " + queue.calls);
        assertTrue(round.failed());
        assertSame(timer.refused.get(0), round.cause(), "the timer's throw");
        assertTrue(List.of(round.cause().getSuppressed()).contains(failed), "the try's failure carried on it");
        assertEquals(0, w.unsettled());

        passLeases(1);
        until(() -> rows.size() == 0 && w.unsettled() == 0, () -> "claimed at its lease end and ran: " + queue.calls);
        assertEquals(2, gate.entered());
    }

    /**
     * The complete throws instead of answering and the timer refuses both the try after it and the lease-end wake: the settle is given
     * up, the item leaves the running ones, and the round fails with the first refusal, the second suppressed on it, never escaping.
     */
    @Test
    void aThrowingCompleteUnderARefusingTimerEndsTheRound() throws Exception {
        queued(null);
        IllegalStateException thrown = new IllegalStateException("the queue threw");
        queue.throwNext("unkeyed", thrown);
        timer.refuse(Duration.ofSeconds(1), LEASE);
        FlowWorker w = worker(5, 3, List.of(RunGate.STEP), RETRY, Duration.ofHours(1));
        gate.open();

        Future<Integer> round = w.poll();
        until(round::isComplete, () -> "the round ended: " + queue.calls);
        assertTrue(round.failed());
        assertEquals(2, timer.refused.size(), timer.refused.toString());
        assertSame(timer.refused.get(0), round.cause());
        assertEquals(List.of(thrown, timer.refused.get(1)), List.of(round.cause().getSuppressed()));
        assertEquals(0, w.unsettled());
    }
}
