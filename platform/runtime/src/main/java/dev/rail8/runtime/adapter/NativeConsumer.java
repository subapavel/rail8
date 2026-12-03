package dev.rail8.runtime.adapter;

import dev.rail8.api.adapter.Receive;
import dev.rail8.api.adapter.Receives;
import io.vertx.core.Future;
import io.vertx.core.Promise;

import java.time.Instant;
import java.util.Objects;

/**
 * One build (one generation) of an adapter's receive part for one endpoint, run as one of the node's consumers, so the node
 * starts, restarts and leases it as it does any consumer.
 *
 * <p>{@link #start()} builds the part on a virtual thread of its own ({@link Receives#receive}) and starts it; a throw of
 * either, a part of the wrong kind or a failed start fails it. {@link #broken()} fails with the first break the part reports
 * through its endpoint. {@link #stop()} refuses new messages at once, then, once the start settled, calls the part's stop
 * once, and completes when that stop and the {@code Ack} of every message handed to the flow have both completed.
 */
@SuppressWarnings("deprecation")   // the node's consumer, which the node's lifecycle runs
final class NativeConsumer implements dev.rail8.api.Consumer, LeaseGate {

    private final String type;
    private final Receives receives;
    private final NativeEndpoint endpoint;
    private final Promise<Void> started = Promise.promise();
    private volatile Receive.@org.jspecify.annotations.Nullable Listener part;

    NativeConsumer(String type, Receives receives, NativeEndpoint endpoint) {
        this.type = Objects.requireNonNull(type, "type");
        this.receives = Objects.requireNonNull(receives, "receives");
        this.endpoint = Objects.requireNonNull(endpoint, "endpoint");
    }

    @Override
    public Future<Void> start() {
        Thread.ofVirtual().name("rail8-receive-" + endpoint.flow()).start(() -> {
            try {
                Receive built = receives.receive(endpoint);
                if (!(built instanceof Receive.Listener listener)) {
                    throw new IllegalStateException("adapter '" + type + "' built " + (built == null ? "no receive part" : "a part that runs in rounds")
                            + " for flow '" + endpoint.flow() + "', whose receive side listens or connects");
                }
                part = listener;
                Future.<Void>future(begun -> listener.start().onComplete(begun)).onComplete(started);
            } catch (Throwable failed) {   // an Error of the adapter's code fails this start, as a throw of a consumer's start does
                started.tryFail(failed);
            }
        });
        return started.future();
    }

    @Override
    public Future<Void> broken() {
        return endpoint.breaks();
    }

    @Override
    public Future<Void> stop() {
        Future<Void> drained = endpoint.stop();
        Future<Void> stopped = started.future().transform(settled -> {
            Receive.Listener listener = part;
            if (listener == null) return Future.succeededFuture();
            return Future.<Void>future(done -> listener.stop().onComplete(done));
        });
        return Future.join(drained, stopped).mapEmpty();
    }

    /** The endpoint this build was given. */
    NativeEndpoint endpoint() {
        return endpoint;
    }

    @Override
    public void leaseUntil(Instant until) {
        endpoint.leaseUntil(until.isBefore(Instant.EPOCH) ? Long.MIN_VALUE : until.toEpochMilli());
    }
}
