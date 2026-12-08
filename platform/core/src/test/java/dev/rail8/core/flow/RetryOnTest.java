package dev.rail8.core.flow;

import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.NackException;
import dev.rail8.api.Stage;
import dev.rail8.api.StepConfig;
import dev.rail8.api.adapter.RetryCondition;
import dev.rail8.testkit.FakeRuntime;
import io.vertx.core.buffer.Buffer;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Function;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A send step's {@code retryOn} as the node loads it and as it decides: the list is checked against the conditions each adapter
 * the step sends to offers, and a failure of the step that met a condition is decided by it, one that met none, or came from
 * the steps after it, is not.
 */
class RetryOnTest {

    static final List<RetryCondition> HTTP = List.of(RetryCondition.of("connection", "Connection failed").byDefault(),
            RetryCondition.of("timeout", "Timed out").byDefault(), RetryCondition.coded("status", "Status code", 100, 599).byDefault("429,500-599"));
    static final List<RetryCondition> QUEUE = List.of(RetryCondition.of("connection", "Connection failed").byDefault());
    static final Function<String, List<RetryCondition>> OFFERED = type -> switch (type) {
        case "http" -> HTTP;
        case "queue" -> QUEUE;
        default -> List.of();
    };

    record Met(String condition, OptionalLong code) implements RetryCondition.Met { }

    static StepConfig step(Object retryOn) {
        Map<String, Object> config = new HashMap<>(Map.of("endpoint", "partner"));
        if (retryOn != null) config.put("retryOn", retryOn);
        return new StepConfig(2, "to", "send", List.of(new StepConfig.Label(Optional.of("send"), "to", Optional.empty())), false, config);
    }

    static RetryOn loaded(Object retryOn, String... adapters) {
        RetryOn r = RetryOn.of(step(retryOn), List.of(adapters), OFFERED);
        assertTrue(r != null, "loaded");
        return r;
    }

    static Map<String, Object> on(String condition) {
        return Map.of("on", condition);
    }

    static Map<String, Object> on(String condition, String codes) {
        return Map.of("on", condition, "codes", codes);
    }

    @Test
    void aStepWithoutRetryOnHasNone() {
        assertNull(RetryOn.of(step(null), List.of("direct"), OFFERED), "no list, nothing checked, even against an adapter offering none");
    }

    @Test
    void aListedConditionPassesAndAnotherIsFinal() {
        RetryOn r = loaded(List.of(on("connection"), on("status", "429,500-599")), "http");
        assertTrue(r.passes(new Met("connection", OptionalLong.empty())));
        assertFalse(r.passes(new Met("timeout", OptionalLong.empty())), "not listed");
        assertTrue(r.passes(new Met("status", OptionalLong.of(429))));
        assertTrue(r.passes(new Met("status", OptionalLong.of(500))));
        assertTrue(r.passes(new Met("status", OptionalLong.of(599))));
        assertFalse(r.passes(new Met("status", OptionalLong.of(404))), "a code outside the listed ranges");
        assertFalse(r.passes(new Met("status", OptionalLong.of(430))));
        assertFalse(r.passes(new Met("status", OptionalLong.empty())), "a coded condition met without a code");
    }

    @Test
    void anEmptyListLetsNoConditionPass() {
        RetryOn r = loaded(List.of(), "http");
        for (RetryCondition c : HTTP) assertFalse(r.passes(new Met(c.name(), c.coded() ? OptionalLong.of(503) : OptionalLong.empty())), c.name());
    }

