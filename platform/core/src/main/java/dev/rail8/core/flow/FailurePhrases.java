package dev.rail8.core.flow;

import dev.rail8.api.text.Phrase;
import dev.rail8.api.text.Phrased;

import org.jspecify.annotations.Nullable;

/** The cause a platform phrase about a failure carries: the failure's own phrase, or its text quoted when it has none. */
final class FailurePhrases {

    private FailurePhrases() {
    }

    /**
     * {@code phrase} with {@code failure} as its cause: the failure's phrase, or else {@code failure-text} {@code {text}}, its
     * text as a quote. No cause without a failure, or when its text cannot be built. Never throws.
     */
    static Phrase because(Phrase phrase, @Nullable Throwable failure) {
        if (failure == null) return phrase;
        try {
            Phrase own = failure instanceof Phrased phrased ? phrased.phrase() : null;
            return phrase.because(own != null ? own : Phrase.platform("failure-text", "{text}", "text", Phrase.quote(String.valueOf(failure))));
        } catch (RuntimeException unreadable) {   // a phrase() or a toString() that throws leaves the phrase without a cause
            return phrase;
        }
    }
}
