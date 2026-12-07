package dev.rail8.core.flow;

import dev.rail8.api.Call;
import dev.rail8.api.adapter.Use;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Field;
import org.jspecify.annotations.Nullable;

import java.net.URI;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * A send step's {@link Use}, read from the step's {@link Call}: its flow, its step, the flow form's settings serving out, the
 * largest reply and the checked address. A send step builds one beside its call, once per flow build. A whole number of the
 * settings is a {@link Long}, converted once here.
 *
 * @since 0.5
 */
@SuppressWarnings("deprecation")   // the step's Call, which the legacy path still hands its producers
public final class StepUse implements Use {

    private final String flow;
    private final String step;
    private final Map<String, Object> settings;
    private final long maxReplyBytes;
    private final Optional<URI> address;

    /** The use that {@code call} describes. */
    public StepUse(Call call) {
        this.flow = call.flow();
        this.step = call.step();
        Map<String, Object> settings = new HashMap<>(call.settings());
        settings.replaceAll((name, value) -> value instanceof Integer || value instanceof Short || value instanceof Byte
                ? ((Number) value).longValue() : value);
        this.settings = Map.copyOf(settings);
        this.maxReplyBytes = call.maxReplyBytes();
        this.address = call.address();
    }

    @Override public String flow() { return flow; }

    @Override public String step() { return step; }

    /** The flow form's settings serving out, as the step's call holds them: the adapter's defaults filled in. */
    public Map<String, Object> settings() { return settings; }

    @Override
    public <T> T get(Field<T> field) {
        if (!field.alwaysSet()) throw new IllegalStateException("field '" + field.name() + "' may be unset: read it with find");
        T value = find(field);
        if (value == null) throw new IllegalStateException("field '" + field.name() + "' is not a field of this flow's send");
        return value;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> @Nullable T find(Field<T> field) {
        if (!field.serves(Direction.OUT)) throw new IllegalStateException("field '" + field.name() + "' does not serve the out direction");
        return (T) settings.get(field.name());
    }

    @Override public long maxReplyBytes() { return maxReplyBytes; }

    @Override public Optional<URI> address() { return address; }
}
