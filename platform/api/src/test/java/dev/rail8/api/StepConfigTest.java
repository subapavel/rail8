package dev.rail8.api;

import dev.rail8.api.StepConfig.Label;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The step SPI's value types: a step's config as a factory reads it, and what a factory may hold on to. */
class StepConfigTest {

    final StepConfig step = new StepConfig(2, "xslt", "a00002", List.of(new Label(Optional.of("toPartner"), "xslt", Optional.empty())), true,
            Map.of("stylesheet", "a.xsl", "n", 3, "empty", ""));

    static List<Label> named(String name, String type) { return List.of(new Label(Optional.of(name), type, Optional.empty())); }

    @Test
    void readsStringsAndNamesTheStepAndTheKeyWhenOneIsMissingOrNotAString() {
        assertEquals("a.xsl", step.requireString("stylesheet"));
        assertEquals(Optional.of("a.xsl"), step.string("stylesheet"));
        assertEquals(Optional.empty(), step.string("n"), "a number is not a string");
        assertEquals(Optional.empty(), step.string("empty"), "an empty string is as good as none");
        assertEquals(Optional.empty(), step.string("missing"));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> step.requireString("n"));
        assertTrue(e.getMessage().contains("step 'toPartner' (step 2,") && e.getMessage().contains("'n'"), e.getMessage());
        assertTrue(assertThrows(IllegalArgumentException.class, () -> step.requireString("missing")).getMessage().contains("'missing'"));
        assertEquals("step 'toPartner' (step 2, xslt)", step.toString(), "the step's number in the run, which a step of a local process has too");
        assertTrue(step.retryable());
        assertFalse(new StepConfig(1, "t", "a00001", named("n", "t"), false, Map.of()).retryable());
    }

    @Test
    void theNameJoinsTheChainsLabelsEachItsNameElseTheProcessItCallsElseItsType() {
        StepConfig inner = new StepConfig(4, "xslt", "m8q1ab/c2d3e4/q81mzc", List.of(
                new Label(Optional.of("Enrich customer"), "process", Optional.of("enrich")),
                new Label(Optional.empty(), "process", Optional.of("lookup")),
                new Label(Optional.empty(), "xslt", Optional.empty())), false, Map.of());
        assertEquals("Enrich customer/lookup/xslt", inner.name());
        assertEquals("m8q1ab/c2d3e4/q81mzc", inner.path());
        assertEquals("Enrich customer › lookup › xslt", inner.label(), "people read the chain with › between its labels");
        assertEquals("step 'Enrich customer › lookup › xslt' (step 4, xslt)", inner.toString(), "a failure text names the step by its labels");
    }

    @Test
    void theIndexStartsAtOneAndTheConfigIsACopy() {
        assertThrows(IllegalArgumentException.class, () -> new StepConfig(0, "t", "a00001", named("n", "t"), false, Map.of()), "ingress is 0; the first configured step is 1");
        assertThrows(NullPointerException.class, () -> new StepConfig(1, null, "a00001", named("n", "t"), false, Map.of()));
        assertThrows(NullPointerException.class, () -> new StepConfig(1, "t", null, named("n", "t"), false, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> new StepConfig(1, "t", "a00001", List.of(), false, Map.of()), "a step has its own label");
        var m = new java.util.HashMap<String, Object>(Map.of("k", "v"));
        StepConfig s = new StepConfig(1, "t", "a00001", named("n", "t"), false, m);
        m.put("k", "changed");
        assertEquals("v", s.config().get("k"));
        assertThrows(UnsupportedOperationException.class, () -> s.config().put("x", "y"));
    }

    @Test
    void resourcesResolveRelativeFilesAgainstTheBaseDirAndRefuseANonPositiveLimit() {
        Clock clock = Clock.fixed(Instant.EPOCH, ZoneOffset.UTC);
        Timer timer = (delay, task) -> () -> false;
        IdGenerator ids = () -> "id";
        BlobStore store = new InMemoryBlobStore(1024);
        StepResources r = new StepResources(clock, timer, ids, store, Hasher.sha256(), 1024, Path.of("packages/demo/flows"));
        assertEquals(Path.of("packages/demo/flows").toAbsolutePath().normalize().resolve("invoice-to-partner.xsl"), r.file("invoice-to-partner.xsl"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> r.file("../common.xsl")).getMessage().contains("leaves the flow's directory"), "a file above the flow's directory is refused (D-052)");
        assertTrue(assertThrows(IllegalArgumentException.class, () -> r.file("/abs/x.xsl")).getMessage().contains("leaves the flow's directory"), "an absolute path outside the flow's directory is refused (D-052)");
        assertEquals(1024L, r.maxBodyBytes());
        assertThrows(IllegalArgumentException.class, () -> new StepResources(clock, timer, ids, store, Hasher.sha256(), 0, Path.of("")));
        assertThrows(NullPointerException.class, () -> new StepResources(clock, timer, ids, store, Hasher.sha256(), 1, null));
        assertThrows(NullPointerException.class, () -> r.file(null));
    }
}
