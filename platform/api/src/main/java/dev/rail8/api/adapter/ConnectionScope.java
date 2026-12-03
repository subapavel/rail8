package dev.rail8.api.adapter;

import dev.rail8.api.settings.Field;
import org.jspecify.annotations.Nullable;

/**
 * One connection on the send side: one object per send-part build (one generation), shared by the flows that send through
 * it. Implemented only by the node and the testkit; a new service is a new method.
 *
 * @since 0.5
 */
public interface ConnectionScope {

    /** The adapter's scope. */
    AdapterScope adapter();

    /** The connection's key, for log lines. */
    String key();

    /**
     * The value of a field of the connection form that serves out, its default filled in. A secret field's value is the
     * handle of its secret.
     *
     * @throws IllegalStateException for a field that may be unset (read it with {@link #find}) or does not serve out
     */
    <T> T get(Field<T> field);

    /**
     * The value of a field of the connection form that serves out, its default filled in, or null when it is unset.
     *
     * @throws IllegalStateException for a field that does not serve out
     */
    <T> @Nullable T find(Field<T> field);

    /**
     * The part found its connection broken outside a send. Any thread; never blocks. The first call counts; later ones, and
     * any from a retired generation, are ignored. It sets only the connection's status and log: the next send that needs
     * the part gets a fresh one.
     */
    void broken(Throwable cause);
}
