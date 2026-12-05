package dev.rail8.core.record;

import dev.rail8.api.Fault;
import dev.rail8.api.NackException;
import dev.rail8.api.text.Phrase;
import dev.rail8.api.text.Phrased;
import dev.rail8.api.text.PhrasedException;
import dev.rail8.api.text.Ref;
import dev.rail8.core.flow.RunStoppedException;
import dev.rail8.core.flow.Runs;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PhrasesTest {

    @Test
    void aStampedComponentPhraseIsRecordedWithItsSchemeAndCutToItsLimitsWhileItsTextStaysWhole() {
        String said = "x".repeat(3000);
        NackException nack = Stamps.stamp(new NackException(Phrase.of("refused", "{path} refused: {said}", "path", Ref.setting("path"),
                "said", Phrase.quote(said)), false), "http");
        Map<String, Object> recorded = Phrases.recorded(nack);
        assertEquals(List.of("namespace", "scheme", "code", "template", "values", "refs"), List.copyOf(recorded.keySet()));
        assertEquals("component", recorded.get("namespace"));
        assertEquals("http", recorded.get("scheme"));
        String quote = (String) ((Map<?, ?>) ((Map<?, ?>) recorded.get("values")).get("said")).get("quote");
        assertEquals(2048, quote.length());
        assertTrue(quote.endsWith("…"));
        assertEquals(Map.of("kind", "setting", "key", "path"), ((Map<?, ?>) recorded.get("refs")).get("path"));
        assertTrue(nack.reason().endsWith(said), "the failure's own text is not cut");
    }

    @Test
    void aPlatformPhraseKeepsItsCauseAndHasNoScheme() {
        PhrasedException failure = new PhrasedException(Phrase.platform("outer", "outer {n}", "n", 1L).because(Phrase.of("inner", "inner")), Fault.Kind.INTERNAL);
        Stamps.stamp(failure, "http");
        Map<String, Object> recorded = Phrases.recorded(failure);
        assertFalse(recorded.containsKey("scheme"));
        assertEquals("inner", ((Map<?, ?>) recorded.get("cause")).get("code"));
    }

    @Test
    void aStampedComponentCauseOfAPlatformPhraseKeepsTheSchemeItsFailureWasStampedWith() {
        NackException refused = Stamps.stamp(new NackException(Phrase.of("refused", "refused"), false), "sftp");
        Map<String, Object> recorded = Phrases.recorded(new RunStoppedException(new Runs.TimeLimit(Duration.ofSeconds(5)), refused));
        assertEquals("platform", recorded.get("namespace"));
        assertFalse(recorded.containsKey("scheme"));
        Map<?, ?> cause = (Map<?, ?>) recorded.get("cause");
        assertEquals(List.of("namespace", "scheme", "code", "template", "values", "refs"), List.copyOf(cause.keySet()));
        assertEquals("sftp", cause.get("scheme"));
    }

    @Test
    void aFailureWithoutAPhraseOrWithOneThatCannotBeReadOrIsMalformedIsRecordedWithoutOne() {
        assertEquals(Map.of(), Phrases.recorded(new IllegalStateException("boom")));
        assertEquals(Map.of(), Phrases.recorded(new Unreadable()));
        assertEquals(Map.of(), Phrases.recorded(new NackException(Phrase.of("bad", "{missing}"), true)));
        assertEquals(Map.of(), Phrases.recorded(null));
    }

    /** A failure whose phrase cannot be read. */
    static final class Unreadable extends RuntimeException implements Phrased {
        @Override public Phrase phrase() { throw new IllegalStateException("no phrase"); }
    }
}
