package dev.rail8.core.flow;

import dev.rail8.api.StepConfig;
import dev.rail8.api.StepConfig.Label;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every step of a flow file carries its own id, unique in the file; its name is a free label for people. The run's path of a
 * step is the ids from the outermost call to it, and its labels are the chain the path names.
 */
class FlowDefinitionStepIdsTest {

    static Map<String, Object> entry(String id, String type, Object... options) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("type", type);
        if (id != null) s.put("id", id);
        for (int i = 0; i < options.length; i += 2) s.put((String) options[i], options[i + 1]);
        return s;
    }

    static Map<String, Object> flow(List<?> steps, Map<String, ?> processes) {
        Map<String, Object> doc = new HashMap<>(FlowDefinitionTest.demo());
        doc.put("steps", steps);
        if (processes != null) doc.put("processes", processes);
        return doc;
    }

    static Map<String, Object> block(Object... steps) {
        return Map.of("steps", List.of(steps));
    }

    static String refusal(Map<String, Object> doc) {
        return assertThrows(IllegalArgumentException.class, () -> FlowDefinition.from(doc)).getMessage();
    }

    static Label label(String name, String type) {
        return new Label(Optional.ofNullable(name), type, Optional.empty());
    }

    static Label call(String name, String process) {
        return new Label(Optional.ofNullable(name), FlowDefinition.PROCESS, Optional.of(process));
    }

    @Test
    void thePathIsTheIdsFromTheOutermostCallAndTheLabelsAreTheChainItNames() {
        FlowDefinition f = FlowDefinition.from(flow(
                List.of(entry("k3f9x2", "xsd", "schema", "flows/invoice.xsd"),
                        entry("m8q1ab", "process", "name", "Enrich customer", "process", "enrichOrder"),
                        entry("p0p0p0", "process", "process", "enrichOrder"),
                        entry("z9z9z9", "to", "name", "Send to the partner", "endpoint", "partner-out")),
                Map.of("enrichOrder", block(entry("q81mzc", "extractKey", "key", "orderId", "xpath", "/Order/Id"),
                        entry("r2d2c3", "xslt", "name", "Add region", "stylesheet", "e.xsl")))));

        List<StepConfig> steps = f.steps();
        assertEquals(List.of("k3f9x2", "m8q1ab/q81mzc", "m8q1ab/r2d2c3", "p0p0p0/q81mzc", "p0p0p0/r2d2c3", "z9z9z9"),
                steps.stream().map(StepConfig::path).toList(), "a process called twice gives one path per call");
        assertEquals(List.of(label(null, "xsd")), steps.get(0).labels());
        assertEquals(List.of(call("Enrich customer", "enrichOrder"), label("Add region", "xslt")), steps.get(2).labels());
        assertEquals(List.of(call(null, "enrichOrder"), label(null, "extractKey")), steps.get(3).labels());
        assertEquals(List.of("xsd", "Enrich customer/extractKey", "Enrich customer/Add region", "enrichOrder/extractKey",
                "enrichOrder/Add region", "Send to the partner"), steps.stream().map(StepConfig::name).toList(),
                "the history's interim name: each label's name, else the process a call calls, else the type");
        assertEquals(Map.of("schema", "flows/invoice.xsd"), steps.getFirst().config(), "the id is no option of the step");
    }

    @Test
    void aStepWithoutAnIdIsRefusedAtItsPlaceWithItsLabel() {
        String main = refusal(flow(List.of(entry("k3f9x2", "to", "endpoint", "a"), entry(null, "to", "name", "Archive", "endpoint", "b")), null));
        assertTrue(main.startsWith("steps[1] ('Archive') has no id; flows get their ids from the editor"), main);

        String inner = refusal(flow(List.of(entry("k3f9x2", "process", "process", "p")), Map.of("p", block(entry(null, "xslt", "stylesheet", "a.xsl")))));
        assertTrue(inner.startsWith("processes.p.steps[0] ('xslt') has no id"), inner);

        String aCall = refusal(flow(List.of(entry(null, "process", "process", "p")), Map.of("p", block(entry("k3f9x2", "to", "endpoint", "a")))));
        assertTrue(aCall.startsWith("steps[0] ('p') has no id"), "a call carries an id too: " + aCall);
    }

    @Test
    void anIdOfAnotherFormIsRefused() {
        for (Object bad : List.of("K3F9X2", "3kf9x2", "k3f9x", "k3f9x2a", "k3f-x2", 123456, true)) {
            String refused = refusal(flow(List.of(entry(null, "to", "id", bad, "endpoint", "a")), null));
            assertTrue(refused.startsWith("steps[0].id") && refused.contains("6 characters"), bad + ": " + refused);
        }
    }

    @Test
    void anIdTwiceInTheFileIsRefusedNamingBothPlacesAcrossTheMainLineAndTheProcesses() {
        String same = refusal(flow(List.of(entry("k3f9x2", "to", "name", "First", "endpoint", "a"), entry("k3f9x2", "to", "name", "Second", "endpoint", "b")), null));
        assertTrue(same.contains("steps[0]") && same.contains("steps[1]") && same.contains("'First'") && same.contains("'Second'")
                && same.contains("'k3f9x2'"), same);

        String across = refusal(flow(List.of(entry("k3f9x2", "process", "process", "p")), Map.of("p", block(entry("k3f9x2", "to", "endpoint", "a")))));
        assertTrue(across.contains("steps[0]") && across.contains("processes.p.steps[0]"), across);

        String twoProcesses = refusal(flow(List.of(entry("a00001", "process", "process", "p"), entry("a00002", "process", "process", "q")),
                Map.of("p", block(entry("b00001", "to", "endpoint", "a")), "q", block(entry("b00001", "to", "endpoint", "b")))));
        assertTrue(twoProcesses.contains("processes.p.steps[0]") && twoProcesses.contains("processes.q.steps[0]"), twoProcesses);
    }

    @Test
    void namesAreFreeTextNeitherUniqueNorReservedAndFollowTheTitleRule() {
        FlowDefinition f = FlowDefinition.from(flow(List.of(
                entry("a00001", "to", "name", "Send", "endpoint", "a"),
                entry("a00002", "to", "name", "Send", "endpoint", "b"),
                entry("a00003", "to", "endpoint", "c"),
                entry("a00004", "to", "endpoint", "d"),
                entry("a00005", "to", "name", "ingress", "endpoint", "e"),
                entry("a00006", "to", "name", "Faktura / Účet – přijatá", "endpoint", "f"),
                entry("a00007", "to", "name", "x".repeat(100), "endpoint", "g")), null));
        assertEquals(List.of("Send", "Send", "to", "to", "ingress", "Faktura / Účet – přijatá", "x".repeat(100)),
                f.steps().stream().map(StepConfig::name).toList());

        for (String bad : List.of("", " Send", "Send ", "x".repeat(101), "Se\u0000nd", "Se​nd")) {
            String refused = refusal(flow(List.of(entry("a00001", "to", "name", bad, "endpoint", "a")), null));
            assertTrue(refused.startsWith("steps[0].name"), "'" + bad + "': " + refused);
        }
        assertTrue(refusal(flow(List.of(entry("a00001", "to", "name", 7, "endpoint", "a")), null)).startsWith("steps[0].name"), "a name is text");
    }

    @Test
    void aCallTakesItsIdBesideTypeNameAndProcess() {
        FlowDefinition f = FlowDefinition.from(flow(List.of(entry("a00001", "process", "name", "Enrich", "process", "p")),
                Map.of("p", block(entry("a00002", "to", "endpoint", "a")))));
        assertEquals("a00001/a00002", f.steps().getFirst().path());
        String refused = refusal(flow(List.of(entry("a00001", "process", "process", "p", "retryable", true)), Map.of("p", block(entry("a00002", "to", "endpoint", "a")))));
        assertTrue(refused.contains("takes only type, id, name and process"), refused);
    }
}
