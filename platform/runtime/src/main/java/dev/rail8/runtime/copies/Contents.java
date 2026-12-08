package dev.rail8.runtime.copies;

import java.util.List;
import java.util.Objects;

/**
 * Many files of a copy in one answer. A path asked for that is in neither list has no file at the rev.
 *
 * @param files the files read, in the order asked
 * @param rest the paths that did not fit the answer, in the order asked
 * @param at the copy's revision they were read at
 * @param commit the commit the rev named: head for {@code work}; a next call of another rev names it
 * @since 0.1
 */
public record Contents(List<File> files, List<String> rest, long at, String commit) {

    public Contents {
        files = List.copyOf(files);
        rest = List.copyOf(rest);
        Objects.requireNonNull(commit, "commit");
    }

    /** One file read. */
    public record File(String path, Content content) {
        public File {
            Objects.requireNonNull(path, "path");
            Objects.requireNonNull(content, "content");
        }
    }
}
