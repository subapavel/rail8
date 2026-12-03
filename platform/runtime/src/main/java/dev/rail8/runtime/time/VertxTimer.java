package dev.rail8.runtime.time;

import dev.rail8.api.Timer;
import io.vertx.core.Vertx;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.RejectedExecutionException;

/**
 * The runtime's {@link Timer}: Vert.x one-shot timers. Tasks run on an event-loop thread and must
 * not block; the batcher's window flush only hands a batch to its sink. Once the event loops have ended, as the node
 * closes, a schedule returns a handle whose task never runs. The node refuses to start with a bounded event-loop task
 * queue, so an event loop that runs refuses no task.
 *
 * @since 0.1
 */
public final class VertxTimer implements Timer {

    private final Vertx vertx;

    public VertxTimer(Vertx vertx) {
        this.vertx = Objects.requireNonNull(vertx, "vertx");
    }

    @Override public Cancellable schedule(Duration delay, Runnable task) {
        Objects.requireNonNull(task, "task");
        if (delay.isNegative()) throw new IllegalArgumentException("negative delay: " + delay);
        long millis = Math.max(1L, delay.toMillis());   // Vert.x timers start at 1 ms
        long id;
        try {
            id = vertx.setTimer(millis, ignored -> task.run());
        } catch (RejectedExecutionException closed) {   // its event loop has ended, as the node closes: a task that never runs
            return () -> false;
        }
        return () -> vertx.cancelTimer(id);
    }
}
