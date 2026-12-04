package dev.rail8.bench;

import dev.rail8.api.Call;
import dev.rail8.api.Connection;
import dev.rail8.api.Deadline;
import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.Outbound;
import dev.rail8.api.Producer;
import dev.rail8.api.adapter.Adapter;
import dev.rail8.api.adapter.ConnectionScope;
import dev.rail8.api.adapter.Description;
import dev.rail8.api.adapter.Exchange;
import dev.rail8.api.adapter.Send;
import dev.rail8.api.adapter.SendSide;
import dev.rail8.api.adapter.Sends;
import dev.rail8.api.plugin.ComponentContext;
import dev.rail8.api.plugin.HttpIngress;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Forms;
import dev.rail8.api.settings.Settings;
import dev.rail8.runtime.adapter.AdapterComponent;
import dev.rail8.testkit.FakeRuntime;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * The heap bytes one send costs on the node's side of the send path, for a plugin's legacy producer and for an adapter's send
 * part: {@code --messages 200000 --warmup 50000 --batch 500 --rounds 9}. The legacy producer did per send what the node now
 * does for an adapter (the message id header set) and answered the envelope as sent; the native path is the node's producer
 * of a connection handing its part the envelope, the use and the dispatch, the part answering {@code sent} at once. Neither
 * reads the body or touches a socket, so the two differ only in the path itself. Prints bytes per send of each round,
 * measured over every thread of the process, and the median of the rounds.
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
            Deadline deadline = () -> Duration.ofSeconds(30);

            Producer plugin = new Producer() {
                @Override public Future<Envelope> send(Envelope out, Call c) { return Future.succeededFuture(out.withOutboundId()); }
                @Override public Future<Void> close() { return Future.succeededFuture(); }
            };
            Supplier<Future<Envelope>> legacy = () -> plugin.send(e, call, deadline);
            Producer node = producer(vertx, rt);
            Supplier<Future<Envelope>> nativePath = () -> node.send(e, call, deadline);

            ReceiveAllocMain.drive(context, legacy, warmup, batch);
            ReceiveAllocMain.drive(context, nativePath, warmup, batch);
            long[] before = new long[rounds];
            long[] after = new long[rounds];
            for (int round = 0; round < rounds; round++) {   // in turn first, so neither gains from the other's warm state
                if (round % 2 == 0) {
                    before[round] = ReceiveAllocMain.drive(context, legacy, messages, batch) / messages;
                    after[round] = ReceiveAllocMain.drive(context, nativePath, messages, batch) / messages;
                } else {
                    after[round] = ReceiveAllocMain.drive(context, nativePath, messages, batch) / messages;
                    before[round] = ReceiveAllocMain.drive(context, legacy, messages, batch) / messages;
                }
                System.out.printf("round %d: legacy %d B/send, native %d B/send%n", round + 1, before[round], after[round]);
            }
            System.out.printf("median of %d rounds of %d sends: legacy %d B/send, native %d B/send%n",
                    rounds, messages, ReceiveAllocMain.median(before), ReceiveAllocMain.median(after));
            node.close().await();
        } finally {
            vertx.close().await();
        }
    }

    /** The node's producer of one connection, as a flow's send step gets it, over a part that answers {@code sent} at once. */
    private static Producer producer(Vertx vertx, FakeRuntime rt) {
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
        AdapterComponent component = new AdapterComponent(adapter, adapter.describe(),
                new ComponentContext(vertx, rt.blobs(), rt.ids(), rt.timer(), rt.clock(), HttpIngress.NONE));
        return component.producer(new Outbound(Optional.of(new Connection("bench/partner", Map.of(), Map.of()))));
    }
}
