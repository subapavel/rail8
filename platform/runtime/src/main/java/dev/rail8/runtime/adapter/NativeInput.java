package dev.rail8.runtime.adapter;

import dev.rail8.api.Ack;
import dev.rail8.api.BlobKey;
import dev.rail8.api.BlobStore;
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
import dev.rail8.api.Views;
import dev.rail8.api.adapter.AdapterScope;
import dev.rail8.api.adapter.Arrival;
import dev.rail8.api.adapter.BodyNotTaken;
import dev.rail8.api.adapter.InputScope;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Field;
import io.vertx.core.AsyncResult;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.streams.ReadStream;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * The node's scope of one input, for one build of its receive part (one generation), and the gate of its messages.
 *
 * <p>{@link #arrive} admits every caller, as the node's entry does today, and hands out an {@link Arrival}: one object per
 * message, which carries the one atomic state of its delivery. Its {@code deliver} mints the message's id, streams the body
 * into the blob store, builds the envelope and runs the flow's delivery on a virtual thread of its own, completing on the
 * caller's context with the flow's {@link Ack}: the same work a component's consumer did, done once by the node.
 *
 * <p>The generation is live until {@link #stop()}: from then on {@code arrive} and {@code deliver} are refused with
 * {@link Refused} {@code BUSY}, and a body stored after it is not handed to the flow: it is never made durable, and retention
 * removes it. {@link #stop()} completes once every
 * message handed to the flow has its {@link Ack}. An input that receives on one node at a time is refused as well while its
 * gate is closed ({@link #gate}): closed until the node sets it.
 */
final class NativeInput implements InputScope {

    /** The refusal while the input does not take messages: it carries no stack trace, so one serves every call. */
    static final Refused BUSY = new Refused(Refused.Reason.BUSY, Optional.of(Duration.ofSeconds(1)));

    private final AdapterScope adapter;
    private final String key;
    private final String flow;
    private final long maxBodyBytes;
    private final Map<String, Object> values;
    private final Set<CredentialKind> kinds;
    private final Function<Envelope, Future<Ack>> delivery;
    private final BlobStore blobs;
    private final IdGenerator ids;
    private final String threadName;

    private final Promise<Void> broken = Promise.promise();
    private final AtomicInteger inFlight = new AtomicInteger();
    private final Promise<Void> drained = Promise.promise();
    private volatile boolean stopping;
    /** Whether a new message of an exclusive input may enter, besides the generation being live: closed until the node sets it. */
    private volatile BooleanSupplier gate;
    /** Whether the input receives on one node at a time; one that does not never asks its gate. */
    private final boolean exclusive;

    /**
     * @param values   the value of each field of either form that serves in and is set, defaults filled in, a secret field's as
     *                 its handle, a whole number as a {@link Long}
     * @param kinds    the kinds of credential the receive side presents
     * @param delivery the flow's delivery: the envelope of one message to its {@link Ack}
     * @param exclusive whether the input receives on one node at a time: it takes messages only while its {@link #gate} is open
     */
    NativeInput(AdapterScope adapter, String key, String flow, long maxBodyBytes, Map<String, Object> values, Set<CredentialKind> kinds,
                   Function<Envelope, Future<Ack>> delivery, BlobStore blobs, IdGenerator ids, boolean exclusive) {
        this.adapter = Objects.requireNonNull(adapter, "adapter");
        this.key = Objects.requireNonNull(key, "key");
        this.flow = Objects.requireNonNull(flow, "flow");
        if (maxBodyBytes < 1) throw new IllegalArgumentException("maxBodyBytes must be at least 1, was " + maxBodyBytes);
        this.maxBodyBytes = maxBodyBytes;
        this.values = Map.copyOf(values);
        this.kinds = Set.copyOf(kinds);
        this.delivery = Objects.requireNonNull(delivery, "delivery");
        this.blobs = Objects.requireNonNull(blobs, "blobs");
        this.ids = Objects.requireNonNull(ids, "ids");
        this.exclusive = exclusive;
        this.gate = () -> false;
        this.threadName = "rail8-in-" + flow;
    }

    @Override public AdapterScope adapter() { return adapter; }

    @Override public String key() { return key; }

    @Override public String flow() { return flow; }

    @Override public long maxBodyBytes() { return maxBodyBytes; }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T get(Field<T> field) {
        if (!field.alwaysSet()) {
            throw new IllegalStateException("field '" + field.name() + "' may be unset: read it with find");
        }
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

    /** Fails once the part reported a break; never succeeds. */
    Future<Void> breaks() {
        return broken.future();
    }

    /** From now on a new message enters only while {@code open} answers true, and the generation is live. */
    void gate(BooleanSupplier open) {
        gate = Objects.requireNonNull(open, "open");
    }

    /** Whether a new message may enter now: the generation is live and the gate is open. */
    private boolean takes() {
        return !stopping && (!exclusive || gate.getAsBoolean());
    }

    @Override
    public Future<Arrival> arrive(Presented presented) {
        Objects.requireNonNull(presented, "presented");
        if (!(presented instanceof Presented.Nothing) && !kinds.contains(kind(presented))) {
            return Future.failedFuture(new IllegalStateException("the input presents no " + kind(presented) + ": its description declares "
                    + kinds.stream().sorted().toList()));
        }
        if (!takes()) return Future.failedFuture(BUSY);
        return Future.succeededFuture(new NativeArrival());
    }

    private static CredentialKind kind(Presented presented) {
        return switch (presented) {
            case Presented.Basic b -> CredentialKind.BASIC;
            case Presented.ApiKey k -> CredentialKind.API_KEY;
            case Presented.Certificate c -> CredentialKind.CERTIFICATE;
            case Presented.Bearer b -> CredentialKind.OAUTH2;
            case Presented.Nothing n -> throw new IllegalArgumentException("nothing presented has no kind");
        };
    }

    /**
     * Takes no new message from now on, and completes once every message handed to the flow has its {@link Ack}. Called once.
     */
    Future<Void> stop() {
        stopping = true;
        if (inFlight.get() == 0) drained.tryComplete();
        return drained.future();
    }

    /** Counts a message that may reach the flow; false, counting nothing, once the input does not take messages. */
    private boolean enter() {
        inFlight.incrementAndGet();
        if (takes()) return true;
        leave();
        return false;
    }

    private void leave() {
        if (inFlight.decrementAndGet() == 0 && stopping) drained.tryComplete();
    }

    /** One message of this generation. */
    private final class NativeArrival implements Arrival {

        private static final AtomicIntegerFieldUpdater<NativeArrival> TAKEN = AtomicIntegerFieldUpdater.newUpdater(NativeArrival.class, "taken");

        @SuppressWarnings("unused")   // through TAKEN
        private volatile int taken;
        private volatile @Nullable String id;

        @Override
        public String messageId() {
            String mine = id;
            if (mine != null) return mine;
            synchronized (this) {
                if (id == null) id = ids.next();
                return Objects.requireNonNull(id);
            }
        }

        @Override
        public String flow() {
            return flow;
        }

        @Override
        public Future<Ack> deliver(Headers headers, Props props, ReadStream<Buffer> body) {
            Objects.requireNonNull(headers, "headers");
            Objects.requireNonNull(props, "props");
            Objects.requireNonNull(body, "body");
            if (!TAKEN.compareAndSet(this, 0, 1)) return Future.failedFuture(new IllegalStateException("an arrival delivers once"));
            if (!takes()) return Future.failedFuture(BUSY);
            String messageId = messageId();
            Context context = Vertx.currentContext();
            Promise<Ack> answer = Promise.promise();
            Future<Body> writing;
            try {
                writing = blobs.write(BlobKey.body(messageId, 0), body, maxBodyBytes);
            } catch (RuntimeException e) {
                return Future.failedFuture(new BodyNotTaken(e));
            }
            writing.onComplete(written -> {
                if (written.failed()) complete(context, answer, Future.failedFuture(new BodyNotTaken(written.cause())));
                else run(new Envelope(messageId, flow, 0, headers, props, Keys.empty(), written.result(), Map.of(), new Views()), context, answer);
            });
            return answer.future();
        }

        @Override
        public Future<Ack> deliver(Headers headers, Props props, Keys keys, Body body) {
            Objects.requireNonNull(headers, "headers");
            Objects.requireNonNull(props, "props");
            Objects.requireNonNull(keys, "keys");
            Objects.requireNonNull(body, "body");
            if (!TAKEN.compareAndSet(this, 0, 1)) return Future.failedFuture(new IllegalStateException("an arrival delivers once"));
            if (!takes()) return Future.failedFuture(BUSY);
            if (body.store() != blobs) {
                return Future.failedFuture(new BodyNotTaken(new IllegalArgumentException("the body " + body.key() + " is not in the node's blob store")));
            }
            if (body.size() > maxBodyBytes) {
                return Future.failedFuture(new BodyNotTaken(new BodyTooLargeException(body.key(), body.size(), maxBodyBytes)));
            }
            Promise<Ack> answer = Promise.promise();
            run(new Envelope(messageId(), flow, 0, headers, props, keys, body, Map.of(), new Views()), Vertx.currentContext(), answer);
            return answer.future();
        }

        /**
         * Hands {@code in} to the flow on a virtual thread of its own, unless the generation stopped meanwhile, and completes
         * {@code answer} on {@code context}.
         */
        private void run(Envelope in, @Nullable Context context, Promise<Ack> answer) {
            if (!enter()) {
                complete(context, answer, Future.failedFuture(BUSY));
                return;
            }
            Thread.ofVirtual().name(threadName).start(() -> Future.<Ack>future(flowRun -> delivery.apply(in).onComplete(flowRun))
                    .onComplete(done -> {
                        leave();
                        complete(context, answer, done);
                    }));
        }
    }

    /**
     * Completes {@code answer} with {@code result} on {@code context}, the caller's, or where it is when the caller had none.
     * It asks no thread for its context: on the flow's virtual thread that would build the thread's locals for each message.
     */
    private static void complete(@Nullable Context context, Promise<Ack> answer, AsyncResult<Ack> result) {
        if (context == null) answer.handle(result);
        else context.runOnContext(v -> answer.handle(result));
    }
}
