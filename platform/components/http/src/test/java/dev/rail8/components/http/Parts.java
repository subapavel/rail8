package dev.rail8.components.http;

import dev.rail8.api.Ack;
import dev.rail8.api.BlobKey;
import dev.rail8.api.BlobStore;
import dev.rail8.api.Body;
import dev.rail8.api.Deadline;
import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.IdGenerator;
import dev.rail8.api.Inbound;
import dev.rail8.api.Keys;
import dev.rail8.api.Presented;
import dev.rail8.api.Props;
import dev.rail8.api.Refused;
import dev.rail8.api.Timer;
import dev.rail8.api.Views;
import dev.rail8.api.adapter.AdapterScope;
import dev.rail8.api.adapter.Arrival;
import dev.rail8.api.adapter.BodyNotTaken;
import dev.rail8.api.adapter.ConnectionScope;
import dev.rail8.api.adapter.Dispatch;
import dev.rail8.api.adapter.InputScope;
import dev.rail8.api.adapter.Receive;
import dev.rail8.api.adapter.Send;
import dev.rail8.api.adapter.Use;
import dev.rail8.api.plugin.HttpIngress;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Field;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.streams.ReadStream;
import org.jspecify.annotations.Nullable;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/**
 * The http adapter's parts as a test drives them, over scopes built here on any blob store, ids and timer, doing the node's
 * work as the node does it. An input's arrival admits every caller its gate admits, every caller by default; its delivery
 * streams the body into the store within the input's largest body, builds the envelope and runs the handler on a virtual
 * thread of its own, completing on the caller's context; once the input stops, an arrival, a delivery or a body stored
 * after the stop began is refused with {@link Refused} {@code BUSY}. Its stop is the receive part's own: unlike the node,
 * it does not wait for the flow's answers. A connection's send hands the adapter the envelope with its message id header
 * set, the use of the step {@code send} of the flow {@link #FLOW}, and a dispatch whose reply is stored under the
 * envelope's next key within the use's largest reply.
 */
final class Parts {

    /** The flow of every send. */
    static final String FLOW = "shop/orders";
    /** The deadline of a send the test does not bound: a day, never reached. */
    static final Deadline UNBOUNDED = () -> Duration.ofDays(1);

    private static final Refused BUSY = new Refused(Refused.Reason.BUSY, Optional.of(Duration.ofSeconds(1)));

    private final HttpAdapter adapter = new HttpAdapter();
    private final BlobStore blobs;
    private final Scope scope;

    /** Parts on {@code vertx} whose inputs mount on {@code http} under {@code /http}; {@link HttpIngress#NONE} for no port. */
    Parts(Vertx vertx, BlobStore blobs, IdGenerator ids, Timer timer, HttpIngress http) {
        this.blobs = blobs;
        this.scope = new Scope(Clock.systemUTC(), timer, ids, vertx, http == HttpIngress.NONE ? HttpIngress.NONE : new TypedPort(http));
    }

    /** An input of {@code flow} at {@code address}, bodies up to {@code maxBodyBytes}, each message handed to {@code handler}; not started. */
    Input input(String flow, String address, long maxBodyBytes, Function<Envelope, Future<Ack>> handler) {
        return new Input(flow, address, maxBodyBytes, handler);
    }

    /** The connection {@code partner} with {@code values}, the other values their defaults; its send part built. */
    Connection connection(Map<String, Object> values) {
        return new Connection(values);
    }

    /** The connection {@code partner} to {@code url}, the other values their defaults; its send part built. */
    Connection connection(String url) {
        return connection(Map.of("url", url));
    }

    private record Scope(Clock clock, Timer timer, IdGenerator ids, Vertx vertx, HttpIngress http) implements AdapterScope {}

    /** The port as the http adapter sees it: an input mounts its address under {@code /http}; the url of the last mount kept. */
    @SuppressWarnings("deprecation")   // the port's mount by prefix, which an input's mount goes through
    private static final class TypedPort implements HttpIngress {
        private final HttpIngress port;

        TypedPort(HttpIngress port) {
            this.port = port;
        }

