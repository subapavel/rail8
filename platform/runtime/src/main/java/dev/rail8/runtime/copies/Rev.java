package dev.rail8.runtime.copies;

import java.util.Objects;

/**
 * Which state of a copy a read is of.
 *
 * @since 0.1
 */
public sealed interface Rev {

    /** Head with the changed files on top. */
    record Work() implements Rev {}

    /** The commit the copy stands on. */
    record Head() implements Rev {}

    /** The branch's commit in the repository at the copy's last fetch. */
    record Upstream() implements Rev {}

    /** A commit of the history of head or upstream, by its id. */
    record At(String commit) implements Rev {
        public At {
            Objects.requireNonNull(commit, "commit");
        }
    }

    /** {@code work}, {@code head}, {@code upstream} or a commit's 40 hex digits. */
    static Rev parse(String text) {
        return switch (text) {
            case "work" -> new Work();
            case "head" -> new Head();
            case "upstream" -> new Upstream();
            default -> new At(text);
        };
    }
}
