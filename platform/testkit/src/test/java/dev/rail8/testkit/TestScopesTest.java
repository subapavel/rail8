package dev.rail8.testkit;

import dev.rail8.api.Ack;
import dev.rail8.api.BlobKey;
import dev.rail8.api.Body;
import dev.rail8.api.Headers;
import dev.rail8.api.Keys;
import dev.rail8.api.Presented;
import dev.rail8.api.Props;
import dev.rail8.api.Refused;
import dev.rail8.api.adapter.BodyNotTaken;
import io.vertx.core.Future;
import io.vertx.core.buffer.Buffer;
import dev.rail8.api.adapter.AdapterScope;
import dev.rail8.api.adapter.Arrival;
import dev.rail8.api.adapter.EndpointScope;
import io.vertx.core.Vertx;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

/**
 * The testkit's scopes implement every method of each scope of the adapter contract, so a method that arrives later as a
 * default that throws never reaches an adapter under test.
 */
class TestScopesTest {

    @Test
    void theTestScopesOverrideEveryMethodOfEachScope() {
        Vertx vertx = Vertx.vertx();
        try {
            TestScopes scopes = new TestScopes(FakeRuntime.create(), vertx);
            InMemoryAdapter adapter = new InMemoryAdapter();
            AdapterScope scope = scopes.adapter(adapter, adapter.describe());
            ReceiveRun run = scopes.receive(adapter, adapter.describe(), "a/b", java.util.Map.of("queue", "q"), 10, e -> null);
            Arrival arrival = run.endpoint().arrive(new dev.rail8.api.Presented.Nothing(dev.rail8.api.Presented.Via.of("", false))).await();
            assertEquals(List.of(), inherited(scope.getClass(), AdapterScope.class));
            assertEquals(List.of(), inherited(run.endpoint().getClass(), EndpointScope.class));
            assertEquals(List.of(), inherited(arrival.getClass(), Arrival.class));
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

    private static Arrival arrive(ReceiveRun run) {
        return run.endpoint().arrive(new Presented.Nothing(Presented.Via.of("", false))).await();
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
