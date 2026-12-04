package dev.rail8.runtime.adapter;

/**
 * A producer that is one build (one generation) of an adapter's send part for one connection. The node's pool of a
 * connection's producers asks it whether its part reported the connection broken, and tells it when it retires it.
 */
public interface SendGeneration {

    /** Whether the part reported its connection broken: a send that needs the part then gets a fresh one. Never blocks. */
    boolean broken();

    /** The node retired this generation: from now on a break or the outcome of its prepare changes nothing. Never blocks. */
    void retire();
}
