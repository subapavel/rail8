package dev.rail8.core.flow;

import dev.rail8.api.Ack;
import dev.rail8.api.BodyKind;
import dev.rail8.api.Call;
import dev.rail8.api.Component;
import dev.rail8.api.Connection;
import dev.rail8.api.Consumer;
import dev.rail8.api.EndpointConfig;
import dev.rail8.api.Envelope;
import dev.rail8.api.Expressions;
import dev.rail8.api.Headers;
import dev.rail8.api.Health;
import dev.rail8.api.Inbound;
import dev.rail8.api.Outbound;
import dev.rail8.api.Pipeline;
import dev.rail8.api.Producer;
import dev.rail8.api.StepResources;
import dev.rail8.api.settings.Forms;
import dev.rail8.testkit.FakeRuntime;
import io.vertx.core.Future;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The cases in {@code flow-rule-cases.json}, which the flow editor's view runs too: the rules of step ids, step names, process calls
 * and the ways of routes, and the cut of a way's condition.
 * A case without problems loads, with each step numbered, at its path and labelled as its run says when it has one; a case with
 * problems is refused, and the refusal starts with the place of one of them, as the node writes a place
 * ({@code processes.enrich.steps[1].name}).
 * A turn of a route with prop into branches, which the editor makes, runs every message of its case through the flow before and
 * after, and each reaches the same receivers in the same order, or fails in both.
 */
class FlowRuleCasesTest {

