package dev.rail8.bench;

import dev.rail8.api.Ack;
import dev.rail8.api.Headers;
import dev.rail8.api.Presented;
import dev.rail8.api.Props;
import dev.rail8.api.Refused;
import dev.rail8.api.adapter.Adapter;
import dev.rail8.api.adapter.Arrival;
import dev.rail8.api.adapter.Description;
import dev.rail8.api.adapter.Exchange;
import dev.rail8.api.adapter.InputScope;
import dev.rail8.api.adapter.Mode;
import dev.rail8.api.adapter.Receive;
import dev.rail8.api.adapter.ReceiveSide;
import dev.rail8.api.adapter.Receives;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Field;
import dev.rail8.api.settings.Forms;
import dev.rail8.api.settings.Settings;
import dev.rail8.testkit.ChunkedReadStream;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Promise;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.streams.ReadStream;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import org.jspecify.annotations.Nullable;

/**
 * The node bench's adapter {@code feed}: an input that receives on one node at a time ({@link Mode#CONNECTION}), built into the
 * bench. Its part opens nothing: while a generation is live, {@link #push} hands messages to it from virtual threads of the
 * bench, each one arrive and one delivery after the other, as fast as the flow takes them. A message is pushed until the flow
 * accepts it, as an adapter of an at-least-once partner does: an {@code arrive} refused {@code BUSY} (the gate closed) is tried
 * again after {@link #GATE_PAUSE}, a delivery refused {@code BUSY} (nothing saved) at once with a fresh arrival. One message of
 * a push can be delivered across the gate's closing ({@link #across}).
 */
final class FeedAdapter implements Receives {

    /** The adapter's type. */
    static final String TYPE = "feed";

    /** What the input holds: a flow-form field serving in, the place. */
    static final Field<String> PLACE = Field.text("place", "Place", "What the input holds.").required().in();

    /** The pause before an {@code arrive} refused while the gate is closed is tried again. */
    static final Duration GATE_PAUSE = Duration.ofMillis(1);

    private static final Presented NOTHING = new Presented.Nothing(Presented.Via.of(TYPE, false));

    private final AtomicReference<InputScope> live = new AtomicReference<>();
    /** The message armed to be delivered across the gate's closing; null before {@link #across}. */
    private volatile @Nullable Across across;

    @Override
    public Description describe() {
        return Description.of(TYPE, Adapter.API)
                .forms(new Forms(Settings.NONE, Settings.of(PLACE), Map.of(Direction.IN, Forms.Reach.NO_CONNECTION)))
                .receive(ReceiveSide.of(Mode.CONNECTION, Exchange.ONE_WAY).place(PLACE)).build();
    }

    @Override
    public Receive receive(InputScope input) {
        return new Receive.Listener() {
            @Override
            public Future<Void> start() {
                live.set(input);
                return Future.succeededFuture();
            }

            @Override
            public Future<Void> stop() {
                live.compareAndSet(input, null);
                return Future.succeededFuture();
            }
        };
    }

    /**
     * Arms the next message a pusher of a push takes to be delivered across the gate's closing ({@link Across}), and answers it.
     */
    Across across() {
        Across armed = new Across();
        across = armed;
        return armed;
    }

