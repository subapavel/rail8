package dev.rail8.api;

import java.time.Duration;

/**
 * One-shot scheduling, handed to code through {@link Runtime} like the clock and the id generator, so that no code
 * owns a timer thread and tests control time. The runtime backs it with Vert.x timers;
 * the testkit's fake fires when the fake clock reaches the due time.
 *
 * <p>A timer is total. {@link #schedule} accepts every task with a delay of zero or more and returns its handle; it never
 * throws. A delay too large for the timer is clamped, never refused, and a task never runs before its delay. Every task it
 * accepted runs once, after its delay, until the timer itself is closed. A timer's life is its own: its owner closes it last,
 * after every wait that depends on one of its deadlines ended. A task scheduled after that close never runs, and its handle's
 * cancel answers {@code false}. {@link Cancellable#cancel()} never throws and never runs a task. An implementation that
 * cannot keep this is not a {@code Timer}, so callers do not defend against a refusal, a throw or a task run inside a cancel.
 *
 * <p>Not covered yet: a task scheduled from a deployment that has ended since (a worker verticle's undeploy can drop its
 * firing), and a timer over any Vert.x but the node's own. That one builds its event loops with unbounded task queues;
 * setting {@code io.netty.eventLoop.maxPendingTasks}, or a transport that bounds its queues, would let a schedule be
 * refused, and nothing checks it.
 *
 * @since 0.1
 */
@FunctionalInterface
public interface Timer {

    /** Runs {@code task} once, {@code delay} after now; returns a handle to cancel it. */
    Cancellable schedule(Duration delay, Runnable task);

    /**
     * Handle of a scheduled task.
     *
     * @since 0.1
     */
    @FunctionalInterface
    interface Cancellable {
        /**
         * Cancels the task. Never throws and never runs a task.
         *
         * @return {@code true} when the task will not run; {@code false} when it ran, runs or was already cancelled. After
         *         {@code false} a task the timer already handed to its thread may still run: a caller that must ignore it
         *         guards that with its own state, such as a count of its armings
         */
        boolean cancel();
    }
}
