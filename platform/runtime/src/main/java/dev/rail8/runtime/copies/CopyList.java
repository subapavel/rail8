package dev.rail8.runtime.copies;

import java.util.List;
import java.util.Objects;

/**
 * The copies a list found, by repository, then owner.
 *
 * @param copies the copies
 * @param truncated whether the answer's room ended the list
 * @since 0.1
 */
public record CopyList(List<Item> copies, boolean truncated) {

    public CopyList {
        copies = List.copyOf(copies);
    }

    /**
     * One copy of a list.
     *
     * @param state its state; {@code changes} and {@code kept} filled only in a list of one repository, without tags
     * @param changed its number of changed paths
     */
    public record Item(CopyState state, int changed) {
        public Item {
            Objects.requireNonNull(state, "state");
        }
    }
}
