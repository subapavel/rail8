package dev.rail8.runtime.deploy;

import dev.rail8.api.Consumer;
import dev.rail8.api.Timer;
import dev.rail8.runtime.adapter.LeaseGate;
import dev.rail8.runtime.lease.PollerLeases;
import io.vertx.core.Future;
import io.vertx.core.Promise;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * A polling consumer run under its endpoint's poller lease: the inner consumer polls only between a hold confirmed true
 * and t0 + ttl, t0 read before that hold was asked.
 *
 * <p>{@link #start} completes at once and schedules tick 0 on the timer. Each tick runs on a virtual thread of its own, the next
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
 * <p>{@link #broken} fails, and no tick follows, when an inner start fails — that consumer is stopped and, once its stop settled,
 * the lease is released, then it fails with the start's cause — or when the inner consumer that runs breaks (its own
 * {@link Consumer#broken}, read once its start succeeded), with that cause: the node then stops this instance, which stops that
 * inner and releases the lease, and later starts a fresh one, with an owner of its own. A lease lost to another owner is no
 * break: the instance waits on standby and asks again at its next tick.
 *
 * <p>An inner consumer that gates its own intake on the lease ({@link LeaseGate}) is told the validity before its start and after
 * every hold, and {@link Instant#MIN} once it is stopped: it takes no message outside the validity, also while its start runs.
 *
 * <p>{@link #stop} cancels the next tick, waits for a tick in flight, stops the inner consumer that runs (its stop awaits the file
 * in flight), then releases the lease — a failed release is a WARNING, the lease lapses after its ttl — and completes as
 * that inner stop did. An instance whose consumer does not run (never held, lost, lapsed) releases nothing.
 *
 * <p>Every failure it logs, at any level, is logged as {@code scrubbed} gives it; {@link #broken} fails with the cause itself.
 */
final class LeasedConsumer implements Consumer {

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
    private final UnaryOperator<Throwable> scrubbed;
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

    // guarded by this
    private boolean stopping;
    /** {@link #broken} failed: no further tick. */
    private boolean broke;
    private Timer.Cancellable next = () -> false;
    /** Completes once the tick in flight ended; complete when none runs. */
    private Future<Void> ticking = Future.succeededFuture();

    LeasedConsumer(PollerLeases leases, String key, String owner, Duration ttl, Duration renewEvery, Timer timer, Clock clock, Consumer first,
                   Supplier<Consumer> fresh, UnaryOperator<Throwable> scrubbed) {
        this.leases = Objects.requireNonNull(leases, "leases");
        this.key = Objects.requireNonNull(key, "key");
        this.owner = Objects.requireNonNull(owner, "owner");
        this.ttl = Objects.requireNonNull(ttl, "ttl");
        this.renewEvery = Objects.requireNonNull(renewEvery, "renewEvery");
        this.timer = Objects.requireNonNull(timer, "timer");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.unused = Objects.requireNonNull(first, "first");
        this.fresh = Objects.requireNonNull(fresh, "fresh");
        this.scrubbed = Objects.requireNonNull(scrubbed, "scrubbed");
    }

    /** Schedules tick 0 and completes at once: a partner or a lease store down never fails a deploy. Called once. */
    @Override
    public synchronized Future<Void> start() {
        next = timer.schedule(Duration.ZERO, this::fire);
        return Future.succeededFuture();
    }

    @Override
    public Future<Void> broken() {
        return broken.future();
    }

    @Override
    public Future<Void> stop() {
        Future<Void> tick;
        synchronized (this) {
            stopping = true;
            next.cancel();
            tick = ticking;
        }
        return tick.compose(ended -> {
            Consumer running = inner;
            inner = null;
            if (running == null) return Future.succeededFuture();   // it holds nothing: another node's lease stays
            return call(running::stop).eventually(this::release);
        });
    }

    /** The timer's task: the tick on a virtual thread of its own, never on the timer's thread. */
    private void fire() {
        Promise<Void> ended = Promise.promise();
        synchronized (this) {
            if (stopping) return;   // fired as stop() cancelled it
            ticking = ended.future();
        }
        Thread.ofVirtual().name("rail8-lease-" + owner).start(() -> tick(ended));
    }

    private void tick(Promise<Void> ended) {
        Duration delay = renewEvery;
        try {
            try {
                Instant t0 = clock.instant();
                if (!t0.isBefore(validUntil)) stopInner();   // its validity ran out while no hold was confirmed
                Outcome answer = hold(upTo(t0));
                failing = answer == Outcome.UNKNOWN;
                if (answer == Outcome.HELD) validUntil = t0.plus(ttl);
                else if (answer == Outcome.REFUSED) validUntil = NONE;   // lost: another owner holds it
                gate(inner);
                Instant now = clock.instant();
                if (inner == null && now.isBefore(validUntil)) {   // valid with none running: this tick's hold was confirmed
                    startInner();
                    now = clock.instant();   // a start can take long: the validity left is measured after it
                }
                if (!now.isBefore(validUntil)) stopInner();
                delay = upTo(now);
            } finally {
                synchronized (this) {
                    if (!stopping && !broke) next = timer.schedule(delay, this::fire);
                }
            }
        } finally {
            ended.complete();   // whatever the scheduling did: a stop() waiting on this tick never waits for ever
        }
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
        Future.<Boolean>future(asked -> leases.hold(key, owner, ttl).onComplete(asked)).onComplete(answered::tryComplete, answered::tryFail);
        return answered.future().andThen(settled -> limit.cancel())
                .map(held -> held ? Outcome.HELD : Outcome.REFUSED)
                .otherwise(this::unanswered).await();
    }

    /**
     * A hold that failed or found no answer in time: a WARNING on the change of state (the first since an answer) — with its stack
     * trace while a consumer runs on it, without on a standby — and FINE when it fails again.
     */
    private Outcome unanswered(Throwable cause) {
        Throwable failed = scrubbed.apply(cause);
        String what = "the poller lease " + key + " was not held by " + owner + " (" + failed + ")";
        if (failing) LOG.log(System.Logger.Level.DEBUG, what + "; it failed before", failed);
        else if (inner != null) LOG.log(System.Logger.Level.WARNING, what + "; its consumer polls on until its last hold lapses", failed);
        else LOG.log(System.Logger.Level.WARNING, what + "; no consumer of it polls, and the next tick asks again");
        return Outcome.UNKNOWN;
    }

    /**
     * Starts the consumer given, or a fresh one once that was used, and reads its break from then on; one that does not start is
     * stopped, once that stop settled the lease is released, and {@link #broken} fails with the start's cause.
     */
    private void startInner() {
        Future<Consumer> taken = Future.future(done -> done.complete(take()));   // the supplier's throw fails it
        Future<Void> started = taken.compose(c -> {
            gate(c);   // a consumer that gates its own intake takes messages only within the validity, also while it starts
            return call(c::start);
        });
        started.otherwiseEmpty().await();
        if (started.succeeded()) {
            Consumer c = taken.result();
            inner = c;
            // a break that completed during the start is read at once; one of an inner stopped since (lost, lapsed) is ignored
            Future.<Void>future(listened -> c.broken().onComplete(listened)).onComplete(done -> {
                if (inner == c) end(done.failed() ? done.cause() : new IllegalStateException("its consumer reported a break without a cause"));
            });
            return;
        }
        LOG.log(System.Logger.Level.DEBUG, "the consumer under the poller lease " + key + " of " + owner + " did not start (" + scrubbed.apply(started.cause())
                + "); it is stopped and the lease is released");
        // a consumer whose start failed may hold a session half open; none was taken if the supplier threw
        taken.compose(c -> settled(call(c::stop), "the consumer under the poller lease " + key + " of " + owner + " that did not start "
                + "did not stop cleanly")).otherwiseEmpty().await();
        release().await();
        validUntil = NONE;
        end(started.cause());
    }

    /** Tells {@code consumer}, when it gates its intake on the lease ({@link LeaseGate}), the validity this instance holds now. */
    private void gate(Consumer consumer) {
        if (consumer instanceof LeaseGate gated) gated.leaseUntil(validUntil);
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

    /** Stops the inner consumer, if one runs, and waits until that stop settled (a failure logged). */
    private void stopInner() {
        Consumer running = inner;
        if (running == null) return;
        inner = null;
        if (running instanceof LeaseGate gated) gated.leaseUntil(NONE);
        settled(call(running::stop), "the consumer under the poller lease " + key + " of " + owner + " did not stop cleanly").await();
    }

    /** {@code call}'s future; a throw fails it. */
    private static Future<Void> call(Supplier<Future<Void>> call) {
        return Future.future(done -> call.get().onComplete(done));
    }

    /** {@code call} once settled, never failed: a failure is a WARNING saying {@code what}, the failure scrubbed. */
    private Future<Void> settled(Future<Void> call, String what) {
        return call.onFailure(cause -> {
            Throwable failed = scrubbed.apply(cause);
            LOG.log(System.Logger.Level.WARNING, what + ": " + failed, failed);
        }).otherwiseEmpty();
    }
}