        @Override
        public Future<Mount> mount(String scheme, Inbound in, Handler<HttpServerRequest> requests) {
            return port.mount(scheme, in, requests);
        }

        @Override
        public Future<Mount> mount(InputScope input, Handler<HttpServerRequest> requests) {
            Future<Mount> mounted = port.mount(HttpAdapter.TYPE, new Inbound(input.flow(), Optional.empty(),
                    Map.of(ADDRESS.name(), input.get(ADDRESS)), input.maxBodyBytes()), requests);
            if (input instanceof Input in) mounted.onSuccess(m -> in.url = m.url());
            return mounted;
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

    /** One input and its receive part. */
    final class Input implements InputScope {
        private final String flow;
        private final long maxBodyBytes;
        private final Map<String, Object> values;
        private final Function<Envelope, Future<Ack>> handler;
        private final Receive.Listener part;
        private volatile boolean stopping;
        private volatile @Nullable URI url;
        private volatile Function<Presented, Future<Void>> gate = presented -> Future.succeededFuture();

        Input(String flow, String address, long maxBodyBytes, Function<Envelope, Future<Ack>> handler) {
            this.flow = flow;
            this.maxBodyBytes = maxBodyBytes;
            this.values = Map.of(HttpIngress.ADDRESS.name(), address);
            this.handler = handler;
            this.part = (Receive.Listener) adapter.receive(this);
        }

        /** Admits a caller of this input only once {@code gate} succeeds for what it presented; its failure fails the arrival. */
        Input admitting(Function<Presented, Future<Void>> gate) {
            this.gate = gate;
            return this;
        }

        /** Starts the receive part: mounts it on the port. */
        Future<Void> start() {
            return part.start();
        }

        /** Refuses new messages and stops the part: completes as the part's stop does. */
        Future<Void> stop() {
            stopping = true;
            return part.stop();
        }

        /** The URL of its mount; empty before its start succeeded. */
        Optional<URI> url() {
            return Optional.ofNullable(url);
        }

        @Override public AdapterScope adapter() { return scope; }

        @Override public String key() { return flow + "/from"; }

        @Override public String flow() { return flow; }

        @Override public long maxBodyBytes() { return maxBodyBytes; }

        @Override
        public <T> T get(Field<T> field) {
            T value = find(field);
            if (value == null) throw new IllegalStateException("field '" + field.name() + "' is not set");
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
            throw new AssertionError("the http input never breaks", cause);
        }

        @Override
        public Future<Arrival> arrive(Presented presented) {
            if (stopping) return Future.failedFuture(BUSY);
            return gate.apply(presented).map(admitted -> new Message());
        }

        /** One message of the input. */
        private final class Message implements Arrival {
            private final AtomicBoolean taken = new AtomicBoolean();
            private @Nullable String id;

            @Override
            public synchronized String messageId() {
                if (id == null) id = scope.ids().next();
                return id;
            }

            @Override public String flow() { return flow; }

            @Override
            public Future<Ack> deliver(Headers headers, Props props, ReadStream<Buffer> body) {
                if (!taken.compareAndSet(false, true)) return Future.failedFuture(new IllegalStateException("an arrival delivers once"));
                if (stopping) return Future.failedFuture(BUSY);
                String messageId = messageId();
                Context context = Vertx.currentContext();
                Promise<Ack> answer = Promise.promise();
                Future<Body> writing;
                try {
                    writing = blobs.write(BlobKey.body(messageId, 0), body, maxBodyBytes);
                } catch (RuntimeException failed) {
                    return Future.failedFuture(new BodyNotTaken(failed));
                }
                writing.onComplete(written -> {
                    if (written.failed()) {
                        complete(context, answer, Future.failedFuture(new BodyNotTaken(written.cause())));
                        return;
                    }
                    if (stopping) {
                        complete(context, answer, Future.failedFuture(BUSY));
                        return;
                    }
                    Envelope in = new Envelope(messageId, flow, 0, headers, props, Keys.empty(), written.result(), Map.of(), new Views());
                    Thread.ofVirtual().start(() -> Future.<Ack>future(ran -> handler.apply(in).onComplete(ran)).onComplete(done -> complete(context, answer, done)));
                });
                return answer.future();
            }

            @Override
            public Future<Ack> deliver(Headers headers, Props props, Keys keys, Body body) {
                throw new AssertionError("the http input delivers a stream");
            }
        }
    }

    private static void complete(@Nullable Context context, Promise<Ack> answer, io.vertx.core.AsyncResult<Ack> result) {
        if (context == null) answer.handle(result);
        else context.runOnContext(v -> answer.handle(result));
    }

    /** One connection and its send part. */
    final class Connection implements ConnectionScope {
        private final Map<String, Object> values;
        private final Send part;

        Connection(Map<String, Object> given) {
            Map<String, Object> all = new HashMap<>(HttpAdapter.FORMS.connection().defaults(Direction.OUT));
            all.putAll(given);
            all.replaceAll((name, value) -> value instanceof Integer i ? Long.valueOf(i) : value);
            this.values = Map.copyOf(all);
            this.part = adapter.send(this);
        }

        /** A send of {@code e} without a path, a reply up to {@code maxReplyBytes}, unbounded. */
        Future<Envelope> send(Envelope e, long maxReplyBytes) {
            return send(e, null, maxReplyBytes, UNBOUNDED);
        }

        /** A send of {@code e} to {@code path} (none: null), a reply up to {@code maxReplyBytes}, unbounded. */
        Future<Envelope> send(Envelope e, @Nullable String path, long maxReplyBytes) {
            return send(e, path, maxReplyBytes, UNBOUNDED);
        }

        /** A send of {@code e} to {@code path} (none: null), a reply up to {@code maxReplyBytes}, bounded by {@code deadline}. */
        Future<Envelope> send(Envelope e, @Nullable String path, long maxReplyBytes, Deadline deadline) {
            Envelope out = e.withOutboundId();
            StepUse use = new StepUse(path, maxReplyBytes);
            return part.send(out, use, new Sending(out, use, deadline));
        }

        Future<Void> close() {
            return part.close();
        }

        @Override public AdapterScope adapter() { return scope; }

        @Override public String key() { return "partner"; }

        @Override
        public <T> T get(Field<T> field) {
            T value = find(field);
            if (value == null) throw new IllegalStateException("field '" + field.name() + "' is not set");
            return value;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> @Nullable T find(Field<T> field) {
            return (T) values.get(field.name());
        }

        @Override
        public void broken(Throwable cause) {
            throw new AssertionError("the http connection never breaks", cause);
        }
    }

    /** The use of the step {@code send} of {@link #FLOW}, with its path. */
    private record StepUse(@Nullable String path, long maxReplyBytes) implements Use {
        @Override public String flow() { return FLOW; }

        @Override public String step() { return "send"; }

        @Override
        public <T> T get(Field<T> field) {
            throw new IllegalStateException("field '" + field.name() + "' may be unset: read it with find");
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> @Nullable T find(Field<T> field) {
            return field.name().equals("path") ? (T) path : null;
        }

        @Override public Optional<URI> address() { return Optional.empty(); }
    }

    /** One send: its reply stored under the envelope's next key. */
    private final class Sending implements Dispatch {
        private final Envelope out;
        private final StepUse use;
        private final Deadline deadline;

        Sending(Envelope out, StepUse use, Deadline deadline) {
            this.out = out;
            this.use = use;
            this.deadline = deadline;
        }

        @Override public String messageId() { return out.id(); }

        @Override public String flow() { return use.flow(); }

        @Override public Deadline deadline() { return deadline; }

        @Override
        public Envelope sent(Headers headers, Props props, Keys keys) {
            throw new IllegalStateException("the http adapter sends request-reply: a send ends with reply");
        }

        @Override
        public Future<Envelope> reply(Headers headers, Props props, Keys keys, ReadStream<Buffer> body) {
            return blobs.write(out.nextKey(), body, use.maxReplyBytes())
                    .map(written -> new Envelope(out.id(), out.flow(), out.step() + 1, headers, props, keys, written, out.attachments(), new Views()));
        }
    }
}
