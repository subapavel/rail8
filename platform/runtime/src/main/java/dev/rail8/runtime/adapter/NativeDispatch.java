package dev.rail8.runtime.adapter;

import dev.rail8.api.BlobStore;
import dev.rail8.api.Body;
import dev.rail8.api.Deadline;
import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.Keys;
import dev.rail8.api.Props;
import dev.rail8.api.Views;
import dev.rail8.api.adapter.Dispatch;
import dev.rail8.api.adapter.Exchange;
import dev.rail8.api.adapter.Use;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Field;
import io.vertx.core.AsyncResult;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Promise;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.streams.ReadStream;
import org.jspecify.annotations.Nullable;

import java.net.URI;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;

/**
 * One send of an adapter's send part, as the node runs it: the send's {@link Dispatch} and the flow's {@link Use} in one
 * object, so a send costs one object of the node's. The use reads the step's {@code Call}: its flow, its step, the flow
 * form's settings serving out (a whole number as a {@link Long}), the largest reply and the checked address.
 *
 * <p>The dispatch carries one atomic state. One of {@link #sent} or {@link #reply} answers it, once, and only as the side's
 * {@link Exchange} allows; a second call, a call the exchange does not allow and a call after the send's future settled fail
 * with {@link IllegalStateException}. {@link #outcome} completes as the part's future does, except that an envelope this
 * dispatch did not produce fails it with an {@link IllegalStateException}, an internal fault. Once the send settled, its
 * producer is told, so its generation closes only after every send it took.
 */
@SuppressWarnings("deprecation")   // the node's send of an adapter reads the step's Call, as its legacy producer is handed it
final class NativeDispatch implements Dispatch, Use, Handler<AsyncResult<Envelope>> {

    private static final int OPEN = 0;
    private static final int ANSWERED = 1;
    private static final int SETTLED = 2;
    private static final AtomicIntegerFieldUpdater<NativeDispatch> STATE = AtomicIntegerFieldUpdater.newUpdater(NativeDispatch.class, "state");

    private final NativeProducer from;
    private final String type;
    private final Envelope out;
    private final dev.rail8.api.Call call;
    private final Deadline deadline;
    private final Exchange exchange;
    private final BlobStore blobs;
    private final Promise<Envelope> outcome = Promise.promise();
    @SuppressWarnings("unused")   // through STATE
    private volatile int state;
    private volatile @Nullable Envelope produced;

    /**
     * One send of {@code from}'s part, told when the send has settled.
     *
     * @param out the envelope as the part sends it: its message id header set
     */
    NativeDispatch(NativeProducer from, Envelope out, dev.rail8.api.Call call, Deadline deadline) {
        this.from = from;
        this.type = from.type();
        this.out = out;
        this.call = call;
        this.deadline = deadline;
        this.exchange = from.exchange();
        this.blobs = from.blobs();
    }

    /** The envelope as the part sends it. */
    Envelope out() {
        return out;
    }

    // --- MessageScope and Use

    @Override public String messageId() { return out.id(); }

    @Override public String flow() { return call.flow(); }

    @Override public String step() { return call.step(); }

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
        Object value = call.settings().get(field.name());
        return (T) (value instanceof Integer || value instanceof Short || value instanceof Byte ? (Object) ((Number) value).longValue() : value);
    }

    @Override public long maxReplyBytes() { return call.maxReplyBytes(); }

    @Override public Optional<URI> address() { return call.address(); }

    // --- Dispatch

    @Override public Deadline deadline() { return deadline; }

    @Override
    public Envelope sent(Headers headers, Props props, Keys keys) {
        Objects.requireNonNull(headers, "headers");
        Objects.requireNonNull(props, "props");
        Objects.requireNonNull(keys, "keys");
        if (exchange == Exchange.REQUEST_REPLY) {
            throw new IllegalStateException("adapter '" + type + "' sends request-reply: a send ends with reply, never with sent");
        }
        answer("sent");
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
        if (exchange == Exchange.ONE_WAY) {
            return Future.failedFuture(new IllegalStateException("adapter '" + type + "' sends one way: a send ends with sent, never with reply"));
        }
        try {
            answer("reply");
        } catch (IllegalStateException twice) {
            return Future.failedFuture(twice);
        }
        Future<Body> writing;
        try {
            writing = blobs.write(out.nextKey(), body, call.maxReplyBytes());
        } catch (RuntimeException failed) {
            return Future.failedFuture(failed);
        }
        return writing.map(written -> {
            Envelope e = new Envelope(out.id(), out.flow(), out.step() + 1, headers, props, keys, written, out.attachments(), new Views());
            produced = e;
            return e;
        });
    }

    /** Takes the one answer of the dispatch; fails when it was answered or its send settled. */
    private void answer(String how) {
        if (STATE.compareAndSet(this, OPEN, ANSWERED)) return;
        throw new IllegalStateException("message " + out.id() + ": " + how + (STATE.get(this) == SETTLED
                ? " after its send settled" : " on a send already answered") + "; a send ends with one of sent or reply, once");
    }

    // --- the outcome

    /** The outcome of the send whose part answered {@code sent}: settles as it does. */
    Future<Envelope> outcome(Future<Envelope> sent) {
        sent.onComplete(this);
        return outcome.future();
    }

    /** The send's future settled: no answer is taken from now on, and the outcome is the part's, checked. */
    @Override
    public void handle(AsyncResult<Envelope> settled) {
        settled();
        if (settled.failed()) {   // try: a future of the adapter's that calls its handler twice changes nothing
            outcome.tryFail(settled.cause());
        } else if (settled.result() != null && settled.result() == produced) {
            outcome.tryComplete(settled.result());
        } else {
            outcome.tryFail(new IllegalStateException("adapter '" + type + "': the send of message " + out.id()
                    + " completed with an envelope its dispatch did not produce; a send completes with what sent or reply gives"));
        }
    }

    /**
     * The send settled, or ended without a future of the part's: no answer is taken from now on, and the producer is told,
     * once, even when a future of the adapter's calls its handler twice.
     */
    void settled() {
        if (STATE.getAndSet(this, SETTLED) != SETTLED) from.left();
    }
}
