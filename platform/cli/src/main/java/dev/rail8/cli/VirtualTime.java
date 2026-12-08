package dev.rail8.cli;

import dev.rail8.testkit.FakeClock;
import dev.rail8.testkit.FakeTimer;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

/**
 * A case's virtual time. A platform thread of its own, {@code rail8-clock} — a tool thread, not a node executor
 * — is the only one that advances the case's {@link FakeClock}, so the timer's tasks run on it: it waits until the world
 * is {@linkplain Quiescence#quiet() quiet}, then stops when the case has settled; else, at the {@link #HORIZON} of flow time, it
 * stops unsettled; else, while the world still moves on without the clock — a thread of the case that runs or waits on wall
 * time, such as a step that waits on something other than the case's clock — it waits again, the clock where it stands;
 * else it asks whether the case settled once more, as a run that waited on wall time may have ended between the first
 * question and that check, and stops if it did; else, with nothing scheduled, nothing can ever happen and it stops unsettled
 * at once; else it advances the clock to the timer's next due task (a zero advance runs the tasks due now), never past the
 * horizon, and waits again. A wall guard bounds the whole wait: a world that never turns quiet, or never stops moving on
 * without the clock, ends unsettled. The thread spins, it never sleeps.
 */
final class VirtualTime {

    /** The flow time after which a case that has not settled never will: the clock never passes it. */
    static final Duration HORIZON = Duration.ofMinutes(10);

    /**
     * How a case's wait ended.
     *
     * @param settled whether the case settled
     * @param flowTime from the case's start to where the clock stands at the end
     * @param reason what did not settle; empty when the case settled
     */
    record Outcome(boolean settled, Duration flowTime, String reason) {}

    private final FakeClock clock;
    private final FakeTimer timer;
    private final Quiescence quiescence;
    private final BooleanSupplier moving;
    private final Duration wallGuard;
    private final Instant start;

    /**
     * @param clock the case's clock: the case starts where it stands now
     * @param timer the fake timer {@code clock} drives
     * @param wallGuard how long, in wall time, the whole wait may take
     */
    VirtualTime(FakeClock clock, FakeTimer timer, Quiescence quiescence, Duration wallGuard) {
        this(clock, timer, quiescence, () -> false, wallGuard);
    }

    /**
     * @param moving whether the world moves on without the clock now: asked on quiet samples of a case not settled, before
     *               each advance; while it answers true, the clock stays where it stands; once it answers false, whether the
     *               case settled is asked again before anything else
     */
    VirtualTime(FakeClock clock, FakeTimer timer, Quiescence quiescence, BooleanSupplier moving, Duration wallGuard) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.timer = Objects.requireNonNull(timer, "timer");
        this.quiescence = Objects.requireNonNull(quiescence, "quiescence");
        this.moving = Objects.requireNonNull(moving, "moving");
        this.wallGuard = Objects.requireNonNull(wallGuard, "wallGuard");
        this.start = clock.instant();
    }

    /**
     * Drives the clock on {@code rail8-clock} until the case settled — {@code settled} is asked on quiet samples only, and
     * asked again once {@code moving} answered false — or did not; the calling thread waits for it.
     */
    Outcome settle(BooleanSupplier settled) {
        return CompletableFuture.supplyAsync(() -> drive(settled), task -> Thread.ofPlatform().name("rail8-clock").start(task)).join();
    }

    private Outcome drive(BooleanSupplier settled) {
        long deadline = System.nanoTime() + wallGuard.toNanos();
        boolean held = false;   // whether the last quiet sample found the world moving on without the clock
        while (true) {
            if (System.nanoTime() - deadline > 0) {
                return unsettled(held ? "the case still moved on without its clock after " + wallGuard.toMillis()
                        + " ms of wall time: a thread of it ran or waited on something else than the case's clock"
                        : "no quiet moment within " + wallGuard.toMillis() + " ms of wall time");
            }
            if (!quiescence.quiet()) {
                Thread.onSpinWait();
                continue;
            }
            if (settled.getAsBoolean()) return new Outcome(true, flowTime(), "");
            held = moving.getAsBoolean();
            if (held) {
                Thread.onSpinWait();
                continue;
            }
            // nothing moves on without the clock from here: a run that ended in wall time after the first read is seen now
            if (settled.getAsBoolean()) return new Outcome(true, flowTime(), "");
            Duration flowTime = flowTime();
            if (flowTime.compareTo(HORIZON) >= 0) return unsettled("flow time reached the horizon");
            if (timer.pending() == 0) return unsettled("nothing is scheduled");
            Duration room = HORIZON.minus(flowTime);
            Duration next = timer.nextDelay();
            clock.advance(next.compareTo(room) > 0 ? room : next);
        }
    }

    private Outcome unsettled(String reason) {
        return new Outcome(false, flowTime(), reason);
    }

    private Duration flowTime() {
        return Duration.between(start, clock.instant());
    }
}
