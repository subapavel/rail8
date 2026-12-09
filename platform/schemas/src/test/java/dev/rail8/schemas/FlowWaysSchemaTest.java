package dev.rail8.schemas;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The two forms of {@code route}: with {@code prop}, the routes set the prop; without it, the routes are ways, each with an id,
 * an optional name, its {@code when} and its steps, and the {@code otherwise} is a way without {@code when}. The forms do not
 * mix, a router of ways takes no {@code retryable}, and it holds 1 to 64 ways.
 */
class FlowWaysSchemaTest {

    static Schemas.Report flowWith(String steps) {
        return Schemas.FLOW.validate(Documents.yaml("""
                schemaVersion: 1
                kind: flow
                title: Orders
                id: orders
                version: 1.0.0
                from: { endpoint: http-in }
                delivery: { mode: sync }
                limits: { maxBodyBytes: 1024 }
                steps: %s
                """.formatted(steps)));
    }

    static String ways(int count) {
        return IntStream.range(0, count).mapToObj(i -> "{ id: w%05d, when: /a, steps: [] }".formatted(i)).collect(Collectors.joining(", ", "[", "]"));
    }

    @Test
    void aRouterWithoutPropHoldsWaysWithTheirStepsAndAnOtherwise() {
        Schemas.Report r = flowWith("""
                [{ type: route, id: r00001, name: By currency, routes: [
                     { id: w00001, name: Domestic, when: "/Invoice/Currency = 'CZK'", steps: [{ type: xslt, id: a00001, stylesheet: maps/d.xsl }, { type: to, id: a00002, endpoint: erp }] },
                     { id: w00002, when: "/Invoice/Currency = 'EUR'", steps: [] }],
                   otherwise: { id: w00003, name: Other, steps: [{ type: route, id: r00002, routes: [{ id: w00004, when: /b, steps: [] }] }] } },
                 { type: to, id: a00003, endpoint: archive }]""");
        assertTrue(r.valid(), r.toString());
        assertTrue(flowWith("[{ type: route, id: r00001, routes: " + ways(64) + " }]").valid(), "64 ways");
    }

    @Test
    void aRouterWithPropIsAsBefore() {
        Schemas.Report r = flowWith("[{ type: route, id: r00001, prop: P, routes: [{ when: /a, set: x }], otherwise: y, retryable: true }]");
        assertTrue(r.valid(), r.toString());
    }

    @ParameterizedTest(name = "{0} at {2}")
    @CsvSource(delimiter = '|', value = {
            "a set in a way|[{ type: route, id: r00001, routes: [{ id: w00001, when: /a, set: x, steps: [] }] }]|/steps/0/routes/0",
            "steps in a route with prop|[{ type: route, id: r00001, prop: P, routes: [{ when: /a, set: x, steps: [] }] }]|/steps/0/routes/0",
            "a way as the otherwise of a route with prop|[{ type: route, id: r00001, prop: P, routes: [{ when: /a, set: x }], otherwise: { id: w00001, steps: [] } }]|/steps/0/otherwise",
            "a value as the otherwise of a router of ways|[{ type: route, id: r00001, routes: [{ id: w00001, when: /a, steps: [] }], otherwise: y }]|/steps/0/otherwise",
            "retryable on a router of ways|[{ type: route, id: r00001, retryable: false, routes: [{ id: w00001, when: /a, steps: [] }] }]|/steps/0",
            "no way|[{ type: route, id: r00001, routes: [] }]|/steps/0/routes",
            "a way without its condition|[{ type: route, id: r00001, routes: [{ id: w00001, steps: [] }] }]|/steps/0/routes/0",
            "a way with an empty condition|[{ type: route, id: r00001, routes: [{ id: w00001, when: '', steps: [] }] }]|/steps/0/routes/0/when",
            "a way without steps|[{ type: route, id: r00001, routes: [{ id: w00001, when: /a }] }]|/steps/0/routes/0",
            "a way without its id|[{ type: route, id: r00001, routes: [{ when: /a, steps: [] }] }]|/steps/0/routes/0",
            "a way id of the wrong form|[{ type: route, id: r00001, routes: [{ id: W1, when: /a, steps: [] }] }]|/steps/0/routes/0/id",
            "a way name that ends with a space|[{ type: route, id: r00001, routes: [{ id: w00001, name: 'Bad ', when: /a, steps: [] }] }]|/steps/0/routes/0/name",
            "an onError in a way|[{ type: route, id: r00001, routes: [{ id: w00001, when: /a, steps: [], onError: [] }] }]|/steps/0/routes/0",
            "a condition on the otherwise|[{ type: route, id: r00001, routes: [{ id: w00001, when: /a, steps: [] }], otherwise: { id: w00002, when: /b, steps: [] } }]|/steps/0/otherwise",
            "a step in a way missing its option|[{ type: route, id: r00001, routes: [{ id: w00001, when: /a, steps: [{ type: xslt, id: a00001 }] }] }]|/steps/0/routes/0/steps/0",
    })
    void aRouterOfTheWrongShapeIsRefusedAtItsPath(String what, String steps, String path) {
        Schemas.Report r = flowWith(steps);
        assertFalse(r.valid(), what + " must be invalid");
        assertTrue(r.problems().stream().anyMatch(p -> p.path().equals(path)), what + ": a problem at " + path + ", got " + r);
    }

