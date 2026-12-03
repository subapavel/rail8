package dev.rail8.testkit;

import dev.rail8.api.Ack;
import dev.rail8.api.BlobKey;
import dev.rail8.api.Body;
import dev.rail8.api.BodyTooLargeException;
import dev.rail8.api.CredentialKind;
import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.IdGenerator;
import dev.rail8.api.Keys;
import dev.rail8.api.Presented;
import dev.rail8.api.Props;
import dev.rail8.api.Refused;
import dev.rail8.api.Timer;
import dev.rail8.api.Views;
import dev.rail8.api.adapter.AdapterScope;
import dev.rail8.api.adapter.Arrival;
import dev.rail8.api.adapter.BodyNotTaken;
import dev.rail8.api.adapter.Description;
import dev.rail8.api.adapter.EndpointScope;
import dev.rail8.api.adapter.Receive;
import dev.rail8.api.adapter.ReceiveSide;
import dev.rail8.api.adapter.Receives;
import dev.rail8.api.plugin.HttpIngress;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Field;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.streams.ReadStream;
import org.jspecify.annotations.Nullable;

import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * The scopes of the adapter contract for a test, over a {@link FakeRuntime}: its fake clock and timer, its sequential ids and
 * its in-memory blob store. They do what the node does: {@link EndpointScope#arrive} admits every caller with a kind the
 * receive side presents, and {@link Arrival#deliver} mints the id, streams the body into the store within the limit, builds
 * the envelope and hands it to the flow on a virtual thread of its own, once per arrival, completing on the caller's context.
 * A stopped endpoint refuses with {@link Refused} {@code BUSY}, and a body stored after its stop began is not handed on. There
 * is no HTTP port: {@link AdapterScope#http()} is {@link HttpIngress#NONE}.
 *
 * @since 0.5
 */
public final class TestScopes implements Scopes {

    private static final Refused BUSY = new Refused(Refused.Reason.BUSY, Optional.of(Duration.ofSeconds(1)));

    private final FakeRuntime rt;
    private final Vertx vertx;
    private final Map<Receives, AdapterScope> scopes = new HashMap<>();

    /** Scopes over {@code rt}, their Vert.x {@code vertx}. */
    public TestScopes(FakeRuntime rt, Vertx vertx) {
        this.rt = Objects.requireNonNull(rt, "rt");
        this.vertx = Objects.requireNonNull(vertx, "vertx");
    }

    @Override
    public synchronized AdapterScope adapter(Receives adapter, Description description) {
        return scopes.computeIfAbsent(adapter, a -> new TestAdapterScope(rt.clock(), rt.timer(), rt.ids(), vertx, HttpIngress.NONE));
    }

    @Override
    public ReceiveRun receive(Receives adapter, Description description, String flow, Map<String, Object> values, long maxBodyBytes,
                              Function<Envelope, Future<Ack>> delivery) {
        Set<CredentialKind> kinds = description.receive().map(ReceiveSide::presentedKinds).orElse(Set.of());
        TestEndpoint endpoint = new TestEndpoint(adapter(adapter, description), flow, maxBodyBytes, values, kinds, delivery);
        return new Run(adapter, endpoint);
    }

    @Override
    public InMemoryBlobStore blobs() {
        return rt.blobs();
    }

    /** The adapter's scope: the runtime's clock, timer and ids, Vert.x, and no HTTP port. */
    private record TestAdapterScope(Clock clock, Timer timer, IdGenerator ids, Vertx vertx, HttpIngress http) implements AdapterScope {}

    /** One build of the receive part. */
    private static final class Run implements ReceiveRun {
        private final Receives adapter;
        private final TestEndpoint endpoint;
        private final Promise<Void> started = Promise.promise();
        private volatile Receive.@Nullable Listener part;

        Run(Receives adapter, TestEndpoint endpoint) {
            this.adapter = adapter;
            this.endpoint = endpoint;
        }

        @Override public EndpointScope endpoint() { return endpoint; }

        @Override
        public Future<Void> start() {
            Thread.ofVirtual().name("testkit-receive").start(() -> {
                try {
                    if (!(adapter.receive(endpoint) instanceof Receive.Listener listener)) {
                        throw new IllegalStateException("the receive part of a listening or connecting side is no Listener");
                    }
                    part = listener;
                    Future.<Void>future(begun -> listener.start().onComplete(begun)).onComplete(started);
                } catch (Throwable failed) {   // an Error of the adapter's code fails its start, as on the node
                    started.tryFail(failed);
                }
            });
            return started.future();
        }

        @Override
        public Future<Void> stop() {
            Future<Void> drained = endpoint.stop();
            Future<Void> stopped = started.future().transform(settled -> {
                Receive.Listener listener = part;
                return listener == null ? Future.succeededFuture() : Future.<Void>future(done -> listener.stop().onComplete(done));
            });
            return Future.join(drained, stopped).mapEmpty();
        }

        @Override public Future<Void> broken() { return endpoint.broken.future(); }
    }

    /** One endpoint of one build. */
    private final class TestEndpoint implements EndpointScope {
        private final AdapterScope adapter;
        private final String flow;
        private final long maxBodyBytes;
        private final Map<String, Object> values;
        private final Set<CredentialKind> kinds;
        private final Function<Envelope, Future<Ack>> delivery;
        private final Promise<Void> broken = Promise.promise();
        private final Promise<Void> drained = Promise.promise();
        private final AtomicInteger inFlight = new AtomicInteger();
        private volatile boolean stopping;

        TestEndpoint(AdapterScope adapter, String flow, long maxBodyBytes, Map<String, Object> values, Set<CredentialKind> kinds,
                     Function<Envelope, Future<Ack>> delivery) {
            this.adapter = adapter;
            this.flow = Objects.requireNonNull(flow, "flow");
            if (maxBodyBytes < 1) throw new IllegalArgumentException("maxBodyBytes must be at least 1, was " + maxBodyBytes);
            this.maxBodyBytes = maxBodyBytes;
            Map<String, Object> typed = new HashMap<>(values);
            typed.replaceAll((name, value) -> value instanceof Integer || value instanceof Short || value instanceof Byte ? ((Number) value).longValue() : value);
            this.values = Map.copyOf(typed);
            this.kinds = Set.copyOf(kinds);
            this.delivery = Objects.requireNonNull(delivery, "delivery");
        }

        @Override public AdapterScope adapter() { return adapter; }

        @Override public String key() { return flow + "/from"; }

        @Override public String flow() { return flow; }

        @Override public long maxBodyBytes() { return maxBodyBytes; }

        @Override
        public <T> T get(Field<T> field) {
            if (!field.alwaysSet()) throw new IllegalStateException("field '" + field.name() + "' may be unset: read it with find");
            T value = find(field);
            if (value == null) throw new IllegalStateException("field '" + field.name() + "' is not a field of this endpoint");
            return value;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> @Nullable T find(Field<T> field) {
            if (!field.serves(Direction.IN)) throw new IllegalStateException("field '" + field.name() + "' does not serve the in direction");
            return (T) values.get(field.name());
        }

        @Override
        public void broken(Throwable cause) {
            Objects.requireNonNull(cause, "cause");
            if (!stopping) broken.tryFail(cause);
        }

        @Override
        public Future<Arrival> arrive(Presented presented) {
            Objects.requireNonNull(presented, "presented");
            CredentialKind kind = kind(presented);
            if (kind != null && !kinds.contains(kind)) {
                return Future.failedFuture(new IllegalStateException("the endpoint presents no " + kind + ": its description declares " + kinds));
            }
            if (stopping) return Future.failedFuture(BUSY);
            return Future.succeededFuture(new TestArrival(this));
        }

        Future<Void> stop() {
            stopping = true;
            if (inFlight.get() == 0) drained.tryComplete();
            return drained.future();
        }

        boolean enter() {
            inFlight.incrementAndGet();
            if (!stopping) return true;
            leave();
            return false;
        }

        void leave() {
            if (inFlight.decrementAndGet() == 0 && stopping) drained.tryComplete();
        }
    }

    /** The kind of {@code presented}; null for {@link Presented.Nothing}. */
    private static @Nullable CredentialKind kind(Presented presented) {
        return switch (presented) {
            case Presented.Basic b -> CredentialKind.BASIC;
            case Presented.ApiKey k -> CredentialKind.API_KEY;
            case Presented.Certificate c -> CredentialKind.CERTIFICATE;
            case Presented.Bearer b -> CredentialKind.OAUTH2;
            case Presented.Nothing n -> null;
        };
    }

    /** One message. */
    private final class TestArrival implements Arrival {
        private final TestEndpoint endpoint;
        private final AtomicBoolean taken = new AtomicBoolean();
        private @Nullable String id;

        TestArrival(TestEndpoint endpoint) {
            this.endpoint = endpoint;
        }

        @Override
        public synchronized String messageId() {
            if (id == null) id = rt.ids().next();
            return id;
        }

        @Override public String flow() { return endpoint.flow; }

        @Override
        public Future<Ack> deliver(Headers headers, Props props, ReadStream<Buffer> body) {
            Objects.requireNonNull(headers, "headers");
            Objects.requireNonNull(props, "props");
            Objects.requireNonNull(body, "body");
            if (!taken.compareAndSet(false, true)) return Future.failedFuture(new IllegalStateException("an arrival delivers once"));
            if (endpoint.stopping) return Future.failedFuture(BUSY);
            String messageId = messageId();
            Context context = Vertx.currentContext();
            Promise<Ack> answer = Promise.promise();
            rt.blobs().write(BlobKey.body(messageId, 0), body, endpoint.maxBodyBytes).onComplete(written -> {
                if (written.failed()) answer.fail(new BodyNotTaken(written.cause()));
                else run(new Envelope(messageId, endpoint.flow, 0, headers, props, Keys.empty(), written.result(), Map.of(), new Views()), answer);
            });
            return on(context, answer.future());
        }

        @Override
        public Future<Ack> deliver(Headers headers, Props props, Keys keys, Body body) {
            Objects.requireNonNull(headers, "headers");
            Objects.requireNonNull(props, "props");
            Objects.requireNonNull(keys, "keys");
            Objects.requireNonNull(body, "body");
            if (!taken.compareAndSet(false, true)) return Future.failedFuture(new IllegalStateException("an arrival delivers once"));
            if (endpoint.stopping) return Future.failedFuture(BUSY);
            if (body.store() != rt.blobs()) {
                return Future.failedFuture(new BodyNotTaken(new IllegalArgumentException("the body " + body.key() + " is not in the runtime's blob store")));
            }
            if (body.size() > endpoint.maxBodyBytes) {
                return Future.failedFuture(new BodyNotTaken(new BodyTooLargeException(body.key(), body.size(), endpoint.maxBodyBytes)));
            }
            Context context = Vertx.currentContext();
            Promise<Ack> answer = Promise.promise();
            run(new Envelope(messageId(), endpoint.flow, 0, headers, props, keys, body, Map.of(), new Views()), answer);
            return on(context, answer.future());
        }

        private void run(Envelope in, Promise<Ack> answer) {
            if (!endpoint.enter()) {
                answer.fail(BUSY);
                return;
            }
            Thread.ofVirtual().name("testkit-in-" + endpoint.flow).start(() -> Future.<Ack>future(ran -> endpoint.delivery.apply(in).onComplete(ran))
                    .onComplete(done -> {
                        endpoint.leave();
                        answer.handle(done);
                    }));
        }
    }

    /** {@code result}, completing on {@code context} when the caller had one. */
    private static Future<Ack> on(@Nullable Context context, Future<Ack> result) {
        if (context == null) return result;
        Promise<Ack> there = Promise.promise();
        result.onComplete(done -> context.runOnContext(v -> there.handle(done)));
        return there.future();
    }
}
