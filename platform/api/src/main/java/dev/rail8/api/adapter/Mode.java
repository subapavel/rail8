package dev.rail8.api.adapter;

/**
 * How a receive part takes messages.
 *
 * @since 0.5
 */
public enum Mode {
    /** On every node: the node's HTTP port, or a port of its own. */
    LISTENS,
    /** One lasting connection, on one node of the cluster at a time. */
    CONNECTION,
    /** Rounds on a schedule the platform owns, on one node at a time. */
    ROUNDS
}
