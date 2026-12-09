package dev.rail8.cli;

import dev.rail8.cli.CliRuns.Ran;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static dev.rail8.cli.MigrateCommandTest.BEFORE;
import static dev.rail8.cli.MigrateCommandTest.yaml;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code rail8 migrate} on a flow whose sends stand inside the ways of a router with branches (a {@code route} without
 * {@code prop}): each is read and rewritten as a send in the flow's own steps is, and a step or way in a way counts for the ids.
 */
class MigrateWaysTest {

    @TempDir Path work;

    /** The demo before systems, with {@code order-partner}'s steps replaced by {@code steps} and an endpoint {@code partner-extra} only that flow may name. */
    Path pkg(String steps) throws IOException {
        Path pkg = CliRuns.copy(BEFORE, work.resolve("demo"));
        Files.writeString(pkg.resolve("endpoints/partner-extra.yaml"), Files.readString(pkg.resolve("endpoints/partner-foreign.yaml"))
                .replace("id: partner-foreign", "id: partner-extra").replace("echo-foreign", "echo-extra"));
        Path flow = pkg.resolve("flows/order-partner.yaml");
        String text = Files.readString(flow);
        Files.writeString(flow, text.substring(0, text.indexOf("steps:\n")) + steps);
        return pkg;
    }

    static final String ROUTER = """
            steps:
              - type: route
                id: r00001
                name: By country
                routes:
                  - id: w00001
                    when: "/Order/Country = 'CZ'"
                    steps:
                      - type: to
                        id: a00001
                        name: domestic
                        endpoint: partner-domestic
                otherwise:
                  id: w00002
                  steps:
                    - type: to
                      id: a00002
                      name: extra
                      endpoint: partner-extra
            """;

    @Test
    void aSendInAWayIsMovedAndItsEndpointSplit() throws IOException {
        Path pkg = pkg(ROUTER);

        Ran ran = run(pkg);

        assertEquals(0, ran.exit(), ran.toString());
        Map<String, Object> flow = yaml(pkg.resolve("flows/order-partner.yaml"));
        assertEquals(2, flow.get("schemaVersion"));
        Map<?, ?> router = (Map<?, ?>) ((List<?>) flow.get("steps")).getFirst();
        Map<?, ?> otherwise = (Map<?, ?>) router.get("otherwise");
        assertEquals(Map.of("type", "to", "id", "a00002", "name", "extra", "adapter", "http", "connection", "partner-extra/http", "maxReplyBytes", 1048576),
                ((List<?>) otherwise.get("steps")).getFirst(), "the send in the otherwise names its connection");
        Map<?, ?> way = (Map<?, ?>) ((List<?>) router.get("routes")).getFirst();
        assertEquals("partner-domestic/http", ((Map<?, ?>) ((List<?>) way.get("steps")).getFirst()).get("connection"));
        assertEquals(Map.of("url", "http://localhost:8090/echo-extra"), yaml(work.resolve("config/base/connection/partner-extra/http.yaml")).get("values"),
                "an endpoint named only in a way gets its connection");
        assertEquals(0, CliRuns.run("validate", pkg.toString()).exit());
    }

    @Test
    void aSendInAWayThatChoosesItsReceiverByAPropKeepsTheFlowAtSchemaVersion1() throws IOException {
        Path pkg = pkg(ROUTER.replace("endpoint: partner-extra", "byProp: PARTNER\n          endpoints: { a: partner-extra }"));
        String before = Files.readString(pkg.resolve("flows/order-partner.yaml"));

        Ran ran = run(pkg);

        assertEquals(0, ran.exit(), ran.toString());
        assertEquals(before, Files.readString(pkg.resolve("flows/order-partner.yaml")), "kept as it was");
        assertTrue(ran.out().contains("flows/order-partner.yaml"), "the output names the flow it kept: " + ran);
    }

