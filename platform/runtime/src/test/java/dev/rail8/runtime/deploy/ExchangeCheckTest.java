package dev.rail8.runtime.deploy;

import dev.rail8.api.adapter.Description;
import dev.rail8.api.adapter.InputScope;
import dev.rail8.api.adapter.Exchange;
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
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The deploy refuses a delivery mode the exchange of an adapter's receive side cannot serve, and checks no legacy component. */
class ExchangeCheckTest {

    static Vertx vertx;

    @BeforeAll
    static void startVertx() {
        vertx = Vertx.vertx();
    }

    @AfterAll
    static void closeVertx() {
        vertx.close().await();
    }

    static AdapterComponent adapter(Exchange exchange) {
        Description d = Description.of("hear", "0.5").forms(new Forms(Settings.NONE, Settings.of(Field.text("topic", "Topic", "What it hears.").in()),
                Map.of(Direction.IN, Forms.Reach.NO_CONNECTION))).receive(ReceiveSide.of(Mode.LISTENS, exchange)).build();
        Receives adapter = new Receives() {
            @Override public Description describe() { return d; }
            @Override public Receive receive(InputScope input) { return (Receive.Listener) Future::succeededFuture; }
        };
        FakeRuntime rt = FakeRuntime.create();
        return new AdapterComponent(adapter, d, new ComponentContext(vertx, rt.blobs(), rt.ids(), rt.timer(), rt.clock(), HttpIngress.NONE));
    }

    static FlowDefinition flow(String mode) {
        Map<String, Object> doc = new HashMap<>();
        doc.put("schemaVersion", 1);
        doc.put("kind", "flow");
        doc.put("id", "pkg/relay");
        doc.put("version", "1.0.0");
        doc.put("from", Map.of("endpoint", "in"));
        doc.put("delivery", Map.of("mode", mode));
        doc.put("limits", Map.of("maxBodyBytes", 4096));
        doc.put("steps", List.of(Map.of("type", "filter", "id", "a00001", "name", "all", "expression", "true")));
        return FlowDefinition.from(doc);
    }

    @Test
    void oneWayTakesNoSyncFlowAndRequestReplyOnlyASyncOne() {
        List<String> modes = List.of("sync", "at-least-once", "at-most-once");
        Map<Exchange, List<Boolean>> allowed = Map.of(
                Exchange.ONE_WAY, List.of(false, true, true),
                Exchange.REQUEST_REPLY, List.of(true, false, false),
                Exchange.BOTH, List.of(true, true, true));
        allowed.forEach((exchange, expected) -> {
            AdapterComponent adapter = adapter(exchange);
            for (int i = 0; i < modes.size(); i++) {
                Optional<String> problem = Deployments.exchangeProblem("relay", flow(modes.get(i)), adapter);
                assertEquals(expected.get(i), problem.isEmpty(), exchange + " with " + modes.get(i) + ": " + problem);
            }
        });
        assertEquals("flow 'relay' is sync, but adapter 'hear' receives one way: it has no answer to give its caller",
                Deployments.exchangeProblem("relay", flow("sync"), adapter(Exchange.ONE_WAY)).orElseThrow());
    }

    @Test
    void aLegacyComponentOrNoneIsNotChecked() {
        assertEquals(Optional.empty(), Deployments.exchangeProblem("relay", flow("sync"), null));
    }
}
