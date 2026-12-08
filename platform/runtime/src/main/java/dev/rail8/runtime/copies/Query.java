package dev.rail8.runtime.copies;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * A question about copies, answered by {@link Copies#read} from one snapshot.
 *
 * @param <T> what the question answers
 * @since 0.1
 */
public sealed interface Query<T> {

    /**
     * The copies the caller may read, by repository, then owner, then id: with {@code repository}, only that repository's, each
     * with its changed paths; with {@code owner}, only that person's; with {@code after}, the page after the one whose
     * {@code next} it is. Pages are not one snapshot: each copy carries its revision.
     */
    record All(Optional<String> repository, Optional<String> owner, Optional<String> after) implements Query<CopyList> {
        public All {
            Objects.requireNonNull(repository, "repository");
            Objects.requireNonNull(owner, "owner");
            Objects.requireNonNull(after, "after");
        }
    }

    /** One copy's state. */
    record State(long copy) implements Query<CopyState> {}

    /**
     * The files of a copy at {@code rev}; with {@code against}, only the paths whose entries differ from those at that rev.
     *
     * @param at for {@code work}: the copy's revision the caller reads at; another is 409 {@code moved}
     * @param after the page after the one whose {@code next} it is; it holds the revision or commit that page was read at
     */
    record Files(long copy, Rev rev, Optional<Rev> against, OptionalLong at, Optional<String> after) implements Query<Listing> {
        public Files {
            Objects.requireNonNull(rev, "rev");
            Objects.requireNonNull(against, "against");
            Objects.requireNonNull(at, "at");
            Objects.requireNonNull(after, "after");
        }
    }

    /**
     * One file of a copy at {@code rev}, whole.
     *
     * @param at for {@code work}: the copy's revision the caller reads at; another is 409 {@code moved}
     */
    record File(long copy, Rev rev, String path, OptionalLong at) implements Query<FileRead> {
        public File {
            Objects.requireNonNull(rev, "rev");
            Objects.requireNonNull(path, "path");
            Objects.requireNonNull(at, "at");
        }
    }

    /**
     * Many files of a copy at {@code rev} in one answer of bounded size; the paths that did not fit are named for the next call.
     *
     * @param at for {@code work}: the copy's revision the caller reads at; another is 409 {@code moved}
     */
    record Texts(long copy, Rev rev, List<String> paths, OptionalLong at) implements Query<Contents> {
        public Texts {
            Objects.requireNonNull(rev, "rev");
            paths = List.copyOf(paths);
            Objects.requireNonNull(at, "at");
        }
    }

    /** The copies' pool: whether copies are open, where from, their totals and the bounds. */
    record Pool() implements Query<PoolState> {}
}
