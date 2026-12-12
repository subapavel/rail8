package dev.rail8.core.flow;

import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.Key;
import dev.rail8.api.Pipeline;
import dev.rail8.api.Stage;
import dev.rail8.api.VisitLog;
import dev.rail8.core.record.InMemoryMessageStore;
import dev.rail8.core.record.VisitSink;
import dev.rail8.testkit.FakeRuntime;
import dev.rail8.testkit.FakeIds;
import io.vertx.core.buffer.Buffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.FutureTask;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(30)
class StepVisitsTest {
    final FakeRuntime runtime = FakeRuntime.create();
    final History history = new History();
    final InMemoryMessageStore legacy = new InMemoryMessageStore();

    static final class History implements VisitSink {
        final FakeIds ids = new FakeIds("history");
        Level level = Level.TRACE;
        boolean loseTerminal;
        final List<Start> starts = new CopyOnWriteArrayList<>();
        final List<Visit> visits = new CopyOnWriteArrayList<>();
        final List<Terminal> terminals = new CopyOnWriteArrayList<>();
        final List<Arrival> arrivals = new CopyOnWriteArrayList<>();
        @Override public Level level(String flow, Instant at) { return level; }
        @Override public void start(Start value) { starts.add(value); }
        @Override public void visit(Visit value) { visits.add(value); }
        @Override public void terminal(Terminal value) {
            if (loseTerminal) throw new AssertionError("diagnostic writer failed");
            terminals.add(value);
        }
        @Override public void arrival(Arrival value) { arrivals.add(value); }
    }

    Map<String, Object> step(String type) { return Map.of("type", type, "id", TestIds.named(type)); }

    Pipeline pipeline(Stage first, Stage second, Map<String, Object> firstConfig, String policy) {
        var doc = new HashMap<>(FlowBuilderTest.flow(List.of(firstConfig, step("next"))));
        doc.put("recording", Map.of("level", policy, "payload", "metadata-only"));
        return new FlowBuilder(runtime.runtime(), List.of(FlowBuilderTest.factory("one", s -> first),
                FlowBuilderTest.factory("next", s -> second)), List.of(), Map.of()).visits(history, history.ids)
                .recording(legacy, () -> 0).build(FlowDefinition.from(doc), FlowBuilderTest.NO_FILES);
    }

    Envelope input() { return runtime.ingress("f", Headers.empty(), Buffer.buffer("synthetic")); }

    @Test
    void aSeparatelyAdmittedSynchronousFlowHasItsOwnAttemptRegardlessOfIncomingProps() {
        var in = input().with(Envelope.ATTEMPT, 17);
        pipeline(Stage.of(e -> e), Stage.of(e -> e), step("one"), "off").apply(in);
        assertEquals(1, history.starts.getFirst().attempt());
    }

    @Test
    void aLostTerminalNeverReplacesThePipelineResultOrItsOriginalFailure() {
        history.loseTerminal = true;
        var in = input();
        assertEquals(in.id(), pipeline(Stage.of(e -> e), Stage.of(e -> e), step("one"), "off").apply(in).id());
        var original = new IllegalStateException("business failure");
        Pipeline failed = pipeline((e, rest) -> { throw original; }, Stage.of(e -> e), step("one"), "off");
        assertSame(original, assertThrows(IllegalStateException.class, () -> failed.apply(in)));
        assertEquals(2, history.starts.size());
        assertTrue(history.terminals.isEmpty());
    }

    @Test
    void aContinuationOnAnOwnedThreadKeepsExecutionIdentityAndOnlyItsOwnVisitLog() {
        var counts = new AtomicInteger();
        Pipeline run = pipeline((e, rest) -> {
            var answer = new CompletableFuture<Envelope>();
            Thread.ofVirtual().start(VisitLog.carry(() -> {
                try {
                    VisitLog.current().log(System.Logger.Level.TRACE, () -> "before handoff");
                    answer.complete(rest.apply(e.withId("child")));
                } catch (Throwable failure) {
                    answer.completeExceptionally(failure);
                }
            }));
            return answer.join();
        }, Stage.of(e -> {
            VisitLog.current().log(System.Logger.Level.TRACE, () -> "callee " + counts.incrementAndGet());
            return e;
        }), step("one"), "off");
        assertEquals("child", run.apply(input()).id());
        var source = history.visits.get(1);
        assertEquals("child", source.forwardedMessage().orElseThrow());
        assertTrue(source.output().isEmpty());
        assertEquals("before handoff", source.log().lines().getFirst().text());
        var callee = history.visits.get(2);
        assertEquals(source.execution(), callee.execution());
        assertEquals(List.of("callee 1"), callee.log().lines().stream().map(l -> l.text()).toList());
    }

