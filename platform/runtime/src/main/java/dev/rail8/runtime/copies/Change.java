package dev.rail8.runtime.copies;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * A change of one copy, made by {@link Copies#change} wholly or not at all. Every change but {@link Open} states what the caller
 * saw; a difference is 412 and nothing is done.
 *
 * @since 0.1
 */
public sealed interface Change {

    /** Opens the caller's copy of the package in {@code repository}, or answers the one the caller has. */
    record Open(String repository) implements Change {
        public Open {
            Objects.requireNonNull(repository, "repository");
        }
    }

    /**
     * Saves one file of the caller's copy.
     *
     * @param seen the path's tag at work as the caller read it: git's blob id, empty for no file
     * @param content the file's new content, whole; empty deletes it
     */
    record Save(long copy, String path, Optional<String> seen, Optional<Content> content) implements Change {
        public Save {
            Objects.requireNonNull(path, "path");
            Objects.requireNonNull(seen, "seen");
            Objects.requireNonNull(content, "content");
        }
    }

    /** Takes back the changes of {@code paths}, each as the caller saw it, in the caller's copy standing on {@code head}. */
    record Discard(long copy, String head, List<SeenPath> paths) implements Change {
        public Discard {
            Objects.requireNonNull(head, "head");
            paths = List.copyOf(paths);
        }
    }

    /** Removes the caller's copy with all its work, which {@code seen} states as the caller was shown it. */
    record Remove(long copy, Seen seen) implements Change {
        public Remove {
            Objects.requireNonNull(seen, "seen");
        }
    }
}
