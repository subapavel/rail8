package dev.rail8.runtime.copies;

import java.util.Objects;

/**
 * A copy as the caller was shown it before a removal: what the removal would lose.
 *
 * @param owner its developer's name
 * @param head the commit it stands on
 * @param changed the number of its changed paths
 * @param ahead the number of its own commits
 * @since 0.1
 */
public record Seen(String owner, String head, int changed, int ahead) {
    public Seen {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(head, "head");
    }
}
