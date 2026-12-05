package dev.rail8.runtime.deploy;

import dev.rail8.core.queue.InMemoryWorkQueue;
import dev.rail8.core.queue.WorkQueue;
import io.vertx.core.Future;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;

/**
 * An {@link InMemoryWorkQueue} that records who asked it what: every claim as {@code "<workerId> <flow>"} and every enqueue as
 * the flow it was enqueued for. A worker that polls — on its timer tick, after an accepted message — shows up here as a claim.
 *
 * <p>P1-09d2b: also the message id of every item a claim handed out, the renewals, and every {@code hasItems} call as
 * {@code "<flow> rows=<n>"} with the rows of that flow at the call; {@link #afterFirstHasItems} runs a hook once, right after
 * the first {@code hasItems(flow)} computed its answer and before that answer is returned: what the hook queues arrived after
 * the check.
 */
public final class CountingQueue implements WorkQueue {

    private final InMemoryWorkQueue inner;
    private final List<String> claims = new CopyOnWriteArrayList<>();
    /** The thread of every claim, in order: a worker's follow-up claim runs on the thread of the claim it follows (in-memory: inline). */
    private final List<Thread> claimers = new CopyOnWriteArrayList<>();
    private final List<String> enqueued = new CopyOnWriteArrayList<>();
    private final List<String> claimed = new CopyOnWriteArrayList<>();
    /** The seq of every row handed out and not yet answered by a complete, defer, stop or hold. */
    private final java.util.Set<Long> out = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final List<String> hasItemsCalls = new CopyOnWriteArrayList<>();
    private final java.util.Map<String, Runnable> afterFirstHasItems = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicInteger renews = new java.util.concurrent.atomic.AtomicInteger();
    private volatile Throwable hasItemsFailure;
    private final java.util.Map<String, Throwable> hasItemsFailures = new java.util.concurrent.ConcurrentHashMap<>();

    private final Clock clock;
    private final List<java.time.Instant> deferredAt = new CopyOnWriteArrayList<>();

    public CountingQueue(Clock clock) {
        this.inner = new InMemoryWorkQueue(clock);
        this.clock = clock;
    }

    /** The clock at every defer the queue answered true (CORE-14a), in order. */
    public List<java.time.Instant> deferredAt() { return List.copyOf(deferredAt); }

    /** Every claim so far, as {@code "<workerId> <flow>"}. */
    public List<String> claims() { return List.copyOf(claims); }

    /**
     * Whether no claim can still land from another thread: every thread but the caller's that claimed has ended. A worker's poll
     * after an item (FlowWorker: at the end of the item's virtual thread) and the follow-up it may have asked for run on that thread,
     * so once it ended every claim it makes is counted; a tick's poll runs on the thread advancing the clock.
     */
    public boolean claimsSettled() {
        Thread self = Thread.currentThread();
        return claimers.stream().allMatch(t -> t == self || !t.isAlive());
    }

    /**
     * Whether every row handed out was answered: completed, deferred, stopped or held. While one is not, its run may still be going
     * on its own thread, and a clock moved then may pass that run's time limit.
     */
    public boolean runsSettled() { return out.isEmpty(); }

    /**
     * The message ids of the runs that may still be going: the rows handed out and not yet answered by a complete, defer, stop or
     * hold, and the rows under a live lease that are not held (a claim leases its rows before it records them here).
     */
    public java.util.Set<String> unanswered() {
        java.util.Set<Long> held = inner.held(Optional.empty(), 500).result().items().stream().map(h -> h.item().seq())
                .collect(java.util.stream.Collectors.toSet());
        inner.stopped(Optional.empty(), 500).result().items().forEach(s -> held.add(s.item().seq()));
        return inner.snapshot().stream()
                .filter(i -> out.contains(i.seq()) || inner.leaseHolder(i.seq()).isPresent() && !held.contains(i.seq()))
                .map(Item::messageId).collect(java.util.stream.Collectors.toSet());
    }

    /** The items queued and not completed (FIX-30: an item completed by its own success leaves none). */
    public int size() { return inner.size(); }

    /** The flow of every enqueue so far. */
    public List<String> enqueued() { return List.copyOf(enqueued); }

    /** The message id of every item a claim handed out, in order: an item claimed twice shows twice. */
    public List<String> claimedIds() { return List.copyOf(claimed); }

    /** The renew calls so far. */
    public int renews() { return renews.get(); }

    /** Every hasItems call, as {@code "<flow> rows=<n>"}: the rows of that flow (queued, leased, held or stopped) when it was asked. */
    public List<String> hasItemsCalls() { return List.copyOf(hasItemsCalls); }

    /** Every row queued, in seq order (leased, held or neither). */
    public List<Item> rows() { return inner.snapshot(); }

    /**
     * Every row queued, in seq order, as {@code "<message id> (seq <n>): attempts <n>, doubts <n>, <state>"}, the state one of
     * {@code stopped}, {@code held}, {@code leased to <worker>} (a live lease) or {@code not leased} (never handed out, its lease
     * ran out, or deferred): what a failure names when a row is left.
     */
    public List<String> describeRows() {
        java.util.Set<Long> held = inner.held(Optional.empty(), 500).result().items().stream().map(h -> h.item().seq())
                .collect(java.util.stream.Collectors.toSet());
        java.util.Set<Long> stopped = inner.stopped(Optional.empty(), 500).result().items().stream().map(s -> s.item().seq())
                .collect(java.util.stream.Collectors.toSet());
        return inner.snapshot().stream().map(i -> i.messageId() + " (seq " + i.seq() + "): attempts " + i.attempts() + ", doubts " + i.doubts() + ", "
                + (stopped.contains(i.seq()) ? "stopped" : held.contains(i.seq()) ? "held"
                        : inner.leaseHolder(i.seq()).map(w -> "leased to " + w).orElse("not leased"))).toList();
    }

