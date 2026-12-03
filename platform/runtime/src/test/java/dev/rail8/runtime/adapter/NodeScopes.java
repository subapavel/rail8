package dev.rail8.runtime.adapter;

import dev.rail8.api.Ack;
import dev.rail8.api.Envelope;
import dev.rail8.api.Inbound;
import dev.rail8.api.adapter.AdapterScope;
import dev.rail8.api.adapter.Description;
import dev.rail8.api.adapter.EndpointScope;
import dev.rail8.api.adapter.Receives;
import dev.rail8.api.plugin.ComponentContext;
import dev.rail8.api.plugin.HttpIngress;
import dev.rail8.testkit.FakeRuntime;
import dev.rail8.testkit.InMemoryBlobStore;
import dev.rail8.testkit.ReceiveRun;
import dev.rail8.testkit.Scopes;
import io.vertx.core.Future;
import io.vertx.core.Vertx;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/** The node's own scopes, for the contract suite: each adapter as the node's component, each build its consumer. */
@SuppressWarnings("deprecation")   // the node hands an endpoint's values over as the legacy path does
final class NodeScopes implements Scopes {

    private final FakeRuntime rt;
    private final Vertx vertx;
    private final Map<Receives, AdapterComponent> components = new HashMap<>();

    NodeScopes(FakeRuntime rt, Vertx vertx) {
        this.rt = rt;
        this.vertx = vertx;
    }

    /** The node's component of {@code adapter}, built once. */
    synchronized AdapterComponent component(Receives adapter, Description description) {
        return components.computeIfAbsent(adapter, a -> new AdapterComponent(a, description,
                new ComponentContext(vertx, rt.blobs(), rt.ids(), rt.timer(), rt.clock(), HttpIngress.NONE)));
    }

    @Override
    public AdapterScope adapter(Receives adapter, Description description) {
        return component(adapter, description).scope();
    }

    @Override
    public ReceiveRun receive(Receives adapter, Description description, String flow, Map<String, Object> values, long maxBodyBytes,
                              Function<Envelope, Future<Ack>> delivery) {
        NativeConsumer consumer = (NativeConsumer) component(adapter, description).consumer(new Inbound(flow, Optional.empty(), values, maxBodyBytes), delivery);
        return new ReceiveRun() {
            @Override public EndpointScope endpoint() { return consumer.endpoint(); }
            @Override public Future<Void> start() { return consumer.start(); }
            @Override public Future<Void> stop() { return consumer.stop(); }
            @Override public Future<Void> broken() { return consumer.broken(); }
        };
    }

    @Override
    public InMemoryBlobStore blobs() {
        return rt.blobs();
    }
}
