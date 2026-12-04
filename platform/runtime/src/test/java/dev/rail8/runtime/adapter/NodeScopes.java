package dev.rail8.runtime.adapter;

import dev.rail8.api.Ack;
import dev.rail8.api.Call;
import dev.rail8.api.Connection;
import dev.rail8.api.Deadline;
import dev.rail8.api.Outbound;
import dev.rail8.api.adapter.Adapter;
import dev.rail8.api.adapter.ConnectionScope;
import dev.rail8.api.adapter.Sends;
import dev.rail8.api.settings.Direction;
import dev.rail8.testkit.SendRun;
import dev.rail8.api.Envelope;
import dev.rail8.api.Inbound;
import dev.rail8.api.adapter.AdapterScope;
import dev.rail8.api.adapter.Description;
import dev.rail8.api.adapter.InputScope;
import dev.rail8.api.adapter.Receives;
import dev.rail8.api.plugin.ComponentContext;
import dev.rail8.api.plugin.HttpIngress;
import dev.rail8.testkit.FakeRuntime;
import dev.rail8.testkit.InMemoryBlobStore;
import dev.rail8.testkit.ReceiveRun;
import dev.rail8.testkit.Scopes;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * The node's own scopes, for the contract suite: each adapter as the node's component, each receive build its consumer and
 * each send build its producer.
 */
@SuppressWarnings("deprecation")   // the node hands an input's values over as the legacy path does
final class NodeScopes implements Scopes {

    private final FakeRuntime rt;
    private final Vertx vertx;
    private final Map<Adapter, AdapterComponent> components = new HashMap<>();

    NodeScopes(FakeRuntime rt, Vertx vertx) {
        this.rt = rt;
        this.vertx = vertx;
    }

    /** The node's component of {@code adapter}, built once. */
    synchronized AdapterComponent component(Adapter adapter, Description description) {
        return components.computeIfAbsent(adapter, a -> new AdapterComponent(a, description,
                new ComponentContext(vertx, rt.blobs(), rt.ids(), rt.timer(), rt.clock(), HttpIngress.NONE)));
    }

    @Override
    public AdapterScope adapter(Adapter adapter, Description description) {
        return component(adapter, description).scope();
    }

    @Override
    public ReceiveRun receive(Receives adapter, Description description, String flow, Map<String, Object> values, long maxBodyBytes,
                              Function<Envelope, Future<Ack>> delivery) {
        NativeConsumer consumer = (NativeConsumer) component(adapter, description).consumer(new Inbound(flow, Optional.empty(), values, maxBodyBytes), delivery);
        consumer.gate(() -> true);   // the node alone holds the input: what the driver's holding and fence would close stays open
        return new ReceiveRun() {
            /** The last round run: the stop waits for it, as the node's driver does before it stops the part. */
            private Future<Void> lastRound = Future.succeededFuture();
            private boolean stopping;

            @Override public InputScope input() { return consumer.input(); }
            @Override public Future<Void> start() { return consumer.start(); }
            @Override public Future<Void> broken() { return consumer.broken(); }

            @Override
            public synchronized Future<Void> stop() {
                stopping = true;
                return lastRound.transform(ran -> consumer.stop());
            }

            @Override
            public synchronized Future<Void> round(BooleanSupplier window) {
                if (stopping || !lastRound.isComplete()) return Future.failedFuture(new IllegalStateException("a round runs, or the stop began"));
                RoundsInput.Round round;
                try {
                    round = consumer.open(window);
                } catch (IllegalStateException refused) {
                    return Future.failedFuture(refused);
                }
                Promise<Void> ran = Promise.promise();
                lastRound = ran.future();
                Thread.ofVirtual().name("node-scopes-round").start(() -> {
                    Throwable threw = null;
                    try {
                        round.run();
                    } catch (Throwable failed) {
                        threw = failed;
                    }
                    Throwable failure = threw;
                    round.close().onComplete(closed -> {
                        if (failure == null) ran.complete();
                        else ran.fail(failure);
                    });
                });
                return ran.future();
            }
        };
    }

    @Override
    public SendRun send(Sends adapter, Description description, String key, Map<String, Object> connection) {
        NativeProducer producer = (NativeProducer) component(adapter, description).producer(new Outbound(Optional.of(new Connection(key, connection, Map.of()))));
        return new SendRun() {
            @Override public ConnectionScope connection() { return producer.connection(); }

            @Override
            public Future<Envelope> send(Envelope e, String step, Map<String, Object> settings, long maxReplyBytes, Deadline deadline) {
                Map<String, Object> values = new HashMap<>(description.forms().flow().defaults(Direction.OUT));
                values.putAll(settings);
                return producer.send(e, new Call(e.flow(), step, values, maxReplyBytes, Optional.empty()), deadline);
            }

            @Override public Future<Void> close() { return producer.close(); }

            @Override public boolean broken() { return producer.broken(); }
        };
    }

    @Override
    public InMemoryBlobStore blobs() {
        return rt.blobs();
    }
}
