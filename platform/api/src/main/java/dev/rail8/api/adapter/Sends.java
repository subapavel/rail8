package dev.rail8.api.adapter;

/**
 * An adapter that sends: implemented exactly when its description declares a send side.
 *
 * @since 0.5
 */
public interface Sends extends Adapter {

    /**
     * The send part of one connection, shared by every flow that sends through it. Called on a virtual thread after a deploy,
     * in the background, and when a send finds no part or one of an older version of its connection. Opens nothing and reads
     * no secret's value. A throw fails the sends that needed the part, retryably.
     */
    Send send(ConnectionScope connection);
}
