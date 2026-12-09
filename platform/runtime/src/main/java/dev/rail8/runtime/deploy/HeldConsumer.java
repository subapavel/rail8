package dev.rail8.runtime.deploy;

import dev.rail8.api.Consumer;
import dev.rail8.api.Timer;
import dev.rail8.api.adapter.Mode;
import dev.rail8.core.node.Inputs;
import dev.rail8.runtime.adapter.InputGate;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * One generation of an input that receives on one node at a time (a lasting connection, or a legacy component that polls), run
 * on the node's holding of its place: the inner consumer runs only while this node holds the place, and takes a message only
 * while its gate is open — this generation was not given up, its holding not released, and the node's fence open.
 *
 * <p>{@link #start} takes the place in the node's {@link Places} and completes at once: a partner or a store down never fails a
 * deploy. It fails only while another consumer of this node still has the place ({@link StillHeld}): one being stopped, or one
 * whose start never settled. From then on, every {@code period} on the timer, and at once when its flow opens ({@link #opened}),
 * it asks {@code barrier} whether the flow's new generation may start ({@link Inputs#barrier}: the deploy that made it committed,
 * and no older generation of the flow still holds its place); once it may, after the wait the barrier answered, the place is
 * claimed at the node's ticks, the first of them sent at once. When a tick grants it,
 * on a virtual thread of its own: the node's fence is read (closed: the holding is released and the place claimed again at the
 * next period); the inner consumer is built from {@code build}, given its gate ({@link InputGate}, when it gates its own
 * messages), and started on a virtual thread of its own, its start bounded by {@code bound}.
 *
 * <p>The holding is released only once nothing of this generation can still take a message: a start that fails, an inner that
 * breaks ({@link Consumer#broken}) and a stop each close the gate first, stop the inner once its start settled, and release the
 * holding once that stop settled (each message handed to the flow has its {@code Ack} by then); then {@link #broken} fails with
 * the cause, and the restart's backoff comes before the next generation claims the place again. A start that has not settled at
 * {@code bound} closes the gate and keeps the holding: the part may still be opening the source. That is an ERROR naming the
 * node, and {@link #broken} fails with a cause that names it ({@link StillHeld}); once the late start settles, the inner is
 * stopped and the holding released, and until then a later generation of the place on this node fails its start with the same
 * cause. Restarting the node frees the place.
 *
 * <p>{@link #stop} gives the place up: it closes the gate, stops the inner once its start settled, releases the holding once
 * that stop settled, and completes as that stop did; while it claims and holds nothing it completes at once.
 */
final class HeldConsumer implements Consumer, Claimer {

    private static final System.Logger LOG = System.getLogger(HeldConsumer.class.getName());

    /**
     * The places this node's held consumers have, and its queue in front of the {@link Inputs}: the node's one {@code Holdings},
     * whose claimant lists the places claimed here and hands a grant to the one that claims it.
     */
    interface Places {

        /** Takes {@code place} for {@code consumer}: false while another consumer of this node has it. */
        boolean take(String place, Claimer consumer);

        /** Gives {@code place} up, when {@code consumer} has it. */
        void leave(String place, Claimer consumer);

        /** The consumer that has {@code place} now, if any. */
        Optional<Claimer> of(String place);

        /** Releases {@code holding} through the node's queue; completes once that settled, never failed. */
        Future<Void> release(Inputs.Holding holding);

        /** Releases {@code holding} after its {@code round} ran, with its {@code result}, through the node's queue; completes once that settled, never failed. */
        Future<Void> release(Inputs.Holding holding, Inputs.Round round, Inputs.Result result);

        /** The consumer of {@code place} claims it again after its round's release: the node's queue arms the attempt for its next round. */
        void claimsAgain(String place);

        /** The consumer of {@code place} starts claiming it: the node's queue ticks at once, not at the next tick of its period. */
        void claims(String place);
    }


    /** Why a generation does not take its place: another one of this node still has it, and why. */
    static final class StillHeld extends IllegalStateException {
        StillHeld(String message) {
            super(message);
        }
    }

    private enum State { NEW, BARRED, CLAIMING, HELD, DONE }

    private final String flow;
    private final String node;
    private final String place;
    private final String revision;
    private final Places places;
    private final Supplier<Future<Optional<Duration>>> barrier;
    private final Function<BooleanSupplier, Consumer> build;
    private final BooleanSupplier fence;
    private final Duration bound;
    private final Duration period;
    private final Timer timer;
    private final UnaryOperator<Throwable> scrubbed;
    private final Promise<Void> broken = Promise.promise();

    /** Open while this generation takes messages: set before its inner starts, closed for good once it is given up. */
    private volatile boolean open;
    /** Why this generation keeps its place without taking messages: its start did not settle in time; null otherwise. */
    private volatile String stalled;

    // guarded by this
    private State state = State.NEW;
    private boolean stopping;
    private Inputs.Holding holding;
    private Consumer inner;
    /** The inner's start, once called. */
    private Future<Void> started;
    private Timer.Cancellable next = () -> false;
    /** Whether the generation still asks its barrier: no answer has cleared it yet. */
    private boolean asking = true;
    /** The latest ask armed; an ask, or its answer, that is not the latest does nothing. */
    private long asks;
    /** Completes once the holding is released or was never taken; what stop() returns after the inner's stop. */
    private final Promise<Void> left = Promise.promise();

    /**
     * @param flow the flow's qualified id, for the logs
     * @param node the node's id, which an unsettled start's ERROR and cause name
     * @param place the place: the connection's key and the input's place fields, or a legacy component's polled place
     * @param revision the flow's hash: the node claims the place for this revision
     * @param barrier whether the generation may start now: empty while barred, else how long it waits first
     * @param build builds the inner consumer whose messages pass while the gate it is given is open
     * @param fence the node's fence: no message passes while it is closed
     * @param bound how long the inner's start may take
     * @param period how often a barred generation asks again
     * @param scrubbed what a failure is logged as
     */
    HeldConsumer(String flow, String node, String place, String revision, Places places, Supplier<Future<Optional<Duration>>> barrier,
                 Function<BooleanSupplier, Consumer> build, BooleanSupplier fence, Duration bound, Duration period, Timer timer,
                 UnaryOperator<Throwable> scrubbed) {
        this.flow = Objects.requireNonNull(flow, "flow");
        this.node = Objects.requireNonNull(node, "node");
        this.place = Objects.requireNonNull(place, "place");
        this.revision = Objects.requireNonNull(revision, "revision");
        this.places = Objects.requireNonNull(places, "places");
        this.barrier = Objects.requireNonNull(barrier, "barrier");
        this.build = Objects.requireNonNull(build, "build");
        this.fence = Objects.requireNonNull(fence, "fence");
        this.bound = Objects.requireNonNull(bound, "bound");
        this.period = Objects.requireNonNull(period, "period");
        this.timer = Objects.requireNonNull(timer, "timer");
        this.scrubbed = Objects.requireNonNull(scrubbed, "scrubbed");
    }

    /** Takes the place and asks the barrier at once; fails, taking nothing, while another consumer of this node has the place. Called once. */
    @Override
    public Future<Void> start() {
        synchronized (this) {
            if (state != State.NEW || stopping) return Future.failedFuture(new IllegalStateException("flow '" + flow + "': its input was started already"));
            state = State.BARRED;
        }
        boolean taken = places.take(place, this);   // outside this lock: the first take starts the node's queue, which asks every consumer
        synchronized (this) {
            if (!taken || stopping) {
                if (taken) places.leave(place, this);
                state = State.DONE;
                left.tryComplete();
                return Future.failedFuture(taken ? new IllegalStateException("flow '" + flow + "': its input was stopped as it started")
                        : still(node, place, places.of(place).orElse(null)));
            }
            long first = ++asks;   // supersedes an ask an opening that found it before this made
            next = timer.schedule(Duration.ZERO, () -> ask(first));
        }
        return Future.succeededFuture();
    }

    /** Why {@code node} did not take {@code place}: the cause the consumer {@code other} that has it gives, or that one is being stopped. */
    static StillHeld still(String node, String place, @Nullable Claimer other) {
        String why = other == null ? null : other.stalled();
        return new StillHeld(why != null ? why : "node " + node + " still holds input '" + place + "' for a generation that is being stopped");
    }

    @Override
    public Future<Void> broken() {
        return broken.future();
    }

    @Override public String revision() {
        return revision;
    }

    @Override public Mode mode() {
        return Mode.CONNECTION;
    }

    @Override public synchronized boolean claiming() {
        return state == State.CLAIMING && !stopping;
    }

    @Override public @Nullable String stalled() {
        return stalled;
    }

    /** Never: a lasting holding is granted with no round. */
    @Override public void granted(Inputs.Holding granted, Inputs.Round round) {
        throw new IllegalStateException("flow '" + flow + "': input '" + place + "' is held by one lasting connection, not in rounds");
    }

    /** Its flow opened: while barred, it asks its barrier again at once rather than at its next ask. Never blocks. */
    @Override public void opened() {
        long now;
        synchronized (this) {
            if (stopping || state != State.BARRED || !asking) return;
            next.cancel();
            now = ++asks;
        }
        ask(now);
    }

    /** The ask {@code token} while barred: the barrier asked on a virtual thread, never on the timer's thread. */
    private void ask(long token) {
        synchronized (this) {
            if (stopping || state != State.BARRED || token != asks) return;
        }
        Thread.ofVirtual().name("rail8-input-" + flow).start(() -> {
            Future<Optional<Duration>> answer = Future.future(p -> barrier.get().onComplete(p));
            answer.otherwiseEmpty().await();
            synchronized (this) {
                if (stopping || state != State.BARRED || token != asks) return;
                if (answer.failed() || answer.result().isEmpty()) {
                    if (answer.failed()) LOG.log(System.Logger.Level.DEBUG, "flow '" + flow + "': the start barrier of its input could not be read: "
                            + scrubbed.apply(answer.cause()));
                    next = timer.schedule(period, () -> ask(token));
                    return;
                }
                asking = false;
                next = timer.schedule(answer.result().get(), this::cleared);   // an older generation's fence may be open until then
            }
        });
    }

    /** The barrier cleared and its wait passed: the node's ticks claim the place from now on, the first of them at once. */
    private void cleared() {
        if (claim()) places.claims(place);
    }

    /** The node's ticks claim the place from now on; answers whether they do. */
    private synchronized boolean claim() {
        if (stopping || state != State.BARRED) return false;
        state = State.CLAIMING;
        return true;
    }

    /**
     * A tick granted the place: the generation starts on a virtual thread of its own. Called by the node's queue; never blocks.
     *
     * @throws IllegalStateException when it no longer claims: the queue releases the holding
     */
    @Override public void granted(Inputs.Holding granted) {
        synchronized (this) {
            if (stopping || state != State.CLAIMING) throw new IllegalStateException("flow '" + flow + "' no longer claims input '" + place + "'");
            state = State.HELD;
            holding = granted;
        }
        Thread.ofVirtual().name("rail8-input-" + flow).start(this::run);
    }

    /** Runs the generation on the holding granted: the fence read, the inner built, given its gate and started. */
    private void run() {
        if (!fence.getAsBoolean()) {   // the node may be losing its lease: the place goes back to the pool
            Inputs.Holding h;
            synchronized (this) {
                h = holding;
                holding = null;
                if (!stopping) state = State.BARRED;
            }
            places.release(h).onComplete(released -> {
                synchronized (this) {
                    if (stopping) {
                        finish();
                        return;
                    }
                    next = timer.schedule(period, this::claim);
                    state = State.BARRED;
                }
            });
            return;
        }
        Consumer c;
        try {
            c = Objects.requireNonNull(build.apply(this::takes), "the component built no consumer");
        } catch (Throwable refused) {   // an Error of a plugin's build too: this generation fails
            giveUp(null, Future.failedFuture(refused), refused);
            return;
        }
        if (c instanceof InputGate gated) gated.gate(this::takes);
        Promise<Void> starting = Promise.promise();
        Future<Void> call = starting.future();
        synchronized (this) {
            if (stopping) {   // stop() came while it was granted: the holding goes back unused
                finish();
                return;
            }
            open = true;
            inner = c;
            started = call;
        }
        // on a thread of its own, outside the lock: a start that blocks its caller is bounded too, and a stop meanwhile is not held up
        Thread.ofVirtual().name("rail8-input-" + flow).start(() -> call(c::start).onComplete(starting));
        if (within(call, bound, timer).failed() && !call.succeeded()) {   // a start that succeeded by now, even past the bound, is used
            if (!call.isComplete()) {
                stall();
                return;
            }
            giveUp(c, call, call.cause());
            return;
        }
        // a break that completed before this listener exists is read at once; a broken() that throws or answers null is a break too
        Future.<Void>future(listened -> c.broken().onComplete(listened)).onComplete(done -> Thread.ofVirtual().name("rail8-input-" + flow)
                .start(() -> giveUp(c, call, done.failed() ? done.cause() : new IllegalStateException("its consumer reported a break without a cause"))));
    }

    /** Whether a message of this generation passes now: it was not given up and the node's fence is open. */
    private boolean takes() {
        return open && fence.getAsBoolean();
    }

    /**
     * Gives this generation up for {@code cause}: the gate closed, the inner stopped once its start {@code call} settled, the holding released
     * once that stop settled, then {@link #broken} failed. A stopping generation is left to its stop, except one whose stop came before its
     * inner was built ({@code c} null): that stop waits for this run, which releases the holding and completes it.
     */
    private void giveUp(Consumer c, Future<Void> call, Throwable cause) {
        synchronized (this) {
            open = false;
            if (stopping) {   // a stop that came while the inner was being built left the release to this run
                if (c == null && state == State.HELD) finish();
                return;
            }
            if (state != State.HELD) return;
            state = State.DONE;
        }
        stopInner(c, call).otherwiseEmpty().await();
        Inputs.Holding h;
        synchronized (this) {
            h = holding;
            holding = null;
        }
        places.release(h).await();
        places.leave(place, this);
        left.tryComplete();
        broken.tryFail(cause);
    }

    /**
     * The inner's start did not settle at the bound: the gate closed, the holding kept while the part may still be opening the
     * source, an ERROR naming the node, and {@link #broken} failed with a cause that names it. Once the late start settles, the
     * inner is stopped and the holding released.
     */
    private void stall() {
        String why = "the start of its input '" + place + "' did not settle within " + bound + "; node " + node
                + " keeps the input and no node receives on it until that start settles: restarting node " + node + " frees it";
        Consumer c;
        Future<Void> call;
        synchronized (this) {
            open = false;
            stalled = why;
            c = inner;
            call = started;
        }
        LOG.log(System.Logger.Level.ERROR, "flow '" + flow + "': " + why);
        broken.tryFail(new StillHeld(why));
        call.onComplete(settled -> Thread.ofVirtual().name("rail8-input-" + flow).start(() -> {
            synchronized (this) {
                if (state != State.HELD) return;
                state = State.DONE;
            }
            stopInner(c, call).otherwiseEmpty().await();
            LOG.log(System.Logger.Level.INFO, "flow '" + flow + "': the late start of its input '" + place + "' settled; the input is released");
            finish();
        }));
    }

    @Override
    public Future<Void> stop() {
        Consumer c;
        Future<Void> call;
        synchronized (this) {
            if (stopping) return left.future();
            stopping = true;
            open = false;
            next.cancel();
            switch (state) {
                case NEW -> {
                    left.tryComplete();
                    return left.future();
                }
                case DONE -> {
                    return left.future();   // given up: completes once its inner stopped and its holding was released
                }
                case BARRED, CLAIMING -> {
                    state = State.DONE;
                    places.leave(place, this);
                    left.tryComplete();
                    return left.future();
                }
                default -> { }
            }
            if (inner == null) return left.future();   // granted, not yet built: run() finds the stop and releases
            state = State.DONE;
            c = inner;
            call = started;
        }
        return stopInner(c, call).eventually(() -> {
            finish();
            return left.future();
        });
    }

    /** Releases the holding, if one is left, then gives the place up; completes {@link #left}. */
    private void finish() {
        Inputs.Holding h;
        synchronized (this) {
            h = holding;
            holding = null;
            state = State.DONE;
        }
        (h == null ? Future.<Void>succeededFuture() : places.release(h)).onComplete(released -> {
            places.leave(place, this);
            left.tryComplete();
        });
    }

    /** Stops {@code c}, once its start {@code call} settled; completes as that stop did. */
    private Future<Void> stopInner(Consumer c, Future<Void> call) {
        if (c == null) return Future.succeededFuture();
        return call.transform(settled -> call(c::stop)).onFailure(failed -> {
            Throwable shown = scrubbed.apply(failed);
            LOG.log(System.Logger.Level.WARNING, "flow '" + flow + "': its input's consumer did not stop cleanly: " + shown, shown);
        });
    }

    /**
     * Waits until the start {@code call} settled or {@code bound} passed on {@code timer}, whichever comes first, blocking the
     * virtual thread that calls it; answers as {@code call} did, or a {@link TimeoutException} at the bound.
     */
    static Future<Void> within(Future<Void> call, Duration bound, Timer timer) {
        Promise<Void> bounded = Promise.promise();
        Timer.Cancellable limit = timer.schedule(bound, () -> bounded.tryFail(new TimeoutException("its start did not complete within " + bound)));
        call.onComplete(r -> {
            if (r.succeeded()) bounded.tryComplete();
            else bounded.tryFail(r.cause());
        });
        bounded.future().otherwiseEmpty().await();
        limit.cancel();
        return bounded.future();
    }

    /** The future {@code call} returned; a throw or no future fails it. */
    static Future<Void> call(Supplier<Future<Void>> call) {
        try {
            return Objects.requireNonNull(call.get(), "the consumer answered no future");
        } catch (Throwable failed) {   // an Error of a plugin's consumer too
            return Future.failedFuture(failed);
        }
    }
}
