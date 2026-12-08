package dev.rail8.core.dlq;

import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.NackException;
import dev.rail8.api.StepConfig;
import dev.rail8.api.text.Phrase;
import dev.rail8.core.record.Phrases;
import dev.rail8.core.record.Stamps;
import dev.rail8.testkit.FakeRuntime;
import io.vertx.core.buffer.Buffer;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ParkedPhraseTest {

    final FakeRuntime rt = FakeRuntime.create();
    final StepConfig step = new StepConfig(1, "send", "a00001", List.of(new StepConfig.Label(Optional.of("send"), "send", Optional.empty())), false, Map.of());

    @Test
    void aParkedFailureKeepsItsPhraseBesideItsText() {
        Envelope e = rt.ingress("f", Headers.empty(), Buffer.buffer("<in/>"));
        NackException failure = Stamps.stamp(new NackException(Phrase.of("refused", "refused"), false), "http");
        Parked parked = Parked.of(e, step, failure, FakeRuntime.T0, Map.of(), Optional.empty());
        assertEquals(failure.toString(), parked.error());
        assertEquals(Phrases.recorded(failure), parked.phrase());
        assertEquals("http", parked.phrase().get("scheme"));
        assertEquals(Map.of(), Parked.of(e, step, new IllegalStateException("boom"), FakeRuntime.T0, Map.of(), Optional.empty()).phrase());
    }
}
