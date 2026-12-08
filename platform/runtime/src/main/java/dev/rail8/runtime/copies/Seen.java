package dev.rail8.runtime.copies;

import java.util.Objects;

/**
 * A copy as the caller was shown it before a removal: what the removal would lose.
 *
 * @param owner its developer's name
 * @param rev its revision: what the removal would lose is exactly what the caller was shown at it
 * @since 0.1
 */
public record Seen(String owner, long rev) {
    public Seen {
        Objects.requireNonNull(owner, "owner");
    }
}