    @Test
    void filterReturnsAndZeroChildSplitsAreLabelledForTheActualStep() {
        var builder = new FlowBuilder(runtime.runtime(), List.of(), List.of(BuiltInStepsTest.HEADERS, BodyKindTest.LINES),
                Map.of()).visits(history, history.ids);
        var filter = Map.<String, Object>of("type", "filter", "id", "f00001", "language", "header", "when", "allow=yes");
        var split = Map.<String, Object>of("type", "split", "id", "s00001", "language", BodyKindTest.LINES.language(), "xpath", "lines");
        for (var step : List.of(filter, split)) {
            var doc = new HashMap<>(FlowBuilderTest.flow(List.of(step)));
            doc.put("recording", Map.of("level", "all"));
            var in = runtime.ingress("f", Headers.empty(), Buffer.buffer("\n"));
            builder.build(FlowDefinition.from(doc), FlowBuilderTest.NO_FILES).apply(in);
            var visit = history.visits.getLast();
            assertEquals(step.get("type"), visit.type());
            assertEquals("returned", visit.outcome());
            assertEquals("returned-result", visit.output().orElseThrow().role());
            assertEquals(in.id(), visit.output().orElseThrow().message());
            doc.put("recording", Map.of("level", "errors"));
            builder.build(FlowDefinition.from(doc), FlowBuilderTest.NO_FILES).apply(in);
            assertTrue(history.visits.getLast().output().isEmpty());
        }
    }

    @Test
    void aDownstreamFailureLeavesItsCallerForwardedAndMarksTheExecutionThrew() {
        var error = new IllegalArgumentException("downstream");
        var pipeline = pipeline(Stage.of(e -> e), (e, rest) -> { throw error; }, step("one"), "all");
        assertSame(error, assertThrows(IllegalArgumentException.class, () -> pipeline.apply(input())));
        assertEquals(List.of("ingress", "forwarded", "failed"), history.visits.stream().map(VisitSink.Visit::outcome).toList());
        assertEquals("threw", history.terminals.getFirst().outcome());
    }

    @Test
    void bufferingTwoSameIdSameKeyOutputsPreservesTheBytesEachCalleeActuallyOpens() {
        List<String> without = sameKey(false);
        assertEquals(List.of("BB", "BB"), without);
        assertEquals(without, sameKey(true));
        var source = history.visits.get(1);
        var first = history.visits.get(2).input().orElseThrow();
        var second = history.visits.get(3).input().orElseThrow();
        assertEquals(source.output().orElseThrow().message(), first.message());
        assertEquals(first.message(), second.message());
        assertNotEquals(history.visits.get(2).id(), history.visits.get(3).id());
        assertEquals("AA", first.headers().get("label"));
        assertEquals("BB", second.headers().get("label"));
        assertEquals("BB", first.body().orElseThrow().whole().toString());
    }

    private List<String> sameKey(boolean trace) {
        var consumed = new ArrayList<String>();
        var builder = new FlowBuilder(runtime.runtime(), List.of(FlowBuilderTest.factory("one", s -> (e, rest) -> {
            for (String text : List.of("AA", "BB")) {
                var body = runtime.blobs().write(e.nextKey(), Buffer.buffer(text), 100).await();
                rest.apply(e.next(body).withHeader("label", text));
            }
            return e;
        }), FlowBuilderTest.factory("next", s -> Stage.of(e -> {
            consumed.add(e.body().whole().toString());
            return e;
        }))), List.of(), Map.of()).recording(legacy, () -> 0);
        if (trace) builder.visits(history, history.ids);
        var retried = new HashMap<>(step("one"));
        retried.put("retryable", true);
        builder.build(FlowDefinition.from(FlowBuilderTest.flow(List.of(retried, step("next")))), FlowBuilderTest.NO_FILES).apply(input());
        return consumed;
    }

