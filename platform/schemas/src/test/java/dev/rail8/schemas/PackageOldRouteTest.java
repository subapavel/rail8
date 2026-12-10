package dev.rail8.schemas;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import static dev.rail8.schemas.PackageTest.PACKAGE;
import static dev.rail8.schemas.PackageTest.write;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A {@code route} with {@code prop}, a router that sets a prop, is told {@link Package#ROUTE_PROP_GONE} once, at its {@code prop},
 * wherever it stands, and nothing else from inside it, however wrong its routes are against today's schema.
 */
class PackageOldRouteTest {

    static final String OLD_ROUTE = "{ type: route, id: %s, prop: PARTNER, routes: [ { when: /a, set: x }, { when: /b, set: y } ], otherwise: z, retryable: true }";

    static List<String> problems(Path dir, String flow) throws IOException {
        write(dir, "package.yaml", PACKAGE);
        write(dir, "flows/invoices.yaml", """
                schemaVersion: 1
                kind: flow
                title: Invoices
                id: invoices
                version: 1.0.0
                from: { endpoint: in }
                delivery: { mode: sync }
                limits: { maxBodyBytes: 1024 }
                """ + flow);
        return Package.load(dir).problems();
    }

    @Test
    void anOldRouteAmongTheStepsIsToldOnceAtItsProp(@TempDir Path dir) throws IOException {
        List<String> found = problems(dir, "steps:\n  - { type: xslt, id: a00001, stylesheet: none }\n  - " + OLD_ROUTE.formatted("a00002") + "\n");
        assertEquals(List.of("flows/invoices.yaml at '/steps/1/prop': " + Package.ROUTE_PROP_GONE), within(found, "/steps/1"));
    }

    @Test
    void anOldRouteInAProcessABranchAndABranchInAProcessIsEachToldOnce(@TempDir Path dir) throws IOException {
        String branch = "{ type: route, id: r%s, routes: [ { id: w%s, when: /c, steps: [ " + OLD_ROUTE + " ] } ], otherwise: { id: w%s, steps: [ " + OLD_ROUTE + " ] } }";
        List<String> found = problems(dir, """
                steps:
                  - %s
                  - %s
                  - { type: process, id: a00004, process: enrich }
                processes:
                  enrich:
                    steps:
                      - %s
                      - %s
                """.formatted(OLD_ROUTE.formatted("a00001"), branch.formatted("00001", "00001", "a00002", "00002", "a00003"),
                OLD_ROUTE.formatted("a00005"), branch.formatted("00002", "00003", "a00006", "00004", "a00007")));
        List<String> places = List.of("/steps/0", "/steps/1/routes/0/steps/0", "/steps/1/otherwise/steps/0",
                "/processes/enrich/steps/0", "/processes/enrich/steps/1/routes/0/steps/0", "/processes/enrich/steps/1/otherwise/steps/0");
        assertEquals(places.stream().map(at -> "flows/invoices.yaml at '" + at + "/prop': " + Package.ROUTE_PROP_GONE).toList(),
                found.stream().filter(p -> p.endsWith(Package.ROUTE_PROP_GONE)).toList(), "once for each, in document order");
        for (String at : places) {
            assertEquals(List.of("flows/invoices.yaml at '" + at + "/prop': " + Package.ROUTE_PROP_GONE), within(found, at), "nothing else from inside " + at);
        }
    }

    @Test
    void anotherProblemOfTheFlowIsStillTold(@TempDir Path dir) throws IOException {
        List<String> found = problems(dir, "steps:\n  - " + OLD_ROUTE.formatted("a00001") + "\n  - { type: xslt, id: a00002 }\n");
        assertEquals(List.of("flows/invoices.yaml at '/steps/0/prop': " + Package.ROUTE_PROP_GONE), within(found, "/steps/0"));
        assertTrue(within(found, "/steps/1").stream().anyMatch(p -> p.contains("\"stylesheet\"")), found.toString());
    }

    /** The problems of {@code flows/invoices.yaml} at the pointer {@code at} or under it. */
    private static List<String> within(List<String> problems, String at) {
        String prefix = "flows/invoices.yaml at '";
        return problems.stream().filter(p -> p.startsWith(prefix + at + "'") || p.startsWith(prefix + at + "/")).toList();
    }
}
