package dev.rail8.core.flow;

import dev.rail8.api.StepConfig;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A router with branches: a {@code route} without {@code prop} holds ways, each a list of steps run when its condition holds.
 * The definition numbers the steps depth first in file order (the router, then the steps of each way in turn, then the step
 * after the router); a step in a way keeps the path it would have outside one, and its labels name the router and the way.
 * {@link FlowDefinition#ways()} gives each router's ways with their paths, labels, conditions and ranges of numbers.
 */
class FlowDefinitionWaysTest {

    static Map<String, Object> step(String id, String type, Object... options) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("type", type);
        s.put("id", id);
        for (int i = 0; i < options.length; i += 2) s.put((String) options[i], options[i + 1]);
        return s;
    }

    static Map<String, Object> way(String id, String name, String when, Object... steps) {
        Map<String, Object> w = new LinkedHashMap<>();
        w.put("id", id);
        if (name != null) w.put("name", name);
        if (when != null) w.put("when", when);
        w.put("steps", List.of(steps));
        return w;
    }

    static Map<String, Object> router(String id, String name, List<?> ways, Map<String, Object> otherwise) {
        Map<String, Object> r = step(id, "route", "routes", ways);
        if (name != null) r.put("name", name);
        if (otherwise != null) r.put("otherwise", otherwise);
        return r;
    }

    static Map<String, Object> flow(List<?> steps, Map<String, ?> processes) {
        Map<String, Object> doc = new HashMap<>(FlowDefinitionTest.demo());
        doc.remove("partitionBy");
        doc.put("steps", steps);
        if (processes != null) doc.put("processes", processes);
        return doc;
    }

    static String refusal(List<?> steps) {
        return refusal(flow(steps, null));
    }

    static String refusal(Map<String, Object> doc) {
        return assertThrows(IllegalArgumentException.class, () -> FlowDefinition.from(doc)).getMessage();
    }

    /** Each step as {@code <number> <path> <label>}. */
    static List<String> run(FlowDefinition f) {
        List<String> out = new ArrayList<>();
        for (StepConfig s : f.steps()) out.add(s.index() + " " + s.path() + " " + s.label());
        return out;
    }

    static final Map<String, Object> DOMESTIC = way("w00001", "Domestic", "/Invoice/Currency = 'CZK'",
            step("a00003", "xslt", "stylesheet", "maps/domestic.xsl"), step("a00004", "to", "endpoint", "erp"));
    static final Map<String, Object> FOREIGN = way("w00002", null, "/Invoice/Currency != 'CZK'", step("a00005", "to", "endpoint", "partner"));

    @Test
    void theStepsAreNumberedDepthFirstAndAStepInAWayKeepsItsOwnPath() {
        FlowDefinition f = FlowDefinition.from(flow(List.of(
                step("a00001", "validate", "required", "/Invoice"),
                router("r00001", "By currency", List.of(DOMESTIC, FOREIGN), way("w00003", "Other", null, step("a00006", "xslt", "stylesheet", "maps/other.xsl"))),
                step("a00007", "to", "endpoint", "archive")), null));

        assertEquals(List.of(
                "1 a00001 validate",
                "2 r00001 By currency",
                "3 a00003 By currency › Domestic › xslt",
                "4 a00004 By currency › Domestic › to",
                "5 a00005 By currency › /Invoice/Currency != 'CZK' › to",
                "6 a00006 By currency › Other › xslt",
                "7 a00007 to"), run(f));
        assertEquals(Map.of(), f.steps().get(1).config(), "a router with ways holds no nested lists in its config");
        assertEquals(List.of(2), List.copyOf(f.ways().keySet()));
        List<FlowDefinition.Way> ways = f.ways().get(2);
        assertEquals(List.of("w00001", "w00002", "w00003"), ways.stream().map(FlowDefinition.Way::path).toList());
        assertEquals(List.of(3, 5, 6), ways.stream().map(FlowDefinition.Way::first).toList());
        assertEquals(List.of(5, 6, 7), ways.stream().map(FlowDefinition.Way::end).toList(), "each way's numbers run up to the next way's first");
        assertEquals(Optional.of("/Invoice/Currency = 'CZK'"), ways.get(0).when());
        assertEquals(Optional.empty(), ways.get(2).when(), "the otherwise has no condition");
        assertEquals(new StepConfig.Label(Optional.of("Domestic"), "when", Optional.empty()), ways.get(0).labels().getLast());
        assertEquals(new StepConfig.Label(Optional.empty(), "when", Optional.of("/Invoice/Currency != 'CZK'")), ways.get(1).labels().getLast(),
                "an unnamed way's label holds its cut condition, the text that names it");
        assertEquals(new StepConfig.Label(Optional.of("Other"), "otherwise", Optional.empty()), ways.get(2).labels().getLast());
        assertEquals(List.of("By currency", "Domestic"), ways.get(0).labels().stream().map(StepConfig.Label::text).toList(), "a way's chain is calls › router › way");
        assertEquals(Optional.empty(), ways.get(0).cut(), "a named way needs no cut condition");
        assertEquals(Optional.of("/Invoice/Currency != 'CZK'"), ways.get(1).cut());
        assertEquals(Optional.empty(), ways.get(2).cut(), "the otherwise has none");
        assertEquals("By currency//Invoice/Currency != 'CZK'/to", f.steps().get(4).name(), "the step's name, its labels' texts joined by /");
    }

    @Test
    void anUnnamedOtherwiseIsCalledOtherwiseAndANamedWayByItsName() {
        FlowDefinition f = FlowDefinition.from(flow(List.of(router("r00001", "R", List.of(way("w00001", "Domestic", "/a", step("a00001", "xslt", "stylesheet", "x.xsl"))),
                way("w00002", null, null, step("a00002", "xslt", "stylesheet", "y.xsl")))), null));
        assertEquals(List.of("1 r00001 R", "2 a00001 R › Domestic › xslt", "3 a00002 R › Otherwise › xslt"), run(f));
        assertEquals(new StepConfig.Label(Optional.of("Domestic"), "when", Optional.empty()), f.ways().get(1).get(0).labels().getLast(), "a named way: nothing else");
        assertEquals(new StepConfig.Label(Optional.empty(), "otherwise", Optional.of("Otherwise")), f.ways().get(1).get(1).labels().getLast());
        assertEquals("R/Otherwise/xslt", f.steps().get(2).name());
        for (StepConfig s : FlowDefinition.from(FlowDefinitionTest.demo()).steps()) {
            assertEquals(List.of(new StepConfig.Label(s.labels().getLast().name(), s.type(), Optional.empty())), s.labels(), "a flow without ways: labels as before");
        }
    }

    @Test
    void aRefusalInAWayNamesTheRouterAndTheWay() {
        assertTrue(refusal(List.of(router("r00001", "R", List.of(way("w00001", null, "cur = 'x'", Map.of("type", "xslt", "stylesheet", "x.xsl"))), null)))
                .startsWith("steps[0].routes[0].steps[0] ('R › cur = 'x' › xslt') has no id"));
        assertTrue(refusal(List.of(router("r00001", "R", List.of(way("W00001", null, "/a")), null))).startsWith("steps[0].routes[0].id 'W00001' ('R › /a')"));
        assertTrue(refusal(List.of(router("r00001", "R", List.of(way("w00001", null, "/a")), way("w00002", null, null, Map.of("type", "xslt", "stylesheet", "x.xsl")))))
                .startsWith("steps[0].otherwise.steps[0] ('R › Otherwise › xslt') has no id"));
    }

    /** A refusal of a way or of an entry in one names its place, then the chain of the router and the way it lies in. */
    @Test
    void everyRefusalInAWayNamesItsPlaceAndTheChain() {
        Map<String, String> refused = new LinkedHashMap<>();
        refused.put("steps[0].routes[0].steps[0] ('R › Domestic') must be an object", refusal(inDomestic("x")));
        refused.put("steps[0].routes[0].steps[0].type ('R › Domestic') is required", refusal(inDomestic(Map.of("id", "a00001"))));
        refused.put("steps[0].routes[0].steps[0].name ('R › Domestic › xslt') starts or ends with a space",
                refusal(inDomestic(step("a00001", "xslt", "name", "Bad ", "stylesheet", "x.xsl"))));
        refused.put("steps[0].routes[0].steps[0].key 'rail8.x' ('R › Domestic › extractKey') starts with 'rail8.'",
                refusal(inDomestic(step("a00001", "extractKey", "key", "rail8.x", "xpath", "/a"))));
        refused.put("steps[0].routes[0].steps[0] ('R › Domestic › p') runs a process and takes only",
                refusal(flow(inDomestic(step("c00001", "process", "process", "p", "retryable", true)), Map.of("p", Map.of("steps", List.of(step("a00001", "xslt", "stylesheet", "x.xsl")))))));
        refused.put("steps[0].routes[0].steps[0].process 'none' ('R › Domestic › none') names no process", refusal(inDomestic(step("c00001", "process", "process", "none"))));
        Map<String, Object> ends = router("r00002", "Inner", List.of(way("w00003", null, "/c", step("e00003", "end"))), null);
        refused.put("steps[0].routes[0].steps[1] ('R › Domestic › xslt'): no message reaches this step",
                refusal(inDomestic(ends, step("a00001", "xslt", "stylesheet", "x.xsl"))));
        refused.put("steps[0].routes[0].steps ('R › Domestic') must be a list",
                refusal(List.of(router("r00001", "R", List.of(Map.of("id", "w00001", "name", "Domestic", "when", "/a", "steps", "x")), null))));
        refused.put("steps[0].routes[0].when ('R') is required", refusal(List.of(router("r00001", "R", List.of(Map.of("id", "w00001", "steps", List.of())), null))));
        refused.put("steps[0].routes[0].name ('R › /a') starts or ends with a space", refusal(List.of(router("r00001", "R", List.of(way("w00001", "Bad ", "/a")), null))));
        Map<String, Object> callsItself = Map.of("p", Map.of("steps", List.of(router("r00001", "R", List.of(way("w00001", "Domestic", "/a", step("c00002", "process", "process", "p"))), null))));
        refused.put("processes.p.steps[0].routes[0].steps[0].process ('R › Domestic › p'): process 'p' calls itself",
                refusal(flow(List.of(step("c00001", "process", "process", "p")), callsItself)));
        Map<String, Object> propRoute = step("r00002", "route", "prop", "p", "routes", List.of(Map.of("when", "/a", "set", "x", "steps", List.of())));
        refused.put("steps[0].routes[0].steps[0].prop ('R › Domestic › route'): " + FlowDefinition.ROUTE_PROP_GONE, refusal(inDomestic(propRoute)));
        Map<String, Object> wayOtherwise = step("r00002", "route", "prop", "p", "routes", List.of(Map.of("when", "/a", "set", "x")), "otherwise", Map.of("id", "w00002", "steps", List.of()));
        refused.put("steps[0].routes[0].steps[0].prop ('R › Domestic › route'): " + FlowDefinition.ROUTE_PROP_GONE, refusal(inDomestic(wayOtherwise)));
        Map<String, Object> deep = new LinkedHashMap<>();
        for (int i = 1; i < FlowDefinition.MAX_NESTING; i++) deep.put("p" + i, Map.of("steps", List.of(step(String.format("c%05d", i + 1), "process", "process", "p" + (i + 1)))));
        deep.put("p" + FlowDefinition.MAX_NESTING, Map.of("steps", List.of(step("a00001", "xslt", "stylesheet", "x.xsl"))));
        List<Object> calledTwice = List.of(step("c00001", "process", "process", "p1"),
                router("r00001", "R", List.of(way("w00001", "Domestic", "/a", step("c00009", "process", "process", "p1"))), null));
        refused.put("steps[1].routes[0].steps[0].process ('R › Domestic › p1'): processes run inside each other at most", refusal(flow(calledTwice, deep)));
        refused.forEach((expected, refusal) -> assertTrue(refusal.startsWith(expected), "expected \"" + expected + "\" in \"" + refusal + "\""));
    }

    /** A flow of one router {@code R} with one way {@code Domestic} that holds {@code steps}. */
    static List<Object> inDomestic(Object... steps) {
        return List.of(router("r00001", "R", List.of(way("w00001", "Domestic", "/a", steps)), null));
    }

    /**
     * A router with ways takes its conditions' language as the name of one, in text: any other value is refused at its place,
     * with the router's chain.
     */
    @Test
    void theLanguageOfARouterWithWaysIsText() {
        for (Object language : List.of(5, "")) {
            Map<String, Object> r = router("r00001", "R", List.of(way("w00001", null, "/a")), null);
            r.put("language", language);
            assertTrue(refusal(List.of(r)).startsWith("steps[0].language ('R'): "), language + ": " + refusal(List.of(r)));
        }
        Map<String, Object> named = router("r00001", "R", List.of(way("w00001", null, "/a")), null);
        named.put("language", "xpath");
        assertEquals("xpath", FlowDefinition.from(flow(List.of(named), null)).steps().getFirst().config().get("language"));
    }

    @Test
    void noStepMayFollowARouterWhoseEveryWayEndsTheMessage() {
        Map<String, Object> after = step("a00009", "xslt", "stylesheet", "x.xsl");
        assertTrue(refusal(List.of(router("r00001", "R", List.of(way("w00001", null, "/a", step("e00001", "end")), way("w00002", null, "/b", step("e00002", "end"))), null), after))
                .startsWith("steps[1] ('xslt'): no message reaches this step: each branch of the router before it ('R') ends the message"));
        Map<String, Object> inner = router("r00002", "Inner", List.of(way("w00003", null, "/c", step("e00003", "end"))), way("w00004", null, null, step("e00004", "end")));
        assertTrue(refusal(List.of(router("r00001", "R", List.of(way("w00001", null, "/a", inner)), null), after)).startsWith("steps[1] ('xslt'): no message reaches this step"),
                "a way that ends with a router that always ends ends too");
        for (Map<String, Object> open : List.of(way("w00001", null, "/a", step("f00001", "filter", "when", "/x")), way("w00001", null, "/a"))) {
            assertDoesNotThrow(() -> FlowDefinition.from(flow(List.of(router("r00001", "R", List.of(open), null), after), null)), "a way that may hand the message on");
        }
        assertDoesNotThrow(() -> FlowDefinition.from(flow(List.of(router("r00001", "R", List.of(way("w00001", null, "/a", step("e00001", "end"))),
                way("w00002", null, null, step("a00001", "xslt", "stylesheet", "x.xsl"))), after), null)), "an otherwise that hands the message on");
    }

    @Test
    void anUnnamedWayIsLabelledByItsConditionCutTo100CodePoints() {
        String when = "/a = '" + "😀".repeat(120) + "'";
        FlowDefinition f = FlowDefinition.from(flow(List.of(router("r00001", null, List.of(way("w00001", null, when)), null)), null));
        String cut = f.ways().get(1).getFirst().cut().orElseThrow();
        assertEquals(100, cut.codePointCount(0, cut.length()));
        assertTrue(cut.endsWith("…") && when.startsWith(cut.substring(0, cut.length() - 1)), cut);
        assertEquals(Optional.of(cut), f.ways().get(1).getFirst().labels().getLast().process(), "the label holds the same cut");
        assertEquals(when, f.ways().get(1).getFirst().when().orElseThrow(), "the condition itself is whole");
    }

    @Test
    void anEmptyWayHasAnEmptyRangeAndAFlowWithoutWaysHasNone() {
        FlowDefinition f = FlowDefinition.from(flow(List.of(router("r00001", null, List.of(way("w00001", null, "/a"), way("w00002", null, "/b", step("a00002", "xslt", "stylesheet", "x.xsl"))),
                way("w00003", null, null)), step("a00003", "xslt", "stylesheet", "y.xsl")), null));
        List<FlowDefinition.Way> ways = f.ways().get(1);
        assertEquals(List.of(2, 2, 3), ways.stream().map(FlowDefinition.Way::first).toList());
        assertEquals(List.of(2, 3, 3), ways.stream().map(FlowDefinition.Way::end).toList());
        assertEquals(Map.of(), FlowDefinition.from(FlowDefinitionTest.demo()).ways());
    }

    @Test
    void aProcessInAWayRunsAtItsPlaceAndARouterInAProcessCalledTwiceHasTwoPaths() {
        FlowDefinition f = FlowDefinition.from(flow(List.of(
                router("r00001", "R", List.of(way("w00001", "A", "/a", step("c00001", "process", "process", "inner"))), null),
                step("c00002", "process", "process", "inner")),
                Map.of("inner", Map.of("steps", List.of(router("r00002", "S", List.of(way("w00002", "B", "/b", step("a00001", "xslt", "stylesheet", "x.xsl"))), null))))));

        assertEquals(List.of(
                "1 r00001 R",
                "2 c00001/r00002 R › A › inner › S",
                "3 c00001/a00001 R › A › inner › S › B › xslt",
                "4 c00002/r00002 inner › S",
                "5 c00002/a00001 inner › S › B › xslt"), run(f));
        assertEquals(List.of(1, 2, 4), List.copyOf(f.ways().keySet()));
        assertEquals("c00001/w00002", f.ways().get(2).getFirst().path());
        assertEquals("c00002/w00002", f.ways().get(4).getFirst().path());
        assertEquals(List.of("R", "A", "inner", "S", "B"), f.ways().get(2).getFirst().labels().stream().map(StepConfig.Label::text).toList());
    }

    @Test
    void aRouterNestsInAWay() {
        FlowDefinition f = FlowDefinition.from(flow(List.of(
                router("r00001", "R", List.of(way("w00001", "A", "/a", router("r00002", "S", List.of(way("w00002", "B", "/b", step("a00001", "xslt", "stylesheet", "x.xsl"))), null))),
                        way("w00003", "O", null, step("a00002", "xslt", "stylesheet", "y.xsl")))), null));
        assertEquals(List.of("1 r00001 R", "2 r00002 R › A › S", "3 a00001 R › A › S › B › xslt", "4 a00002 R › O › xslt"), run(f));
        assertEquals(List.of(2, 4), f.ways().get(1).stream().map(FlowDefinition.Way::first).toList());
        assertEquals(List.of(4, 5), f.ways().get(1).stream().map(FlowDefinition.Way::end).toList());
    }

    /**
     * A route with prop, the form that set a prop, is refused at its prop with the one sentence, wherever it stands: in the flow's
     * steps, in a process, in a branch, and in a branch of a router inside a process; with its rules, steps in them or a way as its
     * otherwise alike. It is never converted.
     */
    @Test
    void aRouteWithPropIsRefusedAtItsPropWhereverItStands() {
        Map<String, Object> prop = step("r00002", "route", "name", "Router", "prop", "PARTNER", "routes", List.of(Map.of("when", "/a", "set", "x")), "otherwise", "y");
        String gone = ": " + FlowDefinition.ROUTE_PROP_GONE;
        assertEquals("steps[0].prop ('Router')" + gone, refusal(List.of(prop)));
        assertEquals("processes.p.steps[0].prop ('Router')" + gone, refusal(flow(List.of(step("c00001", "process", "process", "p")), Map.of("p", Map.of("steps", List.of(prop))))));
        assertEquals("steps[0].routes[0].steps[0].prop ('R › Domestic › Router')" + gone, refusal(inDomestic(prop)));
        assertEquals("processes.p.steps[0].routes[0].steps[0].prop ('R › Domestic › Router')" + gone,
                refusal(flow(List.of(step("c00001", "process", "process", "p")), Map.of("p", Map.of("steps", inDomestic(prop))))));
        Map<String, Object> withSteps = step("r00002", "route", "name", "Router", "prop", "P", "routes", List.of(Map.of("when", "/a", "set", "x", "steps", List.of())));
        assertEquals("steps[0].prop ('Router')" + gone, refusal(List.of(withSteps)), "steps in a prop route");
        Map<String, Object> wayAsOtherwise = step("r00002", "route", "name", "Router", "prop", "P", "routes", List.of(Map.of("when", "/a", "set", "x")),
                "otherwise", way("w00001", null, null));
        assertEquals("steps[0].prop ('Router')" + gone, refusal(List.of(wayAsOtherwise)), "a way as the otherwise of a prop route");
    }

    @Test
    void aSetInABranchAndAValueAsTheOtherwiseAreRefused() {
        String set = refusal(List.of(router("r00001", null, List.of(Map.of("id", "w00001", "when", "/a", "set", "x", "steps", List.of())), null)));
        assertTrue(set.startsWith("steps[0].routes[0].set") && set.contains("a setProp step in its steps sets a prop"), set);
        Map<String, Object> valued = router("r00001", null, List.of(way("w00001", null, "/a")), null);
        valued.put("otherwise", "x");
        assertTrue(refusal(List.of(valued)).startsWith("steps[0].otherwise"), "a value as the otherwise of a router with ways");
    }

    @Test
    void aRouterWithWaysIsNeverRetryable() {
        Map<String, Object> r = router("r00001", null, List.of(way("w00001", null, "/a")), null);
        r.put("retryable", false);
        assertTrue(refusal(List.of(r)).startsWith("steps[0].retryable"), "any retryable on a router with ways");
    }

    @Test
    void aRouterHasOneTo64Ways() {
        assertTrue(refusal(List.of(router("r00001", null, List.of(), null))).startsWith("steps[0].routes"));
        List<Map<String, Object>> many = new ArrayList<>();
        for (int i = 0; i < 65; i++) many.add(way(String.format("w%05d", i), null, "/a"));
        assertTrue(refusal(List.of(router("r00001", null, many, null))).startsWith("steps[0].routes"));
        FlowDefinition.from(flow(List.of(router("r00001", null, many.subList(0, 64), null)), null));
    }

    @Test
    void aWayHasAConditionStepsAndAnIdAndNothingElse() {
        assertTrue(refusal(List.of(router("r00001", null, List.of(Map.of("id", "w00001", "steps", List.of())), null))).startsWith("steps[0].routes[0].when"));
        assertTrue(refusal(List.of(router("r00001", null, List.of(Map.of("id", "w00001", "when", "", "steps", List.of())), null))).startsWith("steps[0].routes[0].when"));
        assertTrue(refusal(List.of(router("r00001", null, List.of(Map.of("id", "w00001", "when", "/a")), null))).startsWith("steps[0].routes[0].steps"));
        assertTrue(refusal(List.of(router("r00001", null, List.of(Map.of("id", "w00001", "when", "/a", "steps", List.of(), "onError", List.of())), null)))
                .startsWith("steps[0].routes[0].onError"));
        assertTrue(refusal(List.of(router("r00001", null, List.of(way("w00001", null, "/a")), Map.of("id", "w00002", "when", "/b", "steps", List.of()))))
                .startsWith("steps[0].otherwise.when"), "the otherwise has no condition");
        assertTrue(refusal(List.of(router("r00001", null, List.of(Map.of("when", "/a", "steps", List.of())), null))).startsWith("steps[0].routes[0]"), "a way without an id");
        assertTrue(refusal(List.of(router("r00001", null, List.of(way("W00001", null, "/a")), null))).startsWith("steps[0].routes[0].id"));
        assertTrue(refusal(List.of(router("r00001", null, List.of(way("w00001", "Bad ", "/a")), null))).startsWith("steps[0].routes[0].name"));
    }

    @Test
    void wayIdsAreUniqueTogetherWithStepIds() {
        String twice = refusal(List.of(step("a00001", "xslt", "stylesheet", "x.xsl"), router("r00001", null, List.of(way("a00001", "Domestic", "/a")), null)));
        assertTrue(twice.startsWith("steps[1].routes[0].id 'a00001'"), twice);
        assertTrue(twice.contains("steps[0]"), "both places: " + twice);
        String inWay = refusal(List.of(router("r00001", null, List.of(way("w00001", null, "/a", step("w00001", "xslt", "stylesheet", "x.xsl"))), null)));
        assertTrue(inWay.startsWith("steps[0].routes[0].steps[0].id 'w00001'"), inWay);
    }

    @Test
    void aStepInAWayIsCheckedAsAnyStepAtItsPlace() {
        assertTrue(refusal(List.of(router("r00001", null, List.of(way("w00001", null, "/a", Map.of("type", "xslt", "stylesheet", "x.xsl"))), null)))
                .startsWith("steps[0].routes[0].steps[0]"));
        assertTrue(refusal(List.of(router("r00001", null, List.of(way("w00001", null, "/a")), way("w00002", null, null, step("c00001", "process", "process", "none")))))
                .startsWith("steps[0].otherwise.steps[0].process"));
    }

    @Test
    void waysAndCallsTogetherLieInsideAtMost8Lists() {
        Object inner = step("a00001", "xslt", "stylesheet", "x.xsl");
        for (int depth = 8; depth >= 1; depth--) inner = router(String.format("r%05d", depth), null, List.of(way(String.format("w%05d", depth), null, "/a", inner)), null);
        FlowDefinition.from(flow(List.of(inner), null));
        Map<String, Object> deeper = router("r00009", null, List.of(way("w00009", null, "/a", inner)), null);
        assertTrue(refusal(List.of(deeper)).startsWith("steps[0].routes[0].steps[0]"), "9 ways deep");

        Object half = step("a00001", "xslt", "stylesheet", "x.xsl");
        for (int depth = 4; depth >= 1; depth--) half = router(String.format("r%05d", depth), null, List.of(way(String.format("w%05d", depth), null, "/a", half)), null);
        Map<String, Object> processes = new LinkedHashMap<>();
        processes.put("p1", Map.of("steps", List.of(step("c00002", "process", "process", "p2"))));
        processes.put("p2", Map.of("steps", List.of(step("c00003", "process", "process", "p3"))));
        processes.put("p3", Map.of("steps", List.of(step("c00004", "process", "process", "p4"))));
        processes.put("p4", Map.of("steps", List.of(half)));
        FlowDefinition.from(flow(List.of(step("c00001", "process", "process", "p1")), processes));
        processes.put("p4", Map.of("steps", List.of(step("c00005", "process", "process", "p5"))));
        processes.put("p5", Map.of("steps", List.of(half)));
        assertFalse(refusal(flow(List.of(step("c00001", "process", "process", "p1")), processes)).isEmpty(), "5 calls and 4 ways");
    }

    @Test
    void theStepsOfWaysCountTowardTheMostStepsOfAFlow() {
        List<Map<String, Object>> steps = new ArrayList<>();
        for (int i = 0; i < FlowDefinition.MAX_STEPS - 1; i++) steps.add(step(String.format("a%05d", i), "xslt", "stylesheet", "x.xsl"));
        FlowDefinition.from(flow(List.of(router("r00001", null, List.of(way("w00001", null, "/a", steps.toArray())), null)), null));
        steps.add(step("b00001", "xslt", "stylesheet", "x.xsl"));
        assertTrue(refusal(List.of(router("r00001", null, List.of(way("w00001", null, "/a", steps.toArray())), null))).contains(String.valueOf(FlowDefinition.MAX_STEPS)));
    }
}
