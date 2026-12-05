package dev.rail8.testkit;

import dev.rail8.api.Ack;
import dev.rail8.api.BlobKey;
import dev.rail8.api.Body;
import dev.rail8.api.Headers;
import dev.rail8.api.Keys;
import dev.rail8.api.NackException;
import dev.rail8.api.Presented;
import dev.rail8.api.Props;
import dev.rail8.api.Refused;
import dev.rail8.api.adapter.AdapterScope;
import dev.rail8.api.adapter.Arrival;
import dev.rail8.api.adapter.BodyNotTaken;
import dev.rail8.api.adapter.ConnectionScope;
import dev.rail8.api.adapter.Description;
import dev.rail8.api.adapter.Dispatch;
import dev.rail8.api.adapter.InputScope;
import dev.rail8.api.adapter.Receive;
import dev.rail8.api.adapter.Receives;
import dev.rail8.api.adapter.Send;
import dev.rail8.api.adapter.Sends;
import dev.rail8.api.adapter.Use;
import dev.rail8.api.plugin.HttpIngress;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The testkit's scopes implement every method of each scope of the adapter contract, so a method that arrives later as a
 * default that throws never reaches an adapter under test, and run a send as the node does.
 */
class TestScopesTest {

    @Test
    void theTestScopesOverrideEveryMethodOfEachScope() {
        Vertx vertx = Vertx.vertx();
        try {
            TestScopes scopes = new TestScopes(FakeRuntime.create(), vertx);
            InMemoryAdapter adapter = new InMemoryAdapter();
            AdapterScope scope = scopes.adapter(adapter, adapter.describe());
            ReceiveRun run = scopes.receive(adapter, adapter.describe(), "a/b", Map.of("queue", "q"), 10, e -> null);
            Arrival arrival = run.input().arrive(new dev.rail8.api.Presented.Nothing(dev.rail8.api.Presented.Via.of("", false))).await();
            assertEquals(List.of(), inherited(scope.getClass(), AdapterScope.class));
            assertEquals(List.of(), inherited(run.input().getClass(), InputScope.class));
            assertEquals(List.of(), inherited(arrival.getClass(), Arrival.class));

            AtomicReference<Use> use = new AtomicReference<>();
            AtomicReference<Dispatch> dispatch = new AtomicReference<>();
            Sends capturing = new Sends() {
                @Override public Description describe() { return adapter.describe(); }
                @Override public Send send(ConnectionScope connection) {
                    return (out, u, message) -> {
                        use.set(u);
                        dispatch.set(message);
                        return Future.succeededFuture(message.sent(out.headers(), out.props(), out.keys()));
                    };
                }
            };
            SendRun sending = scopes.send(capturing, adapter.describe(), "a/out", Map.of("partner", "p"));
            sending.send(FakeRuntime.create().ingress("a/out", Headers.empty(), Buffer.buffer("x")), "send", Map.of(), 10,
                    () -> Duration.ofSeconds(1)).await();
            assertEquals(List.of(), inherited(sending.connection().getClass(), ConnectionScope.class));
            assertEquals(List.of(), inherited(use.get().getClass(), Use.class));
            assertEquals(List.of(), inherited(dispatch.get().getClass(), Dispatch.class));
            sending.close().await();
        } finally {
            vertx.close().await();
        }
    }

    @Test
    void withNoTimeLeftTheTestScopesDoNotCallThePart() {
        Vertx vertx = Vertx.vertx();
        try {
            InMemoryAdapter adapter = new InMemoryAdapter();
            List<String> called = new CopyOnWriteArrayList<>();
            Sends counting = new Sends() {
                @Override public Description describe() { return adapter.describe(); }
                @Override public Send send(ConnectionScope connection) {
                    return (out, use, message) -> {
                        called.add(out.id());
                        return Future.succeededFuture(message.sent(out.headers(), out.props(), out.keys()));
                    };
                }
            };
            FakeRuntime rt = FakeRuntime.create();
            SendRun run = new TestScopes(rt, vertx).send(counting, adapter.describe(), "a/out", Map.of("partner", "p"));
            Future<?> late = run.send(rt.ingress("a/out", Headers.empty(), Buffer.buffer("x")), "send", Map.of(), 10, () -> Duration.ZERO);
            assertTrue(assertInstanceOf(NackException.class, late.cause()).retryable());
            assertEquals(List.of(), called, "the part never saw the send");
            run.close().await();
        } finally {
            vertx.close().await();
        }
    }

