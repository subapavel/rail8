package dev.rail8.runtime.node;

import static dev.rail8.runtime.node.NodeConfigTest.minimal;
import static dev.rail8.runtime.node.NodeConfigTest.with;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The {@code RAIL8_COPIES_*} keys: without {@code RAIL8_COPIES_DIR} the node keeps no copies; with it, it needs a git base, an
 * absolute directory, and holds its cache and the pool's bytes to their ranges.
 */
class NodeConfigWorkingCopiesTest {

    static final long MIB = 1L << 20;

    private static Map<String, String> git() {
        return with(minimal(), "RAIL8_GIT_BASE", "https://git.example.com/packages/");
    }

    private static IllegalArgumentException refused(Map<String, String> env) {
        return assertThrows(IllegalArgumentException.class, () -> NodeConfig.from(env));
    }

    @Test
    void withoutADirectoryTheNodeKeepsNoCopies() {
        assertEquals(Optional.empty(), NodeConfig.from(git()).copies());
        assertEquals(Optional.empty(), NodeConfig.from(with(git(), "RAIL8_COPIES_MAX_BYTES", "1")).copies(), "no directory, no limit read");
    }

    @Test
    void theKeysAreReadUnderTheirNamesWithTheirDefaults() {
        NodeConfig.WorkingCopies copies = NodeConfig.from(with(git(), "RAIL8_COPIES_DIR", "/var/lib/rail8-copies")).copies().orElseThrow();
        assertEquals(new NodeConfig.WorkingCopies(Path.of("/var/lib/rail8-copies"), 1024 * MIB, 4096 * MIB), copies);

        Map<String, String> env = with(git(), "RAIL8_COPIES_DIR", "/srv/copies");
        with(env, "RAIL8_COPIES_CACHE_MAX_BYTES", String.valueOf(64 * MIB));
        with(env, "RAIL8_COPIES_MAX_BYTES", String.valueOf(64 * 1024 * MIB));
        assertEquals(new NodeConfig.WorkingCopies(Path.of("/srv/copies"), 64 * MIB, 64 * 1024 * MIB), NodeConfig.from(env).copies().orElseThrow());
    }

    @Test
    void aDirectoryWithoutAGitBaseOrNotAbsoluteIsRefused() {
        IllegalArgumentException noBase = refused(with(minimal(), "RAIL8_COPIES_DIR", "/srv/copies"));
        assertTrue(noBase.getMessage().contains("RAIL8_COPIES_DIR") && noBase.getMessage().contains("RAIL8_GIT_BASE"), noBase.getMessage());
        IllegalArgumentException relative = refused(with(git(), "RAIL8_COPIES_DIR", "copies"));
        assertTrue(relative.getMessage().contains("RAIL8_COPIES_DIR") && relative.getMessage().contains("absolute"), relative.getMessage());
    }

    @Test
    void theLimitsOutsideTheirRangesAreRefusedNamingTheKey() {
        Map<String, String> env = with(git(), "RAIL8_COPIES_DIR", "/srv/copies");
        for (String[] bad : new String[][] {{"RAIL8_COPIES_MAX_BYTES", String.valueOf(64 * MIB - 1)}, {"RAIL8_COPIES_MAX_BYTES", String.valueOf(64 * 1024 * MIB + 1)},
                {"RAIL8_COPIES_CACHE_MAX_BYTES", String.valueOf(64 * MIB - 1)}, {"RAIL8_COPIES_CACHE_MAX_BYTES", String.valueOf(64 * 1024 * MIB + 1)}}) {
            IllegalArgumentException e = refused(with(new java.util.HashMap<>(env), bad[0], bad[1]));
            assertTrue(e.getMessage().contains(bad[0]), e.getMessage());
        }
    }

    @Test
    void anInProcessConfigurationIsHeldToTheRanges() {
        assertThrows(IllegalArgumentException.class, () -> new NodeConfig.WorkingCopies(Path.of("copies"), 1024 * MIB, 4096 * MIB));
        assertThrows(IllegalArgumentException.class, () -> new NodeConfig.WorkingCopies(Path.of("/c"), 1024 * MIB, 63 * MIB));
        assertThrows(IllegalArgumentException.class, () -> new NodeConfig.WorkingCopies(Path.of("/c"), 63 * MIB, 4096 * MIB));
    }
}
