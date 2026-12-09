package dev.rail8.runtime.text;

import dev.rail8.api.StepConfig;
import dev.rail8.core.flow.FlowDefinition;
import dev.rail8.runtime.deploy.StepLabels;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * A step's chain as the admin API serves it and the step labels document stores it: a call names the process it calls; a way
 * of a router is {@code {"name", "way"}}, with {@code "when"}, its cut condition, when it has no name; the chain reads back
 * as {@link StepConfig#label()} reads the step.
 */
class StepChainsTest {

    static Map<String, Object> step(String id, String type, Object... options) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("type", type);
        s.put("id", id);
        for (int i = 0; i < options.length; i += 2) s.put((String) options[i], options[i + 1]);
        return s;
    }

    static FlowDefinition flow(List<?> steps, Map<String, ?> processes) {
        Map<String, Object> doc = new HashMap<>(Map.of("schemaVersion", 1, "kind", "flow", "id", "f", "version", "1.0.0", "from", Map.of("endpoint", "in"),
                "delivery", Map.of("mode", "sync"), "limits", Map.of("maxBodyBytes", 4096), "steps", steps));
        if (processes != null) doc.put("processes", processes);
        return FlowDefinition.from(doc);
    }

    /** a plain step, a call of p (its step b00001), and router R with an unnamed way, a named way and an unnamed otherwise. */
    static final FlowDefinition WAYS = flow(List.of(
            step("a00001", "xslt", "stylesheet", "x.xsl"),
            step("c00001", "process", "process", "p"),
            step("r00001", "route", "name", "R", "routes", List.of(
                    Map.of("id", "w00001", "when", "cur = 'x'\n  and 1", "steps", List.of(step("a00002", "xslt", "stylesheet", "x.xsl"))),
                    Map.of("id", "w00002", "name", "Domestic", "when", "cur = 'y'", "steps", List.of(step("a00003", "xslt", "stylesheet", "x.xsl")))),
                    "otherwise", Map.of("id", "w00003", "steps", List.of(step("a00004", "xslt", "stylesheet", "x.xsl"))))),
            Map.of("p", Map.of("steps", List.of(step("b00001", "xslt", "name", "Map", "stylesheet", "x.xsl")))));

    static StepConfig at(FlowDefinition f, String path) {
        return f.steps().stream().filter(s -> s.path().equals(path)).findFirst().orElseThrow();
    }

    @Test
    void aWayIsItsNameAndWayAndAnUnnamedWayAlsoItsCutCondition() {
        JsonObject router = new JsonObject().put("name", "R").put("type", "route");
        JsonObject xslt = new JsonObject().putNull("name").put("type", "xslt");
        assertEquals(new JsonArray().add(xslt), StepChains.of(at(WAYS, "a00001")));
        assertEquals(new JsonArray().add(new JsonObject().putNull("name").put("type", "process").put("process", "p")).add(new JsonObject().put("name", "Map").put("type", "xslt")),
                StepChains.of(at(WAYS, "c00001/b00001")));
        assertEquals(new JsonArray().add(router).add(new JsonObject().putNull("name").put("way", "when").put("when", "cur = 'x' and 1")).add(xslt),
                StepChains.of(at(WAYS, "a00002")));
        assertEquals(new JsonArray().add(router).add(new JsonObject().put("name", "Domestic").put("way", "when")).add(xslt), StepChains.of(at(WAYS, "a00003")));
        assertEquals(new JsonArray().add(router).add(new JsonObject().putNull("name").put("way", "otherwise")).add(xslt), StepChains.of(at(WAYS, "a00004")),
                "Otherwise is never stored");
        for (String path : List.of("a00002", "a00003", "a00004")) {
            JsonObject way = StepChains.of(at(WAYS, path)).getJsonObject(1);
            assertFalse(way.containsKey("process") || way.containsKey("type"), "a way element names no process and no type: " + way);
        }
    }

    @Test
    void aChainReadsAsTheStepsLabel() {
        for (StepConfig step : WAYS.steps()) assertEquals(step.label(), StepChains.label(StepChains.of(step)), step.path());
        assertEquals("R › cur = 'x' and 1 › xslt", StepChains.label(StepChains.of(at(WAYS, "a00002"))));
        assertEquals("R › Otherwise › xslt", StepChains.label(StepChains.of(at(WAYS, "a00004"))));
    }

    @Test
    void theDocumentOfAFlowWithWaysHasAChainForEachStepAndEachWayAndAFlowWithoutWaysTheSameAsBefore() {
        JsonObject router = new JsonObject().put("name", "R").put("type", "route");
        JsonObject xslt = new JsonObject().putNull("name").put("type", "xslt");
        JsonObject unnamed = new JsonObject().putNull("name").put("way", "when").put("when", "cur = 'x' and 1");
        JsonObject domestic = new JsonObject().put("name", "Domestic").put("way", "when");
        JsonObject otherwise = new JsonObject().putNull("name").put("way", "otherwise");
        assertEquals(new JsonObject()
                .put("a00001", new JsonArray().add(xslt))
                .put("c00001/b00001", new JsonArray().add(new JsonObject().putNull("name").put("type", "process").put("process", "p")).add(new JsonObject().put("name", "Map").put("type", "xslt")))
                .put("r00001", new JsonArray().add(router))
                .put("w00001", new JsonArray().add(router).add(unnamed))
                .put("a00002", new JsonArray().add(router).add(unnamed).add(xslt))
                .put("w00002", new JsonArray().add(router).add(domestic))
                .put("a00003", new JsonArray().add(router).add(domestic).add(xslt))
                .put("w00003", new JsonArray().add(router).add(otherwise))
                .put("a00004", new JsonArray().add(router).add(otherwise).add(xslt)),
                StepLabels.of(WAYS, "c1").labels(), "each way's path names the router and the way: the chain its decision's row is read by");

        FlowDefinition called = flow(List.of(step("c00001", "process", "process", "p"), step("c00002", "process", "name", "Again", "process", "p")),
                Map.of("p", Map.of("steps", List.of(step("r00001", "route", "routes", List.of(Map.of("id", "w00001", "name", "A", "when", "x", "steps", List.of())))))));
        JsonObject route = new JsonObject().putNull("name").put("type", "route");
        JsonObject a = new JsonObject().put("name", "A").put("way", "when");
        assertEquals(new JsonObject()
                .put("c00001/r00001", new JsonArray().add(new JsonObject().putNull("name").put("type", "process").put("process", "p")).add(route))
                .put("c00001/w00001", new JsonArray().add(new JsonObject().putNull("name").put("type", "process").put("process", "p")).add(route).add(a))
                .put("c00002/r00001", new JsonArray().add(new JsonObject().put("name", "Again").put("type", "process").put("process", "p")).add(route))
                .put("c00002/w00001", new JsonArray().add(new JsonObject().put("name", "Again").put("type", "process").put("process", "p")).add(route).add(a)),
                StepLabels.of(called, "c1").labels(), "a router in a process called twice: a way path under each call");

        FlowDefinition plain = flow(List.of(step("a00001", "xslt", "name", "Map", "stylesheet", "x.xsl"), step("c00001", "process", "process", "p")),
                Map.of("p", Map.of("steps", List.of(step("b00001", "to", "endpoint", "out")))));
        assertEquals(new JsonObject()
                .put("a00001", new JsonArray().add(new JsonObject().put("name", "Map").put("type", "xslt")))
                .put("c00001/b00001", new JsonArray().add(new JsonObject().putNull("name").put("type", "process").put("process", "p")).add(new JsonObject().putNull("name").put("type", "to"))),
                StepLabels.of(plain, "c1").labels());
    }
}
