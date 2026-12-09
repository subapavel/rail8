package dev.rail8.cli;

import dev.rail8.cli.CliRuns.Ran;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import static dev.rail8.cli.MigrateCommandTest.BEFORE;
import static dev.rail8.cli.MigrateCommandTest.yaml;
import static org.junit.jupiter.api.Assertions.assertEquals;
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

    private Ran run(Path pkg) {
        return CliRuns.run("migrate", pkg.toString(), "--config", work.resolve("config").toString());
    }
}
