package dev.rail8.runtime.deploy;

import dev.rail8.api.Consumer;
import dev.rail8.api.Timer;
import dev.rail8.runtime.lease.PollerLeases;
import io.vertx.core.Future;
import io.vertx.core.Promise;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * A polling consumer run under its endpoint's poller lease: the inner consumer polls only between a hold confirmed true
 * and t0 + ttl, t0 read before that hold was asked.
 *
 * <p>{@link #start} completes at once and, when its intake is open, schedules tick 0 on the timer. A shut intake — a flow
 * whose deploy is not recorded yet — asks no lease and starts nothing until {@link #enable}, which schedules tick 0 at once;
 * a timer that refuses tick 0 breaks the instance with its refusal (neither call throws), and so does one that refuses a later
 * tick or a hold's bound, which first stops the inner consumer at once. Each tick runs on a virtual thread of its own, the next
 * one scheduled when it ended (fixed delay): it reads t0; stops the inner consumer if its validity ran out (no hold confirmed in
 * time); asks the lease store to hold the key, the wait bounded on the timer by the renew period — while a consumer runs, by the
 * validity left at t0 if that is shorter — the bound cancelled once the answer came. True: valid until t0 + ttl, and an inner
 * consumer starts if none runs — the one given first, a fresh one from the supplier after that (a stopped consumer is never
 * started again; a new one starts only once the old one's stop settled, which the tick awaits). False: the inner consumer stops at
 * once. Failed or no answer within the bound: the inner consumer polls on while now &lt; the validity, else stops; that is a
 * WARNING on the change of state only — the first failure since an answer, its stack trace only while a consumer runs — and FINE
 * on every tick that fails again. After an inner start the clock is read again: a start that outlasted the validity stops the
 * consumer at once. The next tick comes after the renew period, while a consumer runs no later than its validity's end, both
 * measured from the last clock read.
 *
 * <p>{@link #broken} fails, and no tick follows, when the timer refuses tick 0, when an inner start fails — that consumer is stopped and, once its stop settled,
 * the lease is released, then it fails with the start's cause — or when the inner consumer that runs breaks (its own
 * {@link Consumer#broken}, read once its start succeeded), with that cause: the node then stops this instance, which stops that
 * inner and releases the lease, and later starts a fresh one, with an owner of its own. A lease lost to another owner is no
 * break: the instance waits on standby and asks again at its next tick.
 *
 * <p>{@link #stop} tells the inner consumer that runs to stop at once (it takes no new file; its stop awaits the file in flight);
 * from then on no inner consumer starts, whatever a tick is answered — one whose start was in flight is stopped as soon as it
 * started — and the ticks go on renewing the lease while that stop runs. Once it settled, it cancels the next tick and, once the
 * tick in flight ended, releases the lease — a failed release is a WARNING, the lease lapses after its ttl — and completes as
 * the inner stop did. It releases whenever a hold was asked and not refused since, an unanswered one included; an instance
 * whose last answer was a refusal, or that never asked, releases nothing.
 */
final class LeasedConsumer implements Consumer, Deferred {

    private static final System.Logger LOG = System.getLogger(LeasedConsumer.class.getName());
    /** No validity: nothing held yet, lost, or released. */
    private static final Instant NONE = Instant.MIN;

    private enum Outcome { HELD, REFUSED, UNKNOWN }

    private final PollerLeases leases;
    private final String key;
    private final String owner;
    private final Duration ttl;
    private final Duration renewEvery;
    private final Timer timer;
    private final Clock clock;
    private final Supplier<Consumer> fresh;
    private final java.util.function.BooleanSupplier open;
    private final Promise<Void> broken = Promise.promise();

    // written by the ticks, which run one at a time, and by stop() once the tick in flight ended
    /** The consumer given, until its first start. */
    private volatile Consumer unused;
    /** The inner consumer started and not asked to stop: it polls. */
    private volatile Consumer inner;
    /** t0 + ttl of the last hold confirmed true, {@link #NONE} after a loss or a release. */
    private volatile Instant validUntil = NONE;
    /** The last hold failed or found no answer in time: a failure again is no change of state. */
    private volatile boolean failing;
    /** A hold was asked and not refused since, nor released: the lease may be this owner's. */
    private volatile boolean mayHold;

    // guarded by this
    private boolean stopping;
    /** The stop of the inner consumer that ran at {@link #stop} settled: no further tick. */
    private boolean drained;
    /** Started with its intake shut, or its tick 0 refused by the timer: {@link #enable} schedules tick 0. */
    private boolean deferred;
    /** {@link #broken} failed: no further tick. */
    private boolean broke;
    private Timer.Cancellable next = () -> false;
    /** Completes once the tick in flight ended; complete when none runs. */
    private Future<Void> ticking = Future.succeededFuture();

    /** An instance whose intake is always open. */
    LeasedConsumer(PollerLeases leases, String key, String owner, Duration ttl, Duration renewEvery, Timer timer, Clock clock, Consumer first,
                   Supplier<Consumer> fresh) {
        this(leases, key, owner, ttl, renewEvery, timer, clock, first, fresh, () -> true);
    }

    /** An instance whose intake is open while {@code open} answers true, read at its start. */
    LeasedConsumer(PollerLeases leases, String key, String owner, Duration ttl, Duration renewEvery, Timer timer, Clock clock, Consumer first,
                   Supplier<Consumer> fresh, java.util.function.BooleanSupplier open) {
        this.leases = Objects.requireNonNull(leases, "leases");
        this.key = Objects.requireNonNull(key, "key");
        this.owner = Objects.requireNonNull(owner, "owner");
        this.ttl = Objects.requireNonNull(ttl, "ttl");
        this.renewEvery = Objects.requireNonNull(renewEvery, "renewEvery");
        this.timer = Objects.requireNonNull(timer, "timer");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.unused = Objects.requireNonNull(first, "first");
        this.fresh = Objects.requireNonNull(fresh, "fresh");
        this.open = Objects.requireNonNull(open, "open");
    }

    /**
     * Schedules tick 0 when the intake is open, else waits for {@link #enable}; completes at once: a partner or a lease store down
     * never fails a deploy. Called once.
     */
    @Override
    public Future<Void> start() {
        RuntimeException refused;
        synchronized (this) {
            deferred = true;
            refused = open.getAsBoolean() ? arm() : null;
        }
        if (refused != null) end(refused);
        return Future.succeededFuture();
    }

    /**
     * Opens the intake: schedules tick 0 at once when the start left it waiting, else does nothing — nor after a stop or a
     * break. Never throws: a timer that refuses the tick breaks the instance.
     */
    @Override
    public void enable() {
        RuntimeException refused;
        synchronized (this) {
            refused = arm();
        }
        if (refused != null) end(refused);
    }

    /**
     * Schedules tick 0 if it waits and the instance neither stopped nor broke. Returns the timer's refusal, else null; the caller
     * breaks the instance with it, outside the lock. Called under the lock.
     */
    private RuntimeException arm() {
        if (!deferred || stopping || broke) return null;
        deferred = false;
        try {
            next = timer.schedule(Duration.ZERO, this::fire);
            return null;
        } catch (RuntimeException refused) {
            return refused;
        }
    }

    @Override
    public Future<Void> broken() {
        return broken.future();
    }

    @Override
    public Future<Void> stop() {
        Consumer running;
        synchronized (this) {
            stopping = true;
            running = inner;
            inner = null;
        }
        // the running consumer takes no new file from now on, and the ticks go on renewing the lease while its file is in flight;
        // a tick starts no consumer, and stops one it started meanwhile
        Future<Void> innerStopped = running == null ? Future.succeededFuture() : call(running::stop);
        return innerStopped.otherwiseEmpty().transform(settled -> {
            Future<Void> tick;
            synchronized (this) {
                drained = true;
                next.cancel();
                tick = ticking;
            }
            return tick;
        }).transform(ended -> {
            if (!mayHold) return Future.succeededFuture();   // it holds nothing: another node's lease stays
            return release().transform(released -> innerStopped);
        });
    }

    /** The timer's task: the tick on a virtual thread of its own, never on the timer's thread. */
    private void fire() {
        Promise<Void> ended = Promise.promise();
        synchronized (this) {
            if (drained || broke) return;   // fired as stop() or a break cancelled it
            ticking = ended.future();
        }
        Thread.ofVirtual().name("rail8-lease-" + owner).start(() -> tick(ended));
    }

    private void tick(Promise<Void> ended) {
        Duration delay = renewEvery;
        RuntimeException refused = null;
        try {
            try {
                Instant t0 = clock.instant();
                if (!t0.isBefore(validUntil)) lapse();   // its validity ran out while no hold was confirmed
                Outcome answer;
                try {
                    answer = hold(upTo(t0));
                } catch (RuntimeException timerRefused) {   // the timer refused the hold's bound: nothing was asked
                    refused = timerRefused;
                    return;
                }
                failing = answer == Outcome.UNKNOWN;
                if (answer == Outcome.HELD) validUntil = t0.plus(ttl);
                else if (answer == Outcome.REFUSED) validUntil = NONE;   // lost: another owner holds it
                Instant now = clock.instant();
                if (inner == null && now.isBefore(validUntil)) {   // valid with none running: this tick's hold was confirmed
                    startInner();
                    now = clock.instant();   // a start can take long: the validity left is measured after it
                }
                if (!now.isBefore(validUntil)) lapse();
                delay = upTo(now);
            } finally {
                synchronized (this) {
                    if (refused == null && !drained && !broke) {
                        try {
                            next = timer.schedule(delay, this::fire);
                        } catch (RuntimeException timerRefused) {
                            refused = timerRefused;
                        }
                    }
                }
                if (refused != null) refused(refused);
            }
        } finally {
            ended.complete();   // whatever the scheduling did: a stop() waiting on this tick never waits for ever
        }
    }

    /** The timer refused a tick or a hold's bound: the inner consumer stops at once and the instance breaks with the refusal. */
    private void refused(RuntimeException refused) {
        LOG.log(System.Logger.Level.WARNING, "the poller lease " + key + " of " + owner + ": the timer refused its next schedule; its consumer stops "
                + "and a fresh instance starts after its delay: " + refused, refused);
        lapse();
        end(refused);
    }

    /** The renew period, cut to the validity left at {@code at} while a consumer runs: no wait outlasts that validity. */
    private Duration upTo(Instant at) {
        if (inner == null) return renewEvery;
        Duration left = Duration.between(at, validUntil);
        return left.compareTo(renewEvery) < 0 ? left : renewEvery;
    }

    /** Asks the store to hold the key, the wait bounded by {@code bound} on the timer; a failure or no answer in time is logged. */
    private Outcome hold(Duration bound) {
        Promise<Boolean> answered = Promise.promise();
        Timer.Cancellable limit = timer.schedule(bound, () -> answered.tryFail(new TimeoutException("no answer within " + bound)));
        mayHold = true;
        Future.<Boolean>future(asked -> leases.hold(key, owner, ttl).onComplete(asked)).onComplete(answered::tryComplete, answered::tryFail);
        Outcome outcome = answered.future().andThen(settled -> limit.cancel())
                .map(held -> held ? Outcome.HELD : Outcome.REFUSED)
                .otherwise(this::unanswered).await();
        if (outcome == Outcome.REFUSED) mayHold = false;   // another owner holds it
        return outcome;
    }

    /**
     * A hold that failed or found no answer in time: a WARNING on the change of state (the first since an answer) — with its stack
     * trace while a consumer runs on it, without on a standby — and FINE when it fails again.
     */
    private Outcome unanswered(Throwable failed) {
        String what = "the poller lease " + key + " was not held by " + owner + " (" + failed + ")";
        if (failing) LOG.log(System.Logger.Level.DEBUG, what + "; it failed before", failed);
        else if (inner != null) LOG.log(System.Logger.Level.WARNING, what + "; its consumer polls on until its last hold lapses", failed);
        else LOG.log(System.Logger.Level.WARNING, what + "; no consumer of it polls, and the next tick asks again");
        return Outcome.UNKNOWN;
    }

    /**
     * Starts the consumer given, or a fresh one once that was used, and reads its break from then on; one that does not start is
     * stopped, once that stop settled the lease is released, and {@link #broken} fails with the start's cause. Nothing starts
     * once the stop was asked, and a consumer that started as it was asked is stopped at once, its stop awaited.
     */
    private void startInner() {
        synchronized (this) {
            if (stopping) return;
        }
        Future<Consumer> taken = Future.future(done -> done.complete(take()));   // the supplier's throw fails it
        Future<Void> started = taken.compose(c -> call(c::start));
        started.otherwiseEmpty().await();
        if (started.succeeded()) {
            Consumer c = taken.result();
            boolean late;
            synchronized (this) {
                late = stopping;
                if (!late) inner = c;
            }
            if (late) {   // the stop came during its start: it never polls on, and the stop releases once this tick ended
                settled(call(c::stop), "the consumer under the poller lease " + key + " of " + owner + " that started as it stopped did not stop "
                        + "cleanly").await();
                return;
            }
            // a break that completed during the start is read at once; one of an inner stopped since (lost, lapsed) is ignored
            Future.<Void>future(listened -> c.broken().onComplete(listened)).onComplete(done -> {
                if (inner == c) end(done.failed() ? done.cause() : new IllegalStateException("its consumer reported a break without a cause"));
            });
            return;
        }
        LOG.log(System.Logger.Level.DEBUG, "the consumer under the poller lease " + key + " of " + owner + " did not start (" + started.cause()
                + "); it is stopped and the lease is released");
        // a consumer whose start failed may hold a session half open; none was taken if the supplier threw
        taken.compose(c -> settled(call(c::stop), "the consumer under the poller lease " + key + " of " + owner + " that did not start "
                + "did not stop cleanly")).otherwiseEmpty().await();
        release().await();
        mayHold = false;
        validUntil = NONE;
        end(started.cause());
    }

    /** Fails {@link #broken} with {@code cause}, once, and asks for no further tick. */
    private void end(Throwable cause) {
        synchronized (this) {
            broke = true;
            next.cancel();
        }
        broken.tryFail(cause);
    }

    /** Releases the lease; completes once that settled, never failed: a failure is a WARNING, the lease lapses after its ttl. */
    private Future<Void> release() {
        return settled(call(() -> leases.release(key, owner)),
                "the poller lease " + key + " of " + owner + " was not released; it lapses after its ttl " + ttl);
    }

    private Consumer take() {
        Consumer given = unused;
        unused = null;
        return given != null ? given : fresh.get();
    }

    /** Its validity ran out: it holds nothing from now on, and the inner consumer, if one runs, stops. */
    private void lapse() {
        validUntil = NONE;
        stopInner();
    }

    /** Stops the inner consumer, if one runs and the stop has not taken it, and waits until that stop settled (a failure logged). */
    private void stopInner() {
        Consumer running;
        synchronized (this) {
            running = inner;
            inner = null;
        }
        if (running == null) return;
        settled(call(running::stop), "the consumer under the poller lease " + key + " of " + owner + " did not stop cleanly").await();
    }

    /** {@code call}'s future; a throw fails it. */
    private static Future<Void> call(Supplier<Future<Void>> call) {
        return Future.future(done -> call.get().onComplete(done));
    }

    /** {@code call} once settled, never failed: a failure is a WARNING saying {@code what}. */
    private static Future<Void> settled(Future<Void> call, String what) {
        return call.onFailure(failed -> LOG.log(System.Logger.Level.WARNING, what + ": " + failed, failed)).otherwiseEmpty();
    }
}
