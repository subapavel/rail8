package dev.rail8.runtime.adapter;

import dev.rail8.api.Body;
import dev.rail8.api.Deadline;
import dev.rail8.api.Envelope;
import dev.rail8.api.Fault;
import dev.rail8.api.Headers;
import dev.rail8.api.Keys;
import dev.rail8.api.Props;
import dev.rail8.api.Views;
import dev.rail8.api.adapter.Dispatch;
import dev.rail8.api.adapter.Exchange;
import dev.rail8.core.record.Stamps;
import io.vertx.core.Completable;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.streams.ReadStream;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;

/**
 * One send of an adapter's send part, as the node runs it: the send's {@link Dispatch}, which holds only what is the send's
 * own. The step's use is built once per flow build and handed to the part beside it.
 *
 * <p>The dispatch carries one atomic state. One of {@link #sent} or {@link #reply} answers it, once, and only as the side's
 * {@link Exchange} allows; a second call, a call the exchange does not allow and a call after the send's future settled fail
 * with {@link IllegalStateException}. {@code sent} with the out envelope's own headers, props and keys gives that envelope
 * itself. {@link #outcome} completes as the part's future does, except that an envelope this dispatch did not produce fails it
 * with an {@link IllegalStateException} that is a {@link Fault} of the kind {@link Fault.Kind#INTERNAL}. Once the send settled, its producer is told, so its generation
 * closes only after every send it took.
 */
final class NativeDispatch implements Dispatch, Completable<Envelope> {

    private static final int OPEN = 0;
    private static final int ANSWERED = 1;
    private static final int SETTLED = 2;
    private static final AtomicIntegerFieldUpdater<NativeDispatch> STATE = AtomicIntegerFieldUpdater.newUpdater(NativeDispatch.class, "state");

    private final NativeProducer from;
    private final Envelope out;
    private final long maxReplyBytes;
    private final Deadline deadline;
    private final Promise<Envelope> outcome = Promise.promise();
    @SuppressWarnings("unused")   // through STATE
    private volatile int state;
    private volatile @Nullable Envelope produced;

    /**
     * One send of {@code from}'s part, told when the send has settled.
     *
     * @param out           the envelope as the part sends it: its message id header set
     * @param maxReplyBytes the largest reply body taken, the step's use's
     */
    NativeDispatch(NativeProducer from, Envelope out, long maxReplyBytes, Deadline deadline) {
        this.from = from;
        this.out = out;
        this.maxReplyBytes = maxReplyBytes;
        this.deadline = deadline;
    }

    /** The envelope as the part sends it. */
    Envelope out() {
        return out;
    }

    @Override public String messageId() { return out.id(); }

    @Override public String flow() { return out.flow(); }

    // --- Dispatch

    @Override public Deadline deadline() { return deadline; }

    @Override
    public Envelope sent(Headers headers, Props props, Keys keys) {
        Objects.requireNonNull(headers, "headers");
        Objects.requireNonNull(props, "props");
        Objects.requireNonNull(keys, "keys");
        if (from.exchange() == Exchange.REQUEST_REPLY) {
            throw new IllegalStateException("adapter '" + from.type() + "' sends request-reply: a send ends with reply, never with sent");
        }
        answer("sent");
        Envelope e = headers == out.headers() && props == out.props() && keys == out.keys() ? out
                : new Envelope(out.id(), out.flow(), out.step(), headers, props, keys, out.body(), out.attachments(), out.views());
        produced = e;
        return e;
    }

    @Override
    public Future<Envelope> reply(Headers headers, Props props, Keys keys, ReadStream<Buffer> body) {
        Objects.requireNonNull(headers, "headers");
        Objects.requireNonNull(props, "props");
        Objects.requireNonNull(keys, "keys");
        Objects.requireNonNull(body, "body");
        if (from.exchange() == Exchange.ONE_WAY) {
            return Future.failedFuture(new IllegalStateException("adapter '" + from.type() + "' sends one way: a send ends with sent, never with reply"));
        }
        try {
            answer("reply");
        } catch (IllegalStateException twice) {
            return Future.failedFuture(twice);
        }
        Future<Body> writing;
        try {
            writing = from.blobs().write(out.nextKey(), body, maxReplyBytes);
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
    public void complete(@Nullable Envelope result, @Nullable Throwable failure) {
        settled();
        if (failure != null) {   // try: a future of the adapter's that calls its handler twice changes nothing
            outcome.tryFail(Stamps.stamp(failure, from.type()));
        } else if (result != null && result == produced) {
            outcome.tryComplete(result);
        } else {
            outcome.tryFail(new InternalFault("adapter '" + from.type() + "': the send of message " + out.id()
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

    /** An outcome the dispatch refuses: the adapter broke the contract of a send, a fault inside the node, not the partner's. */
    static final class InternalFault extends IllegalStateException implements Fault {
        InternalFault(String message) {
            super(message);
        }

        @Override public Kind kind() { return Kind.INTERNAL; }
    }
}
