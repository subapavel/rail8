package dev.rail8.schemas;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A step's id: required, of 6 characters, a to z and 0 to 9, the first a letter. Its name: optional text for people, as a
 * flow's title is, with no space at either end. Without a name, a problem line names the step as the flow names it when it
 * loads: after its type, a process call after the process it calls.
 */
class FlowStepNamesSchemaTest {

    /** The cases of the default name that core's loading follows too: each a step entry and its name. */
    static final Path SHARED_CASES = Path.of("src", "test", "resources", "step-names.json");

    @Test
    void aStepAndACallMayHaveNoName() {
        Schemas.Report r = FlowProcessesSchemaTest.flowWith("[{ type: xsd, id: a00001, schema: flows/invoice.xsd }, { type: process, id: a00002, process: enrich }]",
                "{ enrich: { steps: [{ type: xslt, id: a00003, stylesheet: flows/enrich.xsl }, { type: to, id: a00004, name: out, endpoint: partner }] } }");
        assertTrue(r.valid(), r.toString());
    }

    @Test
    void aNameIsTextForPeopleAndMayRepeat() {
        Schemas.Report r = FlowProcessesSchemaTest.flowWith("[{ type: to, id: a00001, name: ingress, endpoint: partner },"
                + " { type: to, id: a00002, name: 'Send to ERP / Přijato', endpoint: partner }, { type: process, id: a00003, name: ingress, process: p }]",
                "{ p: { steps: [{ type: to, id: a00004, name: 'Send to ERP / Přijato', endpoint: partner }] } }");
        assertTrue(r.valid(), r.toString());
    }

    @Test
    void aNameWithASpaceAtAnEndOrOver100CharactersIsRefused() {
        for (String name : List.of("' Send'", "'Send '", "x".repeat(101))) {
            Schemas.Report r = FlowProcessesSchemaTest.flowWith("[{ type: to, id: a00001, name: " + name + ", endpoint: partner }]", "{}");
            assertTrue(r.problems().stream().anyMatch(p -> p.path().equals("/steps/0/name")), name + ": " + r);
        }
    }

    @Test
    void everyStepAndCallHasAnIdOfItsForm() {
        Schemas.Report none = FlowProcessesSchemaTest.flowWith("[{ type: process, process: p }]", "{ p: { steps: [{ type: to, endpoint: partner }] } }");
        assertTrue(none.problems().stream().anyMatch(p -> p.path().equals("/steps/0") && p.message().contains("\"id\"")), none.toString());
        assertTrue(none.problems().stream().anyMatch(p -> p.path().equals("/processes/p/steps/0") && p.message().contains("\"id\"")), none.toString());
        for (String id : List.of("A00001", "1a0000", "a0000", "a000001", "a-0001")) {
            Schemas.Report r = FlowProcessesSchemaTest.flowWith("[{ type: to, id: '" + id + "', endpoint: partner }]", "{}");
            assertTrue(r.problems().stream().anyMatch(p -> p.path().equals("/steps/0/id")), id + ": " + r);
        }
    }

    @Test
    void aProblemLineNamesAnUnnamedStepAsTheSharedCasesDo() throws IOException {
        JsonArray cases = new JsonArray(Files.readString(SHARED_CASES));
        assertTrue(cases.size() >= 4, "the shared cases are read: " + cases);
        for (Object c : cases) {
            JsonObject one = (JsonObject) c;
            Package.WrittenStep step = new Package.WrittenStep(Optional.empty(), one.getJsonObject("step"));
            assertEquals("step '" + one.getString("name") + "'", step.label(), one.encode());
            assertEquals("process 'p' step '" + one.getString("name") + "'", new Package.WrittenStep(Optional.of("p"), one.getJsonObject("step")).label());
        }
    }
}
