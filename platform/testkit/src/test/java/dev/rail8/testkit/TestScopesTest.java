package dev.rail8.testkit;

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