    /** Runs {@code hook} once, right after the first hasItems({@code flow}) from now on computed its answer, before it returns it. */
    public void afterFirstHasItems(String flow, Runnable hook) { afterFirstHasItems.put(flow, hook); }

    @Override
    public Future<Void> enqueue(String messageId, String flow, int step, String partitionKey) {
        enqueued.add(flow);
        return inner.enqueue(messageId, flow, step, partitionKey);
    }

    @Override
    public Future<List<Item>> claim(String workerId, String flow, int max, Duration lease, Supplier<Set<Long>> holding) {
        claimers.add(Thread.currentThread());
        claims.add(workerId + " " + flow);
        Future<List<Item>> items = inner.claim(workerId, flow, max, lease, holding);
        items.onSuccess(taken -> taken.forEach(i -> {   // in-memory: already complete, runs here
            claimed.add(i.messageId());
            out.add(i.seq());
        }));
        return items;
    }

    @Override public Future<Boolean> complete(long seq, int attempts) { return answered(seq, inner.complete(seq, attempts)); }

    @Override public Future<Completion> completeAndTakeNext(long seq, String flow, String partitionKey, int attempts, String workerId, Duration lease) {
        return inner.completeAndTakeNext(seq, flow, partitionKey, attempts, workerId, lease).onSuccess(c -> {
            if (c.completed()) out.remove(seq);
            c.next().ifPresent(i -> out.add(i.seq()));
        });
    }

    /** {@code answer}, after row {@code seq} left the rows handed out when the queue answered true. */
    private Future<Boolean> answered(long seq, Future<Boolean> answer) {
        return answer.onSuccess(done -> {
            if (done) out.remove(seq);
        });
    }

    /**
     * Removes row {@code seq} whatever its state, as its holder would (Q-1, D-074: a complete is fenced by the attempts, and a held
     * row leaves only through release, claim, complete): a held row is released, a row without a holder (never handed out, or
     * released) is claimed (it must be the first eligible row of its flow), then the current token completes it. Throws when the
     * row is not removed.
     */
    public void drop(long seq) {
        inner.release(seq).await();
        Item row = inner.snapshot().stream().filter(i -> i.seq() == seq).findFirst().orElseThrow(() -> new IllegalStateException("no row " + seq));
        int token = row.attempts();
        if (inner.leaseHolder(seq).isEmpty()) {
            List<Item> got = inner.claim("drop", row.flow(), 1, Duration.ofSeconds(1)).await();
            token = got.stream().filter(i -> i.seq() == seq).findFirst().orElseThrow(() -> new IllegalStateException("row " + seq + " not claimable: " + got)).attempts();
        }
        if (!inner.complete(seq, token).await()) throw new IllegalStateException("row " + seq + " not removed at attempts " + token);
    }

    @Override public Future<Boolean> renew(long seq, int attempts, Duration lease) {
        renews.incrementAndGet();
        return inner.renew(seq, attempts, lease);
    }

    /** The in-memory queue's defer (CORE-14a P3); one it answered true recorded with the clock at the call. */
    @Override public Future<Boolean> defer(long seq, int attempts, Duration delay) {
        java.time.Instant at = clock.instant();
        return answered(seq, inner.defer(seq, attempts, delay).onSuccess(deferred -> {
            if (deferred) deferredAt.add(at);
        }));
    }

    @Override public Future<Boolean> stop(long seq, int attempts, dev.rail8.core.dlq.Parked failure) { return answered(seq, inner.stop(seq, attempts, failure)); }

    @Override public Future<dev.rail8.core.record.Page<Stopped>> stopped(Optional<String> after, int limit) { return inner.stopped(after, limit); }

    @Override public Future<Boolean> hold(long seq, int attempts) { return answered(seq, inner.hold(seq, attempts)); }

    @Override public Future<dev.rail8.core.record.Page<Held>> held(Optional<String> after, int limit) { return inner.held(after, limit); }

    @Override public Future<Boolean> release(long seq) { return inner.release(seq); }

    /** From now on every {@link #hasItems} call (still recorded) fails with {@code failure}; {@code null} answers again. */
    public void failHasItems(Throwable failure) { hasItemsFailure = failure; }

    /**
     * FIX-173: from now on every {@link #hasItems}({@code flow}) call (still recorded) fails with {@code failure}, whatever
     * {@link #failHasItems(Throwable)} says; {@code null} drops this flow's failure (the queue-wide one applies again).
     */
    public void failHasItems(String flow, Throwable failure) {
        if (failure == null) hasItemsFailures.remove(flow);
        else hasItemsFailures.put(flow, failure);
    }

    @Override public Future<Boolean> hasItems(String flow) {
        hasItemsCalls.add(flow + " rows=" + inner.snapshot().stream().filter(i -> i.flow().equals(flow)).count());
        Throwable failure = hasItemsFailures.getOrDefault(flow, hasItemsFailure);
        Future<Boolean> answer = failure == null ? inner.hasItems(flow) : Future.failedFuture(failure);
        Runnable hook = afterFirstHasItems.remove(flow);
        if (hook != null) hook.run();
        return answer;
    }
}
