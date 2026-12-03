package dev.rail8.runtime.adapter;

import dev.rail8.api.Inbound;
import dev.rail8.api.Presented;
import dev.rail8.api.Refused;
import dev.rail8.api.adapter.EndpointScope;
import dev.rail8.api.plugin.HttpIngress;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.http.HttpServerRequest;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The node's HTTP port as one adapter sees it: an endpoint mounts its {@code address} under the adapter's prefix,
 * {@code "/" + type}, as a legacy component's sender mounts under its scheme's prefix, and a mount by name takes that type only;
 * everything else is the port's.
 */
@SuppressWarnings("deprecation")   // the port's mount by scheme, which both paths share
record AdapterPort(String type, HttpIngress port) implements HttpIngress {

    AdapterPort {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(port, "port");
    }

    /** Mounts under the adapter's own type only; another name fails the mount with an {@link IllegalArgumentException}. */
    @Override
    public Future<Mount> mount(String scheme, Inbound in, Handler<HttpServerRequest> requests) {
        if (!type.equals(scheme)) {
            return Future.failedFuture(new IllegalArgumentException("adapter '" + type + "' mounts under its own type, not '" + scheme + "'"));
        }
        return port.mount(scheme, in, requests);
    }

    @Override
    public Future<Mount> mount(EndpointScope endpoint, Handler<HttpServerRequest> requests) {
        String address = endpoint.find(ADDRESS);
        Map<String, Object> settings = address == null ? Map.of() : Map.of(ADDRESS.name(), address);
        return port.mount(type, new Inbound(endpoint.flow(), Optional.empty(), settings, endpoint.maxBodyBytes()), requests);
    }

    @Override
    public Presented presented(HttpServerRequest request) {
        return port.presented(request);
    }

    @Override
    public void refuse(HttpServerRequest request, Refused refused) {
        port.refuse(request, refused);
    }
}
