package dev.rail8.api.adapter;

import dev.rail8.api.BodyTooLargeException;
import dev.rail8.api.Deadline;
import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.Keys;
import dev.rail8.api.Props;
import io.vertx.core.Future;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.streams.ReadStream;

/**
 * One send: its message scope on the send side. A send ends with one of {@link #sent} or {@link #reply}, once: a second
 * call, a call the side's {@link Exchange} does not allow, and a call after the send's future settled fail with
 * {@link IllegalStateException}. The message's identity is that of the out envelope: {@link #messageId()} is its id.
 * Implemented only by the node and the testkit.
 *
 * @since 0.5
 */
public interface Dispatch extends MessageScope {

    /** The time the send has left. Re-read at each use: it may grow while a fence allows, never past the message's deadline. */
    Deadline deadline();

    /**
     * {@link Exchange#ONE_WAY} or {@link Exchange#BOTH}: the outcome is the out envelope itself with these headers, props and
     * keys. Its id, flow, step, body, attachments and views stay those of the out envelope.
     */
    Envelope sent(Headers headers, Props props, Keys keys);

    /**
     * {@link Exchange#REQUEST_REPLY} or {@link Exchange#BOTH}: the reply. Streams {@code body} into the blob store under the
     * out envelope's next key, within the use's largest reply. Completes with the envelope that goes on: the id, flow and
     * attachments of the out envelope, the given headers, props and keys, its step one more, fresh views. A reply over the
     * limit fails with {@link BodyTooLargeException}.
     */
    Future<Envelope> reply(Headers headers, Props props, Keys keys, ReadStream<Buffer> body);
}