    /**
     * Pushes {@code count} messages of {@code body} from {@code concurrency} virtual threads once a generation is live (at most
     * {@code within} after the call); {@code accepted} counts the messages the flow accepted so far. A message's latency runs from
     * its first {@code arrive} until the flow accepted it; a message the flow answered otherwise, or whose arrive or delivery
     * failed for another reason than {@code BUSY}, is an error and is not pushed again.
     *
     * @throws IllegalStateException when no generation was live within {@code within}
     */
    Pushed push(int count, int concurrency, Buffer body, Duration within, AtomicLong accepted) {
        long deadline = System.nanoTime() + within.toNanos();
        while (live.get() == null) {
            if (System.nanoTime() - deadline > 0) throw new IllegalStateException("the feed input was not live within " + within);
            LockSupport.parkNanos(Duration.ofMillis(10).toNanos());
        }
        LatencyStats latency = new LatencyStats(Math.max(1, count));
        AtomicInteger next = new AtomicInteger();
        AtomicInteger errors = new AtomicInteger();
        AtomicLong refusedBusy = new AtomicLong();
        AtomicLong arriveBusy = new AtomicLong();
        AtomicReference<String> first = new AtomicReference<>();
        long started = System.nanoTime();
        try (ExecutorService pushers = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int c = 0; c < concurrency; c++) {
                pushers.execute(() -> {
                    for (int i = next.getAndIncrement(); i < count; i = next.getAndIncrement()) {
                        long t0 = System.nanoTime();
                        String failure = pushOne(body, refusedBusy, arriveBusy);
                        if (failure == null) {
                            latency.record(System.nanoTime() - t0);
                            accepted.incrementAndGet();
                        } else {
                            errors.incrementAndGet();
                            first.compareAndSet(null, failure);
                        }
                    }
                });
            }
        }
        return new Pushed(new NodeBenchMain.Window(latency, 0, errors.get(), System.nanoTime() - started, first.get()), refusedBusy.get(),
                arriveBusy.get());
    }

    /** One message pushed until the flow accepted it: null, or why it failed. */
    private String pushOne(Buffer body, AtomicLong refusedBusy, AtomicLong arriveBusy) {
        while (true) {
            InputScope input = live.get();
            if (input == null) {   // between two generations: the gate of neither takes it
                gateClosed(arriveBusy);
                continue;
            }
            Future<Arrival> arrival = input.arrive(NOTHING);
            arrival.otherwiseEmpty().await();
            if (arrival.failed()) {
                if (!busy(arrival.cause())) return "arrive failed: " + arrival.cause();
                gateClosed(arriveBusy);
                continue;
            }
            Across armed = across;
            ChunkedReadStream chunks = new ChunkedReadStream(List.of(body));
            Held held = armed != null && armed.taken.compareAndSet(false, true) ? new Held(chunks) : null;
            Future<Ack> ack = arrival.result().deliver(Headers.empty(), Props.empty(), held != null ? held : chunks);
            if (held != null) {
                if (ack.isComplete()) {
                    armed.taken.set(false);   // refused at once: the next message is held instead
                } else {
                    ack.onComplete(answered -> armed.answered.tryComplete());
                    armed.begun.set(true);
                    armed.released.future().await();
                    held.go();
                }
            }
            ack.otherwiseEmpty().await();
            if (ack.failed()) {
                if (!busy(ack.cause())) return "delivery failed: " + ack.cause();
                refusedBusy.incrementAndGet();
                continue;
            }
            return ack.result() instanceof Ack.Accepted ? null : "the flow answered " + ack.result();
        }
    }

    /** An arrive refused at the closed gate: counted, it releases a held body watched for it, and the next try waits {@link #GATE_PAUSE}. */
    private void gateClosed(AtomicLong arriveBusy) {
        arriveBusy.incrementAndGet();
        Across armed = across;
        if (armed != null && armed.watching) armed.release();
        LockSupport.parkNanos(GATE_PAUSE.toNanos());
    }

    private static boolean busy(Throwable cause) {
        return cause instanceof Refused refused && refused.reason() == Refused.Reason.BUSY;
    }

    /**
     * What one {@link #push} did: its window (the latency of the accepted messages and their errors), the deliveries refused
     * {@code BUSY} (nothing saved; each message pushed again) and the {@code arrive} calls refused {@code BUSY} while the gate was
     * closed.
     */
    record Pushed(NodeBenchMain.Window window, long refusedBusy, long arriveBusy) {}

    /**
     * One message of a push delivered across the gate's closing: its delivery begins while the gate is open ({@link #begun}), and
     * its body is held open until an arrive is refused at the closed gate after {@link #watch}, or until {@link #release}. Only
     * then does its body end, so the input's last check of the gate, made once the body ended, comes after the gate closed: the
     * delivery is refused {@code BUSY} and the message pushed again as any other.
     */
    static final class Across {
        private final AtomicBoolean taken = new AtomicBoolean();
        private final AtomicBoolean begun = new AtomicBoolean();
        private final Promise<Void> released = Promise.promise();
        private final Promise<Void> answered = Promise.promise();
        private volatile boolean watching;

        /** Whether its delivery began: the gate let it in and its body is held. */
        boolean begun() {
            return begun.get();
        }

        /** From now on, an arrive refused at the closed gate releases its body. */
        void watch() {
            watching = true;
        }

        /** Releases its body: it ends now. */
        void release() {
            released.tryComplete();
        }

        /** Completes once its delivery was answered, whatever the answer. */
        Future<Void> answered() {
            return answered.future();
        }
    }

    /** {@code inner}, a stream that moves only once a data handler is set, with its data handler set only from {@link #go} on. */
    private static final class Held implements ReadStream<Buffer> {
        private final ReadStream<Buffer> inner;
        private @Nullable Handler<Buffer> handler;   // guarded by this: set before go
        private boolean going;                       // guarded by this

        Held(ReadStream<Buffer> inner) {
            this.inner = inner;
        }

        /** Lets the body move: its data handler, set or to come, is handed to {@code inner}. */
        void go() {
            Handler<Buffer> h;
            synchronized (this) {
                going = true;
                h = handler;
            }
            if (h != null) inner.handler(h);
        }

        @Override
        public ReadStream<Buffer> handler(@Nullable Handler<Buffer> h) {
            synchronized (this) {
                if (!going) {
                    handler = h;
                    return this;
                }
            }
            inner.handler(h);
            return this;
        }

        @Override
        public ReadStream<Buffer> exceptionHandler(@Nullable Handler<Throwable> h) {
            inner.exceptionHandler(h);
            return this;
        }

        @Override
        public ReadStream<Buffer> endHandler(@Nullable Handler<Void> h) {
            inner.endHandler(h);
            return this;
        }

        @Override
        public ReadStream<Buffer> pause() {
            inner.pause();
            return this;
        }

        @Override
        public ReadStream<Buffer> resume() {
            inner.resume();
            return this;
        }

        @Override
        public ReadStream<Buffer> fetch(long amount) {
            inner.fetch(amount);
            return this;
        }
    }
}
