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
import io.vertx.core.buffer.Buffer;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

/**
 * The node bench's adapter {@code feed}: an input that receives on one node at a time ({@link Mode#CONNECTION}), built into the
 * bench. Its part opens nothing: while a generation is live, {@link #push} hands messages to it from virtual threads of the
 * bench, each one arrive and one delivery after the other, as fast as the flow takes them. A message is pushed until the flow
 * accepts it, as an adapter of an at-least-once partner does: an {@code arrive} refused {@code BUSY} (the gate closed) is tried
 * again after {@link #GATE_PAUSE}, a delivery refused {@code BUSY} (nothing saved) at once with a fresh arrival.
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
                arriveBusy.incrementAndGet();
                LockSupport.parkNanos(GATE_PAUSE.toNanos());
                continue;
            }
            Future<Arrival> arrival = input.arrive(NOTHING);
            arrival.otherwiseEmpty().await();
            if (arrival.failed()) {
                if (!busy(arrival.cause())) return "arrive failed: " + arrival.cause();
                arriveBusy.incrementAndGet();
                LockSupport.parkNanos(GATE_PAUSE.toNanos());
                continue;
            }
            Future<Ack> ack = arrival.result().deliver(Headers.empty(), Props.empty(), new ChunkedReadStream(List.of(body)));
            ack.otherwiseEmpty().await();
            if (ack.failed()) {
                if (!busy(ack.cause())) return "delivery failed: " + ack.cause();
                refusedBusy.incrementAndGet();
                continue;
            }
            return ack.result() instanceof Ack.Accepted ? null : "the flow answered " + ack.result();
        }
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
}
