package dev.rail8.api.adapter;

import dev.rail8.api.CredentialKind;
import dev.rail8.api.settings.Field;
import org.jspecify.annotations.Nullable;

import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * The receive side of an adapter: how its parts take messages ({@link Mode}), what they exchange ({@link Exchange}), what a
 * caller presents, and where they listen or what they hold. Immutable: each method returns a new side.
 * {@link Description.Builder#build()} checks it against the forms.
 *
 * @since 0.5
 */
public final class ReceiveSide {

    private final Mode mode;
    private final Exchange exchange;
    private final Set<CredentialKind> presents;
    private final boolean nodePort;
    private final @Nullable Field<String> host;
    private final @Nullable Field<Long> port;
    private final List<Field<?>> place;
    private final @Nullable Field<String> internal;

    private ReceiveSide(Mode mode, Exchange exchange, Set<CredentialKind> presents, boolean nodePort, @Nullable Field<String> host,
                        @Nullable Field<Long> port, List<Field<?>> place, @Nullable Field<String> internal) {
        this.mode = mode;
        this.exchange = exchange;
        this.presents = presents;
        this.nodePort = nodePort;
        this.host = host;
        this.port = port;
        this.place = place;
        this.internal = internal;
    }

    /** A side of {@code mode} and {@code exchange} that presents nothing, listens nowhere and holds no place. */
    public static ReceiveSide of(Mode mode, Exchange exchange) {
        return new ReceiveSide(Objects.requireNonNull(mode, "mode"), Objects.requireNonNull(exchange, "exchange"), Set.of(), false,
                null, null, List.of(), null);
    }

    /** The kinds of credential a caller presents. None by default. */
    public ReceiveSide presents(CredentialKind... kinds) {
        Set<CredentialKind> set = EnumSet.noneOf(CredentialKind.class);
        for (CredentialKind k : kinds) set.add(Objects.requireNonNull(k, "kind"));
        return new ReceiveSide(mode, exchange, Collections.unmodifiableSet(set), nodePort, host, port, place, internal);
    }

    /** {@link Mode#LISTENS} on the node's HTTP port, under {@code "/" + type}. The flow form must have {@code HttpIngress.ADDRESS} serving in. */
    public ReceiveSide onNodePort() {
        return new ReceiveSide(mode, exchange, presents, true, host, port, place, internal);
    }

    /** {@link Mode#LISTENS} on a port of its own. The fields are flow-form fields serving in. */
    public ReceiveSide listensOn(Field<String> host, Field<Long> port) {
        return new ReceiveSide(mode, exchange, presents, nodePort, Objects.requireNonNull(host, "host"), Objects.requireNonNull(port, "port"),
                place, internal);
    }

    /**
     * {@link Mode#CONNECTION} and {@link Mode#ROUNDS}: what the part holds or polls within its connection. The fields serve
     * in; their values, with defaults filled in, name the place. A deploy refuses two flows on one place of one connection.
     */
    public ReceiveSide place(Field<?>... fields) {
        List<Field<?>> list = List.of(fields);
        return new ReceiveSide(mode, exchange, presents, nodePort, host, port, list, internal);
    }

    /** Joins the flows of one node. The field is a flow-form field serving in. */
    public ReceiveSide internal(Field<String> address) {
        return new ReceiveSide(mode, exchange, presents, nodePort, host, port, place, Objects.requireNonNull(address, "address"));
    }

    public Mode mode() { return mode; }

    public Exchange exchange() { return exchange; }

    /** The kinds of credential a caller presents ({@link #presents(CredentialKind...)}). */
    public Set<CredentialKind> presentedKinds() { return presents; }

    /** Whether the side listens on the node's HTTP port ({@link #onNodePort()}). */
    public boolean isOnNodePort() { return nodePort; }

    /** The host field of a port of its own ({@link #listensOn}). */
    public Optional<Field<String>> listenHost() { return Optional.ofNullable(host); }

    /** The port field of a port of its own ({@link #listensOn}). */
    public Optional<Field<Long>> listenPort() { return Optional.ofNullable(port); }

    /** The fields that name the place ({@link #place}); empty when it holds none. */
    public List<Field<?>> placeFields() { return place; }

    /** The address field of a side that joins the flows of one node ({@link #internal}). */
    public Optional<Field<String>> internalAddress() { return Optional.ofNullable(internal); }
}
