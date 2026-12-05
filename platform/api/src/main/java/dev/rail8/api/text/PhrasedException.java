package dev.rail8.api.text;

import dev.rail8.api.Fault;

import java.util.Objects;

/**
 * A failure with a {@link Phrase} and whose fault it is. Its message is the phrase's {@link Phrase#english()}; a malformed
 * phrase leaves it with that text and no phrase.
 *
 * @since 0.5
 */
public class PhrasedException extends RuntimeException implements Phrased, Fault {

    private final transient Phrase phrase;
    private final Kind kind;

    /** A failure saying {@code phrase}, of {@code kind}. */
    public PhrasedException(Phrase phrase, Kind kind) {
        super(Objects.requireNonNull(phrase, "phrase").english());
        this.phrase = phrase.malformed() ? null : phrase;
        this.kind = Objects.requireNonNull(kind, "kind");
    }

    @Override
    public Phrase phrase() {
        return phrase;
    }

    @Override
    public Kind kind() {
        return kind;
    }
}
