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
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;

/**
 * One node incarnation's queue in front of the {@link Inputs}: every tick and every release of the node goes through it, one
 * call at a time, each attempt bounded. An attempt still unanswered at its bound (half a lease, on the node's monotonic clock) is
 * abandoned: the queue goes on, and the attempt's answer, if one ever comes, is ignored, also when it comes before the timer of
 * its bound has run.
 *
 * <p>A holding is <em>adopted</em> once a tick's answer granted it, before the queue sends anything else, and stays adopted until
 * its release is sent. A tick releases, by exact token, every holding of this incarnation that is not adopted and that an earlier
 * attempt granted: since one call is sent at a time, such a holding can only be the orphan of an answer that was abandoned or
 * lost. So a holding that the node uses is never released by a tick, also by one that reaches the store late, and one it never
 * took is released at the next tick.
 *
 * <p>{@link #start} runs a tick at once and then every {@code period}, on the timer, independent of anything the claimant
 * starts or stops. Each tick asks the {@link Claimant} which places it runs, leaves out those it holds, and hands each holding
 * granted to {@link Claimant#granted}: at once when its grant answered no wait, else once that wait has passed on the timer,
 * counted from the answer (a forced handoff: the old holder's fence may still be open until then). A tick that fails logs one
 * WARNING until a tick succeeds again. {@link #tickNow} sends one more tick at once.
 *
 * <p>A place in {@code ROUNDS} is claimed by every tick while it is not held, and granted only when its round is due. A tick's
 * answer of when a round not granted is due arms one attempt per place on the timer: a tick sent once that wait has passed, never
 * sooner than {@link #FLOOR}. The answer of a round's release arms it the same way once the claimant claims the place again
 * ({@link #claimsAgain}), the wait counted from that answer; an answer that came after its release was abandoned arms nothing. A
 * round due already but not granted is held elsewhere, and a paused input with no run now waits: both are left to the ticks of
 * the period.
 *
 * @since 0.1
 */
