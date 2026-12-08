package dev.rail8.core.dlq;

import java.util.Objects;

/**
 * The message was parked in the DLQ, durably, after a step failed: what an at-least-once consumer acknowledges on
 * (the message is kept, not lost). The step's failure is the cause.
 *
 * @since 0.1
 */
public final class ParkedException extends RuntimeException {

    private final transient Parked parked;

    /** {@code parked}, the row written for {@code failure} of {@code step}: the step as people read it, its labels, number and type. */
    public ParkedException(Parked parked, String step, Throwable failure) {
        super("message " + parked.messageId() + " parked at " + step + ": " + parked.error(), failure);
        this.parked = Objects.requireNonNull(parked, "parked");
    }

    public Parked parked() { return parked; }
}
