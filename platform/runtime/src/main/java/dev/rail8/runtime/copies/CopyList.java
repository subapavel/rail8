package dev.rail8.runtime.copies;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * A page of the copies a list found, by repository, then owner, then id, with the pool's sums.
 *
 * @param copies the copies
 * @param next where the next page starts when the answer's room ended this one; empty for the last page
 * @param bytesByRepository the bytes of the copies of each repository, of every copy whatever the caller may read
 * @param bytes the bytes of every copy of the installation
 * @param count the copies of the installation
 * @param caps the bounds: the pool's are the installation's, and no repository has a budget of its own
 * @since 0.1
 */
public record CopyList(List<Item> copies, Optional<String> next, Map<String, Long> bytesByRepository, long bytes, int count,
                       CopiesLimits caps) {

    public CopyList {
        copies = List.copyOf(copies);
        Objects.requireNonNull(next, "next");
        bytesByRepository = Map.copyOf(bytesByRepository);
        Objects.requireNonNull(caps, "caps");
    }

    /**
     * One copy of a list.
     *
     * @param state its state; {@code changes} filled only in a list of one repository, without tags
     * @param changed its number of changed paths
     */
    public record Item(CopyState state, int changed) {
        public Item {
            Objects.requireNonNull(state, "state");
        }
    }
}