    @Test
    void aBodyByReferenceIsTakenOnlyFromTheRuntimesStore() {
        Vertx vertx = Vertx.vertx();
        try {
            FakeRuntime rt = FakeRuntime.create();
            InMemoryAdapter adapter = new InMemoryAdapter();
            ReceiveRun run = new TestScopes(rt, vertx).receive(adapter, adapter.describe(), "a/b", java.util.Map.of("queue", "q"), 64,
                    e -> Future.succeededFuture(new Ack.Accepted(e.id())));
            Body elsewhere = FakeRuntime.create().blobs().write(BlobKey.body("caller", 1), Buffer.buffer("not ours"), 64).await();
            Body ours = rt.blobs().write(BlobKey.body("caller", 2), Buffer.buffer("ours"), 64).await();

            Future<Ack> refused = arrive(run).deliver(Headers.empty(), Props.empty(), Keys.empty(), elsewhere);
            refused.otherwiseEmpty().await();
            Ack taken = arrive(run).deliver(Headers.empty(), Props.empty(), Keys.empty(), ours).await();

            assertInstanceOf(BodyNotTaken.class, refused.cause(), "a body of another store is not taken, as on the node");
            assertInstanceOf(Ack.Accepted.class, taken);
        } finally {
            vertx.close().await();
        }
    }

    @Test
    void aRoundEndsOnlyOnceEveryDeliveryItStartedHasItsAck() throws Exception {
        Vertx vertx = Vertx.vertx();
        try {
            Description polled = InMemoryAdapterContractTest.MockingAnAdapterInRounds.POLLED;
            java.util.concurrent.atomic.AtomicBoolean returned = new java.util.concurrent.atomic.AtomicBoolean();
            Receives adapter = new Receives() {
                @Override public Description describe() { return polled; }

                @Override
                public Receive receive(InputScope input) {
                    return (Receive.Rounds) () -> {
                        input.arrive(new Presented.Nothing(Presented.Via.of("", false)))
                                .compose(arrival -> arrival.deliver(Headers.empty(), Props.empty(), new ChunkedReadStream(List.of("one"))));   // not awaited
                        returned.set(true);
                    };
                }
            };
            io.vertx.core.Promise<Ack> later = io.vertx.core.Promise.promise();
            List<dev.rail8.api.Envelope> got = new CopyOnWriteArrayList<>();
            ReceiveRun run = new TestScopes(FakeRuntime.create(), vertx).receive(adapter, polled, "a/b", Map.of("folder", "/in"), 64, e -> {
                got.add(e);
                return later.future();
            });
            run.start().await();
            Future<Void> round = run.round(() -> true);
            long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while ((got.isEmpty() || !returned.get()) && System.nanoTime() < deadline) Thread.yield();
            assertEquals(1, got.size(), "the round's message reached the flow");
            long settle = System.nanoTime() + Duration.ofMillis(200).toNanos();   // a round closed too early completes within this
            while (!round.isComplete() && System.nanoTime() < settle) Thread.yield();
            assertFalse(round.isComplete(), "the round returned, and waits for the Ack of what it delivered");
            later.complete(new Ack.Accepted(got.getFirst().id()));
            round.await(10, java.util.concurrent.TimeUnit.SECONDS);
        } finally {
            vertx.close().await();
        }
    }

