package dev.rail8.api.adapter;

import io.vertx.core.Future;

/**
 * The receive part of one input: a {@link Listener} for {@link Mode#LISTENS} and {@link Mode#CONNECTION}, {@link Rounds}
 * for {@link Mode#ROUNDS}. The node checks at each build that the part's type matches the side's mode.
 *
 * @since 0.5
 */
public sealed interface Receive permits Receive.Listener, Receive.Rounds {

    /**
     * A part that binds, mounts or connects, and hands each message on through its {@link InputScope}.
     *
     * @since 0.5
     */
    @FunctionalInterface
    non-sealed interface Listener extends Receive {

        /**
         * Binds, mounts or connects. Completes once the part takes messages, and fails when it cannot. Called at most once, on
         * a virtual thread.
         */
        Future<Void> start();

        /**
         * Takes no new message, finishes its protocol for every message it delivered (answers written, files deleted or moved,
         * sessions committed) and closes what {@link #start()} opened. Called once, after {@code start} completed or failed. A
         * part that holds a socket, a file or a session implements it; the contract suite checks that it drains.
         */
        default Future<Void> stop() {
            return Future.succeededFuture();
        }
    }

    /**
     * A part that works in rounds on a schedule the platform owns. The adapter never sees a node, a holding or the schedule.
     *
     * @since 0.5
     */
    @FunctionalInterface
    non-sealed interface Rounds extends Receive {

        /**
         * One round: lists what waits, then arrives, delivers and finishes its protocol for each message. Runs on a virtual
         * thread and may block. The platform calls it when a round is due and this node holds the round: never two rounds of
         * one input at once anywhere in the cluster, and none after {@link #stop()}. Its arrive calls are taken only while the
         * round runs and its window is open; after that arrive fails with {@code Refused BUSY}, and the round should end. A
         * throw ends the round as failed.
         */
        void round() throws Exception;

        /** Ends the part; called once, after its last round has returned and every {@code Ack} it was handed has settled. */
        default Future<Void> stop() {
            return Future.succeededFuture();
        }
    }
}
