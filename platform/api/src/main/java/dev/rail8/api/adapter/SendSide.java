package dev.rail8.api.adapter;

import dev.rail8.api.settings.Field;
import org.jspecify.annotations.Nullable;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * The send side of an adapter: what a send exchanges ({@link Exchange}), the login methods the protocol carries, and the
 * system its sends are limited by. Immutable: each method returns a new side. {@link Description.Builder#build()} checks it
 * against the forms.
 *
 * @since 0.5
 */
public final class SendSide {

    private final Exchange exchange;
    private final Set<Login> logins;
    private final @Nullable Field<String> url;
    private final @Nullable String scheme;
    private final @Nullable Field<String> host;
    private final @Nullable Field<Long> port;
    private final @Nullable Field<String> internal;

    private SendSide(Exchange exchange, Set<Login> logins, @Nullable Field<String> url, @Nullable String scheme,
                     @Nullable Field<String> host, @Nullable Field<Long> port, @Nullable Field<String> internal) {
        this.exchange = exchange;
        this.logins = logins;
        this.url = url;
        this.scheme = scheme;
        this.host = host;
        this.port = port;
        this.internal = internal;
    }

    /** A side of {@code exchange} that carries no login and names no target. */
    public static SendSide of(Exchange exchange) {
        return new SendSide(Objects.requireNonNull(exchange, "exchange"), Set.of(), null, null, null, null, null);
    }

    /** The login methods the protocol carries. */
    public SendSide logins(Login... logins) {
        Set<Login> set = EnumSet.noneOf(Login.class);
        for (Login l : logins) set.add(Objects.requireNonNull(l, "login"));
        return new SendSide(exchange, Collections.unmodifiableSet(set), url, scheme, host, port, internal);
    }

    /**
     * The system the sends are limited by, from a URL: {@code scheme://host:port}, lower-cased, with the scheme's default port
     * filled in. The field is a connection-form field serving out.
     */
    public SendSide target(Field<String> url) {
        return new SendSide(exchange, logins, Objects.requireNonNull(url, "url"), null, null, null, internal);
    }

    /**
     * The system the sends are limited by, from a scheme, a host and a port: {@code scheme://host:port}, lower-cased. The
     * fields are connection-form fields serving out.
     */
    public SendSide target(String scheme, Field<String> host, Field<Long> port) {
        return new SendSide(exchange, logins, null, Objects.requireNonNull(scheme, "scheme"), Objects.requireNonNull(host, "host"),
                Objects.requireNonNull(port, "port"), internal);
    }

    /** Calls the flows of one node. The field is a flow-form field serving out. */
    public SendSide internal(Field<String> address) {
        return new SendSide(exchange, logins, url, scheme, host, port, Objects.requireNonNull(address, "address"));
    }

    public Exchange exchange() { return exchange; }

    /** The login methods the protocol carries ({@link #logins(Login...)}). */
    public Set<Login> loginMethods() { return logins; }

    /** The URL field of the target ({@link #target(Field)}). */
    public Optional<Field<String>> targetUrl() { return Optional.ofNullable(url); }

    /** The scheme of the target ({@link #target(String, Field, Field)}). */
    public Optional<String> targetScheme() { return Optional.ofNullable(scheme); }

    /** The host field of the target ({@link #target(String, Field, Field)}). */
    public Optional<Field<String>> targetHost() { return Optional.ofNullable(host); }

    /** The port field of the target ({@link #target(String, Field, Field)}). */
    public Optional<Field<Long>> targetPort() { return Optional.ofNullable(port); }

    /** The address field of a side that calls the flows of one node ({@link #internal}). */
    public Optional<Field<String>> internalAddress() { return Optional.ofNullable(internal); }
}
