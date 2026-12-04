package dev.rail8.runtime.adapter;

import java.util.function.BooleanSupplier;

/**
 * A consumer of an input that receives on one node at a time: it takes a new message only while its gate is open. The node
 * sets the gate once, before it starts the consumer; until then the gate is closed.
 */
public interface InputGate {

    /**
     * From now on a new message enters only while {@code open} answers true: asked when a message arrives, before its body is
     * stored and before it is handed to the flow. {@code open} never blocks.
     */
    void gate(BooleanSupplier open);
}
