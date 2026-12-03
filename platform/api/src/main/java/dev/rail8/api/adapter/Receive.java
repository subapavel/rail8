package dev.rail8.api.adapter;

import io.vertx.core.Future;

/**
 * The receive part of one endpoint: a {@link Listener} for {@link Mode#LISTENS} and {@link Mode#CONNECTION}, {@link Rounds}
 * for {@link Mode#ROUNDS}. The node checks at each build that the part's type matches the side's mode.
 *
 * @since 0.5
 */
public sealed interface Receive permits Receive.Listener, Receive.Rounds {

    /**
     * A part that binds, mounts or connects, and hands each message on through its {@link EndpointScope}.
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
     * A part that works in rounds on a schedule the platform owns. Its shape is not final until the poll scheduler is
     * designed; until then a node refuses at load an adapter that declares {@link Mode#ROUNDS}, naming it.
     *
     * @since 0.5
     */
    @FunctionalInterface
    non-sealed interface Rounds extends Receive {

        /**
         * One round: lists what waits, then arrives, delivers and finishes its protocol for each message. Runs on a virtual
         * thread and may block. Never two rounds at once for one endpoint, and none after {@link #stop()}. A throw ends the
         * round and is one failure of the endpoint.
         */
        void round() throws Exception;

        /** Ends the part; called once, after its last round. */
        default Future<Void> stop() {
            return Future.succeededFuture();
        }
    }
}
