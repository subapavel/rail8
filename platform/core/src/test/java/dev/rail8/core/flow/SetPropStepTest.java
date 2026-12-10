package dev.rail8.core.flow;

import dev.rail8.api.BlobKey;
import dev.rail8.api.Body;
import dev.rail8.api.BodyKind;
import dev.rail8.api.Envelope;
import dev.rail8.api.Expressions;
import dev.rail8.api.Fault;
import dev.rail8.api.Headers;
import dev.rail8.api.Key;
import dev.rail8.api.Pipeline;
import dev.rail8.api.StepResources;
import dev.rail8.api.Views;
import dev.rail8.api.text.Phrase;
import dev.rail8.core.pattern.SetProp;
import dev.rail8.testkit.FakeRuntime;
import io.vertx.core.buffer.Buffer;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The built-in {@code setProp}, configured as the flow file writes it, over a tiny language of headers: its value is a list of
 * header names separated by commas, and it selects the value of each of them the message has, in that order; {@code !} does
 * not compile. A constant never reads the message; an expression gives one value, the default for none or an empty string,
 * and fails the message for none without a default, for several, and for a value over 256 characters.
 */
class SetPropStepTest {

    /** The values of the headers named, comma-separated, that the message has, at most {@code max}; asked for each time in {@link #asked}. */
    static class HeaderValues implements Expressions {
        final AtomicInteger asked = new AtomicInteger();
        int failures;   // the first evaluations that fail, as a read of the body can for a moment

        @Override public String language() { return "h"; }
        @Override public Predicate<Envelope> predicate(String expression, StepResources resources) { throw new UnsupportedOperationException(); }
        @Override public Function<Envelope, Optional<String>> value(String expression, StepResources resources) { throw new UnsupportedOperationException(); }
        @Override public Function<Envelope, List<String>> values(String expression, int max, StepResources resources) {
            if (expression.startsWith("!")) throw new IllegalArgumentException("not a list of header names: " + expression);
            return e -> {
                if (asked.incrementAndGet() <= failures) throw new IllegalStateException("the body could not be read");
                List<String> found = new ArrayList<>();
                for (String name : expression.split(",")) e.header(name).filter(v -> found.size() < max).ifPresent(found::add);
                return found;
            };
        }
        @Override public BodyKind bodyKind() { return BodyKind.STREAM; }
    }

    /** A language that gives conditions and single values, not values. */
    static final Expressions NO_VALUES = new Expressions() {
        @Override public String language() { return "single"; }
        @Override public Predicate<Envelope> predicate(String expression, StepResources resources) { return e -> true; }
        @Override public Function<Envelope, Optional<String>> value(String expression, StepResources resources) { return e -> Optional.empty(); }
    };

    final FakeRuntime rt = FakeRuntime.create();
    final HeaderValues headers = new HeaderValues();
    final FlowBuilder builder = new FlowBuilder(rt.runtime(), List.of(), List.of(headers, NO_VALUES), Map.of());
    final Key<String> partner = new Key<>("PARTNER");

    @SafeVarargs
    final Pipeline build(Map<String, Object>... steps) {
        return builder.build(FlowDefinition.from(FlowBuilderTest.flow(List.of(steps))), FlowBuilderTest.NO_FILES);
    }

    static Map<String, Object> setProp(Object... pairs) {
        Map<String, Object> step = new HashMap<>(Map.of("type", "setProp", "id", "a00001", "name", "Partner", "prop", "PARTNER", "language", "h"));
        for (int i = 0; i < pairs.length; i += 2) {
            if (pairs[i + 1] == null) step.remove((String) pairs[i]);
            else step.put((String) pairs[i], pairs[i + 1]);
        }
        return step;
    }

    Envelope message(String... nameValues) {
        Headers h = Headers.empty();
        for (int i = 0; i < nameValues.length; i += 2) h = h.with(nameValues[i], nameValues[i + 1]);
        return rt.ingress("f", h, Buffer.buffer("<x/>"));
    }

    @Test
    void oneSelectedItemIsTheValue() {
        Envelope out = build(setProp("value", "partner")).apply(message("partner", "acme"));
        assertEquals(Optional.of("acme"), out.get(partner));
        assertEquals(1, out.step(), "one stage");
    }