    @Test
    void aStepOrWayInARouterGetsAnIdAndTheIdsOfWaysAndTheirStepsAreTaken() {
        String text = """
                steps:
                  - type: route
                    routes:
                      - id: aaaaab
                        when: /a
                        steps: [ { type: xsd, id: aaaaac }, { type: to } ]
                    otherwise: { steps: [] }
                  - { type: route, id: bbbbbb, prop: P, routes: [ { when: /b, set: b } ] }
                """;
        Iterator<Integer> draws = List.of(0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 2, 0, 0, 0, 0, 0, 3, 0, 0, 0, 0, 0, 4, 0, 0, 0, 0, 0, 5).iterator();

        String given = Migrate.withIds(text, bound -> draws.next());

        assertEquals("""
                steps:
                  - type: route
                    id: aaaaad
                    routes:
                      - id: aaaaab
                        when: /a
                        steps: [ { type: xsd, id: aaaaac }, { type: to, id: aaaaae } ]
                    otherwise: { id: aaaaaf, steps: [] }
                  - { type: route, id: bbbbbb, prop: P, routes: [ { when: /b, set: b } ] }
                """, given, "a route with prop holds rules, which take no id");
    }

    /**
     * The cases of the node's flow rules that give the run of a flow without processes, each step of it as
     * {@code <number> <path> <labels>}, numbered as the node numbers them: there a step's path is its id.
     */
    static List<JsonObject> numbered() throws IOException {
        Path file = CliRuns.REPO.resolve("platform/core/src/test/resources/dev/rail8/core/flow/flow-rule-cases.json");
        return new JsonObject(Files.readString(file)).getJsonArray("cases").stream().map(JsonObject.class::cast)
                .filter(c -> c.containsKey("run") && !c.containsKey("processes")).toList();
    }

    /** The paths of a case's run, in the order the node numbers its steps. */
    static List<String> run(JsonObject c) {
        return c.getJsonArray("run").stream().map(line -> ((String) line).split(" ")[1]).toList();
    }

    @Test
    void stepsWithoutIdsGetThemInTheOrderTheNodeNumbersTheSteps() throws IOException {
        List<JsonObject> cases = numbered();
        assertFalse(cases.isEmpty(), "the node's rule cases give runs of flows with ways");
        for (JsonObject c : cases) {
            List<String> run = run(c);
            JsonArray steps = c.getJsonArray("steps");
            JsonArray stripped = steps.copy();
            strip(stripped, Set.copyOf(run));
            int[] drawn = {0};
            // the k-th id drawn is baaaa followed by the k-th character of the ids' alphabet: b, c, d...
            String given = Migrate.withIds(new JsonObject().put("steps", stripped).encodePrettily(), bound -> {
                int at = drawn[0]++ % 6;
                return at == 0 ? 1 : at < 5 ? 0 : drawn[0] / 6;
            });
            Map<String, String> ids = new HashMap<>();
            pair(steps, new JsonObject(new Yaml().<Map<String, Object>>load(given)).getJsonArray("steps"), Set.copyOf(run), ids);
            List<String> expected = new ArrayList<>();
            for (int k = 1; k <= run.size(); k++) expected.add("baaaa" + "abcdefghijklmnopqrstuvwxyz".charAt(k));
            assertEquals(expected, run.stream().map(ids::get).toList(), c.getString("name") + ": the n-th step the node numbers gets the n-th id");
        }
    }

    /** {@code value} with the id of every entry whose id is one of {@code ids} removed, at any depth. */
    private static void strip(Object value, Set<String> ids) {
        if (value instanceof JsonObject o) {
            if (ids.contains(o.getValue("id"))) o.remove("id");
            o.forEach(e -> strip(e.getValue(), ids));
        } else if (value instanceof JsonArray a) {
            a.forEach(v -> strip(v, ids));
        }
    }

    /** Each entry of {@code before} whose id is one of {@code ids}, to the id of the entry at its place in {@code after}. */
    private static void pair(Object before, Object after, Set<String> ids, Map<String, String> to) {
        if (before instanceof JsonObject b && after instanceof JsonObject a) {
            if (ids.contains(b.getValue("id"))) to.put(b.getString("id"), a.getString("id"));
            b.fieldNames().forEach(k -> pair(b.getValue(k), a.getValue(k), ids, to));
        } else if (before instanceof JsonArray b && after instanceof JsonArray a) {
            for (int i = 0; i < b.size(); i++) pair(b.getValue(i), a.getValue(i), ids, to);
        }
    }

    private Ran run(Path pkg) {
        return CliRuns.run("migrate", pkg.toString(), "--config", work.resolve("config").toString());
    }
}
