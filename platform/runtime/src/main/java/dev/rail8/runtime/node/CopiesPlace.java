package dev.rail8.runtime.node;

import dev.rail8.runtime.git.GitSettings;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Where a node keeps its working copies' cache of git objects. The directory, by its real path, must not be, hold or lie in the
 * journal's directory, the deploys' git cache ({@code <dataDir>/git}) or the folder of a {@code file://} git base: the copies'
 * cache drops what it made, and none of those may lose a file to it, nor may a deploy read an object only a copy holds.
 */
final class CopiesPlace {

    private CopiesPlace() {
    }

    /**
     * Checks {@code dir} against the others and makes it.
     *
     * @param dir {@code RAIL8_COPIES_DIR}
     * @param journal the journal's directory
     * @param dataDir {@code RAIL8_DATA_DIR}, whose {@code git} folder the deploys' cache is
     * @param git the node's git base
     * @return the real path of {@code dir}, made
     * @throws IllegalArgumentException naming the key, when {@code dir} overlaps one of the others
     */
    static Path check(Path dir, Path journal, Path dataDir, Optional<GitSettings> git) {
        Map<String, Path> others = new LinkedHashMap<>();
        others.put("the journal's directory", journal);
        others.put("the deploys' git cache " + dataDir.resolve("git"), dataDir.resolve("git"));
        git.filter(GitSettings::local).ifPresent(settings -> others.put("the folder of RAIL8_GIT_BASE", Path.of(settings.base())));
        Path copies = real(dir);
        others.forEach((what, path) -> {
            Path other = real(path);
            if (copies.startsWith(other) || other.startsWith(copies)) {
                throw new IllegalArgumentException("RAIL8_COPIES_DIR " + dir + " is, holds or lies in " + what
                        + ": the copies' cache keeps a directory of its own");
            }
        });
        try {
            Files.createDirectories(copies);
        } catch (IOException e) {
            throw new UncheckedIOException("RAIL8_COPIES_DIR " + dir + " cannot be made", e);
        }
        return copies;
    }

    /** {@code path} with the part that exists by its real path and the rest as written, normalized. */
    private static Path real(Path path) {
        Path absolute = path.toAbsolutePath();
        Path existing = absolute;
        while (existing != null && !Files.exists(existing)) existing = existing.getParent();
        if (existing == null) return absolute.normalize();
        try {
            return existing.toRealPath().resolve(existing.relativize(absolute)).normalize();
        } catch (IOException e) {
            throw new UncheckedIOException("the real path of " + path + " cannot be read", e);
        }
    }
}
