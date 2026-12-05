package dev.rail8.runtime.deploy;

import io.vertx.core.Future;
import org.jspecify.annotations.Nullable;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * How long one generation of a flow has waited at its start barrier: once it has been barred for {@code bound} or longer, one INFO
 * line names the flow, its exclusive input's place and its revision, and what the generation waits for. An operator then sees why
 * the input is not claimed. One line per generation, never one per answer. A barrier that cannot be read counts as barred, as the
 * generation then waits too; when the answer that logs the line could not be read, the line says so. Safe to call from any thread.
 */
final class BarrierWait {

    private static final System.Logger LOG = System.getLogger(BarrierWait.class.getName());

    private final String flow;
    private final @Nullable String place;
    private final String revision;
    private final Clock clock;
    private final Duration bound;

    // guarded by this
    private @Nullable Instant since;
    private boolean logged;

    /**
     * @param flow the flow's qualified id
     * @param place the place of the flow's exclusive input, or null when its input is not exclusive
     * @param revision the revision the generation runs
     * @param bound how long the generation is barred before the line is logged
     */
    BarrierWait(String flow, @Nullable String place, String revision, Clock clock, Duration bound) {
        this.flow = Objects.requireNonNull(flow, "flow");
        this.place = place;
        this.revision = Objects.requireNonNull(revision, "revision");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.bound = Objects.requireNonNull(bound, "bound");
    }

    /** Counts {@code answer}, a reading of the generation's start barrier, once it completes; returns it unchanged. */
    Future<Optional<Duration>> answered(Future<Optional<Duration>> answer) {
        return answer.andThen(a -> {
            if (a.succeeded() && a.result().isPresent()) return;
            Instant now = clock.instant();
            synchronized (this) {
                if (logged) return;
                if (since == null) since = now;
                if (Duration.between(since, now).compareTo(bound) < 0) return;
                logged = true;
            }
            LOG.log(System.Logger.Level.INFO, line(a.failed()));
        });
    }

    private String line(boolean unread) {
        String waits = unread ? "the barrier could not be read"
                : "it starts once the deploy that made it committed and no older generation of the flow holds "
                        + (place == null ? "its exclusive input" : "the place") + " on any node";
        return "flow '" + flow + "'" + (place == null ? "" : ": its input '" + place + "'") + " has waited "
                + bound.toString().substring(2).toLowerCase(java.util.Locale.ROOT) + " or longer at the start barrier of revision " + revision + ": " + waits;
    }
}
