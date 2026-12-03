package dev.rail8.runtime.adapter;

import dev.rail8.api.Ack;
import dev.rail8.api.BlobStore;
import dev.rail8.api.Component;
import dev.rail8.api.Consumer;
import dev.rail8.api.CredentialKind;
import dev.rail8.api.Entry;
import dev.rail8.api.Envelope;
import dev.rail8.api.Health;
import dev.rail8.api.IdGenerator;
import dev.rail8.api.Inbound;
import dev.rail8.api.Outbound;
import dev.rail8.api.Producer;
import dev.rail8.api.adapter.Adapter;
import dev.rail8.api.adapter.AdapterScope;
import dev.rail8.api.adapter.Description;
import dev.rail8.api.adapter.Mode;
import dev.rail8.api.adapter.ReceiveSide;
import dev.rail8.api.adapter.Receives;
import dev.rail8.api.plugin.ComponentContext;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Field;
import dev.rail8.api.settings.Forms;
import dev.rail8.runtime.node.LateBlobStore;
import io.vertx.core.Future;

import java.net.InetSocketAddress;
import java.time.Clock;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.StringJoiner;
import java.util.function.Function;

/**
 * An adapter as the rest of the node sees every adapter type: its forms, and what the node computes from its description
 * (the prefix on the node's HTTP port, the presented kinds, the listened address, the polled place, the internal address).
 * The node runs its receive part through {@link #consumer(Inbound, Function)}: one {@link NativeConsumer} per build, whose
 * endpoint does the per-message work; {@link #consumer(Inbound, Entry)}, the legacy component's entry, is never called.
 * A send side is not run here.
 */
@SuppressWarnings("deprecation")   // the node's one model of an adapter type, shared with the legacy components
public final class AdapterComponent implements Component {

    private final Adapter adapter;
    private final Description description;
    private final AdapterScope scope;
    private final BlobStore blobs;
    private final IdGenerator ids;
    private final Clock clock;

    /**
     * {@code adapter}, described by {@code description}, which the node checked when it loaded it, run over a scope of its own
     * built from {@code context}: the node's clock, timer, ids and Vert.x, and its HTTP port under the prefix {@code "/" + type}.
     */
    public AdapterComponent(Adapter adapter, Description description, ComponentContext context) {
        this.adapter = Objects.requireNonNull(adapter, "adapter");
        this.description = Objects.requireNonNull(description, "description");
        this.scope = new NodeAdapterScope(context.clock(), context.timer(), context.ids(), context.vertx(), new AdapterPort(description.type(), context.http()));
        this.blobs = context.blobs();
        this.ids = context.ids();
        this.clock = context.clock();
    }

    /** The adapter's scope, which the node begins it with. */
    public AdapterScope scope() {
        return scope;
    }

    /** The adapter's description, as it answered it when the node loaded it. */
    public Description description() {
        return description;
    }

    @Override
    public String scheme() {
        return description.type();
    }

    @Override
    public Forms forms() {
        return description.forms();
    }

    @Override
    public Set<CredentialKind> reads() {
        return description.receive().map(ReceiveSide::presentedKinds).orElse(Set.of());
    }

    /**
     * A fresh build of the receive part for {@code in}: its endpoint reads the values of {@code in}, defaults filled in, and
     * hands each message to {@code handler}. The endpoint works on the store the adapter's bodies name, the node's once it is
     * bound: a body handed over by reference is taken only from there.
     */
    @Override
    public Consumer consumer(Inbound in, Function<Envelope, Future<Ack>> handler) {
        ReceiveSide side = receive();
        NativeEndpoint endpoint = new NativeEndpoint(scope, in.flow() + "/from", in.flow(), in.maxBodyBytes(), values(in), side.presentedKinds(), handler,
                LateBlobStore.resolved(blobs), ids, clock, side.mode() != Mode.LISTENS);
        return new NativeConsumer(description.type(), (Receives) adapter, endpoint);
    }

    /** Never called: the node hands an adapter's messages over through its endpoint. */
    @Override
    public Consumer consumer(Inbound in, Entry entry) {
        throw new UnsupportedOperationException("adapter '" + description.type() + "' receives through its endpoint, not through an entry");
    }

    @Override
    public Producer producer(Outbound out) {
        throw new UnsupportedOperationException("adapter '" + description.type() + "' has no send side this node runs");
    }

    @Override
    public Future<Health> health() {
        return Future.succeededFuture(Health.up());
    }

    @Override
    public Optional<String> httpPrefix() {
        return description.receive().filter(ReceiveSide::isOnNodePort).map(side -> "/" + description.type());
    }

    @Override
    public Optional<InetSocketAddress> listensOn(Inbound in) {
        ReceiveSide side = receive();
        if (side.listenHost().isEmpty() || side.listenPort().isEmpty()) return Optional.empty();
        Map<String, Object> values = values(in);
        Object host = values.get(side.listenHost().get().name());
        Object port = values.get(side.listenPort().get().name());
        if (!(host instanceof String h) || !(port instanceof Long p)) return Optional.empty();
        return Optional.of(InetSocketAddress.createUnresolved(h, Math.toIntExact(p)));
    }

    /** For a receive side that connects, its place: each place field's name and value, in the order declared. */
    @Override
    public Optional<String> polledPlace(Inbound in) {
        ReceiveSide side = receive();
        if (side.mode() == Mode.LISTENS) return Optional.empty();
        Map<String, Object> values = values(in);
        StringJoiner place = new StringJoiner(", ");
        for (Field<?> field : side.placeFields()) place.add(field.name() + "=" + values.get(field.name()));
        return Optional.of(place.toString());
    }

    @Override
    public Optional<String> internalAddress(Direction direction, Map<String, Object> settings) {
        Optional<Field<String>> field = direction == Direction.IN ? description.receive().flatMap(ReceiveSide::internalAddress)
                : description.send().flatMap(side -> side.internalAddress());
        return field.map(f -> settings.get(f.name())).filter(String.class::isInstance).map(String.class::cast);
    }

    private ReceiveSide receive() {
        return description.receive().orElseThrow(() -> new IllegalStateException("adapter '" + description.type() + "' has no receive side"));
    }

    /**
     * What an endpoint of {@code in} reads: the defaults of both forms for the in direction, then the connection's values and
     * secret handles, then the flow's settings; a whole number as a {@link Long}.
     */
    private Map<String, Object> values(Inbound in) {
        Map<String, Object> values = new HashMap<>(description.forms().connection().defaults(Direction.IN));
        values.putAll(description.forms().flow().defaults(Direction.IN));
        in.connection().ifPresent(connection -> {
            values.putAll(connection.values());
            values.putAll(connection.secrets());
        });
        values.putAll(in.settings());
        values.replaceAll((name, value) -> value instanceof Integer || value instanceof Short || value instanceof Byte ? ((Number) value).longValue() : value);
        values.values().removeIf(Objects::isNull);
        return values;
    }
}
