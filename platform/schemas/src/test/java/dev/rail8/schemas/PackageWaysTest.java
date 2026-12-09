package dev.rail8.schemas;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static dev.rail8.schemas.PackageTest.PACKAGE;
import static dev.rail8.schemas.PackageTest.write;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The steps inside the ways of a router with branches (a {@code route} without {@code prop}) are steps of the package like any
 * other: listed depth first where they stand, their connections mockable, their files checked and named.
 */
class PackageWaysTest {

    /** A schema-valid flow {@code invoices} of {@code schemaVersion: 2} whose only step is a router with the ways {@code routes}. */
    static String flowWithWays(String routes) {
        return """
                schemaVersion: 2
                kind: flow
                title: Invoices
                id: invoices
                version: 1.0.0
                from: { adapter: http, settings: { address: /invoices } }
                delivery: { mode: sync }
                limits: { maxBodyBytes: 1024 }
                steps:
                  - type: route
                    id: r00001
                    name: By currency
                    routes:
                %s
                """.formatted(routes.indent(6).stripTrailing());
    }

    static Package load(Path dir, String routes) throws IOException {
        write(dir, "package.yaml", PACKAGE);
        String flow = flowWithWays(routes);
        assertTrue(Schemas.FLOW.validate(Documents.yaml(flow)).valid(), "fixture: the schema accepts the flow: " + Schemas.FLOW.validate(Documents.yaml(flow)));
        write(dir, "flows/invoices.yaml", flow);
        return Package.load(dir);
    }

    @Test
    void writtenStepsListsARoutersWaysDepthFirstWhereTheRouterStands() {
        JsonObject flow = Documents.yaml("""
                schemaVersion: 2
                steps:
                  - { type: xsd, id: a00001, schema: in.xsd }
                  - type: route
                    id: r00001
                    routes:
                      - id: w00001
                        when: /a
                        steps:
                          - { type: xslt, id: a00002, stylesheet: a.xsl }
                          - type: route
                            id: r00002
                            routes: [ { id: w00002, when: /b, steps: [ { type: xslt, id: a00003, stylesheet: b.xsl } ] } ]
                          - { type: to, id: a00004, adapter: http }
                      - { id: w00003, when: /c, steps: [] }
                    otherwise: { id: w00004, steps: [ { type: to, id: a00005, adapter: http } ] }
                  - { type: route, id: a00006, prop: kind, routes: [ { when: /d, set: d } ] }
                  - { type: process, id: a00007, process: enrich }
                processes:
                  enrich:
                    steps:
                      - type: route
                        id: r00003
                        routes: [ { id: w00005, when: /e, steps: [ { type: to, id: a00008, adapter: http } ] } ]
                """);

        List<String> ids = Package.writtenSteps(flow).stream().map(s -> s.entry().getString("id")).toList();

        assertEquals(List.of("a00001", "r00001", "a00002", "r00002", "a00003", "a00004", "a00005", "a00006", "a00007", "r00003", "a00008"), ids,
                "the router, then each way's steps in turn, the otherwise's last, then the step after it; a route with prop holds no steps");
    }

    /**
     * On each case of the node's flow rules that gives the run of a flow without processes, where a step's path is its id, the
     * steps are listed in the order the node numbers them.
     */
    @Test
    void writtenStepsListsTheStepsInTheOrderTheNodeNumbersThem() throws IOException {
        Path file = Path.of("../core/src/test/resources/dev/rail8/core/flow/flow-rule-cases.json");
        List<JsonObject> cases = new JsonObject(Files.readString(file)).getJsonArray("cases").stream().map(JsonObject.class::cast)
                .filter(c -> c.containsKey("run") && !c.containsKey("processes")).toList();
        assertFalse(cases.isEmpty(), "the node's rule cases give runs of flows with ways");
        for (JsonObject c : cases) {
            List<String> run = c.getJsonArray("run").stream().map(line -> ((String) line).split(" ")[1]).toList();
            JsonObject flow = new JsonObject().put("steps", c.getJsonArray("steps", new JsonArray()));
            assertEquals(run, Package.writtenSteps(flow).stream().map(s -> s.entry().getString("id")).toList(), c.getString("name"));
        }
    }

    @Test
    void aTestMocksAConnectionThatASendInAWayNames(@TempDir Path dir) throws IOException {
        write(dir, "fixtures/ack.xml", "<ack/>");
        write(dir, "flows/invoices.test.yaml", """
                schemaVersion: 2
                kind: test
                flow: invoices
                mocks: { partner/http: { reply: fixtures/ack.xml } }
                cases: [ { name: c, send: fixtures/ack.xml, expect: { sent: { partner/http: { count: 1 } } } } ]
                """);

        Package pkg = load(dir, "- { id: w00001, when: /a, steps: [ { type: to, id: a00001, adapter: http, connection: partner/http } ] }");

        assertEquals(List.of(), pkg.problems(), "the send in the way names the connection the test mocks");
        assertEquals(List.of("partner/http"), Package.connections(pkg.flows().get("invoices")));
    }

    @Test
    void aFileAStepInAWayNamesMustExist(@TempDir Path dir) throws IOException {
        List<String> problems = load(dir, "- { id: w00001, when: /a, steps: [ { type: xslt, id: a00001, name: map, stylesheet: maps/missing.xsl } ] }").problems();

        assertEquals(List.of("flows/invoices.yaml: flow 'invoices' step 'map' stylesheet 'maps/missing.xsl' does not exist"), problems);
    }

    @Test
    void aYamlFileAStepInAWayNamesIsNoMisplacedDocument(@TempDir Path dir) throws IOException {
        write(dir, "maps/shape.yaml", "anything: without a kind\n");

        Package pkg = load(dir, "- { id: w00001, when: /a, steps: [] }\n"
                + "- { id: w00002, when: /b, steps: [ { type: xsd, id: a00001, name: check, schema: maps/shape.yaml } ] }");

        assertEquals(List.of(), pkg.problems(), "a file a step in a way names is that step's file, not a document of no kind");
    }
}
