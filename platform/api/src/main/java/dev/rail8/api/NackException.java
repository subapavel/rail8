package dev.rail8.api;

import dev.rail8.api.text.Phrase;
import dev.rail8.api.text.Phrased;

import java.util.Objects;

/**
 * The consumer answered {@link Ack.Nack}: the message was not accepted, with the consumer's reason, and the send
 * fails with this — a producer never reports a NACK as a delivery. {@link #retryable()} is what the retry policy
 * looks at (a transport maps its own signals onto it, e.g. HTTP 503 and 429). A {@link Fault.Kind#DOWNSTREAM} fault.
 * Made with a {@link Phrase}, its reason is the phrase's English text and a screen can show the phrase translated.
 *
 * @since 0.1
 */
public final class NackException extends RuntimeException implements Fault, Phrased {

    private final String reason;
    private final boolean retryable;
    private final transient Phrase phrase;

    public NackException(String reason, boolean retryable) {
        this(Objects.requireNonNull(reason, "reason"), retryable, null);
    }

    /**
     * A NACK whose reason is {@code reason}'s English text; a malformed phrase gives that text and no phrase.
     *
     * @since 0.5
     */
    public NackException(Phrase reason, boolean retryable) {
        this(Objects.requireNonNull(reason, "reason").english(), retryable, reason.malformed() ? null : reason);
    }

    private NackException(String reason, boolean retryable, Phrase phrase) {
        super("not accepted (" + (retryable ? "retryable" : "final") + "): " + reason);
        this.reason = reason;
        this.retryable = retryable;
        this.phrase = phrase;
    }

    public String reason() { return reason; }

    public boolean retryable() { return retryable; }

    /** The reason as a phrase, or null when it was given in words alone. */
    @Override
    public Phrase phrase() { return phrase; }

    /** {@link Fault.Kind#DOWNSTREAM}: the receiver said no. */
    @Override
    public Kind kind() { return Kind.DOWNSTREAM; }
}
