package dev.rail8.runtime.copies;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * A question about copies, answered by {@link Copies#read} from one snapshot.
 *
 * @param <T> what the question answers
 * @since 0.1
 */
public sealed interface Query<T> {

    /**
     * The copies of the pool, by repository, then owner: with {@code repository}, only that repository's, each with its changed
     * paths; with {@code owner}, only that person's.
     */
    record All(Optional<String> repository, Optional<String> owner) implements Query<CopyList> {
        public All {
            Objects.requireNonNull(repository, "repository");
            Objects.requireNonNull(owner, "owner");
        }
    }

    /** One copy's state. */
    record State(long copy) implements Query<CopyState> {}

    /** The files of a copy at {@code rev}; with {@code against}, only the paths whose entries differ from those at that rev. */
    record Files(long copy, Rev rev, Optional<Rev> against) implements Query<Listing> {
        public Files {
            Objects.requireNonNull(rev, "rev");
            Objects.requireNonNull(against, "against");
        }
    }

    /** One file of a copy at {@code rev}, whole. */
    record File(long copy, Rev rev, String path) implements Query<Content> {
        public File {
            Objects.requireNonNull(rev, "rev");
            Objects.requireNonNull(path, "path");
        }
    }

    /** Many files of a copy at {@code rev} in one answer of bounded size; the paths that did not fit are named for the next call. */
    record Texts(long copy, Rev rev, List<String> paths) implements Query<Contents> {
        public Texts {
            Objects.requireNonNull(rev, "rev");
            paths = List.copyOf(paths);
        }
    }
}
