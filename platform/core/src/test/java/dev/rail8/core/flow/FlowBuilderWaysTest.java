package dev.rail8.core.flow;

import dev.rail8.api.BodyKind;
import dev.rail8.api.Envelope;
import dev.rail8.api.Expressions;
import dev.rail8.api.Headers;
import dev.rail8.api.Pipeline;
import dev.rail8.api.Stage;
import dev.rail8.api.StepConfig;
import dev.rail8.api.StepFactory;
import dev.rail8.api.StepResources;
import dev.rail8.core.dlq.InMemoryDlq;
import dev.rail8.core.dlq.Parking;
import dev.rail8.core.dlq.Parked;
import dev.rail8.core.dlq.ParkedException;
import dev.rail8.core.queue.InMemoryWorkQueue;
import dev.rail8.core.record.InMemoryMessageStore;
import dev.rail8.core.record.Recorder;
import dev.rail8.core.record.Snapshot;
import dev.rail8.core.record.StepEvent;
import dev.rail8.testkit.FakeRuntime;
import io.vertx.core.buffer.Buffer;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Predicate;

import static dev.rail8.core.flow.FlowDefinitionWaysTest.step;
import static dev.rail8.core.flow.FlowDefinitionWaysTest.way;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A router with branches as it runs: the router decides inside its own wrappers (numbering, guard, recorder, parking), writes
 * its one row under the path of the way it took, then runs that way, whose last step goes on with the step after the router.
 * A failure in a way is that step's own, recorded and parked there. Each condition of the test language {@code w} reads a
 * header ({@code name=value}) and takes 1 ms of wall and CPU time; each step of type {@code mark} takes 100 ms, notes its path
 * in {@link #trail} and the number of the envelope it was given in a header. A flow without ways builds as before.
 */
class FlowBuilderWaysTest {

    static final Duration CONDITION = Duration.ofMillis(1);
    static final Duration STEP = Duration.ofMillis(100);
    static final Path NO_FILES = Path.of("");

    final FakeRuntime rt = FakeRuntime.create();
    final AtomicLong cpu = new AtomicLong();
    final InMemoryMessageStore store = new InMemoryMessageStore();
    final InMemoryDlq dlq = new InMemoryDlq();
    final List<String> trail = Collections.synchronizedList(new ArrayList<>());

    final Expressions conditions = new Expressions() {
        @Override public String language() { return "w"; }
        @Override public Predicate<Envelope> predicate(String expression, StepResources resources) {
            int eq = expression.indexOf('=');
            if (eq < 1) throw new IllegalArgumentException("not a header condition: " + expression);
            return e -> {
                rt.clock().advance(CONDITION);
                cpu.addAndGet(CONDITION.toNanos());
                return expression.substring(eq + 1).equals(e.headers().get(expression.substring(0, eq)));
            };
        }
        @Override public Function<Envelope, Optional<String>> value(String expression, StepResources resources) { return e -> e.header(expression); }
        @Override public BodyKind bodyKind() { return BodyKind.STREAM; }
    };

    static StepFactory factory(String type, BodyKind kind, Function<StepConfig, Stage> make) {
        return new StepFactory() {
            @Override public String type() { return type; }
            @Override public String configSchema() { return "{}"; }
            @Override public BodyKind bodyKind() { return kind; }
            @Override public Stage create(StepConfig step, StepResources res) { return make.apply(step); }
        };
    }

    FlowBuilder builder() {
        return new FlowBuilder(rt.runtime(), List.of(
                factory("mark", BodyKind.STREAM, s -> Stage.of(e -> {
                    rt.clock().advance(STEP);
                    cpu.addAndGet(STEP.toNanos());
                    trail.add(e.id() + " " + s.path());
                    return e.withHeader("at-" + s.path(), String.valueOf(e.step()));
                })),
                factory("write", BodyKind.STREAM, s -> Stage.of(e -> e.next(rt.store(e, Buffer.buffer(s.path()))))),
                factory("boom", BodyKind.STREAM, s -> Stage.of(e -> { throw new IllegalStateException("boom at " + s.path()); })),
                factory("whole", BodyKind.WHOLE, s -> Stage.of(e -> e))),
                List.of(conditions, BodyKindTest.LINES), Map.of()).recording(store, cpu::get).dlq(dlq).queue(new InMemoryWorkQueue(rt.clock()));
    }

    static Map<String, Object> mark(String id) {
        return step(id, "mark");
    }

    static Map<String, Object> router(String id, String name, List<?> ways, Map<String, Object> otherwise) {
        Map<String, Object> r = FlowDefinitionWaysTest.router(id, name, ways, otherwise);
        r.put("language", "w");
        return r;
    }

    static FlowDefinition flow(String mode, List<?> steps) {
        return flow(mode, steps, null, Map.of());
    }

    static FlowDefinition flow(String mode, List<?> steps, Map<String, ?> processes, Map<String, Object> more) {
        Map<String, Object> doc = new HashMap<>(Map.of("schemaVersion", 1, "kind", "flow", "id", "f", "version", "1.0.0", "from", Map.of("endpoint", "in"),
                "delivery", Map.of("mode", mode), "limits", Map.of("maxBodyBytes", 4096), "steps", steps));
        if (processes != null) doc.put("processes", processes);
        doc.putAll(more);
        return FlowDefinition.from(doc);
    }

    Envelope message(String currency) {
        return rt.ingress("f", Headers.empty().with("cur", currency), Buffer.buffer("x\ny"));
    }

    List<String> trailOf(Envelope e) {
        return trail.stream().filter(t -> t.startsWith(e.id() + " ")).map(t -> t.substring(e.id().length() + 1)).toList();
    }

    /** The rows of {@code e} as {@code <step> <path> <outcome>}, ingress left out. */
    List<String> rows(Envelope e) {
        return store.timeline(e.id()).await().stream().filter(s -> s.step() > 0).map(s -> s.step() + " " + s.stepPath() + " " + s.outcome()).toList();
    }

    /** a1, a router R with ways A (CZK: a2, a3), B (EUR: a4) and an otherwise O (a5), then a6. */
    static final List<Map<String, Object>> CURRENCY = List.of(mark("a00001"),
            router("r00001", "R", List.of(way("w00001", "A", "cur=CZK", mark("a00002"), mark("a00003")), way("w00002", "B", "cur=EUR", mark("a00004"))),
                    way("w00003", "O", null, mark("a00005"))),
            mark("a00006"));

    @Test
    void eachWayRunsItsStepsThenTheStepAfterTheRouterEachGivenTheEnvelopeAtItsNumberLessOne() {
        Pipeline p = builder().build(flow("sync", CURRENCY), NO_FILES);
        Envelope czk = message("CZK");
        Envelope out = p.apply(czk);
        assertEquals(List.of("a00001", "a00002", "a00003", "a00006"), trailOf(czk));
        assertEquals(List.of("2", "3", "6"), List.of(out.header("at-a00002").orElseThrow(), out.header("at-a00003").orElseThrow(), out.header("at-a00006").orElseThrow()));
        assertEquals(7, out.step());
        Envelope eur = message("EUR");
        Envelope eurOut = p.apply(eur);
        assertEquals(List.of("a00001", "a00004", "a00006"), trailOf(eur));
        assertEquals("4", eurOut.header("at-a00004").orElseThrow(), "a way is entered at its first number less one");
        assertEquals("6", eurOut.header("at-a00006").orElseThrow(), "and joins at the next number less one");
        Envelope usd = message("USD");
        p.apply(usd);
        assertEquals(List.of("a00001", "a00005", "a00006"), trailOf(usd));
        assertEquals(List.of("1 a00001 OK", "2 w00003 OK", "6 a00005 OK", "7 a00006 OK"), rows(usd), "the router's row is under the path of the way it took");
    }

    @Test
    void theFirstWayWhoseConditionHoldsIsTaken() {
        Pipeline p = builder().build(flow("sync", List.of(router("r00001", "R", List.of(way("w00001", "A", "cur=CZK", mark("a00001")), way("w00002", "B", "cur=CZK", mark("a00002"))), null))), NO_FILES);
        Envelope czk = message("CZK");
        p.apply(czk);
        assertEquals(List.of("a00001"), trailOf(czk));
    }

    @Test
    void anEmptyWayAndAnEmptyOtherwiseGoOn() {
        Pipeline p = builder().build(flow("sync", List.of(router("r00001", "R", List.of(way("w00001", "A", "cur=CZK"), way("w00002", "B", "cur=EUR", mark("a00001"))),
                way("w00003", "O", null)), mark("a00002"))), NO_FILES);
        for (String currency : List.of("CZK", "USD")) {
            Envelope e = message(currency);
            Envelope out = p.apply(e);
            assertEquals(List.of("a00002"), trailOf(e), currency);
            assertEquals("2", out.header("at-a00002").orElseThrow(), currency + ": the step after the router is given the envelope at its number less one");
        }
    }

    @Test
    void noMatchWithoutOtherwiseFailsUnderTheRoutersPathAndIsParkedThere() {
        List<Map<String, Object>> steps = List.of(router("r00001", "R", List.of(way("w00001", "A", "cur=CZK", mark("a00001"))), null), mark("a00002"));
        Envelope usd = message("USD");
        RuntimeException failure = assertThrows(IllegalStateException.class, () -> builder().build(flow("sync", steps), NO_FILES).apply(usd));
        assertTrue(failure.getMessage().contains("no branch matched for R "), failure.getMessage());
        assertEquals(List.of("1 r00001 FAILED"), rows(usd));

        Envelope parked = message("USD");
        assertThrows(ParkedException.class, () -> builder().build(flow("at-least-once", steps), NO_FILES).apply(parked));
        Parked row = dlq.get(parked.id()).await().orElseThrow();
        assertEquals(1, row.step());
        assertEquals("r00001", row.stepPath());
    }

    @Test
    void aFailureInAWayIsParkedAtItsStepAndTheRoutersRowStaysOneOk() {
        Envelope e = message("CZK");
        ParkedException failure = assertThrows(ParkedException.class, () -> builder().build(flow("at-least-once",
                List.of(router("r00001", "R", List.of(way("w00001", "A", "cur=CZK", mark("a00001"), step("b00001", "boom"))), null), mark("a00002"))), NO_FILES).apply(e));
        Parked row = dlq.get(e.id()).await().orElseThrow();
        assertEquals(3, row.step());
        assertEquals("b00001", row.stepPath());
        assertTrue(failure.getMessage().contains("boom"), failure.getMessage());
        assertEquals(List.of("1 w00001 OK", "2 a00001 OK", "3 b00001 FAILED"), rows(e));
        assertEquals(1, dlq.size(), "parked once");
    }

    @Test
    void aFilterInAWayEndsTheMessage() {
        Envelope e = message("CZK");
        builder().build(flow("sync", List.of(router("r00001", "R", List.of(way("w00001", "A", "cur=CZK", step("f00001", "filter", "language", "w", "when", "cur=EUR"))), null),
                mark("a00001"))), NO_FILES).apply(e);
        assertEquals(List.of(), trailOf(e), "the step after the router is not run");
        assertEquals(List.of("1 w00001 OK", "2 f00001 FILTERED"), rows(e));
    }

    @Test
    void aSplitInAWayRunsTheRestOfTheRunOncePerPart() {
        Envelope e = message("CZK");
        builder().build(flow("sync", List.of(router("r00001", "R", List.of(way("w00001", "A", "cur=CZK", step("s00001", "split", "language", "lines", "xpath", "\\n"), mark("a00001"))), null),
                mark("a00002"))), NO_FILES).apply(e);
        assertEquals(List.of(e.id() + ".0 a00001", e.id() + ".0 a00002", e.id() + ".1 a00001", e.id() + ".1 a00002"),
                trail.stream().filter(t -> t.startsWith(e.id() + ".")).toList());
    }

    @Test
    void aWholeBodyStepAfterTheRouterNeedsASplitOnEveryWayThatReachesIt() {
        FlowBuilder b = builder();
        Map<String, Object> split = step("s00001", "split", "language", "lines", "xpath", "\\n");
        Map<String, Object> big = Map.of("limits", Map.of("maxBodyBytes", 2 * FakeRuntime.DEFAULT_TREE_LIMIT));
        IllegalStateException refused = assertThrows(IllegalStateException.class, () -> b.build(flow("sync",
                List.of(router("r00001", "R", List.of(way("w00001", "A", "cur=CZK", split), way("w00002", "B", "cur=EUR")), null), step("x00001", "whole")), null, big), NO_FILES));
        assertTrue(refused.getMessage().startsWith("step 'whole' (step 3, whole) needs the whole body"), refused.getMessage());
        b.build(flow("sync", List.of(router("r00001", "R", List.of(way("w00001", "A", "cur=CZK", split),
                way("w00002", "B", "cur=EUR", step("s00002", "split", "language", "lines", "xpath", "\\n"))), null), step("x00001", "whole")), null, big), NO_FILES);
        b.build(flow("sync", List.of(split, router("r00001", "R", List.of(way("w00001", "A", "cur=CZK"), way("w00002", "B", "cur=EUR")), null), step("x00001", "whole")), null, big), NO_FILES);
        b.build(flow("sync", List.of(router("r00001", "R", List.of(way("w00001", "A", "cur=CZK", split, step("x00002", "whole"))), way("w00002", "O", null)), mark("a00001")), null, big), NO_FILES);
        assertThrows(IllegalStateException.class, () -> b.build(flow("sync", List.of(router("r00001", "R", List.of(way("w00001", "A", "cur=CZK", split)),
                way("w00002", "O", null, step("x00002", "whole")))), null, big), NO_FILES), "a split in another way does not stand on this one's path");
    }

    @Test
    void aProcessInAWayRunsAtItsPlaceAndARouterInAProcessCalledTwiceRecordsTwoPaths() {
        Map<String, ?> processes = Map.of("inner", Map.of("steps", List.of(router("r00002", "S", List.of(way("w00002", "B", "cur=CZK", mark("a00001"))), way("w00003", "P", null)))));
        Envelope e = message("CZK");
        builder().build(flow("sync", List.of(router("r00001", "R", List.of(way("w00001", "A", "cur=CZK", step("c00001", "process", "process", "inner"))), null),
                step("c00002", "process", "process", "inner"), mark("a00002")), processes, Map.of()), NO_FILES).apply(e);
        assertEquals(List.of("c00001/a00001", "c00002/a00001", "a00002"), trailOf(e));
        assertEquals(List.of("1 w00001 OK", "2 c00001/w00002 OK", "3 c00001/a00001 OK", "4 c00002/w00002 OK", "5 c00002/a00001 OK", "6 a00002 OK"), rows(e));
    }

    @Test
    void aStepThatWritesABodyWritesItUnderItsOwnNumberInEveryWay() {
        Pipeline p = builder().build(flow("sync", List.of(router("r00001", "R", List.of(way("w00001", "A", "cur=CZK", step("x00001", "write"), step("x00002", "write")),
                way("w00002", "B", "cur=EUR", step("x00003", "write"))), way("w00003", "O", null, step("x00004", "write"))), step("x00005", "write"))), NO_FILES);
        for (String currency : List.of("CZK", "EUR", "USD")) {
            Envelope e = message(currency);
            p.apply(e);
            for (Snapshot row : store.timeline(e.id()).await()) {
                if (row.stepPath().startsWith("x")) assertEquals(row.step(), row.bodyKey().orElseThrow().step(), currency + ": the body of " + row.stepPath());
            }
        }
    }

    @Test
    void theRoutersRowFollowsTheRecordingLevel() {
        List<Map<String, Object>> steps = List.of(router("r00001", "R", List.of(way("w00001", "A", "cur=CZK", mark("a00001"))), null));
        Envelope all = message("CZK");
        builder().build(flow("sync", steps), NO_FILES).apply(all);
        assertEquals(List.of("1 w00001 OK", "2 a00001 OK"), rows(all));

        FlowDefinition ends = flow("sync", List.of(router("r00001", "R", List.of(way("w00001", "A", "cur=CZK", mark("a00001"))), null), mark("a00002")), null,
                Map.of("recording", Map.of("level", "ends")));
        Envelope atEnds = message("CZK");
        var history = new StepVisitsTest.History();
        builder().visits(history, history.ids).build(ends, NO_FILES).apply(atEnds);
        var decision = history.visits.get(1);
        assertEquals("w00001", decision.path());
        assertTrue(decision.input().isPresent() && decision.output().isPresent());
        assertTrue(history.visits.get(2).input().isEmpty());
        assertTrue(history.visits.get(3).output().isPresent());
        assertEquals(List.of("1 w00001 OK", "3 a00002 OK"), rows(atEnds), "at ends the decision is recorded: after the join it alone says which way was taken");

        Map<String, Object> lowered = router("r00001", "R", List.of(way("w00001", "A", "cur=CZK", mark("a00001"))), null);
        lowered.put("recording", Map.of("level", "errors"));
        Envelope own = message("CZK");
        builder().build(flow("sync", List.of(lowered, mark("a00002")), null, Map.of("recording", Map.of("level", "ends"))), NO_FILES).apply(own);
        assertEquals(List.of("3 a00002 OK"), rows(own), "the router's own recording lowers it");

        FlowDefinition errors = flow("sync", steps, null, Map.of("recording", Map.of("level", "errors")));
        Envelope ok = message("CZK");
        builder().build(errors, NO_FILES).apply(ok);
        assertEquals(List.of(), rows(ok));
        Envelope failed = message("USD");
        assertThrows(IllegalStateException.class, () -> builder().build(errors, NO_FILES).apply(failed));
        assertEquals(List.of("1 r00001 FAILED"), rows(failed));

        Envelope off = message("USD");
        assertThrows(IllegalStateException.class, () -> builder().build(flow("sync", steps, null, Map.of("recording", Map.of("level", "off"))), NO_FILES).apply(off));
        assertEquals(0, store.timeline(off.id()).await().size());
    }

    @Test
    void anAttemptThatFailsAtTheRouterAndOneThatTakesAWayAreTwoAttemptsOfOneStep() {
        Pipeline p = builder().build(flow("sync", List.of(router("r00001", "R", List.of(way("w00001", "A", "cur=CZK")), null))), NO_FILES);
        Envelope first = message("USD");
        assertThrows(IllegalStateException.class, () -> p.apply(first));
        Envelope second = new Envelope(first.id(), first.flow(), 0, Headers.empty().with("cur", "CZK"), first.props().with(Envelope.ATTEMPT, 2), first.keys(), first.body(),
                Map.of(), first.views());
        p.apply(second);
        List<Snapshot> rows = store.timeline(first.id()).await().stream().filter(s -> s.step() > 0).toList();
        assertEquals(List.of("1 1 r00001 FAILED", "2 1 w00001 OK"), rows.stream().map(s -> s.attempt() + " " + s.step() + " " + s.stepPath() + " " + s.outcome()).toList());
    }

    @Test
    void theRoutersTimeCoversItsConditionsOnly() {
        Envelope eur = message("EUR");
        builder().build(flow("sync", CURRENCY), NO_FILES).apply(eur);
        Snapshot router = store.timeline(eur.id()).await().stream().filter(s -> s.step() == 2).findFirst().orElseThrow();
        assertEquals("w00002", router.stepPath());
        assertEquals(2 * CONDITION.toNanos(), router.wallNanos(), "two conditions tried, the way's step not counted");
        assertEquals(2 * CONDITION.toNanos(), router.cpuNanos());
    }

    @Test
    void theLastStepOfAWayThatEndsTheRunIsLast() {
        List<Map<String, Object>> steps = List.of(mark("a00001"), router("r00001", "R", List.of(way("w00001", "A", "cur=CZK", mark("a00002"), mark("a00003"))),
                way("w00002", "O", null, mark("a00004"))));
        Map<String, Object> ends = Map.of("recording", Map.of("level", "ends"));
        Pipeline p = builder().build(flow("sync", steps, null, ends), NO_FILES);
        Envelope czk = message("CZK");
        p.apply(czk);
        assertEquals(List.of("2 w00001 OK", "4 a00003 OK"), rows(czk), "the decision, then the way's last step as the end");
        Envelope usd = message("USD");
        p.apply(usd);
        assertEquals(List.of("2 w00002 OK", "5 a00004 OK"), rows(usd));

        List<Map<String, Object>> after = new ArrayList<>(steps);
        after.add(mark("a00005"));
        Envelope joined = message("CZK");
        builder().build(flow("sync", after, null, ends), NO_FILES).apply(joined);
        assertEquals(List.of("2 w00001 OK", "6 a00005 OK"), rows(joined), "a way that joins does not end the run");

        Envelope empty = message("EUR");
        builder().build(flow("sync", List.of(mark("a00001"), router("r00001", "R", List.of(way("w00001", "A", "cur=CZK", mark("a00002")), way("w00002", "B", "cur=EUR")), null)),
                null, ends), NO_FILES).apply(empty);
        assertEquals(List.of("2 w00002 OK"), rows(empty), "an empty way of a router last in the flow: the decision is the run's last row");
    }

    @Test
    void aBadConditionIsABuildErrorNamingTheRouterAndTheWay() {
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> builder().build(flow("sync",
                List.of(router("r00001", "By currency", List.of(way("w00001", "Domestic", "cur=CZK"), way("w00002", "Foreign", "nonsense")), null))), NO_FILES));
        assertTrue(refused.getMessage().contains("By currency › Foreign"), refused.getMessage());
        assertTrue(refused.getMessage().contains("nonsense"), refused.getMessage());
        String unnamed = assertThrows(IllegalArgumentException.class, () -> builder().build(flow("sync",
                List.of(router("r00001", "By currency", List.of(way("w00001", null, "nonsense")), null))), NO_FILES)).getMessage();
        assertTrue(unnamed.startsWith("branch 'By currency › nonsense' of step 'By currency' (step 1, route)"), unnamed);
    }

    @Test
    void aFailureInAnUnnamedWayNamesTheWayByItsConditionInTheStoredText() {
        Envelope e = message("CZK");
        List<Map<String, Object>> steps = List.of(router("r00001", "R", List.of(way("w00001", null, "cur=CZK",
                step("v00001", "validate", "name", "Check", "language", "w", "required", "cur=EUR"))), null));
        ParkedException failure = assertThrows(ParkedException.class, () -> builder().build(flow("at-least-once", steps), NO_FILES).apply(e));
        Parked row = dlq.get(e.id()).await().orElseThrow();
        assertTrue(row.error().contains("R › cur=CZK › Check"), row.error());
        assertTrue(failure.getMessage().contains("R › cur=CZK › Check"), failure.getMessage());
    }

    @Test
    void theKeyAFlowIsOrderedByIsNeverReadInsideAWayAndASendInAnEarlierWayComesBeforeIt() {
        Map<String, Object> ordered = Map.of("partitionBy", "k");
        String inWay = assertThrows(IllegalArgumentException.class, () -> builder().delivery(flow("at-least-once",
                List.of(router("r00001", "R", List.of(way("w00001", "A", "cur=CZK", step("k00001", "extractKey", "language", "w", "key", "k", "xpath", "cur"))), null)), null, ordered),
                NO_FILES)).getMessage();
        assertTrue(inWay.contains("R › A › extractKey") && inWay.contains("inside a router's branch"), inWay);
        String after = assertThrows(IllegalArgumentException.class, () -> builder().delivery(flow("at-least-once",
                List.of(router("r00001", "R", List.of(way("w00001", "A", "cur=CZK"), way("w00002", "B", "cur=EUR", step("t00001", "to", "endpoint", "partner"))), null),
                        step("k00001", "extractKey", "language", "w", "key", "k", "xpath", "cur")), null, ordered), NO_FILES)).getMessage();
        assertTrue(after.contains("R › B › to") && after.contains("comes before"), after);
    }

    @Test
    void noStepTypeMayBeNamedWhenOtherwiseOrEnd() {
        for (String type : List.of("when", "otherwise", "end")) {
            assertThrows(IllegalArgumentException.class, () -> new FlowBuilder(rt.runtime(), List.of(factory(type, BodyKind.STREAM, s -> Stage.of(e -> e))), List.of(), Map.of()), type);
        }
    }

    /** The class whose wrapper each stage is, read from the name of the lambda's class. */
    static List<Class<?>> outermost(List<Stage> stages) {
        return stages.stream().<Class<?>>map(s -> chain(s).getFirst()).toList();
    }

    /** The classes a stage is built of, outermost first: its own class, then each stage it holds, depth first. */
    static List<Class<?>> chain(Object stage) {
        List<Class<?>> classes = new ArrayList<>();
        Class<?> c = stage.getClass();
        String name = c.getName();
        try {
            classes.add(name.contains("$$Lambda") ? Class.forName(name.substring(0, name.indexOf("$$Lambda"))) : c);
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || !Stage.class.isAssignableFrom(f.getType()) && f.getType() != Object.class) continue;
                f.setAccessible(true);
                Object held = f.get(stage);
                if (held instanceof Stage) classes.addAll(chain(held));
            }
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(name, e);
        }
        return classes;
    }

    @Test
    void aFlowWithoutWaysBuildsOneStagePerStepInOrderAndMakesTheSameRoundTrips() {
        FlowBuilder b = builder();
        List<Map<String, Object>> steps = List.of(mark("a00001"), step("r00001", "setProp", "prop", "P", "set", "d"), mark("a00002"));
        FlowDefinition plain = flow("sync", steps);
        assertEquals(3, b.built(plain, NO_FILES, () -> true, true).steps().size(), "Pipeline.of over one stage per step, as before");
        List<Class<?>> mark = List.of(Recorder.class, Runs.class, FlowBuilder.class, FlowSecrets.class, Stage.class);
        List<Class<?>> route = List.of(Recorder.class, Runs.class, FlowBuilder.class, Stage.class);
        assertEquals(List.of(mark, route, mark), b.built(plain, NO_FILES, () -> true, true).steps().stream().map(FlowBuilderWaysTest::chain).toList(),
                "each step the same stages in the same order: the recorder, the run's guard, the numbering, then the step");
        assertEquals(List.of(Parking.class, Parking.class, Parking.class), outermost(b.built(flow("at-least-once", steps), NO_FILES, () -> true, true).steps()));
        assertEquals(route, chain(b.built(flow("at-least-once", steps), NO_FILES, () -> true, true).steps().get(1)).subList(1, 5));
        assertEquals(List.of(StepEvent.class, StepEvent.class, StepEvent.class), outermost(builder().stepEvents(true).built(plain, NO_FILES, () -> true, true).steps()));
        Envelope e = message("CZK");
        Envelope out = b.build(plain, NO_FILES).apply(e);
        assertEquals(List.of("a00001", "a00002"), trailOf(e));
        assertEquals(List.of("1 a00001 OK", "2 r00001 OK", "3 a00002 OK"), rows(e));
        assertEquals(3, out.step());
        assertEquals(1, b.built(flow("sync", CURRENCY), NO_FILES, () -> true, true).steps().size(), "a flow with ways runs as one composed pipeline");

        LinkedHashMap<String, Object> recordingEnds = new LinkedHashMap<>(Map.of("recording", Map.of("level", "ends")));
        Envelope ends = message("CZK");
        b.build(flow("sync", steps, null, recordingEnds), NO_FILES).apply(ends);
        assertEquals(List.of("3 a00002 OK"), rows(ends), "at ends: the ingress and the last step, as before");
        assertInstanceOf(Snapshot.class, store.timeline(ends.id()).await().getFirst());
    }
}
