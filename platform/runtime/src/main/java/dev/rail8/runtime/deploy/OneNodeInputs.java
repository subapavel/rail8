package dev.rail8.runtime.deploy;

import dev.rail8.api.adapter.Mode;
import dev.rail8.core.node.Inputs;
import dev.rail8.core.node.Schedule;
import io.vertx.core.Future;
import org.jspecify.annotations.Nullable;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * The {@link Inputs} of deployments that run alone, with no pool to share inputs with (dev, tests and tools): a place is granted
 * to a claim while no holding of it is left, with no wait, and the start barrier never bars. It keeps no rows of a deploy: a
 * place in rounds runs by the schedule its claim carries, from the first claim of that schedule's text on, by {@code clock}
 * (the first slot of {@code every} is that claim's time), and is granted while its next round is due; a claim with no schedule
 * is never granted. It has no pause and no run now.
 *
 * @since 0.1
 */
public final class OneNodeInputs implements Inputs {

    /** The rounds of a place: the text of its schedule, its plan (raised when that text changed), its last slot, when its next round is due. */
    private static final class Rounds {
        Schedule schedule;
        String text;
        long plan;
        Instant lastSlot;
        Instant nextAt;
        int failures;
    }

    private final Clock clock;
    /** Each place held, by its token. */
    private final Map<String, Long> held = new HashMap<>();
    /** The rounds of each place in rounds claimed so far. */
    private final Map<String, Rounds> rounds = new HashMap<>();
    private long tokens;

    /** @param clock the clock of the slots */
    public OneNodeInputs(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override
    public synchronized Future<Tick> tick(String node, long epoch, long attempt, Duration fence, List<Claim> claims, Set<Long> adopted) {
        List<Holding> released = new ArrayList<>();
        held.entrySet().removeIf(e -> {
            if (adopted.contains(e.getValue())) return false;
            released.add(new Holding(e.getKey(), e.getValue()));
            return true;
        });
        Instant now = clock.instant();
        List<Grant> granted = new ArrayList<>();
        List<Due> due = new ArrayList<>();
        for (Claim c : claims) {
            if (held.containsKey(c.place())) continue;
            Round round = null;
            if (c.mode() == Mode.ROUNDS) {
                if (c.schedule() == null) continue;
                Rounds r = rounds(c.place(), c.schedule(), now);
                if (r.nextAt.isAfter(now)) {
                    due.add(new Due(c.place(), Duration.between(now, r.nextAt), false, false));
                    continue;
                }
                round = Round.of(r.plan, r.schedule, r.lastSlot, now, false, false);
            }
            long token = ++tokens;
            held.put(c.place(), token);
            granted.add(new Grant(new Holding(c.place(), token), Duration.ZERO, round));
        }
        return Future.succeededFuture(new Tick(released, granted, due));
    }

    /** The rounds of {@code place}, made again from {@code now} when {@code schedule}'s text is not the one kept. */
    private Rounds rounds(String place, Schedule schedule, Instant now) {
        Rounds r = rounds.computeIfAbsent(place, p -> new Rounds());
        String text = schedule.canonical();
        if (!text.equals(r.text)) {
            if (r.text != null) r.plan++;
            r.schedule = schedule;
            r.text = text;
            r.lastSlot = schedule.anchor(now);
            r.nextAt = schedule.next(r.lastSlot);
            r.failures = 0;
        }
        return r;
    }

    @Override
    public synchronized Future<Boolean> release(String node, long epoch, Holding holding) {
        return Future.succeededFuture(held.remove(holding.place(), holding.token()));
    }

    @Override
    public synchronized Future<Optional<Due>> release(String node, long epoch, Holding holding, Round round, Result result) {
        Rounds r = rounds.get(holding.place());
        if (r == null || !held.remove(holding.place(), holding.token())) return Future.succeededFuture(Optional.empty());
        Instant now = clock.instant();
        r.failures = result.outcome() == Outcome.FAILED ? r.failures + 1 : 0;
        Instant next = round.nextSlot();   // the plan is the grant's: no tick changes a place's schedule while it is held
        Instant earlier = switch (result.outcome()) {
            case DONE -> next;
            case CUT -> now;
            case FAILED -> now.plus(Inputs.retryAfter(r.failures));
        };
        r.lastSlot = round.consumed();
        r.nextAt = earlier.isBefore(next) ? earlier : next;
        Duration wait = r.nextAt.isAfter(now) ? Duration.between(now, r.nextAt) : Duration.ZERO;
        return Future.succeededFuture(Optional.of(new Due(holding.place(), wait, false, false)));
    }

    @Override
    public Future<Optional<Duration>> barrier(String flow, String revision, @Nullable String place) {
        return Future.succeededFuture(Optional.of(Duration.ZERO));
    }
}
