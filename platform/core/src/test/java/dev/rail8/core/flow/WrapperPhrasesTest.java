package dev.rail8.core.flow;

import dev.rail8.api.NackException;
import dev.rail8.api.text.Phrase;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class WrapperPhrasesTest {

    @Test
    void aRunPastItsTimeLimitSaysSoInAPlatformPhraseWhoseCauseIsTheStepsPhrase() {
        Phrase said = Phrase.of("refused", "the partner refused");
        RunStoppedException stopped = new RunStoppedException(new Runs.TimeLimit(Duration.ofSeconds(5)), new NackException(said, true));
        assertEquals("its time limit of PT5S passed", stopped.getMessage());
        Phrase phrase = stopped.phrase();
        assertEquals(Phrase.PLATFORM, phrase.namespace());
        assertEquals("step-timed-out", phrase.code());
        assertEquals(Map.of("after", "PT5S"), phrase.values());
        assertEquals(stopped.getMessage(), phrase.english());
        assertEquals(Optional.of(said), phrase.cause());
    }

    @Test
    void aCauseWithoutAPhraseIsQuotedAndNoCauseLeavesNone() {
        RunStoppedException stopped = new RunStoppedException(new Runs.TimeLimit(Duration.ofSeconds(5)), new IllegalStateException("boom"));
        Phrase cause = stopped.phrase().cause().orElseThrow();
        assertEquals(Phrase.PLATFORM, cause.namespace());
        assertEquals("failure-text", cause.code());
        assertEquals(Map.of("text", Phrase.quote("java.lang.IllegalStateException: boom")), cause.values());
        assertEquals("java.lang.IllegalStateException: boom", cause.english());
        assertEquals(Optional.empty(), new RunStoppedException(new Runs.TimeLimit(Duration.ofSeconds(5)), null).phrase().cause());
    }

    @Test
    void aCancelledRunHasNoPhrase() {
        assertNull(new RunStoppedException(new Runs.Cancelled("ops", Optional.of("stuck")), null).phrase());
    }

    @Test
    void aMessageParkedAfterItsHandOutsSaysSoInAPlatformPhrase() {
        AttemptsExhaustedException exhausted = new AttemptsExhaustedException("m-1", 4, 3);
        assertEquals("message m-1 was claimed 4 times, more than its 3 hand-outs (its retries and its first run): parked without another run",
                exhausted.getMessage());
        Phrase phrase = exhausted.phrase();
        assertEquals(Phrase.PLATFORM, phrase.namespace());
        assertEquals("retries-exhausted", phrase.code());
        assertEquals(Map.of("message", "m-1", "attempts", 4, "bound", 3), phrase.values());
        assertEquals(exhausted.getMessage(), phrase.english());
    }
}
