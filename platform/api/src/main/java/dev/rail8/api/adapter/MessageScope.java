package dev.rail8.api.adapter;

/**
 * One message: {@link Arrival} on the receive side, {@link Dispatch} on the send side. Implemented only by the node and the
 * testkit.
 *
 * @since 0.5
 */
public interface MessageScope {

    /** The message's id. */
    String messageId();

    /** The message's flow, {@code <package>/<flow>}. */
    String flow();
}
