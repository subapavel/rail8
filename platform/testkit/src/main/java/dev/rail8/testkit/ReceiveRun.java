package dev.rail8.testkit;

import dev.rail8.api.adapter.InputScope;
import io.vertx.core.Future;

import java.util.function.BooleanSupplier;

/**
 * One build of an adapter's receive part for one input, run as the node runs it: built and started by {@link #start},
 * stopped once by {@link #stop}.
 *
 * @since 0.5
 */
public interface ReceiveRun {

    /** The input the part was built with. */
    InputScope input();

    /** Builds the part on a virtual thread and starts it; fails when either throws or the start fails. Called once. */
    Future<Void> start();

    /**
     * Refuses new messages at once, then, once the start settled, stops the part; completes when that stop and the {@code Ack}
     * of every message handed to the flow have completed. Called once.
     */
    Future<Void> stop();

    /** Fails with the first break the part reported through its input; never succeeds. */
    Future<Void> broken();

    /**
     * For a part that receives in rounds: runs one round of the started part on a virtual thread, its input taking an arrival
     * only while the round runs and {@code window} answers true, read once at each {@code arrive}. Completes once the round
     * returned and every message it handed to the flow has its {@code Ack}, and fails as the round threw. Fails at once for a
     * part not started, one that does not receive in rounds, one whose round still runs, and once the stop began.
     *
     * @since 0.5
     */
    default Future<Void> round(BooleanSupplier window) {
        return Future.failedFuture(new UnsupportedOperationException("these scopes run no rounds"));
    }
}