    @Test
    void inputIsFrozenAtEntryAndForwardedOnceEvenWhenTheCallerThrowsAfterItsCalleesReturn() {
        var nested = new ArrayList<>(List.of("before"));
        var in = input().with(new Key<>("nested"), nested);
        var failure = new IllegalStateException("after successful delivery");
        Pipeline run = pipeline((e, rest) -> {
            nested.set(0, "after");
            rest.apply(e.withId("child"));
            nested.set(0, "later");
            rest.apply(e.withId("child"));
            throw failure;
        }, Stage.of(e -> e), step("one"), "all");
        assertSame(failure, assertThrows(IllegalStateException.class, () -> run.apply(in)));
        assertEquals(List.of(1L, 2L, 3L, 4L), history.visits.stream().map(VisitSink.Visit::ordinal).toList());
        var parent = history.visits.get(1);
        assertEquals(in.id(), parent.message());
        assertEquals("forwarded", parent.outcome());
        assertEquals(List.of("before"), parent.input().orElseThrow().properties().get("nested"));
        assertEquals(List.of("after"), parent.output().orElseThrow().properties().get("nested"));
        assertEquals("child", parent.output().orElseThrow().message());
        assertEquals("policy", parent.output().orElseThrow().availability());
        assertNotEquals(history.visits.get(2).id(), history.visits.get(3).id());
        assertEquals("threw", history.terminals.getFirst().outcome());
        assertEquals(parent.id(), legacy.timeline("child").await().getFirst().visitId().orElseThrow());
    }

    @Test
    void discardedAndSuccessfulTriesHaveIndependentLogsWithoutBackoffOrProvisionalOutput() throws Exception {
        var calls = new AtomicInteger();
        var tries = new HashMap<>(step("one"));
        tries.put("retryable", true);
        var consumed = new ArrayList<String>();
        Pipeline run = pipeline((e, rest) -> {
            int attempt = calls.incrementAndGet();
            VisitLog.current().log(System.Logger.Level.TRACE, () -> "try-" + attempt);
            rest.apply(e.withHeader("try", String.valueOf(attempt)));
            if (attempt == 1) throw new IllegalStateException("discard");
            return e;
        }, Stage.of(e -> { consumed.add(e.header("try").orElseThrow()); return e; }), tries, "all");
        var in = input();
        var task = new FutureTask<>(() -> run.apply(in));
        Thread.ofVirtual().start(task);
        while (!task.isDone()) {
            if (runtime.timer().pending() > 0 && runtime.timer().nextDelay().compareTo(Duration.ofMillis(20)) <= 0) {
                runtime.clock().advance(runtime.timer().nextDelay());
            }
            Thread.yield();
        }
        task.get();
        assertEquals(List.of("2"), consumed);
        var failed = history.visits.get(1);
        assertEquals("failed", failed.outcome());
        assertTrue(failed.discarded());
        assertTrue(failed.output().isEmpty());
        assertEquals("try-1", failed.log().lines().getFirst().text());
        var success = history.visits.get(2);
        assertEquals("forwarded", success.outcome());
        assertEquals(0, failed.durationNanos());
        assertEquals(0, success.durationNanos());
        assertEquals("try-2", success.log().lines().getFirst().text());
        assertEquals("returned", history.terminals.getFirst().outcome());
        assertEquals(1, history.starts.size());
    }

    @Test
    void errorsSelectsOnlyFailedVisitsAndStepOverridesInheritThePayloadPolicy() {
        var first = new HashMap<>(step("one"));
        first.put("recording", Map.of("level", "all"));
        var in = input();
        var filtered = pipeline((e, rest) -> e.withHeader("filtered", "one"), Stage.of(e -> e), first, "errors");
        filtered.apply(in);
        var visit = history.visits.getLast();
        assertEquals("returned", visit.outcome());
        assertEquals("policy", visit.output().orElseThrow().availability());
        assertEquals("one", visit.output().orElseThrow().headers().get("filtered"));
        var omitted = pipeline((e, rest) -> e, Stage.of(e -> e), step("one"), "errors");
        omitted.apply(input());
        assertTrue(history.visits.getLast().input().isEmpty());
        assertTrue(history.visits.getLast().output().isEmpty());
        assertEquals(2, history.starts.size());
    }
}
