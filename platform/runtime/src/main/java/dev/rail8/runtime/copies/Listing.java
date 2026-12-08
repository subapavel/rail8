package dev.rail8.runtime.copies;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The files of a copy at a rev.
 *
 * @param entries by path
 * @param next where the next page starts when the answer's room ended this one; empty for the last page
 * @param at the copy's revision the listing was read at
 * @param commit the commit the rev named: head for {@code work}; a next call of another rev names it
 * @since 0.1
 */
public record Listing(List<Entry> entries, Optional<String> next, long at, String commit) {

    public Listing {
        entries = List.copyOf(entries);
        Objects.requireNonNull(next, "next");
        Objects.requireNonNull(commit, "commit");
    }

    /** What an entry is: a file, or a link or a submodule, which a copy carries and does not change. */
    public enum Kind {
        FILE("file"), LINK("link"), SUBMODULE("submodule");

        private final String id;

        Kind(String id) {
            this.id = id;
        }

        /** As the API names it. */
        public String id() {
            return id;
        }
    }

    /**
     * One path.
     *
     * @param path relative to the package's folder
     * @param kind what is there; empty for no entry, which only a listing against another rev shows
     * @param tag git's id of its blob, or of a submodule's commit; empty for no entry
     * @param size the bytes of a file's or a link's blob; 0 otherwise
     */
    public record Entry(String path, Optional<Kind> kind, Optional<String> tag, long size) {
        public Entry {
            Objects.requireNonNull(path, "path");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(tag, "tag");
        }
    }
}
