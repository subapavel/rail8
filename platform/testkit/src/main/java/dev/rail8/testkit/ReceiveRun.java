package dev.rail8.testkit;

import dev.rail8.api.adapter.EndpointScope;
import io.vertx.core.Future;

/**
 * One build of an adapter's receive part for one endpoint, run as the node runs it: built and started by {@link #start},
 * stopped once by {@link #stop}.
 *
 * @since 0.5
 */
public interface ReceiveRun {

    /** The endpoint the part was built with. */
    EndpointScope endpoint();

    /** Builds the part on a virtual thread and starts it; fails when either throws or the start fails. Called once. */
    Future<Void> start();

    /**
     * Refuses new messages at once, then, once the start settled, stops the part; completes when that stop and the {@code Ack}
     * of every message handed to the flow have completed. Called once.
     */
    Future<Void> stop();

    /** Fails with the first break the part reported through its endpoint; never succeeds. */
    Future<Void> broken();
}
