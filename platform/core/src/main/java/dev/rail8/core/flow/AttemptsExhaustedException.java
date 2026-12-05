package dev.rail8.core.flow;

import dev.rail8.api.text.Phrase;
import dev.rail8.api.text.Phrased;

/**
 * The failure a message is parked with when its work item was handed out more often than its schedule of retries allows (the
 * number of retries plus the first run). The last run the bound allowed did not settle the message: it crashed, hung past its
 * lease, was fenced, or failed where nothing could park it. So it is parked at step 1 from its ingress envelope instead of
 * running again. It says so in the platform's phrase {@code retries-exhausted} {@code {message, attempts, bound}}.
 *
 * @since 0.1
 */
public final class AttemptsExhaustedException extends RuntimeException implements Phrased {

    private final transient Phrase phrase;

    public AttemptsExhaustedException(String messageId, int attempts, int bound) {
        this(Phrase.platform("retries-exhausted", "message {message} was claimed {attempts} times, more than its {bound} hand-outs"
                + " (its retries and its first run): parked without another run", "message", messageId, "attempts", attempts, "bound", bound));
    }

    private AttemptsExhaustedException(Phrase phrase) {
        super(phrase.english());
        this.phrase = phrase.malformed() ? null : phrase;
    }

    /** {@code retries-exhausted}. @since 0.5 */
    @Override
    public Phrase phrase() {
        return phrase;
    }
}
