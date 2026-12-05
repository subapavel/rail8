package dev.rail8.testkit;

import dev.rail8.api.Ack;
import dev.rail8.api.Deadline;
import dev.rail8.api.NackException;
import dev.rail8.api.adapter.Adapter;
import dev.rail8.api.adapter.ConnectionScope;
import dev.rail8.api.adapter.Dispatch;
import dev.rail8.api.adapter.Exchange;
import dev.rail8.api.adapter.Send;
import dev.rail8.api.adapter.SendSide;
import dev.rail8.api.adapter.Sends;
import dev.rail8.api.adapter.Use;
import io.vertx.core.AsyncResult;
import io.vertx.core.Handler;
import java.net.URI;
import dev.rail8.api.BlobKey;
import dev.rail8.api.Body;
import dev.rail8.api.BodyTooLargeException;
import dev.rail8.api.CredentialKind;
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
import dev.rail8.api.adapter.Description;
import dev.rail8.api.adapter.InputScope;
import dev.rail8.api.adapter.Mode;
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
import io.vertx.core.http.HttpServerRequest;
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
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * The scopes of the adapter contract for a test, over a {@link FakeRuntime}: its fake clock and timer, its sequential ids and
 * its in-memory blob store. They do what the node does: {@link InputScope#arrive} admits every caller with a kind the
 * receive side presents, and {@link Arrival#deliver} mints the id, streams the body into the store within the limit, builds
 * the envelope and hands it to the flow on a virtual thread of its own, once per arrival, completing on the caller's context.
 * A stopped input refuses with {@link Refused} {@code BUSY}, and a body stored after its stop began is not handed on. Without
 * an HTTP port, {@link AdapterScope#http()} is {@link HttpIngress#NONE}; with one, such as a test's own loopback port, an
 * adapter mounts its inputs there under {@code "/" + type}, as on the node.
 *
 * <p>An input of a side in rounds admits a caller only while a round the case runs ({@link ReceiveRun#round}) runs and its
 * window is open; a delivery of its arrival is counted by the round from its first check, so the round ends once it returned
 * and each of them has its {@code Ack}, and an arrival delivered after its round ended is refused {@code BUSY}, nothing stored.
 *
 * <p>On the send side, {@link #send} builds the part with its {@link ConnectionScope} and starts its prepare in the
 * background. Each send hands the part the envelope with its message id header set, the flow's {@link Use} and one
 * {@link Dispatch}, which takes one of {@code sent} or {@code reply}, once, as the side's exchange allows; a reply is
 * written under the envelope's next key within the use's largest reply. An outcome the dispatch did not produce fails the
 * send. The part is closed once every send it took and its prepare have settled.
 *
 * @since 0.5
 */
public final class TestScopes implements Scopes {

    private static final Refused BUSY = new Refused(Refused.Reason.BUSY, Optional.of(Duration.ofSeconds(1)));

    private final FakeRuntime rt;
    private final Vertx vertx;
    private final HttpIngress http;
    private final Map<Adapter, AdapterScope> scopes = new HashMap<>();

    /** Scopes over {@code rt}, their Vert.x {@code vertx}, with no HTTP port. */
    public TestScopes(FakeRuntime rt, Vertx vertx) {
        this(rt, vertx, HttpIngress.NONE);
    }

    /**
     * Scopes over {@code rt}, their Vert.x {@code vertx}, whose adapters mount their inputs on {@code http}, such as a test's own
     * {@code SharedHttpPort.loopback} listening for each adapter's type: an input's {@code address} under {@code "/" + type}.
     *
     * @since 0.5
     */
    public TestScopes(FakeRuntime rt, Vertx vertx, HttpIngress http) {
        this.rt = Objects.requireNonNull(rt, "rt");
        this.vertx = Objects.requireNonNull(vertx, "vertx");
        this.http = Objects.requireNonNull(http, "http");
    }

    @Override
    public synchronized AdapterScope adapter(Adapter adapter, Description description) {
        HttpIngress port = http == HttpIngress.NONE ? HttpIngress.NONE : new TypedPort(description.type(), http);
        return scopes.computeIfAbsent(adapter, a -> new TestAdapterScope(rt.clock(), rt.timer(), rt.ids(), vertx, port));
    }

    @Override
    public ReceiveRun receive(Receives adapter, Description description, String flow, Map<String, Object> values, long maxBodyBytes,
                              Function<Envelope, Future<Ack>> delivery) {
        Set<CredentialKind> kinds = description.receive().map(ReceiveSide::presentedKinds).orElse(Set.of());
        boolean rounds = description.receive().map(side -> side.mode() == Mode.ROUNDS).orElse(false);
        TestInput input = new TestInput(adapter(adapter, description), flow, maxBodyBytes, values, kinds, rounds, delivery);
        return new Run(adapter, input);
    }

    @Override
    public SendRun send(Sends adapter, Description description, String key, Map<String, Object> connection) {
        SendSide side = description.send().orElseThrow(() -> new IllegalArgumentException("adapter '" + description.type() + "' has no send side"));
        Map<String, Object> values = new HashMap<>(description.forms().connection().defaults(Direction.OUT));
        values.putAll(connection);
        TestConnection scope = new TestConnection(adapter(adapter, description), key, widened(values));
        Send part = adapter.send(scope);
        if (part == null) throw new IllegalStateException("adapter '" + description.type() + "' built no send part");
        TestSendRun run = new TestSendRun(description, part, scope, side.exchange());
        run.prepare();
        return run;
    }

    @Override
    public InMemoryBlobStore blobs() {
        return rt.blobs();
    }

    /** {@code values} without its nulls, a whole number as a {@link Long}, as the node reads a form's values. */
    private static Map<String, Object> widened(Map<String, Object> values) {
        Map<String, Object> typed = new HashMap<>(values);
        typed.replaceAll((name, value) -> value instanceof Integer || value instanceof Short || value instanceof Byte ? ((Number) value).longValue() : value);
        typed.values().removeIf(Objects::isNull);
        return Map.copyOf(typed);
    }

    /** The adapter's scope: the runtime's clock, timer and ids, Vert.x, and the HTTP port as the adapter sees it. */
    private record TestAdapterScope(Clock clock, Timer timer, IdGenerator ids, Vertx vertx, HttpIngress http) implements AdapterScope {}

    /** The HTTP port as the adapter of {@code type} sees it: an input mounts its {@code address} under {@code "/" + type}. */
    @SuppressWarnings("deprecation")   // the port's mount by prefix, which an input's mount goes through
    private record TypedPort(String type, HttpIngress port) implements HttpIngress {

        @Override
        public Future<Mount> mount(String scheme, Inbound in, Handler<HttpServerRequest> requests) {
            return port.mount(scheme, in, requests);
        }

        @Override
        public Future<Mount> mount(InputScope input, Handler<HttpServerRequest> requests) {
            String address = input.find(ADDRESS);
            Map<String, Object> settings = address == null ? Map.of() : Map.of(ADDRESS.name(), address);
            return port.mount(type, new Inbound(input.flow(), Optional.empty(), settings, input.maxBodyBytes()), requests);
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

    /** One build of the receive part: a listener started and stopped, or a part in rounds whose rounds the case runs. */
    private static final class Run implements ReceiveRun {
        private final Receives adapter;
        private final TestInput input;
        private final Promise<Void> started = Promise.promise();
        private volatile @Nullable Receive part;
        /** The last round run: the stop waits for it before it ends the part in rounds. */
        private volatile Future<Void> lastRound = Future.succeededFuture();

        Run(Receives adapter, TestInput input) {
            this.adapter = adapter;
            this.input = input;
        }

        @Override public InputScope input() { return input; }

        @Override
        public Future<Void> start() {
            Thread.ofVirtual().name("testkit-receive").start(() -> {
                try {
                    Receive built = adapter.receive(input);
                    if (input.rounds) {
                        if (!(built instanceof Receive.Rounds)) throw new IllegalStateException("the receive part of a side in rounds is no Rounds");
                        part = built;
                        started.complete();   // a part in rounds opens nothing until its first round
                        return;
                    }
                    if (!(built instanceof Receive.Listener listener)) {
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

        /** Synchronized with {@link #round}: a round either is refused once the stop began, or is the last round it waits for. */
        @Override
        public synchronized Future<Void> stop() {
            Future<Void> drained = input.stop();
            if (input.rounds) {   // the part ends once its last round returned and every Ack it was handed settled
                return Future.join(drained, lastRound, started.future()).transform(settled -> part instanceof Receive.Rounds rounds
                        ? Future.<Void>future(done -> rounds.stop().onComplete(done)) : Future.<Void>succeededFuture());
            }
            Future<Void> stopped = started.future().transform(settled -> part instanceof Receive.Listener listener
                    ? Future.<Void>future(done -> listener.stop().onComplete(done)) : Future.<Void>succeededFuture());
            return Future.join(drained, stopped).mapEmpty();
        }

        @Override
        public synchronized Future<Void> round(BooleanSupplier window) {
            Objects.requireNonNull(window, "window");
            if (!(part instanceof Receive.Rounds rounds) || !started.future().succeeded()) {
                return Future.failedFuture(new IllegalStateException("no started part in rounds"));
            }
            if (input.stopping || !lastRound.isComplete()) return Future.failedFuture(new IllegalStateException("a round runs, or the stop began"));
            TestRound round = new TestRound(window);
            input.round = round;
            Promise<Void> ran = Promise.promise();
            lastRound = ran.future();
            Thread.ofVirtual().name("testkit-round").start(() -> {
                Throwable threw = null;
                try {
                    rounds.round();
                } catch (Throwable failed) {   // an Error of the adapter's code fails its round, as on the node
                    threw = failed;
                }
                Throwable failure = threw;
                input.round = null;
                round.close().onComplete(closed -> {
                    if (failure == null) ran.complete();
                    else ran.fail(failure);
                });
            });
            return ran.future();
        }

        @Override public Future<Void> broken() { return input.broken.future(); }
    }

    /** One input of one build. */
    private final class TestInput implements InputScope {
        private final AdapterScope adapter;
        private final String flow;
        private final long maxBodyBytes;
        private final Map<String, Object> values;
        private final Set<CredentialKind> kinds;
        private final Function<Envelope, Future<Ack>> delivery;
        private final Promise<Void> broken = Promise.promise();
        private final Promise<Void> drained = Promise.promise();
        private final AtomicInteger inFlight = new AtomicInteger();
        private final boolean rounds;
        private volatile boolean stopping;
        /** The round that runs; null between rounds. */
        private volatile @Nullable TestRound round;

        TestInput(AdapterScope adapter, String flow, long maxBodyBytes, Map<String, Object> values, Set<CredentialKind> kinds, boolean rounds,
                     Function<Envelope, Future<Ack>> delivery) {
            this.adapter = adapter;
            this.flow = Objects.requireNonNull(flow, "flow");
            if (maxBodyBytes < 1) throw new IllegalArgumentException("maxBodyBytes must be at least 1, was " + maxBodyBytes);
            this.maxBodyBytes = maxBodyBytes;
            this.values = widened(values);
            this.kinds = Set.copyOf(kinds);
            this.rounds = rounds;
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
            if (value == null) throw new IllegalStateException("field '" + field.name() + "' is not a field of this input");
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
                return Future.failedFuture(new IllegalStateException("the input presents no " + kind + ": its description declares " + kinds));
            }
            if (stopping) return Future.failedFuture(BUSY);
            if (!rounds) return Future.succeededFuture(new TestArrival(this, null));
            TestRound running = round;
            if (running == null || !running.admits()) return Future.failedFuture(BUSY);
            return Future.succeededFuture(new TestArrival(this, running));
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

    /**
     * One round of a part in rounds: it admits an arrival while it runs and its window is open, and closes once the round
     * returned and every delivery of its arrivals, counted from its first check, has its {@code Ack}.
     */
    private static final class TestRound {
        private final BooleanSupplier window;
        private final AtomicInteger pending = new AtomicInteger();
        private final Promise<Void> settled = Promise.promise();
        private volatile boolean closed;

        TestRound(BooleanSupplier window) {
            this.window = window;
        }

        boolean admits() {
            return !closed && window.getAsBoolean();
        }

        /** Counts a delivery of one of its arrivals; false once the round closed, when the arrival lapsed. */
        boolean enter() {
            pending.incrementAndGet();
            if (!closed) return true;
            leave();
            return false;
        }

        void leave() {
            if (pending.decrementAndGet() == 0 && closed) settled.tryComplete();
        }

        Future<Void> close() {
            closed = true;
            if (pending.get() == 0) settled.tryComplete();
            return settled.future();
        }
    }

    /** One message; of a round when its input receives in rounds. */
    private final class TestArrival implements Arrival {
        private final TestInput input;
        private final @Nullable TestRound round;
        private final AtomicBoolean taken = new AtomicBoolean();
        private @Nullable String id;

        TestArrival(TestInput input, @Nullable TestRound round) {
            this.input = input;
            this.round = round;
        }

        /** {@code delivery} counted by the arrival's round from now until it settles; BUSY when the round has closed. */
        private Future<Ack> counted(java.util.function.Supplier<Future<Ack>> delivery) {
            if (round == null) return delivery.get();
            if (!round.enter()) return Future.failedFuture(BUSY);
            Future<Ack> ack;
            try {
                ack = delivery.get();
            } catch (RuntimeException thrown) {
                round.leave();
                throw thrown;
            }
            return ack.andThen(done -> round.leave());
        }

        @Override
        public synchronized String messageId() {
            if (id == null) id = rt.ids().next();
            return id;
        }

        @Override public String flow() { return input.flow; }

        @Override
        public Future<Ack> deliver(Headers headers, Props props, ReadStream<Buffer> body) {
            Objects.requireNonNull(headers, "headers");
            Objects.requireNonNull(props, "props");
            Objects.requireNonNull(body, "body");
            if (!taken.compareAndSet(false, true)) return Future.failedFuture(new IllegalStateException("an arrival delivers once"));
            if (input.stopping) return Future.failedFuture(BUSY);
            return counted(() -> stream(headers, props, body));
        }

        private Future<Ack> stream(Headers headers, Props props, ReadStream<Buffer> body) {
            String messageId = messageId();
            Context context = Vertx.currentContext();
            Promise<Ack> answer = Promise.promise();
            rt.blobs().write(BlobKey.body(messageId, 0), body, input.maxBodyBytes).onComplete(written -> {
                if (written.failed()) answer.fail(new BodyNotTaken(written.cause()));
                else run(new Envelope(messageId, input.flow, 0, headers, props, Keys.empty(), written.result(), Map.of(), new Views()), answer);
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
            if (input.stopping) return Future.failedFuture(BUSY);
            return counted(() -> referenced(headers, props, keys, body));
        }

        private Future<Ack> referenced(Headers headers, Props props, Keys keys, Body body) {
            if (body.store() != rt.blobs()) {
                return Future.failedFuture(new BodyNotTaken(new IllegalArgumentException("the body " + body.key() + " is not in the runtime's blob store")));
            }
            if (body.size() > input.maxBodyBytes) {
                return Future.failedFuture(new BodyNotTaken(new BodyTooLargeException(body.key(), body.size(), input.maxBodyBytes)));
            }
            Context context = Vertx.currentContext();
            Promise<Ack> answer = Promise.promise();
            run(new Envelope(messageId(), input.flow, 0, headers, props, keys, body, Map.of(), new Views()), answer);
            return on(context, answer.future());
        }

        private void run(Envelope in, Promise<Ack> answer) {
            if (!input.enter()) {
                answer.fail(BUSY);
                return;
            }
            Thread.ofVirtual().name("testkit-in-" + input.flow).start(() -> Future.<Ack>future(ran -> input.delivery.apply(in).onComplete(ran))
                    .onComplete(done -> {
                        input.leave();
                        answer.handle(done);
                    }));
        }
    }

    /** One connection of one build of the send part. */
    private static final class TestConnection implements ConnectionScope {
        private final AdapterScope adapter;
        private final String key;
        private final Map<String, Object> values;
        private final AtomicBoolean broken = new AtomicBoolean();
        private volatile boolean retired;

        TestConnection(AdapterScope adapter, String key, Map<String, Object> values) {
            this.adapter = adapter;
            this.key = Objects.requireNonNull(key, "key");
            this.values = values;
        }

        @Override public AdapterScope adapter() { return adapter; }

        @Override public String key() { return key; }

        @Override
        public <T> T get(Field<T> field) {
            if (!field.alwaysSet()) throw new IllegalStateException("field '" + field.name() + "' may be unset: read it with find");
            T value = find(field);
            if (value == null) throw new IllegalStateException("field '" + field.name() + "' is not a field of this connection");
            return value;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> @Nullable T find(Field<T> field) {
            if (!field.serves(Direction.OUT)) throw new IllegalStateException("field '" + field.name() + "' does not serve the out direction");
            return (T) values.get(field.name());
        }

        @Override
        public void broken(Throwable cause) {
            Objects.requireNonNull(cause, "cause");
            if (!retired) broken.set(true);
        }
    }

    /** One build of the send part. */
    private final class TestSendRun implements SendRun {
        private final Description description;
        private final Send part;
        private final TestConnection connection;
        private final Exchange exchange;
        private final Promise<Void> prepared = Promise.promise();
        private final AtomicInteger open = new AtomicInteger();
        private final AtomicBoolean closeAsked = new AtomicBoolean();
        private final AtomicBoolean closing = new AtomicBoolean();
        private final Promise<Void> closed = Promise.promise();

        TestSendRun(Description description, Send part, TestConnection connection, Exchange exchange) {
            this.description = description;
            this.part = part;
            this.connection = connection;
            this.exchange = exchange;
        }

        void prepare() {
            Thread.ofVirtual().name("testkit-prepare").start(() -> {
                Future<Void> preparing;
                try {
                    preparing = Objects.requireNonNull(part.prepare(), "prepare answered no future");
                } catch (Throwable failed) {   // an Error of the adapter's code too: the part must still close, as on the node
                    preparing = Future.failedFuture(failed);
                }
                preparing.onComplete(done -> {
                    prepared.tryComplete();
                    closeIfDone();
                });
            });
        }

        @Override public ConnectionScope connection() { return connection; }

        @Override
        public Future<Envelope> send(Envelope e, String step, Map<String, Object> settings, long maxReplyBytes, Deadline deadline) {
            if (!deadline.remaining().isPositive()) return Future.failedFuture(new NackException("deadline passed: message " + e.id() + " not sent", true));
            Map<String, Object> values = new HashMap<>(description.forms().flow().defaults(Direction.OUT));
            values.putAll(settings);
            TestUse use = new TestUse(e.flow(), step, widened(values), maxReplyBytes);
            TestDispatch dispatch = new TestDispatch(this, e.withOutboundId(), use, deadline);
            open.incrementAndGet();
            Future<Envelope> sent;
            try {
                sent = part.send(dispatch.out, use, dispatch);
            } catch (RuntimeException | Error thrown) {   // an Error of the adapter's code too, as on the node
                dispatch.settled();
                return Future.failedFuture(thrown);
            }
            if (sent == null) {
                dispatch.settled();
                return Future.failedFuture(new IllegalStateException("the send of message " + e.id() + " answered no future"));
            }
            sent.onComplete(dispatch);
            return dispatch.outcome.future();
        }

        void left() {
            if (open.decrementAndGet() == 0) closeIfDone();
        }

        @Override
        public Future<Void> close() {
            connection.retired = true;
            closeAsked.set(true);
            closeIfDone();
            return closed.future();
        }

        private void closeIfDone() {
            if (!closeAsked.get() || open.get() != 0 || !prepared.future().isComplete() || !closing.compareAndSet(false, true)) return;
            Future<Void> done;
            try {
                done = Objects.requireNonNullElse(part.close(), Future.succeededFuture());
            } catch (RuntimeException | Error thrown) {
                done = Future.failedFuture(thrown);
            }
            done.onComplete(closed);
        }

        @Override public boolean broken() { return connection.broken.get(); }
    }

    /** One flow's use of the send side. */
    private record TestUse(String flow, String step, Map<String, Object> values, long maxReplyBytes) implements Use {
        @Override
        public <T> T get(Field<T> field) {
            if (!field.alwaysSet()) throw new IllegalStateException("field '" + field.name() + "' may be unset: read it with find");
            T value = find(field);
            if (value == null) throw new IllegalStateException("field '" + field.name() + "' is not a field of this flow's send");
            return value;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> @Nullable T find(Field<T> field) {
            if (!field.serves(Direction.OUT)) throw new IllegalStateException("field '" + field.name() + "' does not serve the out direction");
            return (T) values.get(field.name());
        }

        @Override public Optional<URI> address() { return Optional.empty(); }
    }

    /** One send. */
    private final class TestDispatch implements Dispatch, Handler<AsyncResult<Envelope>> {
        private static final int OPEN = 0;
        private static final int ANSWERED = 1;
        private static final int SETTLED = 2;

        private final TestSendRun run;
        private final Envelope out;
        private final TestUse use;
        private final Deadline deadline;
        private final AtomicInteger state = new AtomicInteger();
        private final Promise<Envelope> outcome = Promise.promise();
        private volatile @Nullable Envelope produced;

        TestDispatch(TestSendRun run, Envelope out, TestUse use, Deadline deadline) {
            this.run = run;
            this.out = out;
            this.use = use;
            this.deadline = deadline;
        }

        @Override public String messageId() { return out.id(); }

        @Override public String flow() { return use.flow(); }

        @Override public Deadline deadline() { return deadline; }

        @Override
        public Envelope sent(Headers headers, Props props, Keys keys) {
            Objects.requireNonNull(headers, "headers");
            Objects.requireNonNull(props, "props");
            Objects.requireNonNull(keys, "keys");
            if (run.exchange == Exchange.REQUEST_REPLY) throw new IllegalStateException("the side sends request-reply: a send ends with reply");
            answer();
            Envelope e = new Envelope(out.id(), out.flow(), out.step(), headers, props, keys, out.body(), out.attachments(), out.views());
            produced = e;
            return e;
        }

        @Override
        public Future<Envelope> reply(Headers headers, Props props, Keys keys, ReadStream<Buffer> body) {
            Objects.requireNonNull(headers, "headers");
            Objects.requireNonNull(props, "props");
            Objects.requireNonNull(keys, "keys");
            Objects.requireNonNull(body, "body");
            if (run.exchange == Exchange.ONE_WAY) return Future.failedFuture(new IllegalStateException("the side sends one way: a send ends with sent"));
            try {
                answer();
            } catch (IllegalStateException twice) {
                return Future.failedFuture(twice);
            }
            return rt.blobs().write(out.nextKey(), body, use.maxReplyBytes()).map(written -> {
                Envelope e = new Envelope(out.id(), out.flow(), out.step() + 1, headers, props, keys, written, out.attachments(), new Views());
                produced = e;
                return e;
            });
        }

        private void answer() {
            if (state.compareAndSet(OPEN, ANSWERED)) return;
            throw new IllegalStateException("message " + out.id() + (state.get() == SETTLED ? ": its send settled" : ": its send was answered already")
                    + "; a send ends with one of sent or reply, once");
        }

        @Override
        public void handle(AsyncResult<Envelope> settled) {
            settled();
            if (settled.failed()) outcome.tryFail(settled.cause());
            else if (settled.result() != null && settled.result() == produced) outcome.tryComplete(settled.result());
            else outcome.tryFail(new IllegalStateException("the send of message " + out.id() + " completed with an envelope its dispatch did not produce"));
        }

        void settled() {
            if (state.getAndSet(SETTLED) != SETTLED) run.left();   // once, also for a future that calls its handler twice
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
