package dev.rail8.runtime.time;

import dev.rail8.api.Timer;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A {@link Timer} on one platform daemon thread of its own, independent of the Vert.x event loops: it takes a task while those
 * refuse one (a queue full). Its queue is unbounded, so it refuses nothing; its thread ends once no task waits and starts again
 * at the next one. Tasks run on that thread one at a time and must not block. A cancel reports {@code false} once the task
 * began. For the few tasks that must outlive a refusal of
 * the node's timer, such as the retry of the node's follower tick.
 *
 * @since 0.1
 */
public final class ThreadTimer implements Timer {

    private final ScheduledThreadPoolExecutor executor;

    /** A timer whose thread is named {@code name}. */
    public ThreadTimer(String name) {
        Objects.requireNonNull(name, "name");
        executor = new ScheduledThreadPoolExecutor(1, task -> Thread.ofPlatform().name(name).daemon().unstarted(task));
        executor.setKeepAliveTime(1, TimeUnit.SECONDS);
        executor.allowCoreThreadTimeOut(true);
        executor.setRemoveOnCancelPolicy(true);
    }

    @Override
    public Cancellable schedule(Duration delay, Runnable task) {
        Objects.requireNonNull(task, "task");
        if (delay.isNegative()) throw new IllegalArgumentException("negative delay: " + delay);
        AtomicBoolean settled = new AtomicBoolean();   // set by whichever comes first: the run, or the cancel
        var scheduled = executor.schedule(() -> {
            if (settled.compareAndSet(false, true)) task.run();
        }, delay.toNanos(), TimeUnit.NANOSECONDS);
        return () -> {
            if (!settled.compareAndSet(false, true)) return false;   // it began, or was cancelled before
            scheduled.cancel(false);
            return true;
        };
    }
}