    static JsonObject cases() throws IOException {
        try (InputStream in = FlowRuleCasesTest.class.getResourceAsStream("flow-rule-cases.json")) {
            assertNotNull(in, "flow-rule-cases.json");
            return new JsonObject(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    /** A path into the file, such as {@code ["processes", "enrich", "steps", 1, "name"]}, as the node names the place. */
    static String place(JsonArray path) {
        StringBuilder out = new StringBuilder();
        for (Object segment : path) {
            if (segment instanceof Number n) out.append('[').append(n.intValue()).append(']');
            else out.append(out.isEmpty() ? "" : ".").append(segment);
        }
        return out.toString();
    }

    @TestFactory
    Stream<DynamicTest> everyCaseIsJudgedAsTheEditorJudgesIt() throws IOException {
        return cases().getJsonArray("cases").stream().map(JsonObject.class::cast).map(c -> DynamicTest.dynamicTest(c.getString("name"), () -> {
            Map<String, Object> doc = new HashMap<>(FlowDefinitionTest.demo());
            doc.put("steps", c.getJsonArray("steps").getList());
            if (c.containsKey("processes")) doc.put("processes", c.getJsonObject("processes").getMap());
            JsonArray problems = c.getJsonArray("problems");
            if (problems.isEmpty()) {
                FlowDefinition loaded = assertDoesNotThrow(() -> FlowDefinition.from(doc));
                if (c.containsKey("run")) {
                    assertEquals(c.getJsonArray("run").getList(), loaded.steps().stream().map(s -> s.index() + " " + s.path() + " " + s.label()).toList());
                }
                return;
            }
            String refusal = assertThrows(IllegalArgumentException.class, () -> FlowDefinition.from(doc)).getMessage();
            List<String> places = problems.stream().map(p -> place(((JsonObject) p).getJsonArray("path"))).toList();
            assertTrue(places.stream().anyMatch(refusal::startsWith), "the refusal \"" + refusal + "\" starts with one of " + places);
        }));
    }

    @TestFactory
    Stream<DynamicTest> everyConditionIsCutAsTheEditorCutsIt() throws IOException {
        return cases().getJsonArray("cuts").stream().map(JsonObject.class::cast).map(c -> DynamicTest.dynamicTest(c.getString("name"),
                () -> assertEquals(c.getString("cut"), FlowDefinition.cut(c.getString("condition")))));
    }

    /** The language {@code header} of the turns' conditions: {@code name=value} holds when the message's header {@code name} is {@code value}. */
    static final Expressions HEADER = new Expressions() {
        @Override public String language() { return "header"; }
        @Override public Predicate<Envelope> predicate(String expression, StepResources resources) {
            int eq = expression.indexOf('=');
            if (eq < 1) throw new IllegalArgumentException("not a header condition: " + expression);
            return e -> expression.substring(eq + 1).equals(e.headers().get(expression.substring(0, eq)));
        }
        @Override public Function<Envelope, Optional<String>> value(String expression, StepResources resources) { return e -> e.header(expression); }
        @Override public BodyKind bodyKind() { return BodyKind.STREAM; }
    };

    /** A sending component that notes the connection of each send, in order, and replies with what it was sent. */
    static final class Receivers implements Component {
        final List<String> sent = new ArrayList<>();
        @Override public String scheme() { return "echo"; }
        @Override public Forms forms() { return FlowBuilderTest.EchoComponent.FORMS; }
        @Override public Consumer consumer(Inbound in, Function<Envelope, Future<Ack>> handler) { throw new UnsupportedOperationException(); }
        @Override public Producer producer(Outbound out) {
            String connection = out.connection().map(Connection::key).orElseThrow();
            return new Producer() {
                @Override public Future<Envelope> send(Envelope e, Call call) {
                    sent.add(connection);
                    return Future.succeededFuture(e);
                }
                @Override public Future<Void> close() { return Future.succeededFuture(); }
            };
        }
        @Override public Future<Health> health() { return Future.succeededFuture(Health.up()); }
    }

    /** The flow of a turn's case: its {@code steps} and {@code processes} in the demo flow. */
    static Map<String, Object> flowOf(JsonObject c) {
        Map<String, Object> doc = new HashMap<>(FlowDefinitionTest.demo());
        doc.put("steps", c.getJsonArray("steps").getList());
        if (c.containsKey("processes")) doc.put("processes", c.getJsonObject("processes").getMap());
        return doc;
    }

    /** Every text that {@code value} holds under the key {@code key}, and under {@code within} in a mapping that key holds, at any depth, into {@code into}. */
    static <T extends java.util.Collection<String>> T valuesOf(Object value, String key, String within, T into) {
        if (value instanceof Map<?, ?> m) m.forEach((k, v) -> {
            if (key.equals(k) && v instanceof String s) into.add(s);
            if (within != null && within.equals(k) && v instanceof Map<?, ?> inner) inner.values().forEach(e -> into.add(String.valueOf(e)));
            valuesOf(v, key, within, into);
        });
        if (value instanceof List<?> l) l.forEach(v -> valuesOf(v, key, within, into));
        return into;
    }

    /** What stands at {@code path} in {@code value}. */
    static Object at(Object value, List<?> path) {
        for (Object segment : path) value = segment instanceof Number n ? ((List<?>) value).get(n.intValue()) : ((Map<?, ?>) value).get(segment);
        return value;
    }

    /**
     * What {@code message} does in the flow {@code doc}, each endpoint it names sending to a receiver of that name: the receivers
     * it is sent to, in order, or null when it fails.
     */
    static List<String> run(Map<String, Object> doc, JsonObject message) {
        FakeRuntime rt = FakeRuntime.create();
        Receivers receivers = new Receivers();
        rt.withComponent(receivers);
        Map<String, EndpointConfig> endpoints = new LinkedHashMap<>();
        for (String name : valuesOf(doc, "endpoint", "endpoints", new TreeSet<>())) endpoints.put(name, new EndpointConfig(name, URI.create("echo://" + name), Map.of()));
        Pipeline pipeline = new FlowBuilder(rt.runtime(), List.of(), List.of(HEADER), endpoints).build(FlowDefinition.from(doc), Path.of(""));
        Headers headers = Headers.empty();
        for (Map.Entry<String, Object> h : message.getJsonObject("headers")) headers = headers.with(h.getKey(), String.valueOf(h.getValue()));
        try {
            pipeline.apply(rt.ingress("invoice-sync", headers, Buffer.buffer("<x/>")));
        } catch (RuntimeException failed) {
            return null;
        }
        return receivers.sent;
    }

    @TestFactory
    Stream<DynamicTest> everyTurnIntoBranchesRunsEachMessageAsTheRouteDid() throws IOException {
        return cases().getJsonArray("turns").stream().map(JsonObject.class::cast).map(c -> DynamicTest.dynamicTest(c.getString("name"), () -> {
            Map<String, Object> before = flowOf(c);
            assertDoesNotThrow(() -> FlowDefinition.from(before), "the flow before the turn loads");
            if (!c.containsKey("turned")) return;
            Map<String, Object> after = flowOf(c.getJsonObject("turned"));
            // the send after the route goes, every other id stays, and each id the turn adds is a new one
            List<Object> route = c.getJsonArray("route").getList();
            List<Object> send = new ArrayList<>(route);
            send.set(send.size() - 1, ((Number) route.getLast()).intValue() + 1);
            Set<String> old = valuesOf(before, "id", null, new TreeSet<>());
            old.remove((String) ((Map<?, ?>) at(before, send)).get("id"));
            Set<String> kept = valuesOf(after, "id", null, new TreeSet<>());
            kept.retainAll(valuesOf(before, "id", null, new TreeSet<>()));
            assertEquals(old, kept, "the ids of the flow after the turn that it had before");
            for (Object m : c.getJsonArray("messages")) {
                JsonObject message = (JsonObject) m;
                List<String> sent = message.getValue("sent") == null ? null : message.getJsonArray("sent").getList().stream().map(String::valueOf).toList();
                assertEquals(sent, run(before, message), "before the turn: " + message.getJsonObject("headers"));
                assertEquals(sent, run(after, message), "after the turn: " + message.getJsonObject("headers"));
            }
        }));
    }
}
