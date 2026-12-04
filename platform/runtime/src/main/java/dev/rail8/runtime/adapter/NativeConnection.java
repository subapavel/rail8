package dev.rail8.runtime.adapter;

import dev.rail8.api.adapter.AdapterScope;
import dev.rail8.api.adapter.ConnectionScope;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Field;
import org.jspecify.annotations.Nullable;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The node's scope of one connection, for one build of its send part (one generation), shared by every flow that sends
 * through it. It reads the connection form's fields that serve out. The first break the part reports, while the generation
 * is not retired, marks the generation broken and writes one line to the connection's log, naming the failure's class only.
 */
final class NativeConnection implements ConnectionScope {

    private static final System.Logger LOG = System.getLogger(NativeConnection.class.getName());

    private final AdapterScope adapter;
    private final String type;
    private final String key;
    private final Map<String, Object> values;
    private final AtomicBoolean broken = new AtomicBoolean();
    private volatile boolean retired;

    /**
     * @param type   the adapter's type, for log lines
     * @param values the value of each field of the connection form that serves out and is set, defaults filled in, a secret
     *               field's as its handle, a whole number as a {@link Long}
     */
    NativeConnection(AdapterScope adapter, String type, String key, Map<String, Object> values) {
        this.adapter = Objects.requireNonNull(adapter, "adapter");
        this.type = Objects.requireNonNull(type, "type");
        this.key = Objects.requireNonNull(key, "key");
        this.values = Map.copyOf(values);
    }

    @Override public AdapterScope adapter() { return adapter; }

    @Override public String key() { return key; }

    @Override
    public <T> T get(Field<T> field) {
        if (!field.alwaysSet()) throw new IllegalStateException("field '" + field.name() + "' may be unset: read it with find");
        T value = find(field);
        if (value == null) throw new IllegalStateException("field '" + field.name() + "' is not a field of this connection");
        return value;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> @Nullable T find(Field<T> field) {
        if (!field.serves(Direction.OUT)) throw new IllegalStateException("field '" + field.name() + "' does not serve the out direction");
        return (T) values.get(field.name());
    }

    @Override
    public void broken(Throwable cause) {
        Objects.requireNonNull(cause, "cause");
        if (retired || !broken.compareAndSet(false, true)) return;
        LOG.log(System.Logger.Level.WARNING, "connection '" + key + "': adapter '" + type + "' reported it broken (" + cause.getClass().getName()
                + "); the next send gets a fresh send part");
    }

    /** Whether the part reported the connection broken while this generation was live. */
    boolean isBroken() {
        return broken.get();
    }

    /** Whether the node retired this generation. */
    boolean retired() {
        return retired;
    }

    /** From now on a break changes nothing. */
    void retire() {
        retired = true;
    }
}
