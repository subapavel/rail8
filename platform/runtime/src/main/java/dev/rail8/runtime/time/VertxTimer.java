package dev.rail8.runtime.time;

import dev.rail8.api.Timer;
import io.vertx.core.Vertx;
import io.vertx.core.impl.VertxImpl;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * The runtime's {@link Timer}: Vert.x one-shot timers. A task runs on the event loop of the context that scheduled it, as
 * {@link Vertx#setTimer} runs it, and must not block; the batcher's window flush only hands a batch to its sink. Unlike
 * {@code setTimer}, a task is the timer's, not the verticle's: undeploying the verticle that scheduled it leaves it armed.
 * A delay is rounded up to whole milliseconds, at least one, so a task never runs before it; one too large is clamped.
 *
 * <p>It keeps the {@link Timer} contract while its Vert.x's event loops have no bound on their task queue, as the node's own
 * Vert.x builds them; nothing checks that. From {@link #close()} on, and once those event loops have ended, a task is
 * accepted and never runs.
 *
 * @since 0.1
 */
public final class VertxTimer implements Timer, AutoCloseable {

    private final VertxImpl vertx;
    private volatile boolean closed;

    /** @throws IllegalArgumentException {@code vertx} is no Vert.x of its own implementation */
    public VertxTimer(Vertx vertx) {
        Objects.requireNonNull(vertx, "vertx");
        if (!(vertx instanceof VertxImpl own)) throw new IllegalArgumentException("not a Vert.x of its own implementation: " + vertx.getClass().getName());
        this.vertx = own;
    }

    @Override public Cancellable schedule(Duration delay, Runnable task) {
        Objects.requireNonNull(task, "task");
        if (delay.isNegative()) throw new IllegalArgumentException("negative delay: " + delay);
        if (closed) return () -> false;
        long id;
        try {
            // the calling context's loop, as setTimer: no hop; no close hook, so no verticle's undeploy cancels it
            id = vertx.scheduleTimeout(vertx.getOrCreateContext(), false, millis(delay), TimeUnit.MILLISECONDS, false, ignored -> task.run());
        } catch (RejectedExecutionException ended) {   // its event loop has ended, as the node closes: a task that never runs
            return () -> false;
        }
        return () -> {
            try {
                return vertx.cancelTimer(id);
            } catch (RejectedExecutionException ended) {   // Netty cancelled the task, then could not hand its removal to the ended loop
                return true;
            }
        };
    }

    /** {@code delay} in whole milliseconds, rounded up, at least one; {@link Long#MAX_VALUE} when it has more. */
    static long millis(Duration delay) {
        try {
            long whole = delay.toMillis();
            return Math.max(1, delay.minusMillis(whole).isZero() ? whole : Math.addExact(whole, 1));
        } catch (ArithmeticException tooLarge) {
            return Long.MAX_VALUE;
        }
    }

    /** Closes the timer: from now on a task is accepted and never runs, and its cancel answers false. Tasks armed before still run. */
    @Override public void close() {
        closed = true;
    }
}