    /** A round asked for as the stop begins is either refused or the last round the stop waits for, never one it misses. */
    @Test
    void aRoundAskedForAsTheStopBeginsIsRefusedOrHoldsTheStop() throws Exception {
        Vertx vertx = Vertx.vertx();
        try {
            Description polled = InMemoryAdapterContractTest.MockingAnAdapterInRounds.POLLED;
            TestScopes scopes = new TestScopes(FakeRuntime.create(), vertx);
            for (int i = 0; i < 2_000; i++) {
                java.util.concurrent.CountDownLatch returns = new java.util.concurrent.CountDownLatch(1);
                Receives adapter = new Receives() {
                    @Override public Description describe() { return polled; }

                    @Override public Receive receive(InputScope input) { return (Receive.Rounds) returns::await; }
                };
                ReceiveRun run = scopes.receive(adapter, polled, "a/b", Map.of("folder", "/in"), 64, e -> Future.succeededFuture(new Ack.Accepted(e.id())));
                run.start().await();
                java.util.concurrent.CyclicBarrier both = new java.util.concurrent.CyclicBarrier(2);
                AtomicReference<Future<Void>> round = new AtomicReference<>();
                Thread asking = Thread.ofPlatform().start(() -> {
                    try {
                        both.await();
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                    round.set(run.round(() -> true));
                });
                both.await();
                Future<Void> stopped = run.stop();
                asking.join();
                boolean refused = round.get().failed();
                assertTrue(refused || !stopped.isComplete(), "a round that was not refused holds the stop until it returns (run " + i + ")");
                returns.countDown();
                stopped.await(10, java.util.concurrent.TimeUnit.SECONDS);
            }
        } finally {
            vertx.close().await();
        }
    }

    @Test
    void afterStopABodyByReferenceIsRefusedBusyWhateverItsSize() {
        Vertx vertx = Vertx.vertx();
        try {
            FakeRuntime rt = FakeRuntime.create();
            InMemoryAdapter adapter = new InMemoryAdapter();
            ReceiveRun run = new TestScopes(rt, vertx).receive(adapter, adapter.describe(), "a/b", java.util.Map.of("queue", "q"), 64,
                    e -> Future.succeededFuture(new Ack.Accepted(e.id())));
            run.start().await();
            Arrival arrival = arrive(run);
            Body large = rt.blobs().write(BlobKey.body("caller", 3), Buffer.buffer(new byte[65]), 128).await();
            run.stop().await();

            Future<Ack> delivered = arrival.deliver(Headers.empty(), Props.empty(), Keys.empty(), large);
            delivered.otherwiseEmpty().await();

            assertEquals(Refused.Reason.BUSY, assertInstanceOf(Refused.class, delivered.cause()).reason(), "as on the node");
        } finally {
            vertx.close().await();
        }
    }

    @Test
    @SuppressWarnings("deprecation")
    void withAnHttpPortAnInputMountsUnderTheAdaptersTypeWithItsFlowAddressAndLimit() {
        Vertx vertx = Vertx.vertx();
        try {
            List<String> mounted = new CopyOnWriteArrayList<>();
            HttpIngress port = (scheme, in, requests) -> {
                mounted.add(scheme + " " + in.flow() + " " + in.settings() + " " + in.maxBodyBytes());
                return Future.failedFuture(new IllegalStateException("only recorded"));
            };
            InMemoryAdapter adapter = new InMemoryAdapter();
            ReceiveRun run = new TestScopes(FakeRuntime.create(), vertx, port).receive(adapter, adapter.describe(), "a/b",
                    Map.of("queue", "q", HttpIngress.ADDRESS.name(), "/orders"), 64, e -> null);

            run.input().adapter().http().mount(run.input(), req -> {}).otherwiseEmpty().await();

            assertEquals(List.of("memory a/b {address=/orders} 64"), mounted);
            assertEquals(HttpIngress.NONE, new TestScopes(FakeRuntime.create(), vertx).adapter(adapter, adapter.describe()).http(),
                    "with no port, an input mounts nothing");
        } finally {
            vertx.close().await();
        }
    }

    private static Arrival arrive(ReceiveRun run) {
        return run.input().arrive(new Presented.Nothing(Presented.Via.of("", false))).await();
    }

    /** The methods of {@code scope} that {@code type} does not implement itself: each one a default it inherits. */
    static List<String> inherited(Class<?> type, Class<?> scope) {
        List<String> missing = new ArrayList<>();
        for (Method m : scope.getMethods()) {
            if (Modifier.isStatic(m.getModifiers())) continue;
            try {
                if (type.getMethod(m.getName(), m.getParameterTypes()).getDeclaringClass().isInterface()) missing.add(m.getName());
            } catch (NoSuchMethodException none) {
                missing.add(m.getName());
            }
        }
        return missing;
    }
}
