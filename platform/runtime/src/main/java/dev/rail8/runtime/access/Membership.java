package dev.rail8.runtime.access;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * One way a user is in a group.
 *
 * @param source {@code rail8} for a membership added by hand, or {@code oidc:<provider>} for one a sign-in set
 * @param confirmedAt a directory's membership: the last sign-in that carried it; empty by hand
 */
public record Membership(String source, Optional<Instant> confirmedAt) {

    /** The source of a membership added by hand. */
    public static final String BY_HAND = "rail8";

    public Membership {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(confirmedAt, "confirmedAt");
    }
}
