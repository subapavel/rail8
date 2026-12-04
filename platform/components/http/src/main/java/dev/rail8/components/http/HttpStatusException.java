package dev.rail8.components.http;

import dev.rail8.api.Fault;

/**
 * The partner answered a non-2xx status: the send failed. Its message names the status and the connection, nothing of the
 * partner's answer.
 * {@link #retryable()} is true for 5xx and 429 (the retry policy's question), false for the other 4xx. A
 * {@link Fault.Kind#DOWNSTREAM} fault: the partner failed, not the sender.
 *
 * @since 0.1
 */
public final class HttpStatusException extends RuntimeException implements Fault {

    private final int status;

    /** A failure with the message {@code HTTP <status> from <connection>}, or {@code HTTP <status>} without a connection. */
    public HttpStatusException(int status, String connection) {
        super("HTTP " + status + (connection == null || connection.isEmpty() ? "" : " from " + connection));
        this.status = status;
    }

    public int status() { return status; }

    public boolean retryable() { return status >= 500 || status == 429; }

    /** {@link Fault.Kind#DOWNSTREAM}: the partner answered with an error. */
    @Override
    public Kind kind() { return Kind.DOWNSTREAM; }
}
