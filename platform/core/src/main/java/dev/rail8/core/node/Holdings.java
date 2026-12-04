package dev.rail8.core.node;

import dev.rail8.api.Timer;
import io.vertx.core.AsyncResult;
import io.vertx.core.Future;
import io.vertx.core.Promise;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeoutException;

/**
 * One node incarnation's queue in front of the {@link Inputs}: every tick and every release of the node goes through it, one
 * call at a time, each attempt bounded. An attempt still unanswered at its bound (half a lease) is abandoned: the queue goes on,
 * and the attempt's answer, if one ever comes, is ignored.
 *
 * <p>A holding is <em>adopted</em> once a tick's answer granted it, before the queue sends anything else, and stays adopted until
 * its release is sent. A tick releases, by exact token, every holding of this incarnation that is not adopted: since one call
 * runs at a time, such a holding can only be the orphan of an answer that was abandoned or lost. So a holding that the node
 * uses is never released by a tick, and one it never took is released at the next tick.
 *
 * <p>{@link #start} runs a tick at once and then every {@code period}, on the timer, independent of anything the claimant
 * starts or stops. Each tick asks the {@link Claimant} which places it runs, leaves out those it holds, and hands each holding
 * granted to {@link Claimant#granted}. A tick that fails logs one WARNING until a tick succeeds again.
 *
 * @since 0.1
 */
