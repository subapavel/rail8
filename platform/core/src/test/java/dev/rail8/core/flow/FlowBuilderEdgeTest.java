package dev.rail8.core.flow;

import dev.rail8.api.Ack;
import dev.rail8.api.Call;
import dev.rail8.api.Component;
import dev.rail8.api.Consumer;
import dev.rail8.api.EndpointConfig;
import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.Health;
import dev.rail8.api.Inbound;
import dev.rail8.api.Outbound;
import dev.rail8.api.Pipeline;
import dev.rail8.api.Producer;
import dev.rail8.api.Stage;
import dev.rail8.api.StepConfig;
import dev.rail8.api.StepFactory;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Forms;
import dev.rail8.api.settings.Settings;
import dev.rail8.testkit.FakeRuntime;
import io.vertx.core.Future;
import io.vertx.core.buffer.Buffer;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.Optional;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The builder's refusals and the numbering wrapper's edges. */
class FlowBuilderEdgeTest {

    final FakeRuntime rt = FakeRuntime.create();

    static class NullComponent implements Component {
        @Override public String scheme() { return "null"; }
        @Override public Forms forms() { return new Forms(Settings.NONE, Settings.NONE, Map.of(Direction.OUT, Forms.Reach.CONNECTION)); }
        @Override public Consumer consumer(Inbound in, Function<Envelope, Future<Ack>> handler) { throw new UnsupportedOperationException(); }
        @Override public Producer producer(Outbound out) {
            return new Producer() {
                @Override public Future<Envelope> send(Envelope e, Call call) { return Future.succeededFuture(e); }
                @Override public Future<Void> close() { return Future.succeededFuture(); }
            };
        }
        @Override public Future<Health> health() { return Future.succeededFuture(Health.up()); }
    }

    static StepConfig step(int index, String type, Map<String, Object> config) { return new StepConfig(index, type, "a00001", List.of(new StepConfig.Label(Optional.of("s" + index), type, Optional.empty())), false, config); }

