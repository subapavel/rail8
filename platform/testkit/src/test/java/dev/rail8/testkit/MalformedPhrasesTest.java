package dev.rail8.testkit;

import dev.rail8.api.text.Phrase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.testkit.engine.EngineTestKit;
import org.junit.platform.testkit.engine.Events;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;

/**
 * Each contract suite fails every case in which a malformed phrase is built, here one whose template
 * names a placeholder it is given no argument for, while the same suites pass the same components otherwise.
 */
class MalformedPhrasesTest {

    private static final String CHECK = "every phrase the component built is well formed";
    private static final AtomicInteger CODES = new AtomicInteger();

    /** Builds a malformed phrase under a code of its own: Phrase warns once per code. */
    static void buildMalformed() {
        assertTrue(Phrase.of("malformed-" + CODES.incrementAndGet(), "{missing}").malformed(), "fixture: the phrase is malformed");
    }

    static class AdapterBuildingOne extends InMemoryAdapterContractTest.Over {
        @Override protected InMemoryAdapter adapter() { return new InMemoryAdapter(); }

        @BeforeEach void buildOne() { buildMalformed(); }
    }

    static class ComponentBuildingOne extends LoopbackComponentContractTest {
        @BeforeEach void buildOne() { buildMalformed(); }
    }

    static class PollingBuildingOne extends PollingConsumerContractSelfTest.VariantPollingContractTest {
        @BeforeEach void buildOne() { buildMalformed(); }
    }

    @Test
    void theAdapterSuiteFailsEachCaseThatBuildsOne() {
        assertEachRunCaseFailsAtTheCheck(AdapterBuildingOne.class);
    }

    @Test
    void theComponentSuiteFailsEachCaseThatBuildsOne() {
        assertEachRunCaseFailsAtTheCheck(ComponentBuildingOne.class);
    }

    @Test
    void thePollingSuiteFailsEachCaseThatBuildsOne() {
        assertEachRunCaseFailsAtTheCheck(PollingBuildingOne.class);
    }

    /** Every case of {@code suite} failed, at the check of malformed phrases. */
    private static void assertEachRunCaseFailsAtTheCheck(Class<?> suite) {
        Events cases = EngineTestKit.engine("junit-jupiter").selectors(selectClass(suite)).execute().testEvents();
        assertEquals(0, cases.succeeded().count(), "no case passed");
        assertTrue(cases.failed().count() > 0, "cases failed");
        List<Throwable> failures = cases.failed().stream()
                .map(e -> e.getPayload(TestExecutionResult.class).flatMap(TestExecutionResult::getThrowable).orElseThrow()).toList();
        for (Throwable failure : failures) assertTrue(said(failure, CHECK), "failed at the check: " + failure);
        assertEquals(List.of(), List.of(java.util.logging.Logger.getLogger(Phrase.class.getName()).getHandlers()),
                "no listener left on Phrase's logger after the cases");
    }

    /** {@code failure}, or one it suppressed, says {@code text}. */
    private static boolean said(Throwable failure, String text) {
        if (String.valueOf(failure.getMessage()).contains(text)) return true;
        for (Throwable s : failure.getSuppressed()) if (said(s, text)) return true;
        return false;
    }
}