    /** A send step inside a way, in a way of a nested router, and in the otherwise is checked as at the flow's top, in each schemaVersion. */
    @ParameterizedTest(name = "schemaVersion {0}: {1} at {3}")
    @CsvSource(delimiter = '|', value = {
            "1|a send without its endpoint in a way|{ type: route, id: r00001, routes: [{ id: w00001, when: /a, steps: [{ type: to, id: a00001 }] }] }|/steps/0/routes/0/steps/0",
            "1|a send without its endpoint in the otherwise|{ type: route, id: r00001, routes: [{ id: w00001, when: /a, steps: [] }], otherwise: { id: w00002, steps: [{ type: to, id: a00001 }] } }|/steps/0/otherwise/steps/0",
            "1|a send naming an adapter in a way|{ type: route, id: r00001, routes: [{ id: w00001, when: /a, steps: [{ type: to, id: a00001, adapter: http }] }] }|/steps/0/routes/0/steps/0",
            "2|a send without its adapter in a way|{ type: route, id: r00001, routes: [{ id: w00001, when: /a, steps: [{ type: to, id: a00001, endpoint: partner }] }] }|/steps/0/routes/0/steps/0",
            "2|a send without its adapter in a nested router's way|{ type: route, id: r00001, routes: [{ id: w00001, when: /a, steps: [{ type: route, id: r00002, routes: [{ id: w00002, when: /b, steps: [{ type: to, id: a00001 }] }] }] }] }|/steps/0/routes/0/steps/0/routes/0/steps/0",
            "2|a send without its adapter in the otherwise|{ type: route, id: r00001, routes: [{ id: w00001, when: /a, steps: [] }], otherwise: { id: w00002, steps: [{ type: to, id: a00001 }] } }|/steps/0/otherwise/steps/0",
    })
    void aSendInAWayIsCheckedAsItsFlowsSendsAre(int version, String what, String step, String path) {
        String from = version == 1 ? "{ endpoint: http-in }" : "{ adapter: http }";
        Schemas.Report r = Schemas.FLOW.validate(Documents.yaml("""
                schemaVersion: %d
                kind: flow
                title: Orders
                id: orders
                version: 1.0.0
                from: %s
                delivery: { mode: sync }
                limits: { maxBodyBytes: 1024 }
                steps: [ %s ]
                """.formatted(version, from, step)));
        assertFalse(r.valid(), what + " must be invalid");
        assertTrue(r.problems().stream().anyMatch(p -> p.path().equals(path)), what + ": a problem at " + path + ", got " + r);
    }

    @Test
    void aRouterHoldsAtMost64Ways() {
        Schemas.Report r = flowWith("[{ type: route, id: r00001, routes: " + ways(65) + " }]");
        assertFalse(r.valid());
        assertTrue(r.problems().stream().anyMatch(p -> p.path().equals("/steps/0/routes")), r.toString());
    }
}
