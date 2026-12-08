package dev.rail8.runtime.copies;

import java.util.Objects;
import java.util.Optional;

/**
 * A path as the caller saw it.
 *
 * @param path relative to the package's folder
 * @param tag git's blob id of its content at work, empty for no file
 * @since 0.1
 */
public record SeenPath(String path, Optional<String> tag) {
    public SeenPath {
        Objects.requireNonNull(path, "path");
        Objects.requireNonNull(tag, "tag");
    }
}
