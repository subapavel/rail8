package dev.rail8.core.flow;

import dev.rail8.api.BlobStore;
import dev.rail8.api.Body;
import dev.rail8.api.Envelope;
import dev.rail8.api.Fault;
import dev.rail8.api.NackException;
import dev.rail8.api.Pipeline;
import dev.rail8.api.Props;
import dev.rail8.api.StepConfig;
import dev.rail8.api.Timer;
import dev.rail8.api.Views;
import dev.rail8.core.dlq.Parked;
import dev.rail8.core.dlq.Parking;
import dev.rail8.core.node.FencedException;
import dev.rail8.core.queue.WorkQueue;
import dev.rail8.core.record.MessageStore;
import dev.rail8.core.record.Recorder;
import dev.rail8.core.record.Snapshot;
import dev.rail8.core.record.Trail;
import io.vertx.core.AsyncResult;
import io.vertx.core.Future;
import io.vertx.core.Promise;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Runs what an at-least-once {@link Delivery} accepted.
 *
 * <p><b>Claim and run.</b> A round claims the flow's due items from the {@link WorkQueue}, with at most one claim in
 * flight per worker, asking for the in-flight limit less the items it still runs. For each item it rebuilds the
 * message's ingress envelope from its {@code ingress} snapshot and the blob store: the same id, step 0, the headers,
 * props and keys, and the body by its recorded key. From the item's second claim on, the claim's attempts are set as
 * {@link Envelope#ATTEMPT}, so the step bodies of a rerun get keys of their own. The worker then runs the pipeline
 * without the ingress snapshot (the save already recorded it) on one virtual thread per item; its steps are not wrapped
 * by {@link Parking}, because a failed run is this worker's to judge. While an item runs, its lease is renewed every
 * third of {@link WorkerPolicy#lease()} on the timer, fenced by the claim's attempts, so a slow but healthy message is
 * never claimed twice at once. A renewal that fails is tried again a third of the lease later; a lease found lost is
 * logged and not renewed any more.
 *
 * <p><b>Recording.</b> The run is bound to a {@link Trail} seeded with the ingress body's key. Its step bodies are
 * persisted and its rows written when the pipeline ends, whether it succeeded or threw (an {@link Error} included), and
 * the item is settled only after the trail closed: a crash before that leaves the item to a rerun that records again.
 * What the trail could not persist or write never changes what is done with the item.
 *
 * <p><b>Cancel.</b> An item marked by an operator's cancel ({@link WorkQueue.Item#cancel()}) ends: a run of one marked at its
 * claim, or learnt before its run is registered, starts already stopped ({@link Runs#stoppedFromStart}), so its first step
 * records the cancel; a mark the lease's renewal ({@link WorkQueue#renewRow}) tells of after that stops the run that is going
 * ({@link Runs#stop}), as does one a claim tells of in the rare case where a claim returns a running item (below). Either way, and for a run stopped by a cancel taken on this node, the item is completed once
 * its run returned — after its sends settled — whatever the run did, and it is not parked, past its bound or not: before it parks
 * an item without a key, the worker asks the queue for its mark, and the queue refuses the stop of a keyed one that is marked.
 *
 * <p><b>Retries, then park.</b> The worker runs under a {@link RetryPolicy}: the flow's {@code delivery.retries}, else
 * the node's default ({@link FlowBuilder#retries}). Its count bounds the hand-outs of an item to count + 1, runs whose
 * outcome is in doubt included; a row with its own {@link WorkQueue.Item#maxAttempts()} (one an operator restarted for
 * one more attempt) uses that bound instead. A takeover of an item an earlier holder left unsettled is an attempt too,
 * and runs at once. A run that fails is a failed attempt unless it failed with a {@link FencedException}, an interrupt
 * or an {@link Error}; those leave the item to its lease. A failed attempt is parked when its failure is final (the
 * first {@link Fault} in its cause chain is a {@link NackException} that is not retryable, or a fault of kind MALFORMED
 * or INVALID) or when it was the last hand-out the bound allows: the ingress envelope is parked at step 1 with the
 * {@link Envelope#ATTEMPT} it failed at. An item without a partition key is then completed. A keyed item is parked and
 * stopped in one step ({@link WorkQueue#stop}), its partition key kept on the DLQ row: its row stays, held, the oldest of its
 * key, so the key's later items wait behind it in order until an operator retries or cancels the message, and one WARNING
 * names the message, the key and the work item. A run its time limit stopped ({@link RunStoppedException}) is a failed attempt
 * that is not final. Any other failed attempt is deferred ({@link WorkQueue#defer}) by the wait before the next retry,
 * {@code delayBefore(attempt)}, and logged at WARNING. No thread waits across the interval: the row becomes claimable at
 * its due by any node allowed to claim it, with the same message id. A defer that fails is sent again like every settle
 * (below); one that answers false is stale, like a stale complete. The worker wakes itself at the earliest
 * due it set, with one timer task, and its wake claims. It keeps at most {@value #MAX_DUES} dues; a due dropped past them
 * waits for the periodic reconciliation claim.
 *
 * <p><b>When an item is completed.</b> Only when its message is done with: the pipeline succeeded; the message of an
 * unkeyed item was parked (the DLQ row is its record, nothing is logged); or the timeline was read and holds no ingress snapshot, a message that
 * can never be rebuilt, which is logged at WARNING and completed so that it never loops. A park that fails, a failed
 * store read, a failed rebuild or an {@link Error} leaves the item to its lease, logged at WARNING with the message id
 * and the cause: the sender holds a 202 for it, so it runs again once the lease runs out. An item handed out more often
 * than its bound allows does not run again: its ingress envelope is parked at step 1 with an
 * {@link AttemptsExhaustedException} and the item is completed, or, keyed, stopped. If the timeline cannot be read, the
 * envelope cannot be rebuilt or the park fails (a keyed item's stop among them), the item is held instead (never claimed again, so it blocks its key), and one ERROR line
 * names the message, the flow, the attempts and the cause, whatever the hold answers; a hold that fails through its window
 * (below) is named in it too and leaves the item to its lease. A message without an ingress snapshot is completed as above.
 *
 * <p><b>A claim skips what the node holds.</b> A claim skips every item a worker of the flow on this node holds (this one and
 * the stopped ones that still settle, {@link Workers#holders}): from its claim, hand-off or fast-path take until its chain lets
 * go of it — its settle answered or was given up, or it was left to its lease. Renewals end with the run, so an item's lease can run out before
 * its settle answers; no claim of this node hands it out again meanwhile, the settle lands under the token it read and the
 * message runs once. A settle that answers after the lease ran out (the send of its hand-out or of its last renewal that
 * answered renewed, plus the lease) logs one WARNING. A deferred row that may be due by the time its chain lets go — the defer
 * answered late, or the retry wake fired before the let-go — may have been skipped by a claim: the worker claims once its chain
 * lets go, as with a known backlog. The queue asks for the items to skip as late as it can, so a claim
 * returns a running item only when the item was handed out after that and its lease ran out before the claim read the rows.
 * Such a claim is counted ({@link #reclaims()}), logged at WARNING, and starts no second run: the run adopts it — its attempts
 * become the token by which the lease is renewed and the item settled, and a renewal stopped as lost resumes —, or, once the
 * settle has read the token, it is a hand-out of its own that runs once the chain of the run before has ended, while that
 * settle, fenced by the older token, answers false.
 *
 * <p><b>Stale settles.</b> The queue completes or holds an item only for its current holder. A complete that answers
 * false (the item was claimed again, held or completed meanwhile) leaves the row to its holder as it is; it is logged
 * once at WARNING with the message, the flow, the work item, the attempt and the worker, and counted by
 * {@link #staleSettles()}. The round succeeds and the complete is never tried again. A defer or a stop that answers false is
 * treated the same way. A hold that answers false is counted the same way, and its ERROR says the item was not held. An answer
 * of false to a try sent again after an earlier try failed is no stale settle, since the earlier try may have landed: it is
 * logged at INFO and not counted, and a hold's ERROR then says the item was not held by this send.
 *
 * <p><b>Sending a settle again.</b> A verdict that leaves the item to its lease lets go of it at once. Any other settle — a
 * complete, a fast path, a defer, a stop, a hold — keeps its item among those the node holds until one of its tries is
 * answered or its window ends. A try that fails, or that a closed fence withholds, is sent again under the same token, read
 * once: one try at a time, on the timer, the k-th try again {@code min(lease / 30 × 2^k, lease / 3)} after the try before
 * failed, and none later than two leases after the first failed or withheld try. The first answer ends it. A fast path is sent
 * again as the same call ({@link WorkQueue#completeAndTakeNext}): when an earlier try landed unseen, the queue answers the row of
 * the key it leased then as the same hand-out, with nothing counted, and that row runs as if the first answer had come; a stale
 * answer sets the backlog and arms the lease-end wake below, and a fast path given up sets the backlog, so its chain's end claims at
 * once. The claim skips the row a fast path of an item still held may have leased, even once that row's lease ran out. A
 * defer sets the retry wake for each failed try too (its instant plus the wait) and ends its chain with the backlog known.
 * One WARNING names the first failed or withheld try, one the end of the window: the settle is then given up and the item
 * left to its lease, the round failing with the last cause — a stop past the bound holds the item instead, sending that hold
 * once —, or, when the fence withheld the last try, left unsettled with the fence's WARNING and the round not failed.
 * Once the node closes past the drain of its flows ({@link Workers#closing()}), no try is sent again: a try that fails or is
 * withheld gives its settle up at once, and a try armed and not started is dropped, its settle given up with the cause of the
 * try before it, each as at the window's end. {@link #resentSettles()} counts the tries sent again.
 *
 * <p><b>Same-key fast path.</b> An item to complete that has a partition key is settled by
 * {@link WorkQueue#completeAndTakeNext}, while the worker is not stopped and its chain is shorter than
 * {@link WorkerPolicy#maxChain()}. The next item of its key handed out with it runs at once in the same slot: it takes
 * the finished item's place among the running items, so the room a claim asks for is unchanged, and it runs under a
 * lease of its own, on a virtual thread of its own, one further along the chain (the claimed item is 0). A stale answer
 * is counted and logged like a stale complete and takes nothing; a failed one is sent again as the same call (above), and the
 * next item it answers takes the slot all the same, under a lease dated from the send of the try that answered. Any other item (no key,
 * left to its lease or held, the worker stopped, the chain at its bound) is settled as above and ends its chain, and the
 * key goes back to the claim ordered by seq; a deferred item also ends its chain and still heads its key, and a stopped
 * one ends its chain and stops its key. A next item past its bound is parked and stopped like a claimed one.
 *
 * <p><b>The node's fence</b> ({@link FlowBuilder#fence}) is checked before every claim (closed, a round claims nothing
 * and answers 0), before every try of a complete, fast path, defer, stop or hold, and before every park. While it is closed
 * the node cannot prove that its lease is live and another node may take its items over, so no try is sent: it is withheld
 * and sent again once the fence reopens within the settle's window (above). A settle whose window ends with the fence closed
 * leaves its item unsettled, its run's outcome to whoever runs it next, with one WARNING per item: the run's own when the run
 * left the item to its lease (a fenced, interrupted or crashed run, or a final failure not parked), else the settle's. A message is not parked, so no later holder can write a second
 * DLQ row, and an item past its bound is not held but left to its lease. The at-least-once {@code to} checks the same
 * fence before each send and fails the send with a {@link FencedException}, which is never retried, deferred or parked.
 *
 * <p><b>Local hand-off.</b> A {@linkplain #start() started} worker is registered in the node's {@link Workers} until its
 * {@link #stop()}. The intake asks it for a {@link Slot} before its insert ({@link Workers#reserve}). There is none while
 * the node's fence is closed, while the worker is stopped, while its room ({@code max - running - reserved}, less what a
 * claim in flight asked for) is taken, or while a backlog is known. The item the intake writes, leased to the node with
 * attempts 1 and the policy's lease, runs in that slot after the commit ({@link Slot#run}) as a claimed item does:
 * renewed, fenced, settled, deferred or parked. A slot is never refused once reserved: it runs after {@link #stop()}, and
 * fenced under a closed fence. A slot whose item was not written leased is given back ({@link Slot#cancel}); one whose
 * commit is in doubt arms the lease-end wake described below.
 *
 * <p><b>What claims.</b> {@link #poll()}; {@link #start()}, once, then every {@link WorkerPolicy#pollInterval()} on the
 * timer (the reconciliation, whose first claim comes an interval plus the flow's offset after the start); a
 * {@linkplain Workers#wake wake}, including a work event from another node ({@link WorkSignals}) and the retry wake;
 * and the end of a chain (an item no fast path followed), but only while a backlog is known. The backlog flag is set at
 * the start, by a wake (a save without a slot, a released hold), by a claim that filled the room it asked for, and by a
 * keyed item settled plainly at the chain's bound (its key goes back to the claim). A claim that returns less than it
 * asked for clears the flag, unless a wake came after the claim was issued. An item left to its lease (its run left it,
 * its settle was given up, its lease was found lost, or its hand-off's commit is in doubt)
 * arms the lease-end wake: one timer at the policy's lease from then, which claims. Items left while it is armed fold
 * into it; a later one arms it again for its own end once it fired. A poll nobody waits for logs its failure and never
 * throws.
 *
 * <p><b>Stop and close.</b> {@link #stop()} ends all of that, the retry wake and its dues included; the deferred rows
 * wait in the queue for whoever claims them. Items already claimed or reserved run to their end and keep their lease
 * renewed. A fast path sent before the stop and sent again after it that answers the item its first try leased runs that item,
 * whose chain then ends. A worker built later over the same store and queue finishes what an earlier one accepted. {@link #close()}
 * closes the producers the builder created for the pipeline, once the worker is stopped and nothing it claimed or
 * reserved still runs.
 *
 * <p>Built by {@link FlowBuilder#worker}. It holds only what the builder handed it (the clock, the timer, the policy,
 * the retries, the parking, the first step, the producers, the node's {@link Workers} and its {@link WorkSignals}),
 * never the {@code Runtime}.
 *
 * @since 0.1
 */
public final class FlowWorker {

    private static final System.Logger LOG = System.getLogger(FlowWorker.class.getName());

    /** The most retry dues a worker keeps for its wake; a due dropped past them is found by its reconciliation claim. */
    static final int MAX_DUES = 1024;

    private final String flow;
    private final String workerId;
    private final int max;
    private final WorkerPolicy policy;
    private final RetryPolicy retries;
    private final WorkQueue queue;
    private final MessageStore store;
    private final BlobStore blobs;
    private final Pipeline pipeline;
    private final Parking parking;
    private final StepConfig firstStep;
    private final Timer timer;
    private final Producers producers;
    private final BooleanSupplier fence;
    private final Clock clock;
    private final Workers workers;
    private final WorkSignals signals;
    private final Runs runs;

    private final Object lock = new Object();
    private final Map<Long, Lease> running = new HashMap<>();   // guarded by lock: claimed by this worker and not finished
    private int reserved;                                        // guarded by lock: slots handed out, not yet run or cancelled
    private boolean claiming;                                    // guarded by lock: a claim is in flight
    private int asking;                                          // guarded by lock: the room the claim in flight asked for, 0 without one
    private Promise<Integer> followUp;                           // guarded by lock: the round after the claim in flight
    private boolean backlog = true;                              // guarded by lock: rows may wait for a claim
    private long wakes;                                          // guarded by lock: wakes so far; a claim clears the backlog only with none since it began
    private Timer.Cancellable leaseEnd;                          // guarded by lock: the armed lease-end wake, null: none
    private Instant laterEnd;                                    // guarded by lock: the end of an item left after it was armed, null: none
    private Timer.Cancellable tick;                              // guarded by lock
    private final TreeSet<Instant> dues = new TreeSet<>();      // guarded by lock: when the rows this worker deferred are due, at most MAX_DUES
    private Timer.Cancellable retryWake;                         // guarded by lock: the one wake, armed at dues.first(); null: none
    private Instant retryWakeAt;                                 // guarded by lock: what it is armed for; null: none
    private boolean stopped;                                     // guarded by lock
    private Promise<Void> closed;                                // guarded by lock: null until close(); then the close every call returns
    private boolean holder;                                      // guarded by lock: one of the flow's holders in workers
    private final AtomicLong staleSettles = new AtomicLong();
    private final AtomicLong reclaims = new AtomicLong();
    private final AtomicLong resentSettles = new AtomicLong();
    private final Set<Resend<?>> armedResends = ConcurrentHashMap.newKeySet();   // the settles with a try armed and not started

    FlowWorker(String flow, String workerId, int max, WorkerPolicy policy, RetryPolicy retries, WorkQueue queue, MessageStore store, BlobStore blobs,
               Pipeline pipeline, Parking parking, StepConfig firstStep, Clock clock, Timer timer, Producers producers, BooleanSupplier fence,
               Workers workers, WorkSignals signals, Runs runs) {
        this.flow = Objects.requireNonNull(flow, "flow");
        this.workerId = Objects.requireNonNull(workerId, "workerId");
        this.max = max;
        this.policy = Objects.requireNonNull(policy, "policy");
        this.retries = Objects.requireNonNull(retries, "retries");
        this.queue = Objects.requireNonNull(queue, "queue");
        this.store = Objects.requireNonNull(store, "store");
        this.blobs = Objects.requireNonNull(blobs, "blobs");
        this.pipeline = Objects.requireNonNull(pipeline, "pipeline");
        this.parking = Objects.requireNonNull(parking, "parking");
        this.firstStep = Objects.requireNonNull(firstStep, "firstStep");
        this.timer = Objects.requireNonNull(timer, "timer");
        this.producers = Objects.requireNonNull(producers, "producers");
        this.fence = Objects.requireNonNull(fence, "fence");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.workers = Objects.requireNonNull(workers, "workers");
        this.signals = Objects.requireNonNull(signals, "signals");
        this.runs = Objects.requireNonNull(runs, "runs");
    }

    /**
     * One round: claims up to the flow's in-flight request limit, less the items this worker still runs and the slots it
     * reserved, and processes them. Requested while a claim is in flight, it returns the one round that starts once that
     * claim returns, shared by every poll requested meanwhile. A claim that returns the room it asked for keeps the backlog
     * known; one that returns less clears it, unless a wake came meanwhile.
     *
     * @return the number of items the claim returned, once every item the round started (the items its fast paths took
     *     after them included) is completed, held or left to its lease; 0, without a claim, when the node's fence is
     *     closed, the worker has no room or it is stopped. It fails when the claim fails or throws, or when a settle in the
     *     queue is given up after failing through its window; a settle given up under a closed fence, and an answer of false
     *     or stale ({@link #staleSettles()}), is no failure
     */
    public Future<Integer> poll() {
        if (!fence.getAsBoolean()) return Future.succeededFuture(0);   // the node's fence is closed: nothing is claimed
        int room;
        long since;
        synchronized (lock) {
            if (stopped) return Future.succeededFuture(0);
            if (claiming) {
                if (followUp == null) followUp = Promise.promise();
                return followUp.future();
            }
            room = max - running.size() - reserved;
            if (room <= 0) return Future.succeededFuture(0);
            claiming = true;
            asking = room;
            since = wakes;
        }
        Instant sent = clock.instant();
        Future<List<WorkQueue.Item>> claim;
        try {
            claim = queue.claim(workerId, flow, room, policy.lease(), this::holding);
        } catch (Throwable thrown) {   // a queue that throws instead of failing its future: the same failed round, never a wedged worker
            claim = Future.failedFuture(thrown);
        }
        return claim.transform(answer -> claimed(answer, room, since, sent));
    }

    /**
     * The items a claim of this worker skips: those it holds and those every other holder of its flow on this node holds, each
     * copied under its own worker's lock in turn, never one inside another.
     */
    private Set<Long> holding() {
        Set<Long> seqs = new HashSet<>();
        heldInto(seqs);
        for (FlowWorker other : workers.holders(flow)) {
            if (other != this) other.heldInto(seqs);
        }
        return seqs;
    }

    /** Adds the items this worker holds to {@code seqs}. */
    private void heldInto(Set<Long> seqs) {
        synchronized (lock) {
            seqs.addAll(running.keySet());
        }
    }

    /**
     * Registers this worker in the node's {@link Workers} for its flow, claims once and then reconciles every
     * {@link WorkerPolicy#pollInterval()} on the timer until {@link #stop()}, the first reconciliation an interval plus
     * {@code floorMod(flow.hashCode(), interval in ms)} ms after this call, so the flows of one node do not claim together
     * (an interval below 1 ms has no offset). A second call, or one after stop, does nothing.
     */
    public void start() {
        synchronized (lock) {
            if (stopped || tick != null) return;
            long every = Math.max(1, policy.pollInterval().toMillis());
            tick = timer.schedule(policy.pollInterval().plusMillis(Math.floorMod(flow.hashCode(), every)), this::tick);
            workers.register(flow, this);   // under the lock: a stop that comes meanwhile finds it registered and removes it
            holder = true;
        }
        pollFor("at the start");
    }

    /**
     * Leaves the node's {@link Workers}, cancels the tick and the lease-end wake; from now on no round starts and no slot is
     * reserved. Items already claimed — those of a claim in flight and of a fast path in flight included — and slots already
     * reserved run to their end and keep their lease renewed; a finished item takes no next one and polls no more, except that a fast
     * path sent before the stop and sent again after it runs the next item its first try leased, and that item's chain then ends. The worker
     * stays one of its flow's holders until it holds nothing: no claim in flight, no item running, no slot reserved. A timer's
     * cancel that throws is rethrown once the other timers were cancelled and the worker left both the registry and, when it holds
     * nothing, its flow's holders.
     */
    public void stop() {
        try {
            synchronized (lock) {
                stopped = true;
                List<Timer.Cancellable> armed = new ArrayList<>(3);
                if (tick != null) armed.add(tick);
                if (leaseEnd != null) armed.add(leaseEnd);
                if (retryWake != null) armed.add(retryWake);
                leaseEnd = null;
                laterEnd = null;
                retryWake = null;
                retryWakeAt = null;
                dues.clear();   // the rows wait in the queue for whichever worker claims them at their due
                letGoWhenDone();
                // each cancel on its own: one that throws leaves the others cancelled, and the first throw is rethrown
                RuntimeException failed = null;
                for (Timer.Cancellable c : armed) {
                    try {
                        c.cancel();
                    } catch (RuntimeException e) {
                        if (failed == null) failed = e;
                        else failed.addSuppressed(e);
                    }
                }
                if (failed != null) throw failed;
            }
        } finally {
            workers.deregister(flow, this);   // even when a cancel threw: a stopped worker never keeps the place
        }
    }

    /** Whether the fence this worker claims and sends under is open now. */
    boolean fenceOpen() {
        return fence.getAsBoolean();
    }

    /**
     * One hand-off reserved in this worker: the room of one item, taken until it is either {@linkplain #run run} with the
     * item the intake wrote leased to the node or {@linkplain #cancel cancelled}, exactly once. A reserved slot is never refused:
     * it runs after the worker's stop, and fenced under a closed fence; {@link #close()} waits for it.
     *
     * @since 0.1
     */
    public final class Slot {

        private final AtomicBoolean used = new AtomicBoolean();
        private final Instant at = clock.instant();   // the reserve: the item's lease runs from no earlier

        private Slot() {
        }

        /** The lease the item is to be written with: the worker's {@link WorkerPolicy#lease()}. */
        public Duration lease() {
            return policy.lease();
        }

        /**
         * Runs {@code leased} — the item written leased to this worker's node by the save the slot was reserved for, its commit
         * acknowledged — in this slot, as a claimed item runs: renewed, fenced, settled, parked past its attempts.
         *
         * @throws IllegalStateException when the slot was run or cancelled already
         */
        public void run(WorkQueue.Item leased) {
            Objects.requireNonNull(leased, "leased");
            use();
            handedOff(leased, at);
        }

        /**
         * Gives the room back: the save failed or its item was not written leased (its key busy: the key's holder hands it on).
         * {@code mayHaveLanded} — the commit is in doubt — arms the lease-end wake, which claims the row once its lease ran out; the
         * room is back before the wake is armed, so a timer that throws reaches the caller with the room given back.
         *
         * @throws IllegalStateException when the slot was run or cancelled already
         */
        public void cancel(boolean mayHaveLanded) {
            use();
            cancelled(mayHaveLanded);
        }

        private void use() {
            if (!used.compareAndSet(false, true)) throw new IllegalStateException("a slot of worker " + workerId + " of flow " + flow + " is run or cancelled once");
        }
    }

    /** A slot of this worker (see {@link Workers#reserve}); empty while the fence is closed, it is stopped, it has no room or a backlog is known. */
    Optional<Slot> reserve() {
        if (!fence.getAsBoolean()) return Optional.empty();   // a node that cannot prove its lease leases nothing to itself
        synchronized (lock) {
            if (stopped || backlog || max - running.size() - reserved - asking <= 0) return Optional.empty();   // a claim out holds what it asked
            reserved++;
        }
        return Optional.of(new Slot());
    }

    /** Rows may wait for a claim: the backlog is known, and a claim starts now if there is room. */
    void wake(String why) {
        synchronized (lock) {
            backlog = true;
            wakes++;
        }
        pollFor(why);
    }

    /**
     * Closes the producers the builder created for this worker's pipeline, each once, as soon as no item this worker
     * claimed still runs and no claim of its is in flight — the items of that claim run to their end too ({@link #stop()}):
     * at once when the worker is idle, otherwise from whichever ends last: a chain's end (its last run settled in the queue) or a
     * claim's return that started no item (nothing new, or the claim failed). Until then the
     * close stays pending and closes nothing, so a running item sends through open producers. Every call returns the same
     * future. A producer whose close fails is logged at WARNING and the others close all the same; the future completes,
     * never fails, once every producer's close has settled.
     *
     * @throws IllegalStateException when called before {@link #stop()}: a close follows the stop and never stops the worker itself
     */
    public Future<Void> close() {
        Promise<Void> close;
        Promise<Void> due;
        synchronized (lock) {
            if (!stopped) throw new IllegalStateException("worker " + workerId + " of flow " + flow + " is closed after its stop: call stop() first");
            if (closed != null) return closed.future();
            close = closed = Promise.promise();
            due = closeDue();
        }
        closeProducers(due);
        return close.future();
    }

    /**
     * Completions, fast paths, defers and holds this worker asked for that the queue answered false or stale: the item was
     * claimed again, held or completed meanwhile and was left to its holder.
     */
    public long staleSettles() { return staleSettles.get(); }

    /**
     * Claims of this worker that returned an item it still ran: the item was handed out after the claim asked what to skip, and its
     * lease ran out before the claim read the rows. Each is logged at WARNING and adopted by the run, or run after it.
     */
    public long reclaims() { return reclaims.get(); }

    /** Settle tries this worker sent after a try of the same settle failed or was withheld. */
    public long resentSettles() { return resentSettles.get(); }

    /**
     * The items this worker claimed or was handed and still runs: none of them completed, held or left to its lease in the queue
     * yet. A {@link #close()} waits for them, and for the slots this worker reserved.
     */
    public int unsettled() {
        synchronized (lock) {
            return running.size();
        }
    }

    private void tick() {
        synchronized (lock) {
            if (stopped) return;   // fired as the worker stopped
            tick = timer.schedule(policy.pollInterval(), this::tick);
        }
        pollFor("on the timer");
    }

    /** A poll nobody waits for: its failure is logged, never thrown into a timer or a consumer. */
    private void pollFor(String why) {
        poll().onFailure(failure -> LOG.log(System.Logger.Level.WARNING,
                "worker " + workerId + " of flow " + flow + ": the poll " + why + " failed: " + failure, failure));
    }

    /**
     * The claim of {@code asked} items, issued after {@code since} wakes and sent at {@code sent}, returned: start what this worker
     * does not run yet, then the follow-up round if one was requested.
     */
    private Future<Integer> claimed(AsyncResult<List<WorkQueue.Item>> claim, int asked, long since, Instant sent) {
        List<Lease> fresh = new ArrayList<>();
        List<Lease> marked = new ArrayList<>();
        List<WorkQueue.Item> again = new ArrayList<>();
        Promise<Integer> next;
        Promise<Void> due;
        synchronized (lock) {
            claiming = false;
            asking = 0;
            next = followUp;
            followUp = null;
            if (claim.succeeded()) {
                if (claim.result().size() >= asked) backlog = true;   // filled: more may wait
                else if (wakes == since) backlog = false;             // drained, and nothing woke it since
                for (WorkQueue.Item item : claim.result()) {
                    Lease ours = running.get(item.seq());
                    if (ours != null) {   // a run of ours that is still going takes this claim on; once it settles, the claim runs after it
                        again.add(item);
                        if (ours.adopt(item, sent)) marked.add(ours);
                        continue;
                    }
                    Lease lease = new Lease(item, sent);
                    running.put(item.seq(), lease);
                    fresh.add(lease);
                }
            }
            due = closeDue();   // a claim that returned nothing new to a closed worker running nothing
        }
        closeProducers(due);
        for (WorkQueue.Item item : again) {
            reclaims.incrementAndGet();
            LOG.log(System.Logger.Level.WARNING, "message " + item.messageId() + " of flow " + flow + " (work item " + item.seq() + ", attempt "
                    + item.attempts() + ") was claimed again by worker " + workerId + " while it still ran there: its lease ran out before the claim"
                    + " read the rows; no second run starts");
        }
        marked.forEach(Lease::stopRun);
        List<Future<Void>> done = new ArrayList<>(fresh.size());
        for (Lease lease : fresh) done.add(process(lease, 0));
        if (next != null) poll().onComplete(next);
        if (claim.failed()) return Future.failedFuture(claim.cause());
        return Future.all(done).map(claim.result().size());
    }

    /**
     * A reserved slot, reserved at {@code reservedAt}, runs {@code item}, written leased to the node: in the running items from now on, out of the reserved
     * ones. A run that cannot start — its renewal not armed (the timer threw), or its virtual thread not started once the renewal
     * was armed — has its lease stopped, is out of the running items again (a close it was the last to hold completes) and its
     * item left to its lease; the throw is passed on, a throw of that cleanup carried on it as suppressed, never in its place.
     */
    private void handedOff(WorkQueue.Item item, Instant reservedAt) {
        Lease lease = new Lease(item, reservedAt);
        synchronized (lock) {
            reserved--;
            running.put(item.seq(), lease);
        }
        Future<Void> ran;
        try {
            ran = process(lease, 0);
        } catch (RuntimeException | Error notStarted) {
            Promise<Void> due;
            synchronized (lock) {
                running.remove(item.seq());
                due = closeDue();
            }
            suppressing(notStarted, lease::stop);   // a renewal armed before the start threw renews no longer
            suppressing(notStarted, () -> closeProducers(due));
            suppressing(notStarted, this::leftToLease);
            throw notStarted;
        }
        ran.onFailure(failure -> LOG.log(System.Logger.Level.WARNING, "worker " + workerId + " of flow " + flow
                + ": the hand-off of message " + item.messageId() + " (work item " + item.seq() + ") failed to settle: " + failure, failure));
    }

    /**
     * {@code cleanup} after {@code primary} was thrown: a throw of its own is carried on {@code primary} as suppressed, never in its
     * place (the very same throw once).
     */
    private static void suppressing(Throwable primary, Runnable cleanup) {
        try {
            cleanup.run();
        } catch (RuntimeException | Error also) {
            if (also != primary) primary.addSuppressed(also);
        }
    }

    /**
     * A reserved slot given back — its room and a close it was the last to hold first; {@code mayHaveLanded}: then the lease-end
     * wake, for its item may be in the queue leased to the node, claimed at its lease end.
     */
    private void cancelled(boolean mayHaveLanded) {
        Promise<Void> due;
        synchronized (lock) {
            reserved--;
            due = closeDue();
        }
        closeProducers(due);
        if (mayHaveLanded) leftToLease();
    }

    /** An item was left to its lease: the lease-end wake claims it once its lease ran out. */
    private void leftToLease() {
        synchronized (lock) {
            armLeaseEnd();
        }
    }

    /**
     * Under the lock: the lease-end wake for an item left now — armed at the policy's lease from now when none is, else kept as
     * the later end the armed one re-arms for when it fires (an end it has reached by then is folded into it). Nothing after the stop.
     */
    private void armLeaseEnd() {
        if (stopped) return;
        if (leaseEnd == null) leaseEnd = timer.schedule(policy.lease(), this::leaseEnded);
        else laterEnd = clock.instant().plus(policy.lease());   // never before the armed end: one lease on a clock that never goes back
    }

    /**
     * A row this worker deferred is due at {@code due}, {@code delay} from now: kept among the dues — the latest dropped past
     * {@link #MAX_DUES}, for the reconciliation claim — and the one retry wake armed at it when it is the earliest. Nothing after the stop.
     */
    private void deferredUntil(Instant due, Duration delay) {
        synchronized (lock) {
            if (stopped) return;
            dues.add(due);
            if (dues.size() > MAX_DUES) dues.pollLast();
            if (retryWakeAt != null && !due.isBefore(retryWakeAt)) return;   // the armed wake comes first (a dropped due is never the earliest)
            if (retryWake != null) retryWake.cancel();
            retryWakeAt = due;
            retryWake = timer.schedule(delay, this::retriesDue);   // the delay from now, never negative: never before the due
        }
    }

    /** The retry wake fired: the dues it reached are gone, the wake armed again at the earliest left, then a wake that claims. */
    private void retriesDue() {
        synchronized (lock) {
            if (stopped) return;   // stop() cancelled the wake; one already firing claims nothing after the stop
            Instant now = clock.instant();
            dues.headSet(now, true).clear();
            retryWake = null;
            retryWakeAt = null;
            if (!dues.isEmpty()) {   // each left is after now: a positive delay
                retryWakeAt = dues.first();
                retryWake = timer.schedule(Duration.between(now, retryWakeAt), this::retriesDue);
            }
        }
        wake("at a retry's due");
    }

    /** The lease-end wake fired: armed again for a later end still ahead, then a wake. */
    private void leaseEnded() {
        synchronized (lock) {
            leaseEnd = null;
            Instant now = clock.instant();
            if (laterEnd != null && laterEnd.isAfter(now)) {
                leaseEnd = timer.schedule(Duration.between(now, laterEnd), this::leaseEnded);
            }
            laterEnd = null;
        }
        wake("at an item's lease end");
    }

    /**
     * Runs the item — {@code chain} items after the one its chain claimed — on a virtual thread of its own under its
     * renewed lease and settles it in the queue; the item the fast path took next runs in its slot, else the chain ends and
     * claims while a backlog is known. Completes when the chain's last item is done with.
     */
    private Future<Void> process(Lease lease, int chain) {
        WorkQueue.Item item = lease.item;
        lease.renewLater();
        Promise<Verdict> ran = Promise.promise();
        Thread.ofVirtual().name("rail8-worker-" + workerId + "-" + item.seq()).start(() -> {
            Verdict verdict = Verdict.LEAVE;
            try {
                verdict = verdict(lease);
            } finally {
                if (lease.stop()) leftToLease();   // found lost: whoever holds it now, its lease end is claimed
                ran.complete(verdict);
            }
        });
        return ran.future().compose(verdict -> settleOrTake(lease, verdict, chain)).transform(settled -> {
            if (settled.succeeded() && settled.result().isPresent()) return process(settled.result().get(), chain + 1);
            Lease again = finished(lease);   // the chain's end
            Future<Void> end = settled.succeeded() ? Future.succeededFuture() : Future.failedFuture(settled.cause());
            return again == null ? end : Future.join(end, process(again, 0)).mapEmpty();
        });
    }

    /**
     * Settles the item — an item its run left is left to its lease at once; one to complete that has a key, while the
     * worker is not stopped and its chain is shorter than {@link WorkerPolicy#maxChain()}, by the same-key fast path: the
     * item the queue hands out with it, if any, is returned under a lease of its own, in the finished item's slot. One at the
     * chain's bound is completed plainly and its key goes back to the claim: the backlog is known. A fast path whose first
     * try failed or was withheld is sent again as the same call: when an earlier try landed unseen, the queue answers the row it
     * leased then, which runs here as if that answer had come. A fast path given up sets the backlog, so the chain's end claims at
     * once: a try that landed unseen may have leased the key's next row to this worker.
     */
    private Future<Optional<Lease>> settleOrTake(Lease lease, Verdict verdict, int chain) {
        WorkQueue.Item item = lease.item;
        if (Verdict.LEAVE.equals(verdict)) {   // the run left its item and logged why
            leftToLease();
            return Future.succeededFuture(Optional.empty());
        }
        int token = lease.settling();
        if (!verdict.complete() || item.partitionKey() == null || stopped()) return settle(lease, token, verdict).map(Optional.empty());
        if (chain >= policy.maxChain()) {
            synchronized (lock) {
                backlog = true;   // the key yields to the claim with its next rows, if any, behind it
            }
            return settle(lease, token, verdict).map(Optional.empty());
        }
        Supplier<Future<WorkQueue.Completion>> take = () -> queue.completeAndTakeNext(item.seq(), item.flow(), item.partitionKey(), token, workerId,
                policy.lease());
        return sendSettle(lease, token, "completed", take, take).transform(answer -> {
            if (answer.succeeded()) return Future.succeededFuture(taken(lease, token, answer.result()));
            synchronized (lock) {
                backlog = true;   // a try that landed unseen may have leased the key's next row here: the chain's end claims it once it is free
            }
            return gaveUp(lease, token, "completed", answer.cause()).map(Optional.empty());
        });
    }

    /**
     * What the fast path answered for {@code done}'s item: stale (nothing taken), nothing taken — the key's next row, if it lies on
     * another node, announced to that node ({@link WorkSignals}), the fast path's commit acknowledged —, or the next item, which
     * takes the finished one's slot under a lease dated from the send of the try that answered — unless a claim of this worker
     * answered after the take started it already, under a newer token: then that run goes on and this chain ends. A first try's
     * stale answer is counted and logged as a stale complete; one to a try sent again after a failed or withheld one is logged at
     * INFO and not counted, sets the backlog and arms the lease-end wake, for an earlier try may have landed.
     */
    private Optional<Lease> taken(Lease done, int token, Sent<WorkQueue.Completion> answer) {
        WorkQueue.Item item = done.item;
        WorkQueue.Completion taken = answer.answer();
        if (!taken.completed()) {
            stale(item, token, "completed", answer.resent());
            if (answer.resent()) {
                synchronized (lock) {
                    backlog = true;   // the key goes back to the claim
                }
                leftToLease();   // a row of the key may stay leased to this worker unseen: claimed at its lease end
            }
            return Optional.empty();
        }
        late(done, token, "completed");
        if (taken.next().isEmpty()) {
            taken.nextNode().ifPresent(this::announce);   // committed: the key's next row is that node's to claim
            return Optional.empty();
        }
        WorkQueue.Item next = taken.next().get();
        synchronized (lock) {
            if (running.containsKey(next.seq())) return Optional.empty();
            running.remove(item.seq());
            Lease lease = new Lease(next, answer.at());
            running.put(next.seq(), lease);
            return Optional.of(lease);
        }
    }

    private boolean stopped() {
        synchronized (lock) {
            return stopped;
        }
    }

    /**
     * How many hand-outs {@code item} may have, runs in doubt included: its row's own bound when it has one (a row an operator
     * restarted), else its first run and one per retry of the schedule.
     */
    private int bound(WorkQueue.Item item) {
        return item.maxAttempts() > 0 ? item.maxAttempts() : retries.attempts() + 1;
    }

    /**
     * Runs the message from its ingress snapshot, or parks it there when it is past the bound; what to do with its item. Anything
     * that fails before the run — the timeline read, the rebuild — leaves the item to its lease (past the bound: holds it); the
     * run's failure is {@link #failed}'s to judge. An item marked by an operator's cancel — at its claim, or by a renewal or a
     * claim while it runs, or a run that stopped for a cancel — ends: it is completed whatever its run did, and is not parked
     * (an unkeyed park asks the queue for the mark first). One marked by the time its run is registered runs already stopped, so
     * its first step records the cancel and nothing of the flow runs.
     */
    private Verdict verdict(Lease lease) {
        WorkQueue.Item item = lease.item;
        String id = item.messageId();
        boolean exhausted = lease.cancel() == null && item.attempts() > bound(item);
        Envelope ingress;
        try {
            // the timeline is in attempt order: the first ingress row is attempt 1's, what arrived, never a later attempt's
            Optional<Snapshot> in = store.timeline(id).await().stream().filter(s -> s.step() == 0).findFirst();
            if (in.isEmpty()) {
                LOG.log(System.Logger.Level.WARNING, "message " + id + " of flow " + flow + " has no ingress snapshot to resume from; its item is completed");
                return Verdict.COMPLETE;
            }
            ingress = rebuild(in.get(), id, flow, in.get().props(), blobs);
            if (item.attempts() > 1) ingress = ingress.with(Envelope.ATTEMPT, item.attempts());   // a rerun's step bodies under keys of its own
            if (exhausted) {
                if (!fence.getAsBoolean()) {   // a park is a settle: never under a closed fence, whose items another node may take and park
                    throw new FencedException("message " + id + " of flow " + flow + " is past its " + bound(item) + " hand-outs and not parked: the node's"
                            + " fence is closed; left unsettled for whoever runs it next");
                }
                AttemptsExhaustedException past = new AttemptsExhaustedException(id, item.attempts(), bound(item));
                if (item.partitionKey() != null) return Verdict.stop(parking.prepare(ingress, firstStep, past, Optional.of(item.partitionKey())).await());
                if (markNow(lease) == null) {
                    parking.park(ingress, firstStep, past, Optional.empty()).await();
                    return Verdict.COMPLETE;
                }   // marked meanwhile: the run below starts stopped, and its first step records the cancel
            }
        } catch (Throwable failure) {
            if (exhausted && !(failure instanceof FencedException)) return Verdict.hold(failure);   // fenced: not a failed park, never held
            LOG.log(System.Logger.Level.WARNING, "message " + id + " of flow " + flow + " could not be run at worker " + workerId + " (attempt " + item.attempts()
                    + " of " + bound(item) + ") and is left to its lease (" + policy.lease() + "): " + failure, failure);
            return Verdict.LEAVE;
        }
        Throwable failure = null;
        Trail trail = new Trail(List.of(ingress.body().key()));   // its seed: the delivery made the ingress body durable
        try {
            Envelope from = ingress;
            Runs.stoppedFromStart(lease::stopping, () -> trail.apply(pipeline, from));   // a mark learnt by now: stopped from its start
        } catch (Throwable thrown) {   // a checked one too: await() rethrows a failed future's checked cause as is
            failure = thrown;
        } finally {   // an Error too: a crashed run's bodies and rows are kept, and a rerun re-records what is missing
            trail.close().toCompletionStage().toCompletableFuture().join();   // never fails; waits through an interrupt
        }
        WorkQueue.Cancel cancel = lease.cancel();
        if (cancel != null || failure instanceof RunStoppedException stopped && stopped.why() instanceof Runs.Cancelled) {
            LOG.log(System.Logger.Level.INFO, "message " + id + " of flow " + flow + " was cancelled" + (cancel == null ? "" : " by " + cancel.actor())
                    + " and ends (work item " + item.seq() + ", attempt " + item.attempts() + ")");
            return Verdict.COMPLETE;
        }
        return failure == null ? Verdict.COMPLETE : failed(lease, ingress, failure);
    }

    /**
     * The mark of {@code lease}'s item as the queue has it now, kept by the lease; null when it is not marked. Asked before a park of
     * an item without a key, which is written apart from its settle: the queue cannot refuse it for a marked row as it refuses a stop.
     */
    private WorkQueue.Cancel markNow(Lease lease) {
        Instant sent = clock.instant();
        WorkQueue.Renewal answer = queue.renewRow(lease.item.seq(), lease.token(), policy.lease()).await();
        if (answer.renewed()) lease.heldFrom(sent);
        lease.learnt(answer.cancel());
        return lease.cancel();
    }

    /** The stop a run of an item marked with {@code cancel} gets. */
    private static Runs.Cancelled cancelled(WorkQueue.Cancel cancel) {
        return new Runs.Cancelled(cancel.actor(), cancel.reason());
    }

    /**
     * The envelope {@code input} shows, as message {@code id} of {@code flow} with {@code props}: at the snapshot's step, its
     * headers and keys, the body by its recorded key, no attachments, fresh views. What the worker resumes an at-least-once
     * message from (its {@code ingress} snapshot, same id).
     */
    private static Envelope rebuild(Snapshot input, String id, String flow, Props props, BlobStore blobs) {
        return new Envelope(id, flow, input.step(), input.headers(), props, input.keys(),
                Body.of(blobs, input.bodyKey().orElseThrow(), input.bodyHash(), input.bodySize()), Map.of(), new Views());
    }

    /**
     * What a run that failed with {@code failure} does with its item: a {@link FencedException}, an interrupt or an
     * {@link Error} is no failed attempt — left to its lease; a failure that is final ({@link #isFinal}) or that of the last hand-out
     * the bound allows parks {@code ingress} at the flow's first step with the {@link Envelope#ATTEMPT} it failed at — only while the
     * node's fence is open, and a park that fails leaves the item to its lease —, an unkeyed item's park written here and its item
     * completed, unless the queue answers it is marked by a cancel by then (completed, not parked), a keyed item's row prepared here
     * and written with its stop by the settle; any other is deferred by the wait before the next retry,
     * {@link RetryPolicy#delayBefore delayBefore(attempt)}.
     */
    private Verdict failed(Lease lease, Envelope ingress, Throwable failure) {
        WorkQueue.Item item = lease.item;
        String run = "message " + item.messageId() + " of flow " + flow + " failed at worker " + workerId + " (attempt " + item.attempts() + " of " + bound(item) + ")";
        if (failure instanceof FencedException || failure instanceof InterruptedException || failure instanceof Error) {
            LOG.log(System.Logger.Level.WARNING, run + ", no failed attempt, and is left to its lease (" + policy.lease() + "): " + failure, failure);
            return Verdict.LEAVE;
        }
        if (!isFinal(failure) && item.attempts() < bound(item)) {
            Duration wait = retries.delayBefore(item.attempts());
            LOG.log(System.Logger.Level.WARNING, run + "; its retry waits " + wait + ": " + failure, failure);
            return Verdict.defer(wait);
        }
        if (!fence.getAsBoolean()) {   // a park is a settle: another node may take the item over and park it too
            LOG.log(System.Logger.Level.WARNING, run + " and is not parked: the node's fence is closed; left unsettled for whoever runs it next: " + failure, failure);
            return Verdict.LEAVE;
        }
        try {
            Envelope failed = ingress.with(Envelope.ATTEMPT, item.attempts());
            if (item.partitionKey() != null) return Verdict.stop(parking.prepare(failed, firstStep, failure, Optional.of(item.partitionKey())).await());
            WorkQueue.Cancel cancel = markNow(lease);
            if (cancel != null) {
                LOG.log(System.Logger.Level.INFO, run + ", was cancelled by " + cancel.actor() + " meanwhile and ends, not parked: " + failure);
                return Verdict.COMPLETE;
            }
            parking.park(failed, firstStep, failure, Optional.empty()).await();
            return Verdict.COMPLETE;   // the DLQ row is the failure's record
        } catch (Throwable parkFailure) {   // an interrupted await too: the park may still land, the rerun parks again
            failure.addSuppressed(parkFailure);
            LOG.log(System.Logger.Level.WARNING, run + ", could not be parked (" + parkFailure + ") and is left to its lease (" + policy.lease() + "): "
                    + failure, failure);
            return Verdict.LEAVE;
        }
    }

    /**
     * Whether {@code failure} fails for good. The first {@link Fault} in its cause chain decides first: one of kind
     * {@link Fault.Kind#MALFORMED} or {@link Fault.Kind#INVALID} is final — the same message fails again however often it runs.
     * Then the {@code retryOn} of the send step it came from, when that decided ({@link RetryOn#decided}): final for a condition
     * or code the step does not list, not final for one it lists. Otherwise a {@link NackException} that is not retryable is
     * final. A chain without a fault, or one that loops before it reaches one, is final only when the step's {@code retryOn}
     * decided so.
     */
    static boolean isFinal(Throwable failure) {
        RetryOn.Decision decided = RetryOn.decided(failure);
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable t = failure; t != null && seen.add(t); t = t.getCause()) {
            if (t instanceof Fault fault) {
                if (fault.kind() == Fault.Kind.MALFORMED || fault.kind() == Fault.Kind.INVALID) return true;
                if (decided != RetryOn.Decision.NONE) return decided == RetryOn.Decision.FINAL;
                return t instanceof NackException nack && !nack.retryable();
            }
        }
        return decided == RetryOn.Decision.FINAL;
    }

    /**
     * {@code node} told this flow has work, after the commit that made it so: a throw is logged at WARNING and changes no answer — the
     * row stays for that node's reconciliation claim.
     */
    private void announce(String node) {
        try {
            signals.announce(node, flow);
        } catch (RuntimeException | Error thrown) {
            LOG.log(System.Logger.Level.WARNING, "announcing flow " + flow + " to node " + node + " failed; its reconciliation claim finds the row: "
                    + thrown, thrown);
        }
    }

    /**
     * Completes, defers, stops or holds the item as the run decided, fenced by {@code token} — the attempts of this worker's
     * newest claim of it, read once —, each by {@link #sendSettle}; an item without a partition key completes by
     * {@link WorkQueue#completeUnkeyed} (batched), a keyed one by {@link WorkQueue#completeRow}; a complete, defer, stop or hold
     * answering false is stale; a deferred one's due goes to the retry wake. A complete naming the node of its key's next row
     * announces it there ({@link WorkSignals}) once the delete is committed. A stop writes the item's DLQ row and stops its key in
     * one call and logs one WARNING; one given up holds an item past its bound as unparkable, that hold sent once, and leaves any
     * other to its lease, as a failed park does. An unparkable item raises one ERROR whatever its hold answers. A settle given up
     * leaves the item to its lease.
     */
    private Future<Void> settle(Lease lease, int token, Verdict verdict) {
        WorkQueue.Item item = lease.item;
        if (verdict.complete()) {
            Supplier<Future<WorkQueue.Completion>> complete = item.partitionKey() == null
                    ? () -> queue.completeUnkeyed(item.seq(), token) : () -> queue.completeRow(item.seq(), token);
            return sendSettle(lease, token, "completed", complete, complete).transform(answer -> {
                if (answer.failed()) return gaveUp(lease, token, "completed", answer.cause());
                completed(lease, token, answer.result());
                return Future.succeededFuture();
            });
        }
        Duration wait = verdict.delay();
        if (wait != null) {
            Supplier<Future<Boolean>> defer = () -> queue.defer(item.seq(), token, wait);
            Instant sent = clock.instant();   // a defer that lands makes the row due no earlier than this plus the wait
            return sendSettle(lease, token, "deferred", defer, defer).transform(answer -> {
                if (answer.failed()) return gaveUp(lease, token, "deferred", answer.cause());
                Sent<Boolean> deferred = answer.result();
                Instant now = clock.instant();
                if (deferred.answer()) {
                    late(lease, token, "deferred");
                    lease.dueAt(sent.plus(wait));
                    deferredUntil(now.plus(wait), wait);   // the queue's due is no later: its now() came first
                } else {
                    stale(item, token, "deferred", deferred.resent());
                }
                for (Instant failed : deferred.failed()) {   // a failed try may have landed: its due is no later than its failure plus the wait
                    Instant due = failed.plus(wait);
                    deferredUntil(due, due.isAfter(now) ? Duration.between(now, due) : Duration.ZERO);
                }
                if (deferred.resent()) {
                    synchronized (lock) {
                        backlog = true;   // a retry wake that fired while the item was still held claimed past it
                    }
                }
                return Future.succeededFuture();
            });
        }
        Parked parked = verdict.stop();
        if (parked != null) {
            Supplier<Future<Boolean>> stop = () -> queue.stop(item.seq(), token, parked);
            return sendSettle(lease, token, "stopped", stop, stop).transform(answer -> {
                if (answer.failed()) {
                    Throwable cause = answer.cause();
                    if (cause instanceof FencedException) return gaveUp(lease, token, "stopped", cause);
                    if (item.attempts() > bound(item)) return hold(lease, token, cause, false);   // past its bound: held, never run again
                    LOG.log(System.Logger.Level.WARNING, "message " + item.messageId() + " of flow " + flow + " (work item " + item.seq() + ", attempt " + token
                            + ") could not be parked and is left to its lease (" + policy.lease() + "): " + cause, cause);
                    suppressing(cause, this::leftToLease);
                    return Future.failedFuture(cause);
                }
                if (answer.result().answer()) {
                    late(lease, token, "stopped");
                    LOG.log(System.Logger.Level.WARNING, "message " + item.messageId() + " of flow " + flow + " is parked and stops its key " + item.partitionKey()
                            + " (work item " + item.seq() + ", attempt " + token + "): the key's later messages wait until an operator retries or cancels it");
                } else {
                    stale(item, token, "stopped", answer.result().resent());
                }
                return Future.succeededFuture();
            });
        }
        return hold(lease, token, verdict.unparkable(), true);
    }

    /**
     * Holds the item, unparkable for {@code unparkable}: sent again while {@code resend}, else once (the fallback of a stop given up).
     * One ERROR whatever the hold answers; a hold given up leaves the item to its lease.
     */
    private Future<Void> hold(Lease lease, int token, Throwable unparkable, boolean resend) {
        WorkQueue.Item item = lease.item;
        String alert = "message " + item.messageId() + " of flow " + flow + " was claimed " + token + " times (" + bound(item)
                + " hand-outs its bound allows) and could not be parked: " + unparkable + "; work item " + item.seq();
        Supplier<Future<Boolean>> hold = () -> queue.hold(item.seq(), token);
        return sendSettle(lease, token, "held", hold, resend ? hold : null).transform(answer -> {
            if (answer.failed()) {
                Throwable cause = answer.cause();
                if (cause instanceof FencedException) return gaveUp(lease, token, "held", cause);
                LOG.log(System.Logger.Level.ERROR, alert + " could not be held either (" + cause + "): it is left to its lease", unparkable);
                suppressing(cause, this::leftToLease);
                return Future.failedFuture(cause);
            }
            Sent<Boolean> held = answer.result();
            if (held.answer()) {
                late(lease, token, "held");
                LOG.log(System.Logger.Level.ERROR, alert + " held for a human (never claimed again, it blocks its key)", unparkable);
            } else if (held.resent()) {
                LOG.log(System.Logger.Level.ERROR, alert + " not held by this send: an earlier send may have held it, or it was claimed again, held or"
                        + " completed meanwhile (attempt " + token + "), it is left to its holder", unparkable);
            } else {
                staleSettles.incrementAndGet();
                LOG.log(System.Logger.Level.ERROR, alert + " not held: claimed again, held or completed meanwhile (attempt " + token
                        + "), it is left to its holder", unparkable);
            }
            return Future.succeededFuture();
        });
    }

    /** A complete of {@code lease}'s item under {@code token} answered: late or stale as it answered, and the node of its key's next row told. */
    private void completed(Lease lease, int token, Sent<WorkQueue.Completion> removed) {
        if (removed.answer().completed()) late(lease, token, "completed");
        else stale(lease.item, token, "completed", removed.resent());
        removed.answer().nextNode().ifPresent(this::announce);   // committed: the key's next row is that node's
    }

    /**
     * A settle ({@code what}: completed, deferred, stopped, held) of {@code lease}'s item given up: left to its lease. One whose last try
     * was withheld by the closed fence logs one WARNING and does not fail the round; any other logs one WARNING and fails it with
     * {@code cause}. A throw of leaving it is carried on {@code cause} as suppressed.
     */
    private Future<Void> gaveUp(Lease lease, int token, String what, Throwable cause) {
        WorkQueue.Item item = lease.item;
        suppressing(cause, this::leftToLease);
        String message = "message " + item.messageId() + " of flow " + flow + " (work item " + item.seq() + ", attempt " + token + ") finished at worker "
                + workerId;
        if (cause instanceof FencedException) {
            LOG.log(System.Logger.Level.WARNING, message + " while the node's fence is closed: left unsettled for whoever runs it next");
            return Future.succeededFuture();
        }
        LOG.log(System.Logger.Level.WARNING, message + " but could not be " + what + " and is left to its lease (" + policy.lease() + "): " + cause, cause);
        return Future.failedFuture(cause);
    }

    /**
     * A settle of {@code lease}'s item under {@code token} that the queue answered as done ({@code what}): one WARNING when it answered
     * after the item's lease ran out. The row was skipped by this node's claims meanwhile, so it ran once all the same.
     */
    private void late(Lease lease, int token, String what) {
        Instant until = lease.until();
        Instant now = clock.instant();
        if (!now.isAfter(until)) return;
        WorkQueue.Item item = lease.item;
        LOG.log(System.Logger.Level.WARNING, "message " + item.messageId() + " of flow " + flow + " (work item " + item.seq() + ", attempt " + token
                + ") was " + what + " at worker " + workerId + " " + Duration.between(until, now) + " after its lease ran out at " + until);
    }

    /**
     * A complete, fast path, defer or stop the queue answered stale; {@code not} names what was not done. Its first try: counted, one
     * WARNING. A later try ({@code resent}): one INFO, not counted, for an earlier try may have landed. Never tried again.
     */
    private void stale(WorkQueue.Item item, int token, String not, boolean resent) {
        String message = "message " + item.messageId() + " of flow " + flow + " (work item " + item.seq() + ", attempt " + token + ") finished at worker " + workerId;
        if (resent) {
            LOG.log(System.Logger.Level.INFO, message + " and its settle, sent again, answered that it holds the row no longer: an earlier send may have"
                    + " landed, or the row was claimed again, held or completed meanwhile; not " + not + " by this send");
            return;
        }
        staleSettles.incrementAndGet();
        LOG.log(System.Logger.Level.WARNING, message + " but was claimed again, held or completed meanwhile; left to its holder, not " + not);
    }

    /**
     * Sends the settle of {@code lease}'s item under {@code token}, read once by the caller, until one try is answered: {@code first}
     * once, then, after a try that failed or was withheld, {@code again} (null: never) on the timer, one try at a time. Before each
     * try the node's fence is read: closed, nothing is sent and the try is withheld, failed with a {@link FencedException}. The
     * k-th try after a failed or withheld one waits {@link #resendWait} after it; no try starts later than two leases after the first
     * one failed or was withheld. A try that throws, or a fence that throws, is a failed try. The item stays among the running ones,
     * which this node's claims skip, until the returned future ends.
     *
     * @param what what the settle does, for the logs: completed, deferred, stopped, held
     * @return the first answer, with whether a try failed or was withheld before it and when each failed try failed; or failed with
     *     the last try's cause once the window ended (a {@link FencedException} when that try was withheld), or with the timer's throw
     *     when it refused to arm a try, that try's cause suppressed on it. Never thrown
     */
    private <T> Future<Sent<T>> sendSettle(Lease lease, int token, String what, Supplier<Future<T>> first, Supplier<Future<T>> again) {
        Resend<T> settle = new Resend<>(lease, token, what, again);
        settle.send(first);
        return settle.done.future();
    }

    /** How long the {@code k}-th try after a failed or withheld one waits after it: a thirtieth of the lease, doubled each time, at most a third. */
    private Duration resendWait(int k) {
        Duration cap = policy.lease().dividedBy(3);
        if (k >= 30) return cap;
        Duration wait = policy.lease().dividedBy(30).multipliedBy(1L << k);
        return wait.compareTo(cap) < 0 ? wait : cap;
    }

    /**
     * A settle's first {@code answer}: {@code resent} when a try failed or was withheld before it; {@code failed}, the instants the
     * tries that were sent and failed failed at, in order; {@code at}, the instant the try that answered was sent.
     */
    private record Sent<T>(T answer, boolean resent, List<Instant> failed, Instant at) {
    }

    /**
     * One settle in {@link #sendSettle}. Its tries come one at a time, each after the one before ended — its fields are read and
     * written by one try at a time, the timer's scheduling and the future's completion ordering them —, and under no monitor.
     */
    private final class Resend<T> {
        private final Lease lease;
        private final int token;
        private final String what;
        private final Supplier<Future<T>> again;
        private final Promise<Sent<T>> done = Promise.promise();
        private final List<Instant> failed = new ArrayList<>();
        private final AtomicReference<Runnable> armed = new AtomicReference<>();   // the next try, armed and not started: taken once
        private Instant windowEnd;   // null until a try failed or was withheld
        private int waits;           // the tries armed after a failed or withheld one
        private Throwable last;      // the cause of the try before the armed one: written before it is armed, read after it is taken

        Resend(Lease lease, int token, String what, Supplier<Future<T>> again) {
            this.lease = lease;
            this.token = token;
            this.what = what;
            this.again = again;
        }

        /** One try of {@code call}, under the fence. */
        void send(Supplier<Future<T>> call) {
            boolean open;
            try {
                open = fence.getAsBoolean();
            } catch (Throwable thrown) {
                failed(thrown, false);
                return;
            }
            if (!open) {
                failed(new FencedException("the node's fence is closed: the settle of work item " + lease.item.seq() + " was not sent"), false);
                return;
            }
            if (windowEnd != null) resentSettles.incrementAndGet();
            Instant at = clock.instant();
            Future<T> answer;
            try {
                answer = call.get();
            } catch (Throwable thrown) {   // a queue that throws instead of failing its future: a failed try
                failed(thrown, true);
                return;
            }
            answer.onComplete(a -> {
                if (a.failed()) failed(a.cause(), true);
                else done.tryComplete(new Sent<>(a.result(), windowEnd != null, List.copyOf(failed), at));
            });
        }

        /** The try that was {@code sent}, or withheld, failed with {@code cause}: the next one armed, or the settle given up. */
        private void failed(Throwable cause, boolean sent) {
            Throwable end = cause;
            try {
                Instant now = clock.instant();
                if (sent) failed.add(now);
                boolean firstFailure = windowEnd == null;
                if (firstFailure) windowEnd = now.plus(policy.lease().multipliedBy(2));
                Duration wait = resendWait(waits);
                if (again == null || workers.isClosing() || now.plus(wait).isAfter(windowEnd)) return;   // given up in the finally
                last = cause;
                Runnable next = () -> send(again);
                armed.set(next);
                armedResends.add(this);
                waits++;
                end = null;
                timer.schedule(wait, () -> {   // the timer sends one queue call; the answer is handled where it completes
                    if (armed.compareAndSet(next, null)) {
                        armedResends.remove(this);
                        next.run();
                    }
                });
                if (workers.isClosing()) {   // the node began to close while it was armed
                    giveUp();
                    return;
                }
                if (firstFailure) {
                    WorkQueue.Item item = lease.item;
                    LOG.log(System.Logger.Level.WARNING, "message " + item.messageId() + " of flow " + flow + " (work item " + item.seq() + ", attempt "
                            + token + ") finished at worker " + workerId + " but could not be " + what + " (" + cause + "): sent again under the same"
                            + " attempt until " + windowEnd, cause);
                }
            } catch (RuntimeException | Error refused) {   // the timer refused the next try: the settle is given up with its throw
                if (armed.getAndSet(null) != null) armedResends.remove(this);
                if (refused != cause) refused.addSuppressed(cause);
                end = refused;
            } finally {
                if (end != null) done.tryFail(end);
            }
        }

        /** The node closes: a try armed and not started is not sent, and the settle is given up with the cause of the try before it. */
        void giveUp() {
            if (armed.getAndSet(null) == null) return;   // none armed, or its timer started it
            armedResends.remove(this);
            done.tryFail(last);
        }
    }

    /** {@link Workers#closing()}: every settle of this worker with a try armed to be sent again is given up. */
    void giveUpResends() {
        for (Resend<?> settle : armedResends) settle.giveUp();
    }

    /**
     * A chain's end, its last run {@code lease}'s: out of the running items, or replaced by the lease of a claim of the same item
     * that came once its settle had read the token, returned for the caller to run; null when there is none. A claim while a
     * backlog is known, or when a defer of the item landed and the row may be due already: a claim skipped it while it was held.
     */
    private Lease finished(Lease lease) {
        WorkQueue.Item item = lease.item;
        boolean skipped = lease.dueBy(clock.instant());
        Lease again = null;
        Promise<Void> due;
        boolean claim;
        synchronized (lock) {
            running.remove(item.seq());
            WorkQueue.Item reclaimed = lease.reclaimed();
            if (reclaimed != null) {
                again = new Lease(reclaimed, lease.reclaimedAt());
                running.put(item.seq(), again);
            }
            due = closeDue();
            claim = backlog || skipped;
        }
        closeProducers(due);
        if (claim) pollFor("after message " + item.messageId() + " finished");
        return again;
    }

    /**
     * The close to run now: the asked one, once nothing runs, no slot is reserved and no claim is in flight; else null. Under the
     * lock. After the stop no claim starts, no slot is reserved and a fast path keeps its item in the slot until the next one
     * takes it, so that state is final: it is reached once — by the close, a claim's return, a slot's cancel or a chain's end. A
     * stopped worker that reached it leaves its flow's holders.
     */
    private Promise<Void> closeDue() {
        letGoWhenDone();
        return closed != null && !claiming && running.isEmpty() && reserved == 0 ? closed : null;
    }

    /** Under the lock: a stopped worker that holds nothing (no claim in flight, no item running, no slot reserved) leaves its flow's holders. */
    private void letGoWhenDone() {
        if (holder && stopped && !claiming && running.isEmpty() && reserved == 0) {
            holder = false;
            workers.letGo(flow, this);
        }
    }

    private void closeProducers(Promise<Void> due) {
        if (due != null) producers.close().onComplete(due);
    }

    /**
     * What a run decided for its item: complete it, leave it to its lease, hold it ({@code unparkable}: past the bound, the park
     * failed), defer it by {@code delay} (a failed attempt with retries left) or stop its key with the DLQ row {@code stop} (a keyed
     * item parked).
     */
    private record Verdict(boolean complete, Throwable unparkable, Duration delay, Parked stop) {
        static final Verdict COMPLETE = new Verdict(true, null, null, null);
        static final Verdict LEAVE = new Verdict(false, null, null, null);

        static Verdict hold(Throwable unparkable) { return new Verdict(false, unparkable, null, null); }

        static Verdict defer(Duration delay) { return new Verdict(false, null, delay, null); }

        static Verdict stop(Parked parked) { return new Verdict(false, null, null, parked); }
    }

    /** Where the renewals of a lease stand: one scheduled or in flight, stopped as lost, or ended with the run. */
    private enum Renewal { RENEWING, LOST, ENDED }

    /**
     * The lease of one running item: renewed every third of the policy's lease, fenced by its token — the attempts of this
     * worker's newest claim of the item, read when a renewal fires — until the run ends or it is lost; a claim adopted later
     * moves the token and resumes a lost lease. Once the settle has read the token, a claim of the item is kept for the run
     * after this one instead. It knows when the lease runs out at the latest: the send of its hand-out, of an adopted claim or of
     * its last renewal that answered renewed, plus the policy's lease. It also knows the earliest a defer that landed may
     * have made its row due: the defer's send plus its wait.
     */
    private final class Lease {
        final WorkQueue.Item item;          // as the run was started with
        private int token;                  // guarded by this
        private Timer.Cancellable next;     // guarded by this
        private Renewal renewal = Renewal.RENEWING;   // guarded by this
        private WorkQueue.Cancel cancel;    // guarded by this: the operator's cancel the item is known to be marked with, null: none
        private boolean settling;           // guarded by this: the settle has read the token
        private WorkQueue.Item reclaimed;   // guarded by this: the claim of the item that came once the settle read the token
        private Instant reclaimedAt;        // guarded by this: when that claim was sent
        private Instant until;              // guarded by this: when the lease runs out at the latest
        private Instant due;                // guarded by this: the earliest its row may be due by a defer that landed, null: none

        /** The lease of {@code item}, handed out by a call sent at {@code sent}. */
        Lease(WorkQueue.Item item, Instant sent) {
            this.item = item;
            this.token = item.attempts();
            this.cancel = item.cancel().orElse(null);
            this.until = sent.plus(policy.lease());
        }

        synchronized Instant until() { return until; }

        /** A defer of the item landed: its row may be due from {@code at} on. */
        synchronized void dueAt(Instant at) {
            if (due == null || at.isBefore(due)) due = at;
        }

        /**
         * Whether the item's row may be due at {@code now} by a defer that landed, while this node still held it: a claim of the node
         * (the retry wake's, the tick's) skipped it meanwhile, so the worker claims again once it lets go.
         */
        synchronized boolean dueBy(Instant now) {
            return due != null && !due.isAfter(now);
        }

        /**
         * A renewal sent at {@code sent} answered renewed: the lease holds at least until then plus the policy's lease. A renewal
         * sent before a later claim, adoption or renewal answered never moves the end back.
         */
        synchronized void heldFrom(Instant sent) {
            Instant held = sent.plus(policy.lease());
            if (held.isAfter(until)) until = held;
        }

        synchronized WorkQueue.Cancel cancel() { return cancel; }

        /** The stop the run of the item gets for the cancel this lease knows of; null when it knows of none. */
        synchronized Runs.Cancelled stopping() { return cancel == null ? null : cancelled(cancel); }

        /** {@code found}, the mark a claim or a renewal answered: true when it is news to this lease, which keeps it from now on. */
        private synchronized boolean learnt(Optional<WorkQueue.Cancel> found) {
            if (cancel != null || found.isEmpty()) return false;
            cancel = found.get();
            return true;
        }

        /** The run of the item, on this node, stopped by the cancel this lease knows of. */
        void stopRun() {
            runs.stop(item.messageId(), stopping());
        }

        synchronized void renewLater() {
            next = timer.schedule(policy.lease().dividedBy(3), this::renew);
        }

        synchronized int token() { return token; }

        /** The token the settle is fenced by; from now on a claim of the item is not adopted but kept for the next run. */
        synchronized int settling() {
            settling = true;
            return token;
        }

        /** The claim of the item that came once the settle had read the token; null when there was none. */
        synchronized WorkQueue.Item reclaimed() { return reclaimed; }

        /** When {@link #reclaimed()}'s claim was sent. */
        synchronized Instant reclaimedAt() { return reclaimedAt; }

        /**
         * This worker claimed the item again while it runs, by a claim sent at {@code sent}: the newer attempts are the token from now on; a lost lease is renewed
         * again. True when the claim told of a cancel this lease did not know of: the caller stops the run. Once the settle has
         * read the token the claim is only kept, for the run after this one ({@link #reclaimed()}), and the answer is false.
         */
        synchronized boolean adopt(WorkQueue.Item again, Instant sent) {
            if (settling) {
                reclaimed = again;
                reclaimedAt = sent;
                return false;
            }
            token = again.attempts();
            until = sent.plus(policy.lease());
            if (renewal == Renewal.LOST) {
                renewal = Renewal.RENEWING;
                renewLater();
            }
            return learnt(again.cancel());
        }

        /**
         * The run ended (or never started): nothing is renewed from now on, and the answer of a renewal in flight is ignored; true
         * when it was found lost. No renewal to cancel when the first one could not be armed.
         */
        synchronized boolean stop() {
            boolean lost = renewal == Renewal.LOST;
            renewal = Renewal.ENDED;
            if (next != null) next.cancel();
            return lost;
        }

        private void renew() {
            int asked;
            synchronized (this) {
                if (renewal == Renewal.ENDED) return;   // fired as the run ended
                asked = token;
            }
            Instant sent = clock.instant();
            queue.renewRow(item.seq(), asked, policy.lease()).onComplete(answer -> renewed(asked, sent, answer));
        }

        /**
         * A false answer is a lost lease only for the token still current; one for a token an adopted claim superseded is not. An
         * answer that tells of a cancel stops the run. A renewal sent at {@code sent} that answered renewed holds the lease until
         * then plus the policy's lease.
         */
        private void renewed(int asked, Instant sent, AsyncResult<WorkQueue.Renewal> answer) {
            boolean lost;
            boolean marked;
            synchronized (this) {
                if (answer.succeeded() && answer.result().renewed()) heldFrom(sent);
                if (renewal == Renewal.ENDED) return;   // the run ended while the renewal was in flight: its answer no longer matters
                lost = answer.succeeded() && !answer.result().renewed() && asked == token;
                if (lost) renewal = Renewal.LOST;
                else renewLater();
                marked = answer.succeeded() && learnt(answer.result().cancel());
            }
            if (marked) stopRun();
            if (lost) {
                LOG.log(System.Logger.Level.WARNING, "lease lost: message " + item.messageId() + " of flow " + flow + " (work item " + item.seq() + ", attempt "
                        + asked + ") runs on at worker " + workerId + " but was claimed again, held or completed meanwhile; its lease is no longer renewed");
            } else if (answer.failed()) {
                LOG.log(System.Logger.Level.WARNING, "the lease of message " + item.messageId() + " of flow " + flow + " (work item " + item.seq()
                        + ") could not be renewed; trying again in " + policy.lease().dividedBy(3) + ": " + answer.cause(), answer.cause());
            }
        }
    }
}
