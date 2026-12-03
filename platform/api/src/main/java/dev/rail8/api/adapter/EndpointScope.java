package dev.rail8.api.adapter;

import dev.rail8.api.Presented;
import dev.rail8.api.Refused;
import dev.rail8.api.settings.Field;
import io.vertx.core.Future;
import org.jspecify.annotations.Nullable;

/**
 * One flow's entry point, its endpoint, on the receive side: one object per receive build, each build a generation of its
 * own. Implemented only by the node and the testkit; a new service is a new method.
 *
 * @since 0.5
 */
public interface EndpointScope {

    /** The adapter's scope. */
    AdapterScope adapter();

    /** The endpoint's id, for log lines. */
    String key();

    /** The flow, {@code <package>/<flow>}. */
    String flow();

    /** The largest body taken, in bytes; at least 1. */
    long maxBodyBytes();

    /**
     * The value of a field of either form that serves in, its default filled in.
     *
     * @throws IllegalStateException for a field that may be unset (read it with {@link #find}) or does not serve in
     */
    <T> T get(Field<T> field);

    /**
     * The value of a field of either form that serves in, its default filled in, or null when it is unset.
     *
     * @throws IllegalStateException for a field that does not serve in
     */
    <T> @Nullable T find(Field<T> field);

    /**
     * The part stopped working on its own: its connection dropped, or its listener closed. The node acts on the first call
     * of a live generation and ignores the rest. Any thread; never blocks. A failed message is never a break.
     */
    void broken(Throwable cause);

    /**
     * Hands over what the caller of one message presented, before any byte of its body is read. Completes with the arrival of
     * that one message, or fails with {@link Refused}: the adapter then answers the refusal in its protocol and reads, stores
     * and delivers nothing. {@link Presented.Nothing} means that no credential was presented: an endpoint that presents no
     * kinds receives with it.
     *
     * <p>A kind the description does not present fails with {@link IllegalStateException}. Once stop began, or, for
     * {@link Mode#CONNECTION} and {@link Mode#ROUNDS}, while the node does not hold the flow's lease, it fails with
     * {@link Refused} {@link Refused.Reason#BUSY BUSY}. Never blocks, from any thread. Called on a Vert.x context, it
     * completes on that context.
     */
    Future<Arrival> arrive(Presented presented);
}
