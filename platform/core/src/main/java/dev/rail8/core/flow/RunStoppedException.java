package dev.rail8.core.flow;

import dev.rail8.api.text.Phrase;
import dev.rail8.api.text.Phrased;

import java.util.Objects;

import org.jspecify.annotations.Nullable;

/**
 * A run stopped: its time limit passed, or an operator cancelled its message. Thrown by the step the run was in, or by the
 * next step it would have started; its message is the stop's {@link Runs.Why#text()}, and its cause, when it has one, is what
 * the step was doing failing at the stop (an interrupted wait, say).
 *
 * <p>A run past its time limit says so in the platform's phrase {@code step-timed-out} {@code {after}}, whose cause is the
 * step's own phrase, or its failure's text quoted when it has none. A cancelled run has no phrase.
 *
 * @since 0.1
 */
public final class RunStoppedException extends RuntimeException implements Phrased {

    private final transient Runs.Why why;
    private final transient @Nullable Phrase phrase;

    public RunStoppedException(Runs.Why why, Throwable cause) {
        super(Objects.requireNonNull(why, "why").text(), cause);
        this.why = why;
        this.phrase = why instanceof Runs.TimeLimit limit
                ? because(Phrase.platform("step-timed-out", "its time limit of {after} passed", "after", limit.limit().toString()), cause)
                : null;
    }

    /**
     * {@code phrase} with {@code failure} as its cause: the failure's phrase, or else {@code failure-text} {@code {text}}, its
     * text as a quote. No cause without a failure, or when its text cannot be built. Never throws.
     */
    private static Phrase because(Phrase phrase, @Nullable Throwable failure) {
        if (failure == null) return phrase;
        try {
            Phrase own = failure instanceof Phrased phrased ? phrased.phrase() : null;
            return phrase.because(own != null ? own : Phrase.platform("failure-text", "{text}", "text", Phrase.quote(String.valueOf(failure))));
        } catch (RuntimeException unreadable) {   // a phrase() or a toString() that throws leaves the phrase without a cause
            return phrase;
        }
    }

    /** Why the run stopped. */
    public Runs.Why why() {
        return why;
    }

    /** {@code step-timed-out} for a run past its time limit; null for a cancelled one. @since 0.5 */
    @Override
    public @Nullable Phrase phrase() {
        return phrase;
    }
}
