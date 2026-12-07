package dev.rail8.runtime.adapter;

import dev.rail8.api.Ack;
import dev.rail8.api.BlobStore;
import dev.rail8.api.Component;
import dev.rail8.api.Connection;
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
import dev.rail8.api.adapter.Send;
import dev.rail8.api.adapter.SendSide;
import dev.rail8.api.adapter.Sends;
import dev.rail8.api.plugin.ComponentContext;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Field;
import dev.rail8.api.settings.Forms;
import dev.rail8.core.record.Stamps;
import dev.rail8.runtime.node.LateBlobStore;
import io.vertx.core.Future;
import org.jspecify.annotations.Nullable;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.Clock;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.StringJoiner;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * An adapter as the rest of the node sees every adapter type: its forms, and what the node computes from its description
 * (the prefix on the node's HTTP port, the presented kinds, the listened address, the polled place, the internal address).
 * The node runs its receive part through {@link #consumer(Inbound, Function)}: one {@link NativeConsumer} per build, whose
 * input does the per-message work; {@link #consumer(Inbound, Entry)}, the legacy component's entry, is never called. It runs
 * its send part through {@link #producer(Outbound)}: one {@link NativeProducer} per build of a connection's send part, whose
 * dispatch does the per-send work; the log and the state of a send part are its connection's, shared by every flow that
 * sends through it.
 */
@SuppressWarnings("deprecation")   // the node's one model of an adapter type, shared with the legacy components
public final class AdapterComponent implements Component {

    /**
     * A URL's scheme, host and port as written, read where {@link URI} reads no server host: a host with an underscore, or a
     * path or query with a character {@link URI} refuses. Userinfo is skipped; an IPv6 literal keeps its brackets; a host
     * name holds the characters a URL allows in one, an underscore among them, and may be empty; the port is at most five digits.
     */
    private static final Pattern AUTHORITY = Pattern.compile("^([A-Za-z][A-Za-z0-9+.-]*)://(?:[^/?#]*@)?(\\[[^\\]/?#]*\\]|[A-Za-z0-9._~!$&'()*+,;=%-]*)(?::([^/?#]*))?(?:[/?#].*)?$");

    /** The default port of each scheme a target URL may leave it out for. */
    private static final Map<String, Integer> DEFAULT_PORTS = Map.of("http", 80, "https", 443, "ws", 80, "wss", 443, "ftp", 21, "sftp", 22, "ssh", 22);

    private final Adapter adapter;
    private final Description description;
    private final AdapterScope scope;
    private final BlobStore blobs;
    private final IdGenerator ids;
    private final Clock clock;
    private final boolean prepares;

    /**
     * {@code adapter}, described by {@code description}, which the node checked when it loaded it, run over a scope of its own
     * built from {@code context}: the node's clock, timer, ids and Vert.x, and its HTTP port under the prefix {@code "/" + type}.
     */
    public AdapterComponent(Adapter adapter, Description description, ComponentContext context) {
        this(adapter, description, context, true);
    }

    /**
     * As above; with {@code prepares} false, for a build that only checks a package, a send part is built without its
     * {@code prepare}, so the check contacts no partner.
     */
    public AdapterComponent(Adapter adapter, Description description, ComponentContext context, boolean prepares) {
        this.prepares = prepares;
        this.adapter = Objects.requireNonNull(adapter, "adapter");
        this.description = Objects.requireNonNull(description, "description");
        this.scope = new NodeAdapterScope(context.clock(), context.timer(), context.ids(), context.vertx(), new AdapterPort(description.type(), context.http()));
        this.blobs = context.blobs();
        this.ids = context.ids();
        this.clock = context.clock();
    }

    /** The class of the adapter this component runs: its jar, or its directory of classes, holds the adapter's resources. */
    public Class<?> adapterClass() {
        return adapter.getClass();
    }

    /**
     * {@code adapter} as a component over {@code context}, described and begun over its scope, as the node does with an
     * adapter it finds on its class path; for a node built from a list of components.
     */
    public static AdapterComponent begun(Adapter adapter, ComponentContext context) {
        AdapterComponent component = new AdapterComponent(adapter, adapter.describe(), context);
        adapter.begin(component.scope());
        return component;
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
     * A fresh build of the receive part for {@code in}: its input reads the values of {@code in}, defaults filled in, and
     * hands each message to {@code handler}. The input works on the store the adapter's bodies name, the node's once it is
     * bound: a body handed over by reference is taken only from there.
     */
    @Override
    public Consumer consumer(Inbound in, Function<Envelope, Future<Ack>> handler) {
        return consumer(in, handler, () -> true);
    }

    /**
     * {@link #consumer(Inbound, Function)} for a flow an install brings: its input is shut, refusing every arrival
     * {@code BUSY}, until {@code opened} answers true, which it asks only while shut ({@link NativeInput}).
     */
    public Consumer consumer(Inbound in, Function<Envelope, Future<Ack>> handler, BooleanSupplier opened) {
        ReceiveSide side = receive();
        NativeInput input = new NativeInput(scope, in.flow() + "/from", in.flow(), in.maxBodyBytes(), values(in), side.presentedKinds(), handler,
                LateBlobStore.resolved(blobs), ids, side.mode(), opened);
        return new NativeConsumer(description.type(), (Receives) adapter, input);
    }

    /** Never called: the node hands an adapter's messages over through its input. */
    @Override
    public Consumer consumer(Inbound in, Entry entry) {
        throw new UnsupportedOperationException("adapter '" + description.type() + "' receives through its input, not through an entry");
    }

    /**
     * A fresh build (generation) of the send part for {@code out}'s connection, on the caller's thread: its connection reads
     * the values of the connection, defaults of the connection form filled in. The part's prepare starts in the background,
     * unless the component was built for a check.
     * A throw of the adapter's {@code send}, or no part, fails the build. Without a connection, the scope's key is the
     * adapter's type.
     */
    @Override
    public Producer producer(Outbound out) {
        SendSide side = sendSide();
        Map<String, Object> values = values(description.forms().connection().defaults(Direction.OUT), out.connection(), Map.of());
        NativeConnection connection = new NativeConnection(scope, description.type(), out.connection().map(Connection::key).orElse(description.type()), values);
        Send part;
        try {
            part = ((Sends) adapter).send(connection);
        } catch (RuntimeException failed) {
            throw Stamps.stamp(failed, description.type());
        }
        if (part == null) throw new IllegalStateException("adapter '" + description.type() + "' built no send part for connection '" + connection.key() + "'");
        NativeProducer producer = new NativeProducer(description.type(), part, connection, side.exchange(), blobs, clock);
        if (prepares) producer.prepare();
        else producer.unprepared();
        return producer;
    }

    /**
     * The system the sends of {@code out} are limited by, from the send side's target: {@code scheme://host:port}, lower-cased,
     * the default port of {@code http}, {@code https}, {@code ws}, {@code wss}, {@code ftp}, {@code sftp} and {@code ssh}
     * filled in, and none for another scheme without a port. Empty for a side that names no target, and while a target
     * field is unset.
     *
     * @throws IllegalArgumentException for a target URL that names no scheme and host, or a port that is no number from 0 to 65535
     */
    @Override
    public Optional<String> target(Outbound out) {
        SendSide side = sendSide();
        Map<String, Object> values = values(description.forms().connection().defaults(Direction.OUT), out.connection(), Map.of());
        if (side.targetUrl().isPresent()) {
            if (!(values.get(side.targetUrl().get().name()) instanceof String url)) return Optional.empty();
            String scheme;
            String host;
            int port;
            URI parsed = parsedOrNull(url);
            if (parsed != null && parsed.getScheme() != null && parsed.getHost() != null) {
                scheme = parsed.getScheme();
                host = parsed.getHost();
                port = parsed.getPort();
            } else {
                Matcher authority = AUTHORITY.matcher(url);
                if (!authority.matches()) {
                    throw new IllegalArgumentException("adapter '" + description.type() + "': the target URL names no scheme and host");
                }
                if (authority.group(2).isEmpty()) return Optional.empty();
                scheme = authority.group(1);
                host = authority.group(2);
                String digits = authority.group(3) == null ? "" : authority.group(3);
                if (!digits.matches("[0-9]{0,5}") || !digits.isEmpty() && Integer.parseInt(digits) > 65_535) {
                    throw new IllegalArgumentException("adapter '" + description.type() + "': the target URL's port is no number from 0 to 65535");
                }
                port = digits.isEmpty() ? -1 : Integer.parseInt(digits);
            }
            scheme = scheme.toLowerCase(Locale.ROOT);
            if (port < 0) port = DEFAULT_PORTS.getOrDefault(scheme, -1);
            return Optional.of(scheme + "://" + host.toLowerCase(Locale.ROOT) + (port >= 0 ? ":" + port : ""));
        }
        if (side.targetScheme().isPresent() && side.targetHost().isPresent() && side.targetPort().isPresent()) {
            if (!(values.get(side.targetHost().get().name()) instanceof String host) || !(values.get(side.targetPort().get().name()) instanceof Long port)) {
                return Optional.empty();
            }
            return Optional.of(side.targetScheme().get().toLowerCase(Locale.ROOT) + "://" + host.toLowerCase(Locale.ROOT) + ":" + port);
        }
        return Optional.empty();
    }

    /** {@code url} as {@link URI} reads it, or null where it cannot. */
    private static @Nullable URI parsedOrNull(String url) {
        try {
            return new URI(url);
        } catch (URISyntaxException unreadable) {
            return null;
        }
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

    /** How its receive part takes messages; empty for an adapter that does not receive. */
    public Optional<Mode> receiveMode() {
        return description.receive().map(ReceiveSide::mode);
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

    private SendSide sendSide() {
        return description.send().orElseThrow(() -> new IllegalStateException("adapter '" + description.type() + "' has no send side"));
    }

    private ReceiveSide receive() {
        return description.receive().orElseThrow(() -> new IllegalStateException("adapter '" + description.type() + "' has no receive side"));
    }

    /**
     * What an input of {@code in} reads: the defaults of both forms for the in direction, then the connection's values and
     * secret handles, then the flow's settings; a whole number as a {@link Long}.
     */
    private Map<String, Object> values(Inbound in) {
        Map<String, Object> defaults = new HashMap<>(description.forms().connection().defaults(Direction.IN));
        defaults.putAll(description.forms().flow().defaults(Direction.IN));
        return values(defaults, in.connection(), in.settings());
    }

    /** {@code defaults}, then the connection's values and secret handles, then {@code settings}; a whole number as a {@link Long}. */
    private static Map<String, Object> values(Map<String, Object> defaults, Optional<Connection> connection, Map<String, Object> settings) {
        Map<String, Object> values = new HashMap<>(defaults);
        connection.ifPresent(c -> {
            values.putAll(c.values());
            values.putAll(c.secrets());
        });
        values.putAll(settings);
        values.replaceAll((name, value) -> value instanceof Integer || value instanceof Short || value instanceof Byte ? ((Number) value).longValue() : value);
        values.values().removeIf(Objects::isNull);
        return values;
    }
}
