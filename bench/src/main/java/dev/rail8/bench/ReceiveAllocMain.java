package dev.rail8.bench;

import dev.rail8.api.Ack;
import dev.rail8.api.BlobKey;
import dev.rail8.api.CredentialKind;
import dev.rail8.api.Entry;
import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.Inbound;
import dev.rail8.api.Presented;
import dev.rail8.api.Props;
import dev.rail8.api.adapter.Adapter;
import dev.rail8.api.adapter.Description;
import dev.rail8.api.adapter.InputScope;
import dev.rail8.api.adapter.Exchange;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Forms;
import dev.rail8.api.settings.Settings;
import dev.rail8.api.adapter.Mode;
import dev.rail8.api.adapter.ReceiveSide;
import dev.rail8.api.adapter.Receive;
import dev.rail8.api.adapter.Receives;
import dev.rail8.api.plugin.ComponentContext;
import dev.rail8.api.plugin.HttpIngress;
import dev.rail8.runtime.adapter.AdapterComponent;
import dev.rail8.testkit.ChunkedReadStream;
import dev.rail8.testkit.FakeRuntime;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;

import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The heap bytes one received message costs on the node's side of the receive path, for the legacy entry and for an adapter's
 * input: {@code --messages 200000 --warmup 50000 --batch 500 --body-bytes 256 --rounds 9}. The legacy path is what a plugin's consumer
 * did per message (the entry admitting every caller, a fresh id, the body written, the envelope, a virtual thread for the flow,
 * the answer on the caller's context); the native path is {@code arrive} then {@code deliver} of an input. Both write into
 * the same in-memory blob store and answer from a flow that acknowledges at once, so the two differ only in the path itself.
 * Each arrival presents an API key, a kind the input's description declares, so the native path checks it as a node does.
 * Prints bytes per message of each round, measured over every thread of the process, and the median of the rounds.
 *
 * @since 0.5
 */
public final class ReceiveAllocMain {

    private static final String FLOW = "bench/receive";

    private ReceiveAllocMain() {}

    public static void main(String[] args) throws InterruptedException {
        Map<String, String> a = BenchMain.parse(args);
        int messages = Integer.parseInt(a.getOrDefault("messages", "200000"));
        int warmup = Integer.parseInt(a.getOrDefault("warmup", "50000"));
        int batch = Integer.parseInt(a.getOrDefault("batch", "500"));
        int bodyBytes = Integer.parseInt(a.getOrDefault("body-bytes", "256"));
        int rounds = Integer.parseInt(a.getOrDefault("rounds", "9"));
        Buffer body = Buffer.buffer(new byte[bodyBytes]);
        Function<Envelope, Future<Ack>> flow = e -> Future.succeededFuture(new Ack.Accepted(e.id()));
        Presented presented = new Presented.ApiKey("bench-key", Presented.Via.of("127.0.0.1", false));   // the native path checks its kind

        Vertx vertx = Vertx.vertx();
        try {
            FakeRuntime rt = FakeRuntime.create();
            Context context = vertx.getOrCreateContext();

            String flowName = a.getOrDefault("flow", FLOW);   // held as a consumer holds it, not as a constant the JIT folds
            Entry entry = Entry.of(p -> Future.succeededFuture(once(flowName, flow)));
            Supplier<Future<Ack>> legacy = () -> legacy(vertx, rt, flowName, entry, presented, body);

            InputScope input = input(vertx, rt, flowName, flow);
            Supplier<Future<Ack>> nativePath = () -> input.arrive(presented)
                    .compose(arrival -> arrival.deliver(Headers.empty(), Props.empty(), new ChunkedReadStream(List.of(body))));

            drive(context, legacy, warmup, batch);
            drive(context, nativePath, warmup, batch);
            long[] before = new long[rounds];
            long[] after = new long[rounds];
            for (int round = 0; round < rounds; round++) {   // in turn first, so neither gains from the other's warm state
                if (round % 2 == 0) {
                    before[round] = drive(context, legacy, messages, batch) / messages;
                    after[round] = drive(context, nativePath, messages, batch) / messages;
                } else {
                    after[round] = drive(context, nativePath, messages, batch) / messages;
                    before[round] = drive(context, legacy, messages, batch) / messages;
                }
                System.out.printf("round %d: legacy %d B/message, native %d B/message%n", round + 1, before[round], after[round]);
            }
            System.out.printf("median of %d rounds of %d messages, body %d B: legacy %d B/message, native %d B/message%n",
                    rounds, messages, bodyBytes, median(before), median(after));
        } finally {
            vertx.close().await();
        }
    }

    /** What a plugin's consumer did for one request once paused: entered, an id, the body written, the flow on a thread of its own. */
    private static Future<Ack> legacy(Vertx vertx, FakeRuntime rt, String flow, Entry entry, Presented presented, Buffer body) {
        return entry.enter(presented).compose(handler -> {
            String id = rt.ids().next();
            Context context = vertx.getOrCreateContext();
            Promise<Ack> answer = Promise.promise();
            rt.blobs().write(BlobKey.body(id, 0), new ChunkedReadStream(List.of(body)), rt.blobs().treeLimit()).onComplete(written -> {
                if (written.failed()) {
                    answer.fail(written.cause());
                    return;
                }
                Envelope in = Envelope.ingress(id, flow, Headers.empty(), written.result());
                Thread.ofVirtual().name("webhook-" + flow).start(() -> Future.<Ack>future(done -> handler.apply(in).onComplete(done))
                        .onComplete(done -> context.runOnContext(v -> answer.handle(done))));
            });
            return answer.future();
        });
    }

    /** The handler the legacy entry built for each message: one envelope of the flow, once. */
    private static Function<Envelope, Future<Ack>> once(String flow, Function<Envelope, Future<Ack>> delivery) {
        AtomicBoolean applied = new AtomicBoolean();
        return e -> {
            if (!flow.equals(e.flow())) return Future.failedFuture(new IllegalArgumentException("another flow"));
            if (!applied.compareAndSet(false, true)) return Future.failedFuture(new IllegalStateException("applied twice"));
            return delivery.apply(e);
        };
    }

    /** A started input of the node, as an adapter that listens gets it. */
    private static InputScope input(Vertx vertx, FakeRuntime rt, String flowName, Function<Envelope, Future<Ack>> flow) {
        AtomicReference<InputScope> scope = new AtomicReference<>();
        Receives adapter = new Receives() {
            private final Description description = Description.of("bench", Adapter.API)
                    .forms(new Forms(Settings.NONE, Settings.NONE, Map.of(Direction.IN, Forms.Reach.NO_CONNECTION)))
                    .receive(ReceiveSide.of(Mode.LISTENS, Exchange.BOTH).presents(CredentialKind.API_KEY)).build();

            @Override public Description describe() { return description; }

            @Override
            public Receive receive(InputScope input) {
                scope.set(input);
                return new Receive.Listener() {
                    @Override public Future<Void> start() { return Future.succeededFuture(); }
                    @Override public Future<Void> stop() { return Future.succeededFuture(); }
                };
            }
        };
        AdapterComponent component = new AdapterComponent(adapter, adapter.describe(),
                new ComponentContext(vertx, rt.blobs(), rt.ids(), rt.timer(), rt.clock(), HttpIngress.NONE));
        component.consumer(new Inbound(flowName, Optional.empty(), Map.of(), rt.blobs().treeLimit()), flow).start().await();
        return scope.get();
    }

    /**
     * Runs {@code messages} messages through {@code path} on {@code context}, {@code batch} at a time, and answers the heap bytes
     * the process allocated meanwhile.
     */
    static long drive(Context context, Supplier<? extends Future<?>> path, int messages, int batch) throws InterruptedException {
        long start = allocated();
        for (int sent = 0; sent < messages; sent += batch) {
            int n = Math.min(batch, messages - sent);
            CountDownLatch done = new CountDownLatch(n);
            context.runOnContext(v -> {
                for (int i = 0; i < n; i++) {
                    path.get().onComplete(r -> {
                        if (r.failed()) throw new IllegalStateException("a message failed", r.cause());
                        done.countDown();
                    });
                }
            });
            done.await();
        }
        return allocated() - start;
    }

    static long median(long[] values) {
        long[] sorted = values.clone();
        Arrays.sort(sorted);
        return sorted[sorted.length / 2];
    }

    static long allocated() {
        return ManagementFactory.getPlatformMXBean(com.sun.management.ThreadMXBean.class).getTotalThreadAllocatedBytes();
    }
}
