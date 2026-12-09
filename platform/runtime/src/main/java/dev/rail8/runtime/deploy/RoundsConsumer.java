package dev.rail8.runtime.deploy;

import dev.rail8.api.Consumer;
import dev.rail8.api.Timer;
import dev.rail8.api.adapter.Mode;
import dev.rail8.core.node.Inputs;
import dev.rail8.core.node.Schedule;
import dev.rail8.runtime.adapter.InputGate;
import dev.rail8.runtime.adapter.RoundsInput;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * One generation of an input that works in rounds, run on the node's holding of its place for one round at a time.
 *
 * <p>{@link #start} takes the place in the node's {@link HeldConsumer.Places} and completes at once; it fails only while another
 * consumer of this node still has the place ({@link HeldConsumer.StillHeld}). Every {@code period} it asks {@code barrier}
 * whether the generation may start ({@link Inputs#barrier}), and at once when its flow opens ({@link #opened}); once it may, after
 * the wait answered, it builds the part from {@code build} and starts it (a part in rounds opens nothing), bounded by
 * {@code bound}, and from then on the node's ticks claim the place, the first of them sent at once. A build or start that fails,
 * or does not settle in time, fails {@link #broken}.
 *
 * <p>A tick grants the place when a round is due ({@link #granted(Inputs.Holding, Inputs.Round)}). On a virtual thread of its
 * own the round then runs:
 * <ol>
 *   <li>the node's fence is read and the generation is checked live; either failing, the holding is released with no round, so a
 *       run now its grant consumed is pending again;</li>
 *   <li>the window opens and the part's round runs. The window closes at the first of {@link #LIMIT} after the start, the start of
 *       the stop, and the fence closing (read at each arrival, and every {@code period} for the log below);</li>
 *   <li>once the round returned, every {@code Ack} it was handed settles, and its arrivals not delivered lapse;</li>
 *   <li>the holding is released with the round's result: {@code CUT} when the limit closed the window, {@code FAILED} when the
 *       round threw (its error scrubbed), {@code DONE} otherwise. The store answers when the next round is due.</li>
 * </ol>
 * The start is logged at DEBUG; the result at INFO when the round found something or failed, at WARNING for the first failure
 * in a row, at DEBUG otherwise. Each line names the flow and the place. A round still running {@link #STALL} after its window
 * closed is an ERROR naming the node, which keeps the input until that round returns: its thread is never interrupted.
 *
 * <p>{@link #stop} closes the window; once the round returned and its {@code Ack}s settled, the holding is released, then the
 * part is stopped once, and only then is the place given up for the next generation. A break the part reports ends the
 * generation the same way, then fails {@link #broken}.
 */
final class RoundsConsumer implements Consumer, Claimer {

    private static final System.Logger LOG = System.getLogger(RoundsConsumer.class.getName());

    /** The longest a round's window stays open. */
    static final Duration LIMIT = Duration.ofMinutes(10);

    /** How long after its window closed a round still running is an ERROR. */
    static final Duration STALL = Duration.ofMinutes(1);

    private enum State { NEW, BARRED, BUILDING, CLAIMING, ROUND, DONE }

    private final String flow;
    private final String node;
    private final String place;
    private final String revision;
    private final Schedule schedule;
    private final HeldConsumer.Places places;
    private final Supplier<Future<Optional<Duration>>> barrier;
    private final Function<BooleanSupplier, Consumer> build;
    private final BooleanSupplier fence;
    private final Duration bound;
    private final Duration period;
    private final Timer timer;
    private final UnaryOperator<Throwable> scrubbed;
    private final Promise<Void> broken = Promise.promise();
    /** Completes once the part stopped and the place was given up, or none was taken. */
    private final Promise<Void> left = Promise.promise();

    /** Set while a round runs, when its window closed: by the limit, the stop or the fence. */
    private volatile boolean shut;
    /** The holding of the round that runs; null between rounds. */
    private volatile Inputs.@Nullable Holding holding;
    /** Why this generation keeps its place without a round running: a round that did not return; null otherwise. */
    private volatile @Nullable String stalled;

    // guarded by this
    private State state = State.NEW;
    private boolean stopping;
    private @Nullable Throwable ending;
    private @Nullable Consumer inner;
    private Future<Void> started = Future.succeededFuture();
    private boolean innerStopped;
    private boolean cut;
    /** Whether the running round returned: a stall timer firing after it logs nothing. */
    private boolean returned;
    private Timer.Cancellable next = () -> false;
    /** Whether the generation still asks its barrier: no answer has cleared it yet. */
    private boolean asking = true;
    /** The latest ask armed; an ask, or its answer, that is not the latest does nothing. */
    private long asks;
    private Timer.Cancellable limit = () -> false;
    private Timer.Cancellable watch = () -> false;
    private Timer.Cancellable stall = () -> false;
    /** The rounds that failed in a row, for the log. */
    private int failures;

    /**
     * @param flow the flow's qualified id, for the logs
     * @param node the node's id, which a stalled round's ERROR names
     * @param place the place: the connection's key and the input's place fields
     * @param revision the flow's hash: the node claims the place for this revision
     * @param schedule the schedule of the flow's rounds, which its claims carry
     * @param barrier whether the generation may start now: empty while barred, else how long it waits first
     * @param build builds the part's consumer, a {@link RoundsInput}; an at-least-once save asks the supplier it is given as its
     *              last check: a round holds the place and the node's fence is open
     * @param fence the node's fence: no arrival is taken and no delivery goes on while it is closed
     * @param bound how long the part's build and start may take
     * @param period how often a barred generation asks again, and how often a running round reads the fence for its log
     * @param scrubbed what a failure is logged and recorded as
     */
    RoundsConsumer(String flow, String node, String place, String revision, Schedule schedule, HeldConsumer.Places places, Supplier<Future<Optional<Duration>>> barrier,
                   Function<BooleanSupplier, Consumer> build, BooleanSupplier fence, Duration bound, Duration period, Timer timer,
                   UnaryOperator<Throwable> scrubbed) {
        this.flow = Objects.requireNonNull(flow, "flow");
        this.node = Objects.requireNonNull(node, "node");
        this.place = Objects.requireNonNull(place, "place");
        this.revision = Objects.requireNonNull(revision, "revision");
        this.schedule = Objects.requireNonNull(schedule, "schedule");
        this.places = Objects.requireNonNull(places, "places");
        this.barrier = Objects.requireNonNull(barrier, "barrier");
        this.build = Objects.requireNonNull(build, "build");
        this.fence = Objects.requireNonNull(fence, "fence");
        this.bound = Objects.requireNonNull(bound, "bound");
        this.period = Objects.requireNonNull(period, "period");
        this.timer = Objects.requireNonNull(timer, "timer");
        this.scrubbed = Objects.requireNonNull(scrubbed, "scrubbed");
    }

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
                        : HeldConsumer.still(node, place, places.of(place).orElse(null)));
            }
            long first = ++asks;   // supersedes an ask an opening that found it before this made
            next = timer.schedule(Duration.ZERO, () -> ask(first));
        }
        return Future.succeededFuture();
    }

    @Override
    public Future<Void> broken() {
        return broken.future();
    }

    @Override public String revision() {
        return revision;
    }

    @Override public Mode mode() {
        return Mode.ROUNDS;
    }

    @Override public Schedule schedule() {
        return schedule;
    }

    @Override public synchronized boolean claiming() {
        return state == State.CLAIMING && !stopping;
    }

    @Override public @Nullable String stalled() {
        return stalled;
    }

    /** Never: a place in rounds is granted for a round. */
    @Override public void granted(Inputs.Holding granted) {
        throw new IllegalStateException("flow '" + flow + "': input '" + place + "' works in rounds; a grant with no round is not used");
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
                next = timer.schedule(answer.result().get(), this::begin);   // an older generation's fence may be open until then
            }
        });
    }

    /** The barrier cleared: the part is built and started on a virtual thread, bounded; then the ticks claim the place. */
    private void begin() {
        synchronized (this) {
            if (stopping || state != State.BARRED) return;
            state = State.BUILDING;
        }
        Thread.ofVirtual().name("rail8-input-" + flow).start(() -> {
            Consumer c;
            try {
                c = Objects.requireNonNull(build.apply(this::holds), "the component built no consumer");
                if (!(c instanceof RoundsInput)) throw new IllegalStateException("the component built a consumer that does not run in rounds");
            } catch (Throwable refused) {   // an Error of a plugin's build too: this generation fails
                fail(refused);
                return;
            }
            if (c instanceof InputGate gated) gated.gate(fence);
            Future<Void> call = HeldConsumer.call(c::start);
            synchronized (this) {
                inner = c;
                started = call;
            }
            Future<Void> bounded = HeldConsumer.within(call, bound, timer);
            if (bounded.failed() && !call.succeeded()) {   // a start that succeeded by now, even past the bound, is used
                fail(bounded.cause());   // the part is stopped once its start settles
                return;
            }
            Future.<Void>future(listened -> c.broken().onComplete(listened)).onComplete(done -> end(done.failed() ? done.cause()
                    : new IllegalStateException("its consumer reported a break without a cause")));
            boolean stop;
            synchronized (this) {
                stop = stopping;
                if (!stop) state = State.CLAIMING;
            }
            if (stop) close();
            else places.claims(place);
        });
    }

    /**
     * A tick granted the place for {@code round}: it runs on a virtual thread of its own. Called by the node's queue; never blocks.
     *
     * @throws IllegalStateException when it no longer claims: the queue releases the holding with no round
     */
    @Override public void granted(Inputs.Holding granted, Inputs.Round round) {
        synchronized (this) {
            if (stopping || state != State.CLAIMING) throw new IllegalStateException("flow '" + flow + "' no longer claims input '" + place + "'");
            state = State.ROUND;
            holding = granted;
            shut = false;
            cut = false;
            returned = false;
        }
        Thread.ofVirtual().name("rail8-round-" + flow).start(() -> run(granted, round));
    }

    /** Whether a message of this generation may be saved now: a round holds the place and the node's fence is open. */
    private boolean holds() {
        return holding != null && fence.getAsBoolean();
    }

    /** Whether the running round's window is open: a closed fence, once read, closes it for good. */
    private boolean window() {
        if (shut) return false;
        if (fence.getAsBoolean()) return true;
        shut(false);
        return false;
    }

    /**
     * One round under {@code granted}, then its release with the result. A throw of the platform's own code around the round
     * releases the holding {@code FAILED} all the same: no input is kept for it until a restart.
     */
    private void run(Inputs.Holding granted, Inputs.Round round) {
        Inputs.@Nullable Result result = null;   // none: released with no round
        try {
            result = round(round);
        } catch (Throwable unexpected) {
            result = new Inputs.Result(0, 0, Inputs.Outcome.FAILED, String.valueOf(scrubbed.apply(unexpected)));
        } finally {
            returned();
            holding = null;
            try {
                if (result == null) {
                    places.release(granted).await();
                } else {
                    logged(result);
                    places.release(granted, round, result).await();
                }
            } finally {
                after();
            }
        }
    }

    /** The round, once its Acks settled: none when the fence is closed or the generation no longer runs. */
    private Inputs.@Nullable Result round(Inputs.Round round) {
        RoundsInput rounds;
        synchronized (this) {
            rounds = (RoundsInput) inner;
        }
        if (!fence.getAsBoolean() || !live()) return null;   // neither run nor failed: a run now its grant consumed is pending again
        RoundsInput.Round r = rounds.open(this::window);
        synchronized (this) {
            limit = timer.schedule(LIMIT, () -> shut(true));
            watch = timer.schedule(period, this::watch);
        }
        LOG.log(System.Logger.Level.DEBUG, () -> "flow '" + flow + "', input '" + place + "': a round starts" + (round.runNow() ? " (run now)" : ""));
        Throwable thrown = null;
        try {
            r.run();
        } catch (Throwable failed) {   // an Error of the adapter's code fails the round too
            thrown = failed;
        }
        boolean limited = returned();
        r.close().await();   // every Ack it was handed settled; its arrivals not delivered lapse
        String error = thrown == null ? null : String.valueOf(scrubbed.apply(thrown));
        Inputs.Outcome outcome = thrown != null ? Inputs.Outcome.FAILED : limited ? Inputs.Outcome.CUT : Inputs.Outcome.DONE;
        return new Inputs.Result(r.found(), r.delivered(), outcome, error);
    }

    /**
     * The round returned, or the code around it threw: its timers are cancelled, its window closes, and a stall timer firing
     * from now on logs nothing. A stall already logged ends with an INFO. Answers whether the limit closed the window.
     */
    private boolean returned() {
        boolean limited;
        String wasStalled;
        synchronized (this) {
            limit.cancel();
            watch.cancel();
            stall.cancel();
            shut = true;
            returned = true;
            limited = cut;
            wasStalled = stalled;
            stalled = null;
        }
        if (wasStalled != null) {
            LOG.log(System.Logger.Level.INFO, "flow '" + flow + "': the round of its input '" + place + "' returned at last; the input is released");
        }
        return limited;
    }

    /** Whether the generation still runs: not stopping, and its part was built. */
    private synchronized boolean live() {
        return !stopping && state == State.ROUND;
    }

    /** After a round's release: claims again, and tells the node's queue so, or ends as the stop or a break asked. */
    private void after() {
        boolean stop;
        synchronized (this) {
            stop = stopping;
            if (!stop) state = State.CLAIMING;
        }
        if (stop) close();
        else places.claimsAgain(place);
    }

    /** Every period while a round runs: a closed fence closes its window. */
    private void watch() {
        synchronized (this) {
            if (state != State.ROUND || shut) return;
            if (fence.getAsBoolean()) {
                watch = timer.schedule(period, this::watch);
                return;
            }
        }
        shut(false);
    }

    /** Closes the running round's window, by the limit or not, and arms the ERROR of a round that does not return. */
    private void shut(boolean byLimit) {
        synchronized (this) {
            if (state != State.ROUND || shut) return;
            shut = true;
            cut = byLimit;
            stall = timer.schedule(STALL, this::stall);
        }
    }

    /**
     * The round still runs {@link #STALL} after its window closed: an ERROR naming the node, which keeps the input. Decided and
     * logged under the generation's lock, so a round returning meanwhile is no stall.
     */
    private synchronized void stall() {
        if (state != State.ROUND || returned) return;
        String why = "a round of its input '" + place + "' has not returned " + STALL.toMinutes() + " minute after its window closed; node " + node
                + " keeps the input and no node runs a round of it until that round returns: restarting node " + node + " frees it";
        stalled = why;
        LOG.log(System.Logger.Level.ERROR, "flow '" + flow + "': " + why);
    }

    private void logged(Inputs.Result result) {
        int inARow;
        synchronized (this) {
            failures = result.outcome() == Inputs.Outcome.FAILED ? failures + 1 : 0;
            inARow = failures;
        }
        System.Logger.Level level = inARow == 1 ? System.Logger.Level.WARNING
                : result.found() > 0 || inARow > 1 ? System.Logger.Level.INFO : System.Logger.Level.DEBUG;
        LOG.log(level, () -> "flow '" + flow + "', input '" + place + "': a round " + switch (result.outcome()) {
            case DONE -> "ended";
            case CUT -> "was cut at its limit of " + LIMIT.toMinutes() + " minutes";
            case FAILED -> "failed (" + inARow + " in a row): " + result.error();
        } + "; it found " + result.found() + ", delivered " + result.delivered());
    }

    /** Ends the generation for {@code cause}, as a stop does, then fails {@link #broken}. */
    private void end(Throwable cause) {
        synchronized (this) {
            if (ending == null) ending = cause;
        }
        stop();
    }

    /** Ends the generation for {@code cause} before it claimed: the part, if built, stopped once its start settled, then {@link #broken} failed. */
    private void fail(Throwable cause) {
        synchronized (this) {
            if (ending == null) ending = cause;
            stopping = true;
            next.cancel();
        }
        close();
    }

    @Override
    public Future<Void> stop() {
        synchronized (this) {
            if (stopping) return left.future();
            stopping = true;
            next.cancel();
            switch (state) {
                case NEW -> {
                    state = State.DONE;
                    left.tryComplete();
                    return left.future();
                }
                case ROUND -> {   // the round's end releases its holding, then closes
                    shut(false);
                    return left.future();
                }
                case BUILDING -> {
                    if (inner == null) return left.future();   // the build finds the stop, and closes
                }
                default -> { }
            }
        }
        close();
        return left.future();
    }

    /** Stops the part once, after its start settled, then gives the place up; completes {@link #left}, then fails {@link #broken} on a break. */
    private void close() {
        Consumer c;
        Future<Void> call;
        synchronized (this) {
            if (innerStopped) return;
            innerStopped = true;
            state = State.DONE;
            c = inner;
            call = started;
        }
        Future<Void> stopped = c == null ? Future.succeededFuture() : call.transform(settled -> HeldConsumer.call(c::stop)).onFailure(failed -> {
            Throwable shown = scrubbed.apply(failed);
            LOG.log(System.Logger.Level.WARNING, "flow '" + flow + "': its input's part did not stop cleanly: " + shown, shown);
        });
        stopped.onComplete(done -> {
            places.leave(place, this);
            left.tryComplete();
            Throwable cause;
            synchronized (this) {
                cause = ending;
            }
            if (cause != null) broken.tryFail(cause);
        });
    }

}
