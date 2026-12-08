package dev.rail8.runtime.node;

import dev.rail8.runtime.git.GitSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static dev.rail8.runtime.node.NodeConfigTest.minimal;
import static dev.rail8.runtime.node.NodeConfigTest.with;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@code RAIL8_GIT_*} keys: where the pool's package repositories are and how they are read. No base, no repositories. An
 * {@code https://} base in every environment, a {@code file://} one in dev and ci only, never one with user information, and no
 * refusal repeats the base. A deployed environment that sets a base sets its ref. The git user and token are no setting: they are
 * left to the import of a secret store never written, whatever the base, and the configuration's string never shows them.
 */
class NodeConfigGitTest {

    private static final String TOKEN = "glpat-Secret-Token-4711";

    private static Map<String, String> deployed() {
        Map<String, String> env = with(with(minimal(), "RAIL8_ENV", "prod"), "RAIL8_JOURNAL_COPIES", "1");
        return with(env, "RAIL8_GIT_REF", "refs/heads/release");
    }

    private static IllegalArgumentException refused(Map<String, String> env) {
        return assertThrows(IllegalArgumentException.class, () -> NodeConfig.from(env));
    }

    @Test
    void withoutABaseTheNodeHasNoRepositories() {
        assertEquals(Optional.empty(), NodeConfig.from(minimal()).git());
        assertEquals(Optional.empty(), NodeConfig.from(with(minimal(), "RAIL8_GIT_PATH", "examples/demo")).git());
    }

    @Test
    void theKeysAreReadUnderTheirNamesWithTheirDefaults() {
        GitSettings git = NodeConfig.from(with(minimal(), "RAIL8_GIT_BASE", "https://gitlab.example.com/integration")).git().orElseThrow();
        assertEquals(new GitSettings(URI.create("https://gitlab.example.com/integration/")), git, "a base is given its /");
        assertEquals(Duration.ofSeconds(60), git.timeout());
        assertEquals(1L << 30, git.maxBytes());
        assertEquals(Duration.ofMinutes(15), git.checkEvery());
        assertEquals(Duration.ofSeconds(10), git.checkTimeout());

        Map<String, String> env = with(deployed(), "RAIL8_GIT_BASE", "https://gitlab.example.com/integration/");
        with(env, "RAIL8_GIT_PATH", "examples/demo");
        with(env, "RAIL8_GIT_USER", "rail8-reader");
        with(env, "RAIL8_GIT_TOKEN", TOKEN);
        with(env, "RAIL8_GIT_TIMEOUT", "PT2M");
        with(env, "RAIL8_GIT_MAX_BYTES", String.valueOf(2L << 30));
        with(env, "RAIL8_GIT_CHECK_EVERY", "PT1H");
        with(env, "RAIL8_GIT_CHECK_TIMEOUT", "PT30S");
        NodeConfig config = NodeConfig.from(env);
        git = config.git().orElseThrow();
        assertEquals("examples/demo", git.path());
        assertEquals(Optional.of("refs/heads/release"), git.ref());
        assertEquals(List.of("RAIL8_GIT_TOKEN", "RAIL8_GIT_USER"), config.secrets().imports().names(), "the git variables are the import's alone");
        assertEquals(Duration.ofMinutes(2), git.timeout());
        assertEquals(2L << 30, git.maxBytes());
        assertEquals(Duration.ofHours(1), git.checkEvery());
        assertEquals(Duration.ofSeconds(30), git.checkTimeout());
    }

    @ParameterizedTest(name = "{0}={1}")
    @CsvSource({
            "RAIL8_GIT_CHECK_EVERY, PT59S", "RAIL8_GIT_CHECK_EVERY, PT24H1S", "RAIL8_GIT_CHECK_EVERY, often",
            "RAIL8_GIT_CHECK_TIMEOUT, PT0.5S", "RAIL8_GIT_CHECK_TIMEOUT, PT5M1S",
    })
    void theCheckOfTheCredentialsHasAFiniteIntervalAndTimeout(String key, String value) {
        IllegalArgumentException refused = refused(with(with(minimal(), "RAIL8_GIT_BASE", "https://gitlab.example.com/"), key, value));
        assertTrue(refused.getMessage().startsWith(key + " must be an ISO-8601 duration from "), refused.getMessage());
    }

    @Test
    void theStringOfTheConfigurationNeverShowsTheToken() {
        Map<String, String> env = with(deployed(), "RAIL8_GIT_BASE", "https://gitlab.example.com/integration/");
        with(env, "RAIL8_GIT_USER", "rail8-reader");
        with(env, "RAIL8_GIT_TOKEN", TOKEN);
        NodeConfig config = NodeConfig.from(env);
        assertFalse(config.toString().contains(TOKEN), config.toString());
        assertFalse(config.toString().contains("rail8-reader"), config.toString());
        assertFalse(config.withSecrets(config.secrets()).toString().contains(TOKEN));
        assertEquals(config.git(), config.withSecrets(config.secrets()).git(), "withSecrets keeps the repositories");
    }

    @ParameterizedTest(name = "RAIL8_GIT_BASE={0}")
    @ValueSource(strings = {"https://rail8:" + TOKEN + "@gitlab.example.com/integration/", "https://" + TOKEN + "@gitlab.example.com/"})
    void aBaseWithUserInformationIsRefusedWithoutRepeatingIt(String base) {
        IllegalArgumentException refused = refused(with(minimal(), "RAIL8_GIT_BASE", base));
        assertTrue(refused.getMessage().startsWith("RAIL8_GIT_BASE is refused: it carries user information"), refused.getMessage());
        assertFalse(refused.getMessage().contains(TOKEN), refused.getMessage());
        assertFalse(refused.getMessage().contains("gitlab.example.com"), refused.getMessage());
    }

    @ParameterizedTest(name = "RAIL8_ENV={0}, RAIL8_GIT_BASE={1}")
    @CsvSource({
            "ci, http://gitlab.example.com/integration/",
            "ci, ssh://git@gitlab.example.com/integration/",
            "ci, gitlab.example.com/integration/",
            "ci, https:///integration/",
            "ci, https://gitlab.example.com/integration/?private=" + TOKEN,
            "ci, 'https://gitlab.example.com/integration/ x'",
            "prod, file:///workspace/",
    })
    void aBaseOutsideItsSchemesIsRefusedWithoutRepeatingIt(String environment, String base) {
        Map<String, String> env = with(with(deployed(), "RAIL8_ENV", environment), "RAIL8_GIT_BASE", base);
        IllegalArgumentException refused = refused(env);
        assertTrue(refused.getMessage().startsWith("RAIL8_GIT_BASE is refused: "), refused.getMessage());
        assertTrue(refused.getMessage().endsWith("(the value is not shown)"), refused.getMessage());
        assertFalse(refused.getMessage().contains("example.com") || refused.getMessage().contains("workspace"), refused.getMessage());
    }

    @Test
    void aFileBaseServesDevAndCi() {
        for (String environment : new String[] {"dev", "ci"}) {
            GitSettings git = NodeConfig.from(with(with(minimal(), "RAIL8_ENV", environment), "RAIL8_GIT_BASE", "file:///workspace")).git().orElseThrow();
            assertEquals(URI.create("file:///workspace/"), git.base());
            assertTrue(git.local());
        }
    }

    @Test
    void aDeployedEnvironmentThatSetsABaseSetsItsRef() {
        Map<String, String> env = with(with(deployed(), "RAIL8_GIT_BASE", "https://gitlab.example.com/integration/"), "RAIL8_GIT_REF", null);
        IllegalArgumentException refused = refused(env);
        assertTrue(refused.getMessage().startsWith("RAIL8_GIT_REF must be set in a deployed environment that sets RAIL8_GIT_BASE"), refused.getMessage());
        assertEquals(Optional.empty(), NodeConfig.from(with(minimal(), "RAIL8_GIT_BASE", "https://gitlab.example.com/")).git().orElseThrow().ref(),
                "optional in dev and ci");
    }

    @ParameterizedTest(name = "RAIL8_GIT_REF={0}")
    @ValueSource(strings = {"main", "release", "refs/remotes/origin/main", "refs/heads/bad..name", "refs/heads/"})
    void aRefThatIsNoFullBranchOrTagNameIsRefused(String ref) {
        Map<String, String> env = with(with(minimal(), "RAIL8_GIT_BASE", "https://gitlab.example.com/"), "RAIL8_GIT_REF", ref);
        assertTrue(refused(env).getMessage().startsWith("RAIL8_GIT_REF must be a full branch or tag name"));
    }

    /** The working copies' branches are no node's ref, in any environment. */
    @ParameterizedTest(name = "RAIL8_GIT_REF={0}")
    @ValueSource(strings = {"refs/heads/rail8/acme/main", "refs/heads/rail8/acme/ana/orders"})
    void aRefUnderTheWorkingCopiesBranchesIsRefused(String ref) {
        for (Map<String, String> env : List.of(with(minimal(), "RAIL8_GIT_BASE", "https://gitlab.example.com/"),
                with(deployed(), "RAIL8_GIT_BASE", "https://gitlab.example.com/integration/"))) {
            String refusal = refused(with(env, "RAIL8_GIT_REF", ref)).getMessage();
            assertTrue(refusal.startsWith("RAIL8_GIT_REF must be a full branch or tag name outside refs/heads/rail8/"), refusal);
        }
        Map<String, String> named = with(with(minimal(), "RAIL8_GIT_BASE", "https://gitlab.example.com/"), "RAIL8_GIT_REF", "refs/heads/rail8");
        assertEquals(Optional.of("refs/heads/rail8"), NodeConfig.from(named).git().orElseThrow().ref(), "a branch named rail8 lies outside it");
    }

    @ParameterizedTest(name = "RAIL8_GIT_PATH={0}")
    @ValueSource(strings = {"/examples", "examples/", "../demo", "examples/../demo", "examples//demo", "./demo", "examples\\demo"})
    void aPathThatIsNotARelativeFolderIsRefused(String path) {
        Map<String, String> env = with(with(minimal(), "RAIL8_GIT_BASE", "https://gitlab.example.com/"), "RAIL8_GIT_PATH", path);
        assertTrue(refused(env).getMessage().startsWith("RAIL8_GIT_PATH must be a relative folder"));
    }

    /**
     * The git variables are read by no setting: whatever the base, alone, blank or set with a {@code file://} base, the node's
     * configuration is read, its git settings are those without them, and the import of a store never written is given them.
     */
    @Test
    void theGitVariablesAreLeftToTheImportWhateverTheBase() {
        for (String base : new String[] {"https://gitlab.example.com/", "file:///workspace/"}) {
            Map<String, String> plain = with(minimal(), "RAIL8_GIT_BASE", base);
            GitSettings without = NodeConfig.from(plain).git().orElseThrow();
            for (Map<String, String> set : List.of(Map.of("RAIL8_GIT_TOKEN", TOKEN), Map.of("RAIL8_GIT_USER", "rail8-reader", "RAIL8_GIT_TOKEN", " "),
                    Map.of("RAIL8_GIT_USER", "rail8-reader", "RAIL8_GIT_TOKEN", TOKEN))) {
                Map<String, String> env = new java.util.HashMap<>(plain);
                env.putAll(set);
                NodeConfig config = NodeConfig.from(env);
                assertEquals(without, config.git().orElseThrow(), base + " with " + set.keySet());
                assertEquals(new java.util.TreeSet<>(set.keySet()).stream().toList(), config.secrets().imports().names());
            }
        }
    }

    @ParameterizedTest(name = "{0}={1}")
    @CsvSource({
            "RAIL8_GIT_TIMEOUT, PT0.5S",
            "RAIL8_GIT_TIMEOUT, PT11M",
            "RAIL8_GIT_TIMEOUT, sixty",
            "RAIL8_GIT_MAX_BYTES, 1048575",
            "RAIL8_GIT_MAX_BYTES, 68719476737",
            "RAIL8_GIT_MAX_BYTES, lots",
    })
    void aTimeoutOrACacheSizeOutOfItsRangeIsRefusedNamingTheKey(String key, String value) {
        Map<String, String> env = with(with(minimal(), "RAIL8_GIT_BASE", "https://gitlab.example.com/"), key, value);
        assertTrue(refused(env).getMessage().startsWith(key), key);
    }

    @Test
    void bothBoundsOfTheTimeoutAndTheCacheSizeAreAccepted() {
        Map<String, String> low = with(with(with(minimal(), "RAIL8_GIT_BASE", "https://gitlab.example.com/"), "RAIL8_GIT_TIMEOUT", "PT1S"),
                "RAIL8_GIT_MAX_BYTES", String.valueOf(1L << 20));
        assertEquals(Duration.ofSeconds(1), NodeConfig.from(low).git().orElseThrow().timeout());
        Map<String, String> high = with(with(with(minimal(), "RAIL8_GIT_BASE", "https://gitlab.example.com/"), "RAIL8_GIT_TIMEOUT", "PT10M"),
                "RAIL8_GIT_MAX_BYTES", String.valueOf(64L << 30));
        assertEquals(64L << 30, NodeConfig.from(high).git().orElseThrow().maxBytes());
    }
}
