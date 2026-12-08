package dev.rail8.bench;

import dev.rail8.api.Call;
import dev.rail8.api.Connection;
import dev.rail8.api.Deadline;
import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.Outbound;
import dev.rail8.api.Pipeline;
import dev.rail8.api.Producer;
import dev.rail8.api.adapter.Adapter;
import dev.rail8.api.adapter.ConnectionScope;
import dev.rail8.api.adapter.Description;
import dev.rail8.api.adapter.Exchange;
import dev.rail8.api.adapter.Send;
import dev.rail8.api.adapter.SendSide;
import dev.rail8.api.adapter.Sends;
import dev.rail8.api.adapter.Use;
import dev.rail8.api.plugin.ComponentContext;
import dev.rail8.api.plugin.HttpIngress;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Forms;
import dev.rail8.api.settings.Settings;
import dev.rail8.core.flow.ConnectionSends;
import dev.rail8.core.flow.FlowBuilder;
import dev.rail8.core.flow.FlowDefinition;
import dev.rail8.core.flow.StepUse;
import dev.rail8.core.flow.UseProducer;
import dev.rail8.core.scope.MessageContext;
import dev.rail8.runtime.adapter.AdapterComponent;
import dev.rail8.testkit.FakeRuntime;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * The heap bytes one send costs on the node's side of the send path, for a plugin's legacy producer and for an adapter's send
 * part: {@code --messages 200000 --warmup 50000 --batch 500 --rounds 9}. The legacy producer did per send what the node now
 * does for an adapter (the message id header set) and answered the envelope as sent; the native path is the node's producer
 * of a connection handing its part the envelope, the step's use and the dispatch, the part answering {@code sent} at once.
 * Neither reads the body or touches a socket, so the two differ only in the path itself. Each is measured twice: the producer
 * alone, called on an event-loop context as a send step calls it, and the whole send step of a flow through a connection, run
 * on one virtual thread with the message's context bound, each attempt handed the same producer. Prints bytes per send of each
 * round, measured over every thread of the process, the step's nanoseconds per send, and the median of the rounds.
 *
 * @since 0.5
 */
@SuppressWarnings("deprecation")   // the legacy producer, the baseline, and the node's producer of a connection
public final class SendAllocMain {

    private static final String FLOW = "bench/send";

    private SendAllocMain() {}

    public static void main(String[] args) throws InterruptedException {
        Map<String, String> a = BenchMain.parse(args);
        int messages = Integer.parseInt(a.getOrDefault("messages", "200000"));
        int warmup = Integer.parseInt(a.getOrDefault("warmup", "50000"));
        int batch = Integer.parseInt(a.getOrDefault("batch", "500"));
        int rounds = Integer.parseInt(a.getOrDefault("rounds", "9"));

        Vertx vertx = Vertx.vertx();
        try {
            FakeRuntime rt = FakeRuntime.create();
            Context context = vertx.getOrCreateContext();
            String flowName = a.getOrDefault("flow", FLOW);   // held as a flow build holds it, not as a constant the JIT folds
            Envelope e = rt.ingress(flowName, Headers.empty().with("content-type", "application/json"), Buffer.buffer(new byte[256]));
            Call call = new Call(flowName, "send", Map.of("path", "/orders"), 1024, Optional.empty());
            Use use = new StepUse(call);   // as a send step builds it, once
            Deadline deadline = () -> Duration.ofSeconds(30);

            Producer plugin = new Producer() {
                @Override public Future<Envelope> send(Envelope out, Call c) { return Future.succeededFuture(out.withOutboundId()); }
                @Override public Future<Void> close() { return Future.succeededFuture(); }
            };
            AdapterComponent adapter = component(vertx, rt);
            Producer node = adapter.producer(new Outbound(Optional.of(new Connection("bench/partner", Map.of(), Map.of()))));
            UseProducer part = (UseProducer) node;
            Supplier<Future<Envelope>> legacy = () -> plugin.send(e, call, deadline);
            Supplier<Future<Envelope>> nativePath = () -> part.send(e, use, deadline);
            FakeRuntime withAdapter = rt.withComponent(adapter);
            Pipeline legacyStep = step(withAdapter, flowName, plugin);
            Pipeline nativeStep = step(withAdapter, flowName, node);
            MessageContext bound = MessageContext.of(e, rt.clock().instant().plus(Duration.ofDays(1)));

            ReceiveAllocMain.drive(context, legacy, warmup, batch);
            ReceiveAllocMain.drive(context, nativePath, warmup, batch);
            steps(bound, legacyStep, e, warmup);
            steps(bound, nativeStep, e, warmup);
            long[][] bytes = new long[4][rounds];   // the producer's legacy, native; the step's legacy, native
            long[][] nanos = new long[2][rounds];   // the step's legacy, native
            for (int round = 0; round < rounds; round++) {
                for (int turn = 0; turn < 2; turn++) {   // in turn first, so neither gains from the other's warm state
                    if ((round + turn) % 2 == 0) {
                        bytes[0][round] = ReceiveAllocMain.drive(context, legacy, messages, batch) / messages;
                        long[] step = steps(bound, legacyStep, e, messages);
                        bytes[2][round] = step[0] / messages;
                        nanos[0][round] = step[1] / messages;
                    } else {
                        bytes[1][round] = ReceiveAllocMain.drive(context, nativePath, messages, batch) / messages;
                        long[] step = steps(bound, nativeStep, e, messages);
                        bytes[3][round] = step[0] / messages;
                        nanos[1][round] = step[1] / messages;
                    }
                }
                System.out.printf("round %d: producer legacy %d, native %d B/send; step legacy %d, native %d B/send, legacy %d, native %d ns/send%n",
                        round + 1, bytes[0][round], bytes[1][round], bytes[2][round], bytes[3][round], nanos[0][round], nanos[1][round]);
            }
            System.out.printf("median of %d rounds of %d sends: producer legacy %d, native %d B/send; step legacy %d, native %d B/send, "
                    + "legacy %d, native %d ns/send%n", rounds, messages, ReceiveAllocMain.median(bytes[0]), ReceiveAllocMain.median(bytes[1]),
                    ReceiveAllocMain.median(bytes[2]), ReceiveAllocMain.median(bytes[3]), ReceiveAllocMain.median(nanos[0]), ReceiveAllocMain.median(nanos[1]));
            node.close().await();
        } finally {
            vertx.close().await();
        }
    }