public final class Holdings implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(Holdings.class.getName());

    /** The shortest wait before an attempt armed for a round. */
    public static final Duration FLOOR = Duration.ofMillis(100);

    /**
     * The places the node runs, as the queue's ticks see them. Both methods are called by the queue, on whichever thread runs it
     * (the timer's, the store's answer, the caller of {@link #start} or {@link #release}), and must not block.
     *
     * @since 0.1
     */
    public interface Claimant {

        /** The {@code CONNECTION} and {@code ROUNDS} places the node runs now, each with the revision and mode it runs there. */
        List<Inputs.Claim> claims();

        /**
         * A holding a tick granted, adopted already, once its wait has passed: the claimant uses it or hands it to {@link #release}.
         * One that throws has its holding released by the queue.
         */
        void granted(Inputs.Holding holding);

        /**
         * A holding of a place in {@code ROUNDS} a tick granted for {@code round}, adopted already: the claimant runs the round and
         * hands the holding to {@link #release(Inputs.Holding, Inputs.Round, Inputs.Result)}, or, with no round run, to
         * {@link #release(Inputs.Holding)}. One that throws has its holding released by the queue with no round. A claimant that
         * runs no rounds throws.
         */
        default void granted(Inputs.Holding holding, Inputs.Round round) {
            throw new IllegalStateException("it runs no rounds");
        }
    }

    /** One call of the queue. */
    private sealed interface Call permits TickCall, ReleaseCall, RoundCall {}

    private record TickCall() implements Call {}

    private record ReleaseCall(Inputs.Holding holding, Promise<Boolean> answer) implements Call {}

    private record RoundCall(Inputs.Holding holding, Inputs.Round round, Inputs.Result result, Promise<Optional<Inputs.Due>> answer) implements Call {}

    /** A round's release answered {@code due} at {@code at} on the monotonic clock. */
    private record Answered(Inputs.Due due, long at) {}

    private final String node;
    private final long epoch;
    private final Inputs inputs;
    private final Duration period;
    private final Duration bound;
    private final long boundNanos;
    private final LongSupplier nanos;
    private final Timer timer;
    private final Claimant claimant;

    private final Object lock = new Object();
    private final Map<Long, Inputs.Holding> adopted = new HashMap<>();   // guarded by lock: by token
    private final ArrayDeque<Call> queue = new ArrayDeque<>();           // guarded by lock
    private long attempts;                // guarded by lock: the id of the last attempt sent
    private long running;                 // guarded by lock: the attempt sent and neither answered nor abandoned, 0 for none
    private long sentAt;                  // guarded by lock: the running attempt's send, on nanos
    private Timer.Cancellable deadline;   // guarded by lock: the running attempt's
    private boolean pumping;              // guarded by lock: a thread is sending the queue's calls
    private boolean again;                // guarded by lock: a call ended while that thread sent: it looks once more
    private boolean tickQueued;           // guarded by lock
    private boolean failing;              // guarded by lock: the last tick failed or was abandoned (its WARNING logged)
    private boolean closed;               // guarded by lock
    private Timer.Cancellable next;       // guarded by lock: the next tick
    private final Map<String, Timer.Cancellable> armed = new HashMap<>();   // guarded by lock: the attempt armed for each place in rounds
    private final Map<String, Answered> answered = new HashMap<>();   // guarded by lock: a round's release answered, until its place is claimed again

    /**
     * @param node the node's id
     * @param epoch the incarnation's epoch, as its join answered it
     * @param period the time between two ticks
     * @param bound half the node's lease: the longest an attempt is waited for, and the node's fence at its longest, which each
     *              holding it is granted records
     * @param nanos the node's monotonic clock, any origin
     */
    public Holdings(String node, long epoch, Inputs inputs, Duration period, Duration bound, LongSupplier nanos, Timer timer, Claimant claimant) {
        this.node = Objects.requireNonNull(node, "node");
        this.epoch = epoch;
        this.inputs = Objects.requireNonNull(inputs, "inputs");
        this.period = Objects.requireNonNull(period, "period");
        this.bound = Objects.requireNonNull(bound, "bound");
        if (!period.isPositive() || !bound.isPositive()) throw new IllegalArgumentException("period " + period + " and bound " + bound + " must be positive");
        this.boundNanos = bound.toNanos();
        this.nanos = Objects.requireNonNull(nanos, "nanos");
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

    /**
     * Releases {@code holding} after its {@code round} ran, with its {@code result}, through the queue, as {@link #release(Inputs.Holding)}
     * does; the answer is kept until the claimant claims the place again ({@link #claimsAgain}). Answers when the place's next
     * round is due, empty when exactly that holding was not held; fails as the release failed, or with a {@link TimeoutException}
     * when it was abandoned.
     */
    public Future<Optional<Inputs.Due>> release(Inputs.Holding holding, Inputs.Round round, Inputs.Result result) {
        Promise<Optional<Inputs.Due>> answer = Promise.promise();
        synchronized (lock) {
            queue.add(new RoundCall(Objects.requireNonNull(holding, "holding"), Objects.requireNonNull(round, "round"),
                    Objects.requireNonNull(result, "result"), answer));
        }
        pump();
        return answer.future();
    }

    /**
     * The claimant claims {@code place} again after its round's release: arms the attempt for the place's next round, as that
     * release's answer gave it, its wait counted from the answer, so a claimant that claims late is tried at once rather than at
     * the next tick of the period. Nothing when no answer of a round's release waits for the place.
     */
    public void claimsAgain(String place) {
        Answered a;
        synchronized (lock) {
            a = answered.remove(Objects.requireNonNull(place, "place"));
        }
        if (a == null) return;
        Duration passed = Duration.ofNanos(nanos.getAsLong() - a.at());
        Duration left = wait(a.due()).minus(passed);
        arm(place, left.isNegative() ? Duration.ZERO : left);
    }

    /**
     * Sends a tick at once, unless one waits already: a claimant that starts claiming a place is tried without waiting for the
     * next tick of the period. The ticks of the period go on as before.
     */
    public void tickNow() {
        attempt();
    }

    /**
     * Stops the ticks and the attempts armed. Releases asked before or after go on, so a node that stops can still release what it held, and a holding
     * still waiting for its handoff is still handed to the claimant.
     */
    @Override public void close() {
        synchronized (lock) {
            closed = true;
            if (next != null) next.cancel();
            armed.values().forEach(Timer.Cancellable::cancel);
            armed.clear();
            answered.clear();
        }
    }

    private void tick() {
        synchronized (lock) {
            if (closed) return;
            next = timer.schedule(period, this::tick);
        }
        attempt();
    }

    /** Queues a tick, unless one waits already. */
    private void attempt() {
        synchronized (lock) {
            if (closed || tickQueued) return;   // one tick waits at a time
            tickQueued = true;
            queue.add(new TickCall());
        }
        pump();
    }

    /**
     * Arms the attempt for {@code due}'s place in place of the one armed before: none when the input is paused with no run now,
     * nor, for a {@code tick}'s answer, when the round is due already (held elsewhere).
     */
    private void arm(Inputs.Due due, boolean tick) {
        if (due.paused() && !due.runNow()) return;
        if (tick && !due.in().isPositive()) return;
        arm(due.place(), wait(due));
    }

    /** How long after {@code due} was answered its attempt is sent: its wait, never less than {@link #FLOOR}. */
    private static Duration wait(Inputs.Due due) {
        return due.in().compareTo(FLOOR) < 0 ? FLOOR : due.in();
    }

    /** Arms the attempt for {@code place}, sent after {@code wait}, in place of the one armed before. */
    private void arm(String place, Duration wait) {
        synchronized (lock) {
            if (closed) return;
            Timer.Cancellable before = armed.remove(place);
            if (before != null) before.cancel();
            Timer.Cancellable[] self = new Timer.Cancellable[1];
            self[0] = timer.schedule(wait, () -> {
                synchronized (lock) {
                    armed.remove(place, self[0]);
                }
                attempt();
            });
            armed.put(place, self[0]);
        }
    }

    /**
     * Sends the queue's calls, one at a time, on one thread at a time: a call that ends while it sends (its answer came at once)
     * makes it look again, so answers that come at once are drained in a loop, never on a deeper stack.
     */
    private void pump() {
        synchronized (lock) {
            if (pumping) {
                again = true;
                return;
            }
            pumping = true;
        }
        while (true) {
            send();
            synchronized (lock) {
                if (!again) {
                    pumping = false;
                    return;
                }
                again = false;
            }
        }
    }

    /** Sends the next call when none runs. */
    private void send() {
        Call call;
        long id;
        Set<Long> used = Set.of();
        Set<String> held = Set.of();
        synchronized (lock) {
            if (running != 0 || queue.isEmpty()) return;
            call = queue.poll();
            id = ++attempts;
            running = id;
            sentAt = nanos.getAsLong();
            switch (call) {
                case TickCall t -> {
                    tickQueued = false;
                    used = Set.copyOf(adopted.keySet());
                    held = Set.copyOf(adopted.values().stream().map(Inputs.Holding::place).toList());
                }
                case ReleaseCall r -> adopted.remove(r.holding().token());
                case RoundCall r -> adopted.remove(r.holding().token());
            }
            deadline = timer.schedule(bound, () -> abandon(id, call));
        }
        Set<Long> adoptedNow = used;
        Set<String> heldNow = held;
        switch (call) {
            case TickCall t -> Future.<List<Inputs.Claim>>future(p -> p.complete(claimant.claims()))
                    .map(claims -> claims.stream().filter(c -> !heldNow.contains(c.place())).toList())
                    .compose(claims -> inputs.tick(node, epoch, id, bound, claims, adoptedNow))
                    .onComplete(answer -> ticked(id, answer));
            case ReleaseCall r -> Future.<Boolean>future(p -> inputs.release(node, epoch, r.holding()).onComplete(p))
                    .onComplete(answer -> released(id, r, r.holding(), r.answer(), answer, () -> { }));
            case RoundCall r -> Future.<Optional<Inputs.Due>>future(p -> inputs.release(node, epoch, r.holding(), r.round(), r.result()).onComplete(p))
                    .onComplete(answer -> released(id, r, r.holding(), r.answer(), answer, () -> {
                        if (answer.succeeded()) answer.result().ifPresent(this::answered);
                    }));
        }
    }

    /** Attempt {@code id} reached its bound unanswered: abandoned, and the queue goes on. */
    private void abandon(long id, Call call) {
        synchronized (lock) {
            if (running != id) return;   // answered in time, or abandoned by a late answer: the cancel came too late
            abandoned(call);
        }
        failed(call);
        pump();
    }

    /** Under the lock: the running attempt is abandoned at its bound. */
    private void abandoned(Call call) {
        running = 0;
        deadline.cancel();
        if (call instanceof TickCall) failing("was abandoned, unanswered after " + bound);
    }

    /** Outside the lock: what an abandoned release owes its caller. */
    private void failed(Call call) {
        switch (call) {
            case TickCall t -> { }
            case ReleaseCall r -> abandonedRelease(r.holding(), r.answer());
            case RoundCall r -> abandonedRelease(r.holding(), r.answer());
        }
    }

    private void abandonedRelease(Inputs.Holding holding, Promise<?> answer) {
        LOG.log(System.Logger.Level.WARNING, "node " + node + " (epoch " + epoch + ") abandoned the release of " + holding
                + ", unanswered after " + bound + ": the next tick releases it");
        answer.fail(new TimeoutException("the release of " + holding + " was unanswered after " + bound));
    }

    /** Under the lock: whether the running attempt's answer comes at or after its bound, whatever its timer has done yet. */
    private boolean late() {
        return nanos.getAsLong() - sentAt >= boundNanos;
    }

    private void ticked(long id, AsyncResult<Inputs.Tick> answer) {
        boolean late;
        synchronized (lock) {
            if (running != id) return;   // abandoned at its bound: what it granted is an orphan for the next tick
            late = late();
            if (late) {
                abandoned(new TickCall());
            } else {
                running = 0;
                deadline.cancel();
                if (answer.failed()) {
                    failing("failed: " + answer.cause());
                } else {
                    failing = false;
                    for (Inputs.Grant g : answer.result().granted()) adopted.put(g.holding().token(), g.holding());   // before the queue sends anything else
                }
            }
        }
        if (!late && answer.succeeded()) {
            for (Inputs.Holding h : answer.result().released()) {
                LOG.log(System.Logger.Level.WARNING, "node " + node + " (epoch " + epoch + ") released " + h
                        + ": a holding granted by an answer it never took");
            }
            for (Inputs.Grant g : answer.result().granted()) {
                if (g.handoff().isPositive()) {
                    timer.schedule(g.handoff(), () -> hand(g));   // a forced handoff: the old holder's fence may be open until then
                } else {
                    hand(g);
                }
            }
            for (Inputs.Due due : answer.result().due()) arm(due, true);
        }
        pump();
    }

    /** Keeps {@code due}, a round's release answered, until the claimant claims its place again: none for a paused input with no run now. */
    private void answered(Inputs.Due due) {
        if (due.paused() && !due.runNow()) return;
        synchronized (lock) {
            if (!closed) answered.put(due.place(), new Answered(due, nanos.getAsLong()));
        }
    }

    /** The answer to release attempt {@code id}: {@code taken} runs before the caller is answered, unless the attempt was abandoned. */
    private <T> void released(long id, Call r, Inputs.Holding holding, Promise<T> promise, AsyncResult<T> answer, Runnable taken) {
        boolean late;
        synchronized (lock) {
            if (running != id) return;   // abandoned at its bound, its answer failed already
            late = late();
            if (late) {
                abandoned(r);
            } else {
                running = 0;
                deadline.cancel();
            }
        }
        if (late) {
            failed(r);
        } else {
            if (answer.failed()) {
                LOG.log(System.Logger.Level.WARNING, "node " + node + " (epoch " + epoch + ") could not release " + holding
                        + ": the next tick releases it", answer.cause());
            }
            taken.run();
            promise.handle(answer);
        }
        pump();
    }

    /** Hands a holding granted to the claimant, with its round when it has one; one it throws on is released with no round. */
    private void hand(Inputs.Grant g) {
        try {
            if (g.round() == null) claimant.granted(g.holding());
            else claimant.granted(g.holding(), g.round());
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "node " + node + " could not take " + g.holding() + ": it is released", e);
            release(g.holding());
        }
    }

    private void failing(String what) {
        if (!failing) LOG.log(System.Logger.Level.WARNING, "node " + node + " (epoch " + epoch + ") could not hold its inputs "
                + "(logged once until a tick succeeds): a tick " + what);
        failing = true;
    }
}
