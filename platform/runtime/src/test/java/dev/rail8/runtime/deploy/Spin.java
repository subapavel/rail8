package dev.rail8.runtime.deploy;

import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.fail;

/** Waits of the deploy tests that spin rather than sleep: the code under test runs on threads of its own, on a fake clock. */
final class Spin {

    /** The longest any wait spins before it fails the case. */
    static final Duration BOUND = Duration.ofSeconds(10);

    private Spin() {
    }

    /** Spins (no sleep) until {@code condition} holds, at most {@link #BOUND}; fails the case naming {@code what} otherwise. */
    static void until(BooleanSupplier condition, String what) {
        long deadline = System.nanoTime() + BOUND.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) fail(what + ": not within " + BOUND);
            Thread.onSpinWait();
            Thread.yield();
        }
    }

    /**
     * Waits until {@code t} has ended or is parked (waiting with a park blocker: on a latch, a lock, a future's await), not merely
     * between two statements; the witness that whatever {@code t} would do next it has done, or waits for.
     */
    static void quiet(Thread t, String what) {
        until(() -> {
            Thread.State s = t.getState();
            return s == Thread.State.TERMINATED
                    || (s == Thread.State.WAITING || s == Thread.State.TIMED_WAITING) && LockSupport.getBlocker(t) != null;
        }, what + ": the thread " + t + " ends or parks; it sits at " + Arrays.toString(t.getStackTrace()));
    }
}