    /**
     * {@code messages} runs of {@code step} on {@code e}, on one virtual thread with {@code bound} bound: the bytes they
     * allocated and the nanoseconds they took.
     */
    private static long[] steps(MessageContext bound, Pipeline step, Envelope e, int messages) throws InterruptedException {
        long[] used = new long[2];
        Thread.ofVirtual().start(() -> bound.run(() -> {
            long start = ReceiveAllocMain.allocated();
            long began = System.nanoTime();
            for (int i = 0; i < messages; i++) step.apply(e);
            used[1] = System.nanoTime() - began;
            used[0] = ReceiveAllocMain.allocated() - start;
        })).join();
        return used;
    }

    /** The send step {@code send} of the flow {@code flow} through the connection {@code bench/partner}, each attempt handed {@code producer}. */
    private static Pipeline step(FakeRuntime rt, String flow, Producer producer) {
        ConnectionSends.Attempt attempt = new ConnectionSends.Attempt() {
            @Override public Producer producer() { return producer; }
            @Override public Optional<String> target() { return Optional.empty(); }
            @Override public void settled() { }
        };
        FlowDefinition def = FlowDefinition.from(Map.of("schemaVersion", 2, "kind", "flow", "id", flow, "version", "1.0.0",
                "from", Map.of("adapter", "http", "settings", Map.of("address", "/in")), "delivery", Map.of("mode", "sync"),
                "limits", Map.of("maxBodyBytes", 4096), "retry", Map.of("attempts", 1, "initial", "1s", "max", "1s"),
                "steps", List.of(Map.of("type", "to", "id", "a00001", "name", "send", "adapter", "bench", "connection", "bench/partner"))));
        return new FlowBuilder(rt.runtime(), List.of(), List.of(), Map.of()).connections((key, adapter, within) -> attempt)
                .build(def, Path.of("."));
    }

    /** The adapter {@code bench}, sending through a connection, its part answering {@code sent} at once. */
    private static AdapterComponent component(Vertx vertx, FakeRuntime rt) {
        Sends adapter = new Sends() {
            private final Description description = Description.of("bench", Adapter.API)
                    .forms(new Forms(Settings.NONE, Settings.NONE, Map.of(Direction.OUT, Forms.Reach.CONNECTION)))
                    .send(SendSide.of(Exchange.ONE_WAY)).build();

            @Override public Description describe() { return description; }

            @Override
            public Send send(ConnectionScope connection) {
                return (out, use, message) -> Future.succeededFuture(message.sent(out.headers(), out.props(), out.keys()));
            }
        };
        return new AdapterComponent(adapter, adapter.describe(), new ComponentContext(vertx, rt.blobs(), rt.ids(), rt.timer(), rt.clock(), HttpIngress.NONE));
    }
}