    @Test
    void nothingSelectedTakesTheDefaultAndFailsWithoutOne() {
        assertEquals(Optional.of("other"), build(setProp("value", "partner", "default", "other")).apply(message()).get(partner));
        SetProp.SetPropFailedException none = assertThrows(SetProp.SetPropFailedException.class, () -> build(setProp("value", "partner")).apply(message()));
        Phrase said = BuiltInStepsTest.assertSaid(none, "setprop-none");
        assertEquals("PARTNER has no value: 'partner' selected nothing and the step has no default", said.english());
        assertEquals(Fault.Kind.INVALID, none.kind());
    }

    @Test
    void anEmptyStringIsNoValue() {
        assertEquals(Optional.of("other"), build(setProp("value", "partner", "default", "other")).apply(message("partner", "")).get(partner));
        BuiltInStepsTest.assertSaid(assertThrows(SetProp.SetPropFailedException.class, () -> build(setProp("value", "partner")).apply(message("partner", ""))),
                "setprop-none");
    }

    @Test
    void twoItemsFailTheMessageEvenWithADefault() {
        Pipeline p = build(setProp("value", "a,b,c", "default", "other"));
        SetProp.SetPropFailedException many = assertThrows(SetProp.SetPropFailedException.class, () -> p.apply(message("a", "x", "b", "y", "c", "z")));
        Phrase said = BuiltInStepsTest.assertSaid(many, "setprop-many");
        assertEquals("PARTNER has 2 values: 'a,b,c' selected more than one item; a prop holds one", said.english(), "asked for two: one more than a prop takes");
        assertEquals(Optional.of("y"), p.apply(message("b", "y")).get(partner), "one of them is the value");
    }

    @Test
    void aValueOver256CharactersFailsTheMessageAndIsNeverCut() {
        Pipeline p = build(setProp("value", "partner"));
        assertEquals(Optional.of("x".repeat(256)), p.apply(message("partner", "x".repeat(256))).get(partner));
        assertEquals(Optional.of("😀".repeat(256)), p.apply(message("partner", "😀".repeat(256))).get(partner), "counted in code points");
        SetProp.SetPropFailedException tooLong = assertThrows(SetProp.SetPropFailedException.class, () -> p.apply(message("partner", "x".repeat(257))));
        assertEquals("PARTNER would be 257 characters long; a prop's value is at most 256", BuiltInStepsTest.assertSaid(tooLong, "setprop-long").english());
    }

    @Test
    void aConstantNeverReadsTheMessage() {
        Envelope in = message();
        Body unreadable = Body.of(rt.blobs(), new BlobKey(in.id(), 0, "gone"), in.body().hash(), in.body().size());   // no such blob: opening it fails
        Envelope gone = new Envelope(in.id(), in.flow(), in.step(), in.headers(), in.props(), in.keys(), unreadable, in.attachments(), new Views());
        assertThrows(RuntimeException.class, () -> unreadable.whole(), "fixture: the body cannot be read");

        Envelope out = build(setProp("set", "domestic", "language", null)).apply(gone);

        assertEquals(Optional.of("domestic"), out.get(partner));
        assertEquals(0, headers.asked.get(), "no expression is evaluated");
    }

    @Test
    void aConstantNeedsNoBodyInTheWholeBodyCheck() {
        FakeRuntime small = FakeRuntime.create().withTreeLimit(16);
        Map<String, Object> flow = new HashMap<>(FlowBuilderTest.flow(List.of(setProp("set", "domestic", "language", null))));
        flow.put("limits", Map.of("maxBodyBytes", 1024));
        new FlowBuilder(small.runtime(), List.of(), List.of(BuiltInStepsTest.HEADERS), Map.of()).build(FlowDefinition.from(flow), FlowBuilderTest.NO_FILES);
        Map<String, Object> computed = new HashMap<>(FlowBuilderTest.flow(List.of(setProp("value", "/a", "language", null))));
        computed.put("limits", Map.of("maxBodyBytes", 1024));
        String refused = assertThrows(IllegalStateException.class, () -> new FlowBuilder(small.runtime(), List.of(), List.of(WHOLE), Map.of())
                .build(FlowDefinition.from(computed), FlowBuilderTest.NO_FILES)).getMessage();
        assertTrue(refused.contains("needs the whole body"), "a value takes its language's kind: " + refused);
    }

