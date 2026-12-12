package dev.rail8.core.pattern;

import dev.rail8.api.Envelope;
import dev.rail8.api.Fault;
import dev.rail8.api.Stage;
import dev.rail8.api.Step;
import dev.rail8.api.Timer;
import dev.rail8.core.flow.RetryOn;
import dev.rail8.core.flow.RetryPolicy;
import dev.rail8.core.flow.Runs;
import dev.rail8.core.node.FencedException;
import dev.rail8.core.record.Visits;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;

/**
 * Retry per step: a step marked {@code retryable} is tried again after a failure, with the
 * flow's {@link RetryPolicy} backoff, driven by the injected {@link Timer} — the message's virtual thread parks
 * between attempts, never sleeps, and a fake clock drives it in tests. After the last attempt the last exception
 * is thrown with the earlier ones suppressed; the message fails (DLQ is the runtime's job). An interrupt while
 * waiting (a cancelled scope) stops retrying at once, keeps the interrupt and throws the last exception.
 *
 * <p>Any {@link Exception} is retried, a checked one too ({@code Future.await()} rethrows a failed future's checked cause
 * as is, a refused connection's {@link java.net.ConnectException} among them), except an
 * {@link InterruptedException}: a cancelled run, rethrown at once with the interrupt flag restored and, on an attempt after
 * the first, the earlier attempts' failures suppressed on it in attempt order; and a {@link FencedException}: the
 * node's fence is closed, so no attempt may send, and it is thrown at once with the earlier failures suppressed. A failure
 * whose first {@link Fault} in its cause chain is of kind {@link Fault.Kind#INVALID} (a send refused as invalid) fails again
 * however often it runs, so it is thrown at once too, with the earlier failures suppressed; and so is a failure the step's
 * {@code retryOn} decided is final ({@link RetryOn.Decision#FINAL}), one that met a condition the step does not list. A failure
 * while the message's run is stopped ({@link Runs#why()}: its time limit passed or it was cancelled) is thrown at once too,
 * with no pause and no further attempt. An {@link Error} is not a transient failure and is never caught.
 *
 * @since 0.1
 */
public final class Retry {

    private Retry() {}

    /** The step with the policy applied; the step itself when the policy has no retries. */
    public static Step step(Step step, RetryPolicy policy, Timer timer) {
        Objects.requireNonNull(step, "step");
        Objects.requireNonNull(policy, "policy");
        Objects.requireNonNull(timer, "timer");
        if (policy.attempts() == 0) return step;
        return e -> {
            List<Exception> earlier = new ArrayList<>();
            for (int attempt = 1; ; attempt++) {
                try {
                    return step.apply(e);
                } catch (Exception failure) {   // a checked one too: await() rethrows a failed future's checked cause as is
                    if (failure instanceof InterruptedException) {   // a cancelled run, not the step's failure: never retried
                        Thread.currentThread().interrupt();
                        earlier.forEach(failure::addSuppressed);
                        throw failure;
                    }
                    if (failure instanceof FencedException || invalid(failure) || RetryOn.decided(failure) == RetryOn.Decision.FINAL
                            || attempt > policy.attempts() || Runs.why().isPresent()
                            || !pause(policy.delayBefore(attempt), timer)) {
                        earlier.forEach(failure::addSuppressed);
                        throw failure;
                    }
                    earlier.add(failure);
                }
            }
        };
    }

    /**
     * The stage with the policy applied to its own work: what it hands down is collected while it runs and passed
     * to the rest of the pipeline once it has succeeded, so a retry never re-runs the steps after it. With one
     * envelope handed down the rest's result is returned (the usual step); with none or several, the stage's own
     * (a filter's, a splitter's).
     */
    public static Stage stage(Stage stage, RetryPolicy policy, Timer timer) {
        return stage(stage, policy, timer, null);
    }

    /** Observes each raw try independently. A collected envelope is provisional until the real continuation accepts it. */
    public static Stage stage(Stage stage, RetryPolicy policy, Timer timer, Visits.Site site) {
        Objects.requireNonNull(stage, "stage");
        if (policy.attempts() == 0) return stage;
        return (e, rest) -> {
            List<Envelope> handed = new ArrayList<>();
            Visits.Attempt[] visit = new Visits.Attempt[1];
            Step own = x -> {
                handed.clear();
                dev.rail8.api.Pipeline collect = h -> { handed.add(h); return h; };
                if (site == null) return stage.apply(x, collect);
                Visits.Attempt current = site.enter(x);
                visit[0] = current;
                try {
                    Envelope out = current.during(() -> stage.apply(x, collect));
                    if (handed.isEmpty()) current.returned(out);
                    return out;
                } catch (Throwable failure) {
                    current.failed(failure, !handed.isEmpty());
                    throw failure;
                }
            };
            Envelope result = step(own, policy, timer).apply(e);
            Envelope last = null;
            for (Envelope h : handed) {
                if (visit[0] == null) last = rest.apply(h);
                else {
                    try {
                        last = visit[0].during(() -> rest.apply(h));
                    } catch (Throwable failure) {
                        visit[0].failed(failure, false);
                        throw failure;
                    }
                }
            }
            return handed.size() == 1 ? last : result;
        };
    }

    /** Whether the first {@link Fault} in {@code failure}'s cause chain is of kind {@link Fault.Kind#INVALID}; a loop ends the walk. */
    static boolean invalid(Throwable failure) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable t = failure; t != null && seen.add(t); t = t.getCause()) {
            if (t instanceof Fault fault) return fault.kind() == Fault.Kind.INVALID;
        }
        return false;
    }

    /** Parks until the timer fires; false when interrupted (the interrupt is kept, the timer task cancelled). */
    private static boolean pause(java.time.Duration delay, Timer timer) {
        CountDownLatch fired = new CountDownLatch(1);
        Timer.Cancellable scheduled = timer.schedule(delay, fired::countDown);
        try {
            fired.await();
            return true;
        } catch (InterruptedException interrupted) {
            scheduled.cancel();
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
