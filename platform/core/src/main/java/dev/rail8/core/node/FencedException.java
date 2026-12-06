package dev.rail8.core.node;

import dev.rail8.api.text.Phrase;
import dev.rail8.api.text.Phrased;
import org.jspecify.annotations.Nullable;

/**
 * What an at-least-once send, claim, park or settle meets while the node's fence is closed: the node cannot prove its lease is
 * live, so another node may take its items over. Never retried, never parked: the item is left unsettled for whoever runs it
 * next.
 *
 * @since 0.1
 */
public final class FencedException extends RuntimeException implements Phrased {

    private final @Nullable Phrase phrase;

    public FencedException(String message) {
        super(message);
        this.phrase = null;
    }

    /** One that says {@code phrase}, its message the phrase's English. */
    public FencedException(Phrase phrase) {
        super(phrase.english());
        this.phrase = phrase.malformed() ? null : phrase;
    }

    /** One that stands for {@code cause}, a failure the fence kept from being settled — a step's failure not parked. */
    public FencedException(String message, Throwable cause) {
        super(message, cause);
        this.phrase = null;
    }

    /** One that says {@code phrase} and stands for {@code cause}. */
    public FencedException(Phrase phrase, Throwable cause) {
        super(phrase.english(), cause);
        this.phrase = phrase.malformed() ? null : phrase;
    }

    /** What it says, when it was given a phrase; else none. */
    @Override
    public @Nullable Phrase phrase() {
        return phrase;
    }
}
