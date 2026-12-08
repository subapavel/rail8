package dev.rail8.core.flow;

import dev.rail8.api.Envelope;
import dev.rail8.api.Expressions;
import dev.rail8.api.Headers;
import dev.rail8.api.Key;
import dev.rail8.api.Pipeline;
import dev.rail8.api.Stage;
import dev.rail8.api.StepConfig;
import dev.rail8.api.StepFactory;
import dev.rail8.api.StepResources;
import dev.rail8.testkit.FakeRuntime;
import io.vertx.core.buffer.Buffer;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The builder's built-in route / filter / extractKey / validate, configured as the flow schema writes them, over a
 * registered expression language; here a tiny header language ({@code name=value} tests, {@code name} reads) so
 * core is tested without XML — the xpath language lives in rail8-step-xslt.
 */
class BuiltInStepsTest {

    /** {@code name=value} is a condition on a header; {@code name} is a header's value; {@code !} is a compile error. */
    static final Expressions HEADERS = new Expressions() {
        @Override public String language() { return "header"; }
        @Override public Predicate<Envelope> predicate(String expression, StepResources resources) {
            int eq = expression.indexOf('=');
            if (eq < 1) throw new IllegalArgumentException("not a header condition: " + expression);
            return e -> expression.substring(eq + 1).equals(e.headers().get(expression.substring(0, eq)));
        }
        @Override public Function<Envelope, Optional<String>> value(String expression, StepResources resources) {
            if (expression.startsWith("!")) throw new IllegalArgumentException("not a header name: " + expression);
            return e -> e.header(expression);
        }
    };

    final FakeRuntime rt = FakeRuntime.create();
    final FlowBuilder builder = new FlowBuilder(rt.runtime(), List.of(), List.of(HEADERS), Map.of());
    final Key<String> PARTNER = new Key<>("PARTNER");

    Pipeline build(Map<String, Object>... steps) {
        return builder.build(FlowDefinition.from(FlowBuilderTest.flow(List.of(steps))), FlowBuilderTest.NO_FILES);
    }

    Envelope invoice(String currency) {
        return rt.ingress("f", Headers.empty().with("currency", currency).with("id", "4711"), Buffer.buffer("<Invoice/>"));
    }

    @Test
    void routeFilterExtractKeyAndValidateFromTheFlowDocument() {
        Pipeline p = build(
                Map.of("type", "validate", "id", "a00001", "language", "header", "required", "id=4711"),
                Map.of("type", "extractKey", "id", "a00019", "language", "header", "key", "invoiceId", "xpath", "id"),
                Map.of("type", "route", "id", "a00002", "language", "header", "prop", "PARTNER",
                        "routes", List.of(Map.of("when", "currency=CZK", "set", "domestic")), "otherwise", "foreign"),
                Map.of("type", "filter", "id", "a00003", "name", "onlyDomestic", "language", "header", "when", "currency=CZK"));
        Envelope czk = p.apply(invoice("CZK"));
        assertEquals(Optional.of("4711"), czk.key("invoiceId"));
        assertEquals(Optional.of("domestic"), czk.get(PARTNER));
        assertEquals(4, czk.step(), "validate, extractKey, route, filter: four steps, all without a new body");
        Envelope eur = p.apply(invoice("EUR"));
        assertEquals(Optional.of("foreign"), eur.get(PARTNER));
        assertEquals(3, eur.step(), "filtered at step 4: handed back as the output of step 3");
        ValidationFailedException failed = assertThrows(ValidationFailedException.class, () -> p.apply(rt.ingress("f", Headers.empty(), Buffer.buffer("<x/>"))));
        assertEquals("validate", failed.step());
        assertEquals("id=4711", failed.expression());
        assertTrue(failed.getMessage().contains("validate") && failed.getMessage().contains("id=4711"), failed.getMessage());
        assertSaid(failed, "validation-failed");
    }

    @Test
    void extractKeyWithoutAValueKeepsNoKeyAndRouteWithoutOtherwiseFails() {
        Pipeline p = build(Map.of("type", "extractKey", "id", "a00004", "name", "k", "language", "header", "key", "orderNo", "xpath", "order"));
        assertEquals(Optional.empty(), p.apply(invoice("CZK")).key("orderNo"));
        Pipeline strict = build(Map.of("type", "route", "id", "a00005", "language", "header", "prop", "PARTNER",
                "routes", List.of(Map.of("when", "currency=CZK", "set", "domestic"))));
        assertEquals(Optional.of("domestic"), strict.apply(invoice("CZK")).get(PARTNER));
        assertTrue(assertThrows(IllegalStateException.class, () -> strict.apply(invoice("EUR"))).getMessage().contains("PARTNER"));
    }

