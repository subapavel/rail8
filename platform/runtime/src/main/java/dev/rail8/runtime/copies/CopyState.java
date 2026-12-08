package dev.rail8.runtime.copies;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * One copy as its readers see it.
 *
 * @param id the copy's id
 * @param repository the package's repository by its name
 * @param owner its developer's name
 * @param ownerBlocked whether its developer's account is blocked: nobody changes the copy then
 * @param branch the branch it follows, {@code refs/heads/…}
 * @param head the commit it stands on
 * @param upstream the branch's commit at its last fetch
 * @param fetchedAt when it last fetched
 * @param ahead its own commits
 * @param behind the commits of upstream that head lacks; empty where they cannot be counted
 * @param bytes the content of its changed files
 * @param idle whether nobody changed it for {@link #IDLE_AFTER}
 * @param touchedAt its last change
 * @param handed its last hand-over; empty for none
 * @param changes its changed paths by path; empty for a list's item
 * @param kept the paths its own commits changed, by path
 * @since 0.1
 */
public record CopyState(long id, String repository, String owner, boolean ownerBlocked, String branch, String head, String upstream,
                        Instant fetchedAt, int ahead, OptionalInt behind, long bytes, boolean idle, Instant touchedAt,
                        Optional<Handed> handed, List<FileChange> changes, List<FileChange> kept) {

    /** How long a copy nobody changed is listed as idle after. */
    public static final java.time.Duration IDLE_AFTER = java.time.Duration.ofDays(90);

    public CopyState {
        Objects.requireNonNull(repository, "repository");
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(branch, "branch");
        Objects.requireNonNull(head, "head");
        Objects.requireNonNull(upstream, "upstream");
        Objects.requireNonNull(fetchedAt, "fetchedAt");
        Objects.requireNonNull(behind, "behind");
        Objects.requireNonNull(touchedAt, "touchedAt");
        Objects.requireNonNull(handed, "handed");
        changes = List.copyOf(changes);
        kept = List.copyOf(kept);
    }

    /** What happened to a path. */
    public enum How {
        ADDED("added"), MODIFIED("modified"), DELETED("deleted");

        private final String id;

        How(String id) {
            this.id = id;
        }

        /** As the API names it. */
        public String id() {
            return id;
        }
    }

    /**
     * A changed path.
     *
     * @param path relative to the package's folder
     * @param change added, modified or deleted
     * @param tag git's blob id of its content at work, empty for a deletion
     * @param size the bytes of its content at work, 0 for a deletion
     */
    public record FileChange(String path, How change, Optional<String> tag, long size) {
        public FileChange {
            Objects.requireNonNull(path, "path");
            Objects.requireNonNull(change, "change");
            Objects.requireNonNull(tag, "tag");
        }
    }

    /**
     * A hand-over of the copy.
     *
     * @param from the developer who had it
     * @param by who handed it over
     * @param at when
     */
    public record Handed(String from, String by, Instant at) {
        public Handed {
            Objects.requireNonNull(from, "from");
            Objects.requireNonNull(by, "by");
            Objects.requireNonNull(at, "at");
        }
    }
}
