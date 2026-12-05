package dev.rail8.runtime.adapter;

import dev.rail8.api.BlobStore;
import dev.rail8.api.Deadline;
import dev.rail8.api.Envelope;
import dev.rail8.api.NackException;
import dev.rail8.api.adapter.Exchange;
import dev.rail8.api.adapter.Send;
import dev.rail8.api.adapter.Use;
import dev.rail8.core.flow.FlowDefinition;
import dev.rail8.core.record.Stamps;
import dev.rail8.core.flow.StepUse;
import dev.rail8.core.flow.UseProducer;
import io.vertx.core.Future;
import io.vertx.core.Promise;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * One build (one generation) of an adapter's send part for one connection, run as one of the node's producers, so the node
 * builds, shares, retires and closes it as it does any producer.
 *
 * <p>Each send hands the part the envelope with its message id header set ({@link Envelope#withOutboundId()}), the step's
 * use, which a send step builds once per flow build, and one {@link NativeDispatch}. A caller that hands it a {@code Call}
 * instead, the legacy path, gets the use read from that call for each send. With no time left the part is not called and
 * the send fails retryably. A flow's send always carries its message's deadline, the flow's own timeout; a send without a
 * deadline, which only a caller outside a flow makes, gets {@link FlowDefinition#DEFAULT_TIMEOUT}, counted from the send.
 * After its close was asked, a send fails retryably and the part is not called. Building it runs the part's {@code prepare}
 * in the background on a virtual thread, unless the build only checks; its failure writes one line to the connection's log
 * while the generation is live. {@link #close()} retires the generation and calls the part's close once, after every send
 * the part took and its prepare have settled.
 */
@SuppressWarnings("deprecation")   // the node's producer, which the node's sends run
final class NativeProducer implements dev.rail8.api.Producer, UseProducer, SendGeneration {

    private static final System.Logger LOG = System.getLogger(NativeProducer.class.getName());

    private final String type;
    private final Send part;
    private final NativeConnection connection;
    private final Exchange exchange;
    private final BlobStore blobs;
    private final Clock clock;
    private final Promise<Void> prepared = Promise.promise();
    private final AtomicInteger open = new AtomicInteger();
    private final AtomicBoolean closeAsked = new AtomicBoolean();
    private final AtomicBoolean closing = new AtomicBoolean();
    private final Promise<Void> closed = Promise.promise();

    /**
     * @param type     the adapter's type, for failures and log lines
     * @param exchange what the adapter's send side exchanges
     * @param blobs    where a reply is written
     */
    NativeProducer(String type, Send part, NativeConnection connection, Exchange exchange, BlobStore blobs, Clock clock) {
        this.type = Objects.requireNonNull(type, "type");
        this.part = Objects.requireNonNull(part, "part");
        this.connection = Objects.requireNonNull(connection, "connection");
        this.exchange = Objects.requireNonNull(exchange, "exchange");
        this.blobs = Objects.requireNonNull(blobs, "blobs");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** Runs the part's prepare in the background, on a virtual thread of its own. Called once, right after the build. */
    void prepare() {
        Thread.ofVirtual().name("rail8-prepare-" + connection.key()).start(() -> {
            Future<Void> preparing;
            try {
                preparing = Objects.requireNonNull(part.prepare(), "prepare answered no future");
            } catch (Throwable failed) {   // an Error of the adapter's code too: the generation must still close
                preparing = Future.failedFuture(failed);
            }
            preparing.onComplete(done -> {
                if (done.failed() && !connection.retired()) {
                    LOG.log(System.Logger.Level.WARNING, "connection '" + connection.key() + "': adapter '" + type + "' could not prepare it ("
                            + done.cause().getClass().getName() + ")");
                }
                prepared.tryComplete();
                closeIfDone();
            });
        });
    }

    /** Leaves the part unprepared, for a build that only checks: its close need not wait for a prepare. Called once, right after the build. */
    void unprepared() {
        prepared.tryComplete();
    }

    /** The connection's scope this generation was built with. */
    NativeConnection connection() {
        return connection;
    }

    @Override
    public Future<Envelope> send(Envelope e, dev.rail8.api.Call call) {
        return send(e, new StepUse(call));
    }

    @Override
    public Future<Envelope> send(Envelope e, dev.rail8.api.Call call, Deadline d) {
        return send(e, new StepUse(call), d);
    }

    @Override
    public Future<Envelope> send(Envelope e, Use use) {
        Instant until = clock.instant().plus(FlowDefinition.DEFAULT_TIMEOUT);
        return send(e, use, () -> Duration.between(clock.instant(), until));
    }

    @Override
    public Future<Envelope> send(Envelope e, Use use, Deadline d) {
        if (!d.remaining().isPositive()) {
            return Future.failedFuture(new NackException("deadline passed: message " + e.id() + " not sent", true));
        }
        open.incrementAndGet();   // before the close is read: a close asked meanwhile waits for this send, or this send sees it
        if (closeAsked.get()) {
            left();
            return Future.failedFuture(new NackException("adapter '" + type + "': message " + e.id() + " not sent: its send part is closed", true));
        }
        NativeDispatch dispatch = new NativeDispatch(this, e.withOutboundId(), use.maxReplyBytes(), d);
        Future<Envelope> sent;
        try {
            sent = part.send(dispatch.out(), use, dispatch);
        } catch (RuntimeException | Error thrown) {   // an Error of the adapter's code too: the send must still count as settled
            dispatch.settled();
            return Future.failedFuture(Stamps.stamp(thrown, type));
        }
        if (sent == null) {
            dispatch.settled();
            return Future.failedFuture(new IllegalStateException("adapter '" + type + "': its send of message " + e.id() + " answered no future"));
        }
        return dispatch.outcome(sent);
    }

    /** The adapter's type. */
    String type() {
        return type;
    }

    /** What the adapter's send side exchanges. */
    Exchange exchange() {
        return exchange;
    }

    /** Where a reply is written. */
    BlobStore blobs() {
        return blobs;
    }

    /** One send the part took has settled, or ended without its future. */
    void left() {
        if (open.decrementAndGet() == 0) closeIfDone();
    }

    @Override
    public boolean broken() {
        return connection.isBroken();
    }

    @Override
    public void retire() {
        connection.retire();
    }

    /** Retires the generation; the part's close follows once every send it took and its prepare have settled. Called once. */
    @Override
    public Future<Void> close() {
        connection.retire();
        closeAsked.set(true);
        closeIfDone();
        return closed.future();
    }

    /** Closes the part, once, when the close was asked and nothing it took is open. */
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
}
