package dev.rail8.runtime.deploy;

import dev.rail8.core.flow.FlowDefinition;
import dev.rail8.runtime.deploy.DeploymentStore.Configuration;
import dev.rail8.runtime.config.Environment;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The connections a package's flows reach, one use for each flow, step, connection and direction. */
class NamedChecksUsesTest {

    static Map<String, Object> send(String id, String connection) {
        return Map.of("type", "to", "id", id, "name", "Send", "adapter", "partner", "connection", connection);
    }

    /** Two steps of one name are two steps: each sending through a connection is a use of its own, under its path. */
    @Test
    void twoStepsOfOneNameSendingThroughOneConnectionAreTwoUses() {
        FlowDefinition def = FlowDefinition.from(Map.of("schemaVersion", 2, "kind", "flow", "id", "orders", "version", "1.0.0",
                "from", Map.of("adapter", "partner", "connection", "acme/erp/in"), "delivery", Map.of("mode", "at-most-once"),
                "limits", Map.of("maxBodyBytes", 4096),
                "steps", List.of(send("a00001", "acme/erp/rest"), send("a00002", "acme/erp/rest"), send("a00003", "acme/erp/other"))));
        List<String> problems = new ArrayList<>();
        Configuration configuration = NamedChecks.check("pkg", Map.of("orders", def), Map.of(), Secrets.placeholder(),
                Optional.of(new NamedChecks.Pooled("dev", Environment.Snapshot.empty(), List.of())), problems);
        assertEquals(List.of(), problems);
        assertEquals(List.of("in from acme/erp/in", "out a00001 acme/erp/rest", "out a00002 acme/erp/rest", "out a00003 acme/erp/other"),
                configuration.uses().stream().map(u -> u.direction() + " " + u.step() + " " + u.connection()).toList());
    }
}
