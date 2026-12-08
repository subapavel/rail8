package dev.rail8.runtime.copies;

import java.util.Objects;

/**
 * One file of a copy, read whole.
 *
 * @param path relative to the package's folder
 * @param content its content
 * @param at the copy's revision it was read at
 * @param commit the commit the rev named: head for {@code work}
 * @since 0.1
 */
public record FileRead(String path, Content content, long at, String commit) {
    public FileRead {
        Objects.requireNonNull(path, "path");
        Objects.requireNonNull(content, "content");
        Objects.requireNonNull(commit, "commit");
    }
}