    @Test
    void twoFactoriesForOneTypeAreRefused() {
        StepFactory a = FlowBuilderTest.factory("x", s -> Stage.of(e -> e));
        StepFactory b = FlowBuilderTest.factory("x", s -> Stage.of(e -> e));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> new FlowBuilder(rt.runtime(), List.of(a, b), List.of(), Map.of()));
        assertTrue(e.getMessage().contains("'x'"), e.getMessage());
    }

    @Test
    void theNumberingWrapperAdvancesAnUnchangedStepLeavesANumberedOneAndRefusesOneThatWentPast() {
        Envelope in = rt.ingress("f", Headers.empty(), Buffer.buffer("<x/>"));
        StepConfig two = step(2, "t", Map.of());
        Envelope atOne = in.advance();
        assertEquals(2, FlowBuilder.numbered(Stage.of(e -> e.withHeader("h", "v")), two).apply(atOne, e -> e).step(), "headers only: advanced to 2");
        assertEquals(2, FlowBuilder.numbered(Stage.of(e -> e.next(rt.store(e, Buffer.buffer("<y/>")))), two).apply(atOne, e -> e).step(), "a new body is already at 2");
        assertEquals(2, FlowBuilder.numbered(Stage.of(e -> e), two).apply(in, e -> e).step(), "two steps behind: advanced twice");
        Stage past = Stage.of(e -> e.advance().advance().advance());
        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> FlowBuilder.numbered(past, two).apply(atOne, e -> e));
        assertTrue(ex.getMessage().contains("s2") && ex.getMessage().contains("step 4"), ex.getMessage());
        Envelope kept = in.withHeader("a", "b");
        Envelope filtered = FlowBuilder.numbered((e, rest) -> kept, two).apply(in, e -> { throw new AssertionError("rest must not run"); });
        assertSame(kept, filtered, "a stage that does not hand on is not numbered: the rest never runs");
    }

    /** A {@code to} step through an adapter that only takes messages in is refused at build, naming the step, the endpoint and the adapter; no producer is built. */
    @Test
    void aSendThroughAnAdapterThatDoesNotSendIsRefusedAtBuild() {
        java.util.concurrent.atomic.AtomicInteger built = new java.util.concurrent.atomic.AtomicInteger();
        rt.withComponent(new NullComponent() {
            @Override public String scheme() { return "inonly"; }
            @Override public Forms forms() { return new Forms(Settings.NONE, Settings.NONE, Map.of(Direction.IN, Forms.Reach.NO_CONNECTION)); }
            @Override public Producer producer(Outbound out) { built.incrementAndGet(); return super.producer(out); }
        });
        FlowBuilder builder = new FlowBuilder(rt.runtime(), List.of(), List.of(), Map.of("door", new EndpointConfig("door", URI.create("inonly://door"), Map.of())));
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> builder.build(FlowDefinition.from(FlowBuilderTest.flow(List.of(
                Map.of("type", "to", "id", "a00001", "name", "send", "endpoint", "door")))), FlowBuilderTest.NO_FILES));
        assertTrue(refused.getMessage().contains("send") && refused.getMessage().contains("'door'") && refused.getMessage().contains("'inonly' does not send"), refused.getMessage());
        assertEquals(0, built.get(), "no producer built");
    }

    @Test
    void toStepRefusesABadEndpointsMapAndAMissingPropAtRunTime() {
        rt.withComponent(new NullComponent());
        FlowBuilder builder = new FlowBuilder(rt.runtime(), List.of(), List.of(), Map.of("n", new EndpointConfig("n", URI.create("null://x"), Map.of())));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> builder.build(FlowDefinition.from(FlowBuilderTest.flow(List.of(
                Map.of("type", "to", "id", "a00002", "name", "send", "byProp", "P", "endpoints", Map.of())))), FlowBuilderTest.NO_FILES)).getMessage().contains("endpoints"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> builder.build(FlowDefinition.from(FlowBuilderTest.flow(List.of(
                Map.of("type", "to", "id", "a00003", "name", "send", "byProp", "P")))), FlowBuilderTest.NO_FILES)).getMessage().contains("endpoints"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> builder.build(FlowDefinition.from(FlowBuilderTest.flow(List.of(
                Map.of("type", "to", "id", "a00004", "name", "send", "endpoint", "")))), FlowBuilderTest.NO_FILES)).getMessage().contains("endpoint"), "an empty endpoint name");
        assertTrue(assertThrows(IllegalArgumentException.class, () -> builder.build(FlowDefinition.from(FlowBuilderTest.flow(List.of(
                Map.of("type", "to", "id", "a00005", "name", "send")))), FlowBuilderTest.NO_FILES)).getMessage().contains("byProp"), "neither endpoint nor byProp");
        Pipeline p = builder.build(FlowDefinition.from(FlowBuilderTest.flow(List.of(
                Map.of("type", "to", "id", "a00006", "name", "send", "byProp", "P", "endpoints", Map.of("a", "n"))))), FlowBuilderTest.NO_FILES);
        IllegalStateException unset = assertThrows(IllegalStateException.class, () -> p.apply(rt.ingress("f", Headers.empty(), Buffer.buffer("<x/>"))));
        assertTrue(unset.getMessage().contains("P") && unset.getMessage().contains("send"), unset.getMessage());
        BuiltInStepsTest.assertSaid(unset, "route-prop-unset");
        IllegalStateException none = assertThrows(IllegalStateException.class,
                () -> p.apply(rt.ingress("f", Headers.empty(), Buffer.buffer("<x/>")).with(new dev.rail8.api.Key<String>("P"), "b")));
        assertEquals("step 'send' (step 1, to): no endpoint for P = 'b' ([a])", none.getMessage());
        assertEquals(dev.rail8.api.text.Phrase.quote("b"), BuiltInStepsTest.assertSaid(none, "route-no-endpoint").values().get("value"), "the prop's value quoted");
        Pipeline direct = builder.build(FlowDefinition.from(FlowBuilderTest.flow(List.of(Map.of("type", "to", "id", "a00007", "name", "send", "endpoint", "n")))), FlowBuilderTest.NO_FILES);
        assertEquals(1, direct.apply(rt.ingress("f", Headers.empty(), Buffer.buffer("<x/>"))).step());
    }

    @Test
    void theFlowsRetryPolicyIsReadFromTheDocument() {
        assertEquals(Duration.ofMillis(10), FlowDefinition.from(FlowBuilderTest.flow(List.of(Map.of("type", "t", "id", "a00008", "name", "n")))).retry().initial());
    }
}
