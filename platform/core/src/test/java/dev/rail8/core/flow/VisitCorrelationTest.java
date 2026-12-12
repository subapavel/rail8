package dev.rail8.core.flow;

import dev.rail8.api.Stage;
import dev.rail8.core.record.Recorder;
import dev.rail8.core.record.RecordingPolicy;
import dev.rail8.core.record.Snapshot;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertTrue;

class VisitCorrelationTest {
    @Test
    void aSeparateLegacyObservationDoesNotInheritTheForwardingVisitToken() {
        var fixture = new StepVisitsTest();
        var recorder = new Recorder(fixture.legacy, fixture.runtime.clock(), () -> 0, Map.of());
        var separate = new AtomicReference<Snapshot>();
        var run = fixture.pipeline((e, rest) -> {
            rest.apply(e);
            separate.set(recorder.startSnapshot(e.withHeader("other", "value"), "", RecordingPolicy.DEFAULT));
            return e;
        }, Stage.of(e -> e), fixture.step("one"), "all");
        run.apply(fixture.input());
        assertTrue(separate.get().visitId().isEmpty());
    }
}
