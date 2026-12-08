package dev.rail8.runtime.node;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.rail8.runtime.git.GitSettings;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Where a node may keep its working copies' cache: not in, around or at its journal's directory, its deploys' git cache or the
 * folder of a {@code file://} git base, each by its real path, so a link does not hide the overlap.
 */
class CopiesPlaceTest {

    @TempDir
    Path root;

    Path journal() {
        return root.resolve("data/journal");
    }

    Path data() {
        return root.resolve("data");
    }

    Optional<GitSettings> base(Path folder) {
        return Optional.of(new GitSettings(folder.toUri()));
    }

    IllegalArgumentException refused(Path copies, Optional<GitSettings> git) {
        return assertThrows(IllegalArgumentException.class, () -> CopiesPlace.check(copies, journal(), data(), git));
    }

    @Test
    void aDirectoryApartFromTheOthersIsKeptAndMade() throws IOException {
        Path copies = root.resolve("copies");
        assertEquals(root.toRealPath().resolve("copies"), assertDoesNotThrow(() -> CopiesPlace.check(copies, journal(), data(),
                base(root.resolve("repos")))));
        assertTrue(Files.isDirectory(copies));
        assertDoesNotThrow(() -> CopiesPlace.check(root.resolve("data/copies"), journal(), data(), Optional.empty()),
                "beside the journal and the git cache in the data directory");
    }

    @Test
    void theJournalsDirectoryItsParentAndWhatLiesInItAreRefused() {
        for (Path copies : new Path[] {journal(), data(), journal().resolve("copies")}) {
            IllegalArgumentException e = refused(copies, Optional.empty());
            assertTrue(e.getMessage().contains("RAIL8_COPIES_DIR"), e.getMessage());
        }
        assertTrue(refused(journal(), Optional.empty()).getMessage().contains("journal"));
    }

    @Test
    void theDeploysGitCacheAndAFileBaseAreRefused() {
        assertTrue(refused(data().resolve("git"), Optional.empty()).getMessage().contains("git"));
        assertTrue(refused(data().resolve("git/copies"), Optional.empty()).getMessage().contains("git"));
        Path repos = root.resolve("repos");
        assertTrue(refused(repos.resolve("copies"), base(repos)).getMessage().contains("RAIL8_GIT_BASE"));
        assertTrue(refused(root.resolve("outer"), base(root.resolve("outer/repos"))).getMessage().contains("RAIL8_GIT_BASE"), "the copies around the base");
        assertDoesNotThrow(() -> CopiesPlace.check(root.resolve("copies"), journal(), data(), Optional.of(new GitSettings(java.net.URI.create(
                "https://git.example.com/packages/")))), "an https:// base has no folder here");
    }

    @Test
    void aLinkDoesNotHideTheJournal() throws IOException {
        Files.createDirectories(journal());
        Path link = Files.createSymbolicLink(root.resolve("link"), journal());
        refused(link, Optional.empty());
        refused(link.resolve("copies"), Optional.empty());
        Path linkedData = Files.createSymbolicLink(root.resolve("data-link"), data());
        assertThrows(IllegalArgumentException.class, () -> CopiesPlace.check(root.resolve("data/copies-x/../journal"), linkedData.resolve("journal"),
                linkedData, Optional.empty()));
    }
}
