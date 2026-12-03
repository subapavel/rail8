package dev.rail8.api.adapter;

import dev.rail8.api.BodyTooLargeException;

import java.util.Objects;

/**
 * {@link Arrival#deliver} failed before the flow got the message: the body could not be taken in, and nothing was handed to
 * the flow. {@link #getCause()} is the store's failure: a {@link BodyTooLargeException} for a body over the limit, otherwise
 * the blob store's error.
 *
 * @since 0.5
 */
public final class BodyNotTaken extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** The failure of the body's write, {@code cause}. */
    public BodyNotTaken(Throwable cause) {
        super("the body was not taken in: " + Objects.requireNonNull(cause, "cause"), cause);
    }
}
