package dev.rail8.runtime.adapter;

import io.vertx.core.Future;

import java.util.function.BooleanSupplier;

/**
 * A consumer of an input that works in rounds ({@code Receive.Rounds}): its start builds the part and opens nothing, and the
 * node's driver runs each round through {@link #open}, under a holding of the input's place. Its gate ({@link InputGate}) is the
 * node's fence.
 */
public interface RoundsInput {

    /**
     * Opens a round under the holding the driver was granted: from now until {@link Round#close}, the part's arrive calls are
     * taken while {@code window} answers true, the generation is live and the gate is open; each arrival taken belongs to this
     * round. {@code window} never blocks.
     *
     * @throws IllegalStateException when the part was not built, or a round is open already
     */
    Round open(BooleanSupplier window);

    /**
     * One round of the part.
     */
    interface Round {

        /** Runs the part's round on the calling thread, a virtual one; throws as it threw. Called once. */
        void run() throws Exception;

        /**
         * Takes no new arrival from now on, and completes once every delivery of the round has its {@code Ack}: a body still
         * streaming finishes first. From then on its holding counts as released: an arrival of the round not yet delivered is
         * refused {@code BUSY}. Called once, after {@link #run} returned.
         */
        Future<Void> close();

        /** The arrive calls the round took. */
        long found();

        /** The arrivals of the round whose flow answered {@code Accepted} or {@code Reply}. */
        long delivered();
    }
}
