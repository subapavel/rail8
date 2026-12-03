package dev.rail8.api.adapter;

import dev.rail8.api.settings.Field;
import org.jspecify.annotations.Nullable;

import java.net.URI;
import java.util.Optional;

/**
 * One flow's use of the send side: built once per flow build. Implemented only by the node and the testkit, so it grows by
 * methods.
 *
 * @since 0.5
 */
public interface Use {

    /** The flow, {@code <package>/<flow>}. */
    String flow();

    /** The name of the send step. */
    String step();

    /**
     * The value of a field of the flow form that serves out, its default filled in.
     *
     * @throws IllegalStateException for a field that may be unset (read it with {@link #find}) or does not serve out
     */
    <T> T get(Field<T> field);

    /**
     * The value of a field of the flow form that serves out, its default filled in, or null when it is unset.
     *
     * @throws IllegalStateException for a field that does not serve out
     */
    <T> @Nullable T find(Field<T> field);

    /** The largest reply body taken, in bytes; at least 1. */
    long maxReplyBytes();

    /** The checked address of an address field; empty for a step without one. */
    Optional<URI> address();
}
