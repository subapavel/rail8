package dev.rail8.testkit;

import dev.rail8.api.Headers;
import io.vertx.core.buffer.Buffer;

import java.util.List;

/**
 * The far side of an adapter's send part in {@link AdapterContract}: a recording server, in the adapter's protocol. It
 * takes each send one way, until it is told to answer with a reply, and holds the sends it takes while it is told to hold.
 *
 * @since 0.5
 */
public interface SendPartner {

    /** One message as it reached the partner: its headers and its body. */
    record Received(Headers headers, Buffer body) {}

    /** Every message that reached the partner so far, in order. */
    List<Received> received();

    /** From now on the partner answers each send it takes with a reply of {@code body}. */
    void replyWith(Buffer body);

    /** From now on the partner takes each send and answers none, until {@link #release()}. */
    void hold();

    /** Answers each send it holds, as it answers sends now, and holds no more. */
    void release();
}
