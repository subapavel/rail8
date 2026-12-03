package dev.rail8.api.adapter;

import dev.rail8.api.Ack;
import dev.rail8.api.Body;
import dev.rail8.api.BodyTooLargeException;
import dev.rail8.api.Headers;
import dev.rail8.api.Keys;
import dev.rail8.api.Props;
import dev.rail8.api.Refused;
import io.vertx.core.Future;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.streams.ReadStream;

/**
 * One message that may enter the flow: its message scope on the receive side, from {@link EndpointScope#arrive}. It
 * delivers once: the first {@code deliver} takes it, and a second call, at once or later, fails with
 * {@link IllegalStateException} and hands nothing on. An arrival never delivered holds nothing and lapses. Its message id is
 * minted at the first {@link #messageId()} or at {@code deliver}.
 *
 * <p>{@code deliver} fails, by stage: with {@link BodyNotTaken} when the body could not be taken in; with {@link Refused}
 * {@link Refused.Reason#BUSY BUSY} when the endpoint began to stop before the message reached the flow (a stored body is
 * then discarded); otherwise with the flow's own failure. When its future completes, the platform has stopped reading the
 * body, so the adapter may then act on its source. An {@link Ack.Accepted} from an at-least-once flow comes only once the
 * message is committed, so the adapter may acknowledge to its partner irreversibly on it. It never blocks and may be called
 * from any thread; called on a Vert.x context, it completes on that context.
 *
 * @since 0.5
 */
public interface Arrival extends MessageScope {

    /**
     * A new body. The platform streams {@code body} into the blob store within the endpoint's largest body, builds the
     * envelope under {@link #messageId()}, runs the flow on a virtual thread of its own and completes with the flow's
     * {@link Ack}. {@code body} is paused, and the platform resumes it.
     */
    Future<Ack> deliver(Headers headers, Props props, ReadStream<Buffer> body);

    /**
     * A body the node already holds, by reference: nothing is copied. Refused with {@link BodyNotTaken} when {@code body} is
     * not in the node's blob store (written through the store the adapter was given), and (its cause a
     * {@link BodyTooLargeException}) when {@code body.size()} is above the endpoint's largest body. {@code keys} are the
     * message's correlation keys.
     */
    Future<Ack> deliver(Headers headers, Props props, Keys keys, Body body);
}