    @Test
    void aBadListIsRefusedNamingTheStep() {
        Map<String, Object[]> bad = new LinkedHashMap<>();
        bad.put("the adapter 'direct' offers no retry condition", new Object[] {List.of(), List.of("direct")});
        bad.put("the adapter 'direct' offers no retry condition ", new Object[] {List.of(on("connection")), List.of("http", "direct")});
        bad.put("must be a list of conditions", new Object[] {"connection", List.of("http")});
        bad.put("lists more than 16 conditions", new Object[] {IntStream.range(0, 17).mapToObj(i -> on("connection")).toList(), List.of("http")});
        bad.put("must be an object with 'on'", new Object[] {List.of("connection"), List.of("http")});
        bad.put("must be an object with 'on' ", new Object[] {List.of(Map.of("codes", "500")), List.of("http")});
        bad.put("an entry takes on and codes", new Object[] {List.of(Map.of("on", "connection", "when", "always")), List.of("http")});
        bad.put("codes must be a string", new Object[] {List.of(Map.of("on", "status", "codes", 500)), List.of("http")});
        bad.put("offers no condition 'refused'", new Object[] {List.of(on("refused")), List.of("http")});
        bad.put("the adapter 'queue' offers no condition 'timeout'", new Object[] {List.of(on("timeout")), List.of("http", "queue")});
        bad.put("'status' takes codes: name them", new Object[] {List.of(on("status")), List.of("http")});
        bad.put("'connection' takes no codes", new Object[] {List.of(on("connection", "1")), List.of("http")});
        bad.put("are not codes and ranges joined by commas", new Object[] {List.of(on("status", "5xx")), List.of("http")});
        bad.put("are not codes and ranges joined by commas ", new Object[] {List.of(on("status", "500,")), List.of("http")});
        bad.put("the range 599-500 ends below its start", new Object[] {List.of(on("status", "599-500")), List.of("http")});
        bad.put("takes codes from 100 to 599, not 99", new Object[] {List.of(on("status", "99")), List.of("http")});
        bad.put("takes codes from 100 to 599, not 500-600", new Object[] {List.of(on("status", "500-600")), List.of("http")});
        bad.put("'connection' is listed twice", new Object[] {List.of(on("connection"), on("connection")), List.of("http")});
        List<String> wrong = new ArrayList<>();
        bad.forEach((says, given) -> {
            @SuppressWarnings("unchecked") List<String> adapters = (List<String>) given[1];
            try {
                RetryOn.of(step(given[0]), adapters, OFFERED);
                wrong.add(says + ": loaded");
            } catch (IllegalArgumentException e) {
                if (!e.getMessage().startsWith("step 'send' (step 2, to): retryOn") || !e.getMessage().contains(says.strip())) wrong.add(says + ": " + e.getMessage());
            }
        });
        assertEquals(List.of(), wrong);
    }

    @Test
    void everyAdapterOfAByPropStepMustOfferEachListedCondition() {
        RetryOn r = loaded(List.of(on("connection")), "http", "queue");
        assertTrue(r.passes(new Met("connection", OptionalLong.empty())));
    }

    @Test
    void theStepsOwnFailureIsDecidedAndOneFromTheStepsAfterItIsNot() throws Exception {
        RetryOn r = loaded(List.of(on("status", "503")), "http");
        Envelope in = FakeRuntime.create().ingress("f", Headers.empty(), Buffer.buffer("x"));
        Throwable unavailable = new NackException("HTTP 503", true).initCause(new SimpleMet("status", 503));
        Throwable notFound = new SimpleMet("status", 404);
        Throwable plain = new IllegalStateException("no condition");

        assertSame(unavailable, assertThrows(NackException.class, () -> r.wrap(Stage.of(e -> { throw (NackException) unavailable; })).apply(in, e -> e)));
        assertEquals(RetryOn.Decision.PASS, RetryOn.decided(unavailable));
        assertThrows(SimpleMet.class, () -> r.wrap(Stage.of(e -> { throw (SimpleMet) notFound; })).apply(in, e -> e));
        assertEquals(RetryOn.Decision.FINAL, RetryOn.decided(notFound));
        assertThrows(IllegalStateException.class, () -> r.wrap(Stage.of(e -> { throw (IllegalStateException) plain; })).apply(in, e -> e));
        assertEquals(RetryOn.Decision.NONE, RetryOn.decided(plain), "a failure that met no condition");

        Throwable later = new SimpleMet("status", 404);
        assertThrows(SimpleMet.class, () -> r.wrap(Stage.of(e -> e)).apply(in, e -> { throw (SimpleMet) later; }));
        assertEquals(RetryOn.Decision.NONE, RetryOn.decided(later), "a failure of a later step is that step's to decide");

        Throwable copy = new IllegalStateException("scrubbed");
        RetryOn.carry(notFound, copy);
        assertEquals(RetryOn.Decision.FINAL, RetryOn.decided(copy), "a copy is decided as its original");
        assertEquals(RetryOn.Decision.NONE, RetryOn.decided(new IllegalStateException("wrapping", notFound)), "a wrap is not decided");
    }

    /** A failure that is itself the condition it met. */
    static final class SimpleMet extends RuntimeException implements RetryCondition.Met {
        private final String condition;
        private final long code;

        SimpleMet(String condition, long code) {
            super(condition + " " + code);
            this.condition = condition;
            this.code = code;
        }

        @Override public String condition() { return condition; }

        @Override public OptionalLong code() { return OptionalLong.of(code); }
    }
}