    /** The default language, here one that reads the whole body. */
    static final Expressions WHOLE = new HeaderValues() {
        @Override public String language() { return FlowBuilder.DEFAULT_LANGUAGE; }
        @Override public BodyKind bodyKind() { return BodyKind.WHOLE; }
    };

    @Test
    void aValueReplacesAnEarlierOneAndLeavesTheRestAsItWas() {
        Pipeline p = build(setProp("set", "first", "language", null), setProp("id", "a00002", "value", "partner"));
        Envelope in = message("partner", "second");
        Envelope out = p.apply(in);
        assertEquals(Optional.of("second"), out.get(partner));
        assertEquals(in.headers(), out.headers());
        assertEquals(in.keys(), out.keys());
        assertEquals(in.body(), out.body());
    }

    @Test
    void aBadExpressionIsRefusedAtLoad() {
        String refused = assertThrows(IllegalArgumentException.class, () -> build(setProp("value", "!x"))).getMessage();
        assertTrue(refused.contains("Partner") && refused.contains("!x") && refused.contains("not a list of header names"), refused);
    }

    @Test
    void aLanguageWithoutValuesIsRefusedAtLoadInPlainWords() {
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> build(setProp("value", "x", "language", "single")));
        assertTrue(refused.getMessage().contains("Partner") && refused.getMessage().contains("the language 'single' cannot give a value"), refused.getMessage());
        assertInstanceOf(UnsupportedOperationException.class, refused.getCause());
    }

    @Test
    void aRetryableStepIsRetried() {
        headers.failures = 1;
        Pipeline p = build(setProp("value", "partner", "retryable", true));
        Envelope in = message("partner", "acme");
        Envelope[] out = new Envelope[1];
        Thread t = Thread.ofVirtual().start(() -> out[0] = p.apply(in));
        while (t.isAlive()) { if (rt.timer().pending() > 1) rt.clock().advance(rt.timer().nextDelay()); Thread.onSpinWait(); Thread.yield(); }
        assertEquals(Optional.of("acme"), out[0].get(partner));
        assertEquals(2, headers.asked.get(), "failed once, retried once");
    }

    @Test
    void theReservedPrefixIsRefused() {
        String refused = assertThrows(IllegalArgumentException.class, () -> build(setProp("prop", "rail8.depth", "set", "x", "language", null))).getMessage();
        assertTrue(refused.startsWith("steps[0].prop 'rail8.depth' ('Partner')") && refused.contains("reserved"), refused);
    }

    @Test
    void exactlyOneOfSetAndValueAndTheirCompanionsOnlyWithValue() {
        assertTrue(refusal(setProp("value", "a", "set", "x")).startsWith("steps[0] ('Partner'): a setProp takes exactly one of set (a constant) and value (an expression), not both"));
        assertTrue(refusal(setProp()).startsWith("steps[0] ('Partner'): a setProp takes exactly one of set (a constant) and value (an expression), and has neither"));
        assertTrue(refusal(setProp("set", "x")).startsWith("steps[0].language ('Partner'): language goes only with value"));
        assertTrue(refusal(setProp("set", "x", "language", null, "default", "y")).startsWith("steps[0].default ('Partner'): default goes only with value"));
        assertTrue(refusal(setProp("set", "x".repeat(257), "language", null)).startsWith("steps[0].set ('Partner') must be text of 1 to 256 characters"));
        assertTrue(refusal(setProp("value", "a", "default", "x".repeat(257))).startsWith("steps[0].default ('Partner') must be text of 1 to 256 characters"));
        assertTrue(refusal(setProp("value", "a".repeat(1025))).startsWith("steps[0].value ('Partner') must be text of 1 to 1024 characters"));
        assertTrue(refusal(setProp("value", "")).startsWith("steps[0].value ('Partner') must be text"));
        assertTrue(refusal(setProp("prop", null, "value", "a")).startsWith("steps[0].prop ('Partner') is required"));
    }

    private static String refusal(Map<String, Object> step) {
        return assertThrows(IllegalArgumentException.class, () -> FlowDefinition.from(FlowBuilderTest.flow(List.of(step)))).getMessage();
    }

    @Test
    void theListsThatNameTypesNameSetProp() {
        assertTrue(FlowBuilder.BUILT_INS.contains("setProp"), "no plugin may register it");
        assertEquals(Map.of("extractKey", "key", "setProp", "prop", "to", "byProp"), FlowDefinition.NAMES_A_KEY_OR_PROP, "the route names no prop");
    }
}
