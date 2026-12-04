package dev.rail8.bench;

import dev.rail8.api.Ack;
import dev.rail8.api.Call;
import dev.rail8.api.Component;
import dev.rail8.api.Consumer;
import dev.rail8.api.Deadline;
import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.Inbound;
import dev.rail8.api.Outbound;
import dev.rail8.api.Producer;
import dev.rail8.api.plugin.ComponentContext;
import dev.rail8.api.plugin.HttpIngress;
import dev.rail8.core.flow.StepUse;
import dev.rail8.core.flow.UseProducer;
import dev.rail8.runtime.plugin.Plugins;
import dev.rail8.runtime.time.VertxTimer;
import dev.rail8.testkit.FakeRuntime;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;

import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * The cost of one call from a flow to another through the node's {@code direct}, as its send step makes it: the heap bytes
 * the process allocates per call, over every thread, and the nanoseconds per call, with {@code --batch} calls in flight at a
 * time: {@code --messages 100000 --warmup 50000 --batch 200 --rounds 9}. The callee's flow answers at once, accepted (an
 * at-least-once or at-most-once callee) or with a reply of the message it got (a sync callee). It finds {@code direct} on the
 * class path as a node does and drives it through the component a node builds, with the node's timer and the system clock,
 * so it measures the same call whichever way the node runs {@code direct}. The blob store is in memory: no disk is touched.
 * Prints each round and the median of the rounds.
 *
 * @since 0.5
 */
@SuppressWarnings("deprecation")   // the component a node builds for direct, the way both its forms are driven
public final class CallBenchMain {

    private CallBenchMain() {}

    public static void main(String[] args) throws InterruptedException {
        Map<String, String> a = BenchMain.parse(args);
        int messages = Integer.parseInt(a.getOrDefault("messages", "100000"));
        int warmup = Integer.parseInt(a.getOrDefault("warmup", "50000"));
        int batch = Integer.parseInt(a.getOrDefault("batch", "200"));
        int rounds = Integer.parseInt(a.getOrDefault("rounds", "9"));

        Vertx vertx = Vertx.vertx();
        FakeRuntime rt = FakeRuntime.create();
        ComponentContext node = new ComponentContext(vertx, rt.blobs(), rt.ids(), new VertxTimer(vertx), Clock.systemUTC(), HttpIngress.NONE);
        try (Plugins plugins = Plugins.fromEnv(Map.of())) {
            Component direct = plugins.components(node).stream().filter(c -> c.scheme().equals("direct")).findFirst().orElseThrow();
            Consumer accepting = direct.consumer(new Inbound("bench/accepting", Optional.empty(), Map.of("address", "/accepting"), 1 << 20),
                    in -> Future.succeededFuture(new Ack.Accepted(in.id())));
            Consumer replying = direct.consumer(new Inbound("bench/replying", Optional.empty(), Map.of("address", "/replying"), 1 << 20),
                    in -> Future.succeededFuture(new Ack.Reply(in)));
            accepting.start().await();
            replying.start().await();
            Producer producer = direct.producer(new Outbound(Optional.empty()));
            Envelope e = rt.ingress("bench/caller", Headers.empty().with("content-type", "application/json"), Buffer.buffer(new byte[256])).advance();
            Deadline deadline = () -> Duration.ofSeconds(30);
            Supplier<Future<Envelope>> accepted = sending(producer, e, "/accepting", deadline);
            Supplier<Future<Envelope>> replied = sending(producer, e, "/replying", deadline);
            Context context = vertx.getOrCreateContext();

            ReceiveAllocMain.drive(context, accepted, warmup, batch);
            ReceiveAllocMain.drive(context, replied, warmup, batch);
            long[][] bytes = new long[2][rounds];   // accepted, replied
            long[][] nanos = new long[2][rounds];
            for (int round = 0; round < rounds; round++) {
                for (int turn = 0; turn < 2; turn++) {   // in turn first, so neither gains from the other's warm state
                    int which = (round + turn) % 2;
                    long began = System.nanoTime();
                    bytes[which][round] = ReceiveAllocMain.drive(context, which == 0 ? accepted : replied, messages, batch) / messages;
                    nanos[which][round] = (System.nanoTime() - began) / messages;
                }
                System.out.printf("round %d: accepted %d B/call %d ns/call; replied %d B/call %d ns/call%n",
                        round + 1, bytes[0][round], nanos[0][round], bytes[1][round], nanos[1][round]);
            }
            System.out.printf("median of %d rounds of %d calls, %d in flight: accepted %d B/call %d ns/call; replied %d B/call %d ns/call%n",
                    rounds, messages, batch, ReceiveAllocMain.median(bytes[0]), ReceiveAllocMain.median(nanos[0]),
                    ReceiveAllocMain.median(bytes[1]), ReceiveAllocMain.median(nanos[1]));
            producer.close().await();
            accepting.stop().await();
            replying.stop().await();
        } finally {
            vertx.close().await();
        }
    }

    /** One call of {@code e} to {@code address}, as the send step {@code call} makes it through {@code producer}. */
    private static Supplier<Future<Envelope>> sending(Producer producer, Envelope e, String address, Deadline deadline) {
        Call call = new Call(e.flow(), "call", Map.of("address", address), 1 << 20, Optional.empty());
        if (producer instanceof UseProducer part) {
            StepUse use = new StepUse(call);   // as a send step builds it, once
            return () -> part.send(e, use, deadline);
        }
        return () -> producer.send(e, call, deadline);
    }
}
