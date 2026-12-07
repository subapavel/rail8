package dev.rail8.components.http;

import dev.rail8.api.Fault;
import dev.rail8.api.text.Phrase;
import dev.rail8.api.text.Phrased;
import dev.rail8.api.text.Ref;
import org.jspecify.annotations.Nullable;

/**
 * The partner answered a non-2xx status: the send failed. Its message names the status and the connection, nothing of the
 * partner's answer, and so does its phrase: {@code status-from} {@code {status, connection}}, or {@code status}
 * {@code {status}} without a connection.
 * {@link #retryable()} is true for 5xx and 429 (the retry policy's question), false for the other 4xx. A
 * {@link Fault.Kind#DOWNSTREAM} fault: the partner failed, not the sender.
 *
 * @since 0.1
 */
public final class HttpStatusException extends RuntimeException implements Fault, Phrased {

    /** The template of the phrase {@code status}, which the adapter declares. */
    static final String STATUS = "HTTP {status}";
    /** The template of the phrase {@code status-from}, which the adapter declares. */
    static final String STATUS_FROM = "HTTP {status} from {connection}";

    private final int status;
    private final transient @Nullable Phrase phrase;

    /** A failure with the message {@code HTTP <status> from <connection>}, or {@code HTTP <status>} without a connection. */
    public HttpStatusException(int status, String connection) {
        this(status, phrase(status, connection));
    }

    private HttpStatusException(int status, Phrase phrase) {
        super(phrase.english());
        this.status = status;
        this.phrase = phrase.malformed() ? null : phrase;
    }

    /** The phrase of a status {@code status} answered through {@code connection}, which may be null or empty. */
    static Phrase phrase(int status, String connection) {
        return connection == null || connection.isEmpty()
                ? Phrase.of("status", STATUS, "status", status)
                : Phrase.of("status-from", STATUS_FROM, "status", status, "connection", Ref.connection(connection));
    }

    public int status() { return status; }

    public boolean retryable() { return status >= 500 || status == 429; }

    /** {@link Fault.Kind#DOWNSTREAM}: the partner answered with an error. */
    @Override
    public Kind kind() { return Kind.DOWNSTREAM; }

    @Override
    public @Nullable Phrase phrase() { return phrase; }
}
