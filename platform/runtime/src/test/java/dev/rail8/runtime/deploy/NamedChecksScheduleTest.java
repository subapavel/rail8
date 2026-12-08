package dev.rail8.runtime.deploy;

import dev.rail8.api.Component;
import dev.rail8.api.adapter.Adapter;
import dev.rail8.api.adapter.Description;
import dev.rail8.api.adapter.Exchange;
import dev.rail8.api.adapter.InputScope;
import dev.rail8.api.adapter.Mode;
import dev.rail8.api.adapter.Receive;
import dev.rail8.api.adapter.ReceiveSide;
import dev.rail8.api.adapter.Receives;
import dev.rail8.api.plugin.ComponentContext;
import dev.rail8.api.plugin.HttpIngress;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Field;
import dev.rail8.api.settings.Forms;
import dev.rail8.api.settings.Settings;
import dev.rail8.core.flow.FlowDefinition;
import dev.rail8.runtime.adapter.AdapterComponent;
import dev.rail8.testkit.FakeRuntime;
import io.vertx.core.Vertx;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A flow's {@code from.schedule}: required exactly when its adapter receives in rounds, and refused otherwise. A flow of
 * schemaVersion 1, which has no schedule, is refused over such an adapter.
 */
class NamedChecksScheduleTest {

    static final Forms FORMS = new Forms(Settings.NONE, Settings.of(Field.text("topic", "Topic", "What it reads.").in()),
            Map.of(Direction.IN, Forms.Reach.NO_CONNECTION));

    final FakeRuntime rt = FakeRuntime.create();
    final Vertx vertx = Vertx.vertx();

    @AfterEach
    void close() {
        vertx.close().await();
    }

    /** An adapter of {@code type} whose receive side works in {@code mode}. */
    record Fixture(String type, Mode mode) implements Receives {
        @Override public Description describe() {
            return Description.of(type, Adapter.API).forms(FORMS).receive(ReceiveSide.of(mode, Exchange.ONE_WAY)).build();
        }

        @Override public Receive receive(InputScope input) { return (Receive.Rounds) () -> { }; }
    }

    Map<String, Component> components() {
        Map<String, Component> byType = new HashMap<>();
        for (Fixture f : List.of(new Fixture("tick", Mode.ROUNDS), new Fixture("hook", Mode.LISTENS))) {
            byType.put(f.type(), new AdapterComponent(f, f.describe(), new ComponentContext(vertx, rt.blobs(), rt.ids(), rt.timer(), rt.clock(), HttpIngress.NONE)));
        }
        return byType;
    }

    static FlowDefinition flow(String adapter, Map<String, Object> schedule) {
        Map<String, Object> from = new HashMap<>(Map.of("adapter", adapter, "settings", Map.of("topic", "orders")));
        if (schedule != null) from.put("schedule", schedule);
        return FlowDefinition.from(Map.of("schemaVersion", 2, "kind", "flow", "id", "orders", "version", "1.0.0", "from", from,
                "delivery", Map.of("mode", "at-most-once"), "limits", Map.of("maxBodyBytes", 4096), "steps", List.of(Map.of("type", "log", "id", "a00001"))));
    }

    @Test
    void anAdapterThatReceivesInRoundsTakesItsSchedule() {
        assertEquals(List.of(), NamedChecks.flow("orders", flow("tick", Map.of("every", "30s")), components()));
    }

    @Test
    void anAdapterThatReceivesInRoundsWithoutAScheduleIsRefused() {
        assertEquals(List.of("flow 'orders' from: the adapter 'tick' receives in rounds: give it a schedule (from.schedule: every, or at with zone)"),
                NamedChecks.flow("orders", flow("tick", null), components()));
    }

    @Test
    void aScheduleOnAnAdapterThatDoesNotReceiveInRoundsIsRefused() {
        assertEquals(List.of("flow 'orders' from.schedule: the adapter 'hook' does not receive in rounds: only one that does takes a schedule"),
                NamedChecks.flow("orders", flow("hook", Map.of("every", "30s")), components()));
    }

    static FlowDefinition endpointFlow() {
        return FlowDefinition.from(Map.of("schemaVersion", 1, "kind", "flow", "id", "orders", "version", "1.0.0", "from", Map.of("endpoint", "orders-in"),
                "delivery", Map.of("mode", "at-most-once"), "limits", Map.of("maxBodyBytes", 4096), "steps", List.of(Map.of("type", "log", "id", "a00002"))));
    }

    @Test
    void aFlowOfSchemaVersionOneOverAnAdapterThatReceivesInRoundsIsRefused() {
        assertEquals(Optional.of("flow 'orders' consumes from endpoint 'orders-in' of the adapter 'tick', which receives in rounds: "
                        + "name that adapter in a flow of schemaVersion 2, with its from.schedule"),
                Deployments.roundsProblem("orders", endpointFlow(), components().get("tick")));
        assertEquals(Optional.empty(), Deployments.roundsProblem("orders", endpointFlow(), components().get("hook")));
        assertEquals(Optional.empty(), Deployments.roundsProblem("orders", flow("tick", Map.of("every", "30s")), components().get("tick")),
                "a flow of schemaVersion 2 has its schedule checked with its sender");
    }

    @Test
    void aScheduleNotOfOneValidFormIsRefusedWhenTheFlowIsRead() {
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> flow("tick", Map.of("every", "30s", "zone", "UTC")));
        assertEquals("from.schedule: zone and days go with at, never with every", refused.getMessage());
    }
}
