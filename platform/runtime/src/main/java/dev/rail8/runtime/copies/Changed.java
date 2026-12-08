package dev.rail8.runtime.copies;

import java.util.Objects;
import java.util.Optional;

/**
 * What a change answers.
 *
 * @param state the copy's state after it; empty after a removal and after a save, which answers {@code saved}
 * @param created whether the change made the copy: an open that found the caller's copy made nothing
 * @param saved what a save left: the path's tag and the copy's counts
 * @since 0.1
 */
public record Changed(Optional<CopyState> state, boolean created, Optional<Saved> saved) {
    public Changed {
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(saved, "saved");
    }

    /** A change that answers the copy's state. */
    static Changed of(CopyState state, boolean created) {
        return new Changed(Optional.of(state), created, Optional.empty());
    }

    /**
     * What a save left.
     *
     * @param tag the path's tag at work after it: git's blob id, empty for no file
     * @param rev the copy's revision after it: the one the save wrote, or the one it found when the path already held the bytes
     * @param changed the copy's changed paths
     * @param bytes the bytes of the copy's changed files
     */
    public record Saved(Optional<String> tag, long rev, int changed, long bytes) {
        public Saved {
            Objects.requireNonNull(tag, "tag");
        }
    }
}