    @Test
    void aBadConfigurationIsABuildErrorNamingTheStep() {
        String noLanguage = assertThrows(IllegalArgumentException.class, () -> build(Map.of("type", "filter", "id", "a00006", "name", "f", "when", "currency=CZK"))).getMessage();
        assertTrue(noLanguage.contains("xpath") && noLanguage.contains("'f'"), "the default language is xpath, and none is registered here: " + noLanguage);
        String badExpression = assertThrows(IllegalArgumentException.class, () -> build(Map.of("type", "filter", "id", "a00007", "name", "f", "language", "header", "when", "nonsense"))).getMessage();
        assertTrue(badExpression.contains("nonsense"), "compiled at build time: " + badExpression);
        String badValue = assertThrows(IllegalArgumentException.class, () -> build(Map.of("type", "extractKey", "id", "a00008", "name", "k", "language", "header", "key", "x", "xpath", "!bad"))).getMessage();
        assertTrue(badValue.contains("!bad"), badValue);
        assertTrue(assertThrows(IllegalArgumentException.class, () -> build(Map.of("type", "filter", "id", "a00009", "name", "f", "language", "header"))).getMessage().contains("'when'"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> build(Map.of("type", "validate", "id", "a00010", "name", "v", "language", "header"))).getMessage().contains("'required'"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> build(Map.of("type", "extractKey", "id", "a00020", "name", "k", "language", "header", "xpath", "id"))).getMessage().contains("'key'"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> build(Map.of("type", "route", "id", "a00011", "name", "r", "language", "header", "routes", List.of()))).getMessage().contains("'prop'"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> build(Map.of("type", "route", "id", "a00012", "name", "r", "language", "header", "prop", "P", "routes", List.of()))).getMessage().contains("'routes'"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> build(Map.of("type", "route", "id", "a00013", "name", "r", "language", "header", "prop", "P", "routes", "all"))).getMessage().contains("'routes'"));
        String badBranch = assertThrows(IllegalArgumentException.class, () -> build(Map.of("type", "route", "id", "a00014", "name", "r", "language", "header", "prop", "P",
                "routes", List.of(Map.of("when", "currency=CZK", "set", "d"), Map.of("when", "currency=EUR"))))).getMessage();
        assertTrue(badBranch.contains("routes[1]"), badBranch);
        String badSet = assertThrows(IllegalArgumentException.class, () -> build(Map.of("type", "route", "id", "a00015", "name", "r", "language", "header", "prop", "P",
                "routes", List.of(Map.of("when", "currency=CZK", "set", 1))))).getMessage();
        assertTrue(badSet.contains("routes[0]") && badSet.contains("'set'"), badSet);
        assertTrue(assertThrows(IllegalArgumentException.class, () -> build(Map.of("type", "route", "id", "a00016", "name", "r", "language", "header", "prop", "P",
                "routes", List.of("currency=CZK")))).getMessage().contains("routes[0]"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> new FlowBuilder(rt.runtime(), List.of(), List.of(HEADERS, HEADERS), Map.of())).getMessage().contains("'header'"));
    }

    /**
     * {@link FlowBuilder#BUILT_INS} are the types the platform handles itself: a step of each, with no factory registered and none
     * of its keys, fails for a missing key and never as an unknown type, while a type not listed is unknown; and a factory for a
     * built-in type, which would never be called, is refused ({@code process} included: the flow's definition replaces such a
     * step by its process's steps).
     */
    @Test
    void theBuiltInTypesNeedNoFactoryAndTakeNone() {
        assertEquals(Set.of("to", "route", "filter", "extractKey", "validate", "split", "process"), FlowBuilder.BUILT_INS);
        for (String type : FlowBuilder.BUILT_INS) {
            RuntimeException failed = assertThrows(RuntimeException.class, () -> build(Map.of("type", type, "id", "a00017", "name", "s", "language", "header")));
            assertFalse(String.valueOf(failed.getMessage()).contains("unknown step type"), type + " is built in: " + failed.getMessage());
        }
        assertTrue(assertThrows(IllegalArgumentException.class, () -> build(Map.of("type", "sign", "id", "a00018", "name", "s"))).getMessage().contains("unknown step type 'sign'"));
        StepFactory route = new StepFactory() {
            @Override public String type() { return "route"; }
            @Override public String configSchema() { return "{}"; }
            @Override public Stage create(StepConfig step, StepResources resources) { return (e, rest) -> rest.apply(e); }
        };
        String refused = assertThrows(IllegalArgumentException.class, () -> new FlowBuilder(rt.runtime(), List.of(route), List.of(HEADERS), Map.of())).getMessage();
        assertTrue(refused.contains("'route'") && refused.contains("built in"), refused);
        StepFactory process = new StepFactory() {
            @Override public String type() { return "process"; }
            @Override public String configSchema() { return "{}"; }
            @Override public Stage create(StepConfig step, StepResources resources) { return (e, rest) -> rest.apply(e); }
        };
        String processRefused = assertThrows(IllegalArgumentException.class, () -> new FlowBuilder(rt.runtime(), List.of(process), List.of(HEADERS), Map.of())).getMessage();
        assertTrue(processRefused.contains("'process'") && processRefused.contains("built in"), processRefused);
    }

    /** {@code failure} says the platform's phrase {@code code}, its English the failure's text (a Nack's reason). */
    static dev.rail8.api.text.Phrase assertSaid(Throwable failure, String code) {
        dev.rail8.api.text.Phrase said = assertInstanceOf(dev.rail8.api.text.Phrased.class, failure, "a phrase: " + failure).phrase();
        assertNotNull(said, failure.toString());
        assertEquals("platform", said.namespace(), "the platform's own sentence");
        assertEquals(code, said.code());
        assertEquals(failure instanceof dev.rail8.api.NackException n ? n.reason() : failure.getMessage(), said.english(), "its English is its text");
        return said;
    }
}