public final class Holdings implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(Holdings.class.getName());

    /**
     * The places the node runs, as the queue's ticks see them. Both methods are called by the queue's ticks, on whichever thread
     * runs them (the timer's, the store's answer, the caller of {@link #start} or {@link #release}), and must not block.
     *
     * @since 0.1
     */
    public interface Claimant {

        /** The {@code CONNECTION} places the node runs now, each with the revision it runs there. */
        List<Inputs.Claim> claims();

        /**
         * A holding a tick granted, adopted already: the claimant uses it or hands it to {@link #release}. One that throws has its
         * holding released by the queue.
         */
        void granted(Inputs.Holding holding);
    }

    /** One call of the queue. */
    private sealed interface Call permits TickCall, ReleaseCall {}

    private record TickCall() implements Call {}

    private record ReleaseCall(Inputs.Holding holding, Promise<Boolean> answer) implements Call {}

    private final String node;
    private final long epoch;
    private final Inputs inputs;
    private final Duration period;
    private final Duration bound;
    private final Timer timer;
    private final Claimant claimant;

    private final Object lock = new Object();
    private final Map<Long, Inputs.Holding> adopted = new HashMap<>();   // guarded by lock: by token
    private final ArrayDeque<Call> queue = new ArrayDeque<>();           // guarded by lock
    private long attempts;                // guarded by lock: the id of the last attempt sent
    private long running;                 // guarded by lock: the attempt sent and neither answered nor abandoned, 0 for none
    private Timer.Cancellable deadline;   // guarded by lock: the running attempt's
    private boolean tickQueued;           // guarded by lock
    private boolean failing;              // guarded by lock: the last tick failed or was abandoned (its WARNING logged)
    private boolean closed;               // guarded by lock
    private Timer.Cancellable next;       // guarded by lock: the next tick

    /**
     * @param node the node's id
     * @param epoch the incarnation's epoch, as its join answered it
     * @param period the time between two ticks
     * @param bound the longest an attempt is waited for: half the node's lease
     */
    public Holdings(String node, long epoch, Inputs inputs, Duration period, Duration bound, Timer timer, Claimant claimant) {
        this.node = Objects.requireNonNull(node, "node");
        this.epoch = epoch;
        this.inputs = Objects.requireNonNull(inputs, "inputs");
        this.period = Objects.requireNonNull(period, "period");
        this.bound = Objects.requireNonNull(bound, "bound");
        if (!period.isPositive() || !bound.isPositive()) throw new IllegalArgumentException("period " + period + " and bound " + bound + " must be positive");
        this.timer = Objects.requireNonNull(timer, "timer");
        this.claimant = Objects.requireNonNull(claimant, "claimant");
    }

    /** Runs a tick now, and then one every period until {@link #close}. */
    public void start() {
        synchronized (lock) {
            if (closed || next != null) return;
        }
        tick();
    }

    /**
     * Releases {@code holding} through the queue: from when its attempt is sent the holding is no longer adopted, so a release
     * that fails or is abandoned leaves it to the next tick. Answers whether exactly that holding was held and is now free; fails
     * as the release failed, or with a {@link TimeoutException} when it was abandoned.
     */
    public Future<Boolean> release(Inputs.Holding holding) {
        Promise<Boolean> answer = Promise.promise();
        synchronized (lock) {
            queue.add(new ReleaseCall(Objects.requireNonNull(holding, "holding"), answer));
        }
        pump();
        return answer.future();
    }

    /** Stops the ticks. Releases asked before or after go on, so a node that stops can still release what it held. */
    @Override public void close() {
        synchronized (lock) {
            closed = true;
            if (next != null) next.cancel();
        }
    }

    private void tick() {
        synchronized (lock) {
            if (closed) return;
            next = timer.schedule(period, this::tick);
            if (tickQueued) return;   // one tick waits at a time
            tickQueued = true;
            queue.add(new TickCall());
        }
        pump();
    }

    /** Sends the next call when none runs. */
    private void pump() {
        Call call;
        long id;
        Set<Long> used;
        Set<String> held;
        synchronized (lock) {
            if (running != 0 || queue.isEmpty()) return;
            call = queue.poll();
            id = ++attempts;
            running = id;
            if (call instanceof TickCall) tickQueued = false;
            if (call instanceof ReleaseCall r) adopted.remove(r.holding().token());
            used = Set.copyOf(adopted.keySet());
            held = Set.copyOf(adopted.values().stream().map(Inputs.Holding::place).toList());
            deadline = timer.schedule(bound, () -> abandon(id, call));
        }
        switch (call) {
            case TickCall t -> Future.<List<Inputs.Claim>>future(p -> p.complete(claimant.claims()))
                    .map(claims -> claims.stream().filter(c -> !held.contains(c.place())).toList())
                    .compose(claims -> inputs.tick(node, epoch, claims, used))
                    .onComplete(answer -> ticked(id, answer));
            case ReleaseCall r -> Future.<Boolean>future(p -> inputs.release(node, epoch, r.holding()).onComplete(p))
                    .onComplete(answer -> released(id, r, answer));
        }
    }

    /** Attempt {@code id} reached its bound unanswered: abandoned, and the queue goes on. */
    private void abandon(long id, Call call) {
        synchronized (lock) {
            if (running != id) return;   // answered in time: the cancel came too late
            running = 0;
            if (call instanceof TickCall) failing("was abandoned, unanswered after " + bound);
        }
        if (call instanceof ReleaseCall r) {
            LOG.log(System.Logger.Level.WARNING, "node " + node + " (epoch " + epoch + ") abandoned the release of " + r.holding()
                    + ", unanswered after " + bound + ": the next tick releases it");
            r.answer().fail(new TimeoutException("the release of " + r.holding() + " was unanswered after " + bound));
        }
        pump();
    }

    private void ticked(long id, AsyncResult<Inputs.Tick> answer) {
        synchronized (lock) {
            if (running != id) return;   // abandoned at its bound: what it granted is an orphan for the next tick
            running = 0;
            deadline.cancel();
            if (answer.failed()) {
                failing("failed: " + answer.cause());
            } else {
                failing = false;
                for (Inputs.Holding h : answer.result().granted()) adopted.put(h.token(), h);   // before the queue sends anything else
            }
        }
        if (answer.succeeded()) {
            for (Inputs.Holding h : answer.result().released()) {
                LOG.log(System.Logger.Level.WARNING, "node " + node + " (epoch " + epoch + ") released " + h
                        + ": a holding granted by an answer it never took");
            }
            for (Inputs.Holding h : answer.result().granted()) {
                try {
                    claimant.granted(h);
                } catch (RuntimeException e) {
                    LOG.log(System.Logger.Level.WARNING, "node " + node + " could not take " + h + ": it is released", e);
                    release(h);
                }
            }
        }
        pump();
    }

    private void released(long id, ReleaseCall r, AsyncResult<Boolean> answer) {
        synchronized (lock) {
            if (running != id) return;   // abandoned at its bound, its answer failed already
            running = 0;
            deadline.cancel();
        }
        if (answer.failed()) {
            LOG.log(System.Logger.Level.WARNING, "node " + node + " (epoch " + epoch + ") could not release " + r.holding()
                    + ": the next tick releases it", answer.cause());
        }
        r.answer().handle(answer);
        pump();
    }

    private void failing(String what) {
        if (!failing) LOG.log(System.Logger.Level.WARNING, "node " + node + " (epoch " + epoch + ") could not hold its inputs "
                + "(logged once until a tick succeeds): a tick " + what);
        failing = true;
    }
}
