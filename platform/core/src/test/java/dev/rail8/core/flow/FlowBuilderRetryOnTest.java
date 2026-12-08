package dev.rail8.core.flow;

import dev.rail8.api.EndpointConfig;
import dev.rail8.api.adapter.RetryCondition;
import dev.rail8.core.record.InMemoryMessageStore;
import dev.rail8.testkit.FakeRuntime;
import dev.rail8.testkit.RecordingComponent;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static dev.rail8.core.flow.FlowWorkerTest.NO_FILES;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A send step's {@code retryOn} is checked as its flow is built, against the conditions the adapters it sends to offer: the
 * adapter a step of {@code schemaVersion: 2} names, and the type of each endpoint a step of {@code schemaVersion: 1} may send
 * to, every one a {@code byProp} step names. Only a send step takes it.
 */
class FlowBuilderRetryOnTest {

    static final List<RetryCondition> OFFERED = List.of(RetryCondition.of("connection", "Connection failed").byDefault(),
            RetryCondition.coded("status", "Status code", 100, 599).byDefault("429,500-599"));
    static final List<Map<String, Object>> CONNECTION = List.of(Map.of("on", "connection"));

    final FakeRuntime rt = FakeRuntime.create().withComponent(new RecordingComponent("mock")).withComponent(new RecordingComponent("queue"))
            .withComponent(new ConnectionSendTest.Partner(true));
    final Map<String, EndpointConfig> endpoints = Map.of("partner", new EndpointConfig("partner", URI.create("mock://partner"), Map.of()),
            "billing", new EndpointConfig("billing", URI.create("queue://billing"), Map.of()));

    FlowBuilder builder(Function<String, List<RetryCondition>> offered) {
        return new FlowBuilder(rt.runtime(), List.of(), List.of(), endpoints).recording(new InMemoryMessageStore(), () -> 0)
                .connections(new ConnectionSendTest.Sends()).retryConditions(offered);
    }

    static Map<String, Object> to(Map<String, Object> how, Object retryOn) {
        Map<String, Object> step = new HashMap<>(Map.of("type", "to", "id", TestIds.next(), "name", "send"));
        step.putAll(how);
        step.put("retryOn", retryOn);
        return step;
    }

    static FlowDefinition flow(Map<String, Object> step) {
        return FlowDefinition.from(DeliveryTest.flow("sync", List.of(step)));
    }

    String refusal(FlowBuilder b, FlowDefinition def) {
        return assertThrows(IllegalArgumentException.class, () -> b.build(def, NO_FILES)).getMessage();
    }

    @Test
    void aStepToAnAdapterThatOffersNoConditionIsRefused() {
        String refused = refusal(builder(type -> List.of()), flow(to(Map.of("endpoint", "partner"), List.of())));
        assertTrue(refused.contains("retryOn: the adapter 'mock' offers no retry condition"), refused);
    }

    @Test
    void aStepToAnAdapterThatOffersItsConditionsIsBuilt() {
        builder(type -> OFFERED).build(flow(to(Map.of("endpoint", "partner"), List.of(Map.of("on", "status", "codes", "500-599")))), NO_FILES);
        builder(type -> OFFERED).build(flow(to(Map.of("endpoint", "partner"), List.of())), NO_FILES);
    }

    @Test
    void everyEndpointAByPropStepNamesMustOfferEachListedCondition() {
        Map<String, Object> byProp = Map.of("byProp", "target", "endpoints", Map.of("a", "partner", "b", "billing"));
        String none = refusal(builder(type -> type.equals("mock") ? OFFERED : List.of()), flow(to(byProp, CONNECTION)));
        assertTrue(none.contains("the adapter 'queue' offers no retry condition"), none);
        Function<String, List<RetryCondition>> connectionOnly = type -> type.equals("mock") ? OFFERED : List.of(OFFERED.getFirst());
        String status = refusal(builder(connectionOnly), flow(to(byProp, List.of(Map.of("on", "status", "codes", "503")))));
        assertTrue(status.contains("the adapter 'queue' offers no condition 'status'"), status);
        builder(connectionOnly).build(flow(to(byProp, CONNECTION)), NO_FILES);
    }

    @Test
    void aStepOfSchemaVersionTwoIsCheckedAgainstItsAdapter() {
        Map<String, Object> doc = ConnectionSendTest.doc(ConnectionSendTest.HTTP_SENDER,
                List.of(ConnectionSendTest.send(Map.of("retryOn", List.of(Map.of("on", "timeout"))))));
        String refused = refusal(builder(type -> type.equals("partner") ? OFFERED : List.of()), FlowDefinition.from(doc));
        assertTrue(refused.contains("retryOn[0]: the adapter 'partner' offers no condition 'timeout'"), refused);
    }

    @Test
    void onlyASendStepTakesRetryOn() {
        Map<String, Object> filter = new HashMap<>(Map.of("type", "filter", "id", TestIds.next(), "name", "only", "when", "x=1"));
        filter.put("retryOn", CONNECTION);
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> FlowDefinition.from(DeliveryTest.flow("sync", List.of(filter))));
        assertEquals("step 'only' retryOn: only a send step (to) takes retryOn", refused.getMessage());
    }
}
