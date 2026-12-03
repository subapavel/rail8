package dev.rail8.api.adapter;

/**
 * An adapter that receives: implemented exactly when its description declares a receive side.
 *
 * @since 0.5
 */
public interface Receives extends Adapter {

    /**
     * The receive part of one flow's entry point, its input. Called on a virtual thread at each deploy, restore and
     * restart of that input, each time with a scope of its own. Opens nothing and reads no secret's value. A throw is a
     * failed start.
     */
    Receive receive(InputScope input);
}
