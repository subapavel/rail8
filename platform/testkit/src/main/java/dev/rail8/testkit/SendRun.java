package dev.rail8.testkit;

import dev.rail8.api.Deadline;
import dev.rail8.api.Envelope;
import dev.rail8.api.adapter.ConnectionScope;
import io.vertx.core.Future;

import java.util.Map;

/**
 * One build (one generation) of an adapter's send part for one connection, run as the node runs it: built with its
 * connection's scope, its prepare started in the background, shared by the sends of every flow, closed once by
 * {@link #close}.
 *
 * @since 0.5
 */
public interface SendRun {

    /** The connection the part was built with. */
    ConnectionScope connection();

    /**
     * One send of {@code e} by the step {@code step} of the flow {@code e.flow()}, as the node sends it: the part gets
     * {@code e} with its message id header set, and the flow's use, whose settings are {@code settings} over the flow form's
     * defaults and whose largest reply is {@code maxReplyBytes}. With no time left on {@code deadline} the part is not called
     * and the send fails with a retryable {@link dev.rail8.api.NackException}. Completes with the part's outcome; one that
     * the send's dispatch did not produce fails it with an {@link IllegalStateException}.
     */
    Future<Envelope> send(Envelope e, String step, Map<String, Object> settings, long maxReplyBytes, Deadline deadline);

    /**
     * Retires the generation, so a later break changes nothing, and closes the part once every send it took and its prepare
     * have settled. Called once.
     */
    Future<Void> close();

    /** Whether the part reported its connection broken while the generation was live. */
    boolean broken();
}
