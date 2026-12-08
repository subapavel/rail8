package dev.rail8.runtime.deploy;

import dev.rail8.runtime.node.NodeConfig;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What {@link Secrets} keeps of the env, how two compare (a {@link NodeConfig} is a record: its equality covers them), what
 * its text shows, and how {@link NodeConfig} carries them: read by {@link NodeConfig#from}, none by its other constructors,
 * swapped by {@link NodeConfig#withSecrets}.
 */
class SecretsEqualityTest {

    static Map<String, String> node() {
        return Map.of("RAIL8_ENV", "dev", "RAIL8_INSTALLATION", "test", "RAIL8_NODE_ID", "node-1", "RAIL8_DATA_DIR", "/tmp/rail8-secrets-equality");
    }

    /** A string that does not start with {@code secret://} is no reference, even when the rest would be a name. */
    @Test
    void aStringWithoutTheSchemeIsRefused() {
        for (Secrets s : new Secrets[] {Secrets.fromEnv(Map.of("RAIL8_SECRET_PARTNER_TOKEN", "x")), Secrets.placeholder()}) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> s.resolve("partner-token"));
            assertTrue(e.getMessage().contains("'partner-token'"), e.getMessage());
        }
    }

    /**
     * Only the names of the variables the import is given are kept, never a value: two envs that differ elsewhere, or in a
     * value, hold equal secrets.
     */
    @Test
    void equalOverTheSecretVariablesNamesOnly() {
        Secrets one = Secrets.fromEnv(Map.of("RAIL8_SECRET_A", "1", "PATH", "/bin"));
        Secrets same = Secrets.fromEnv(Map.of("RAIL8_SECRET_A", "1", "HOME", "/root"));
        assertEquals(one, same);
        assertEquals(one.hashCode(), same.hashCode());
        assertEquals(one, Secrets.fromEnv(Map.of("RAIL8_SECRET_A", "2")), "another value is no other import");
        assertNotEquals(one, Secrets.fromEnv(Map.of("RAIL8_SECRET_B", "1")), "another variable");
        assertEquals(Secrets.fromEnv(Map.of()), Secrets.fromEnv(Map.of("PATH", "/bin")), "none kept of an env without one");
        assertEquals(Secrets.placeholder(), Secrets.placeholder());
        assertNotEquals(Secrets.placeholder(), Secrets.fromEnv(Map.of()), "the placeholder is not an empty env");
        assertNotEquals(Secrets.fromEnv(Map.of()), Secrets.placeholder(), "nor the other way round");
        assertFalse(one.equals("RAIL8_SECRET_A"), "no other type is equal");
    }

    /** The text names the variables and the key's id, never a value nor a key; the placeholder's names the placeholder. */
    @Test
    void textNamesNoValue() {
        String key = "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=";
        String text = Secrets.fromEnv(Map.of("RAIL8_SECRET_B", "v-b", "RAIL8_SECRET_A", "v-a", "PATH", "/bin", "RAIL8_SECRETS_KEY", key)).toString();
        assertTrue(text.startsWith("Secrets[Import[RAIL8_SECRET_A, RAIL8_SECRET_B], StoreKey["), text);
        assertFalse(text.contains("v-a") || text.contains("v-b") || text.contains(key), text);
        assertEquals("Secrets[placeholder https://secret.invalid/]", Secrets.placeholder().toString());
    }

    /**
     * {@link NodeConfig#from} reads the store's key and the names of the variables to import, and no value: a reference is not
     * set before the store joins. {@link NodeConfig#withSecrets} replaces them and nothing else.
     */
    @Test
    void nodeConfigCarriesTheSecrets() {
        Map<String, String> env = new java.util.HashMap<>(node());
        env.put("RAIL8_SECRET_A", "value-a");
        NodeConfig read = NodeConfig.from(env);
        assertEquals(Optional.empty(), read.secrets().resolve("secret://a"), "the variable is no value of the resolver");
        assertEquals(java.util.List.of("RAIL8_SECRET_A"), read.secrets().imports().names());
        assertEquals(Secrets.fromEnv(env), read.secrets());

        NodeConfig dry = read.withSecrets(Secrets.placeholder());
        assertEquals(Secrets.placeholder(), dry.secrets());
        assertEquals(read, dry.withSecrets(read.secrets()), "every other component is kept");
        assertNotEquals(read, dry, "the secrets are part of the config's equality");
        assertThrows(NullPointerException.class, () -> read.withSecrets(null), "a config always has secrets");
    }

    /** A config built by its constructor without secrets has none: every reference is not set. */
    @Test
    void theConstructorWithoutSecretsHasNone() {
        NodeConfig read = NodeConfig.from(node());
        NodeConfig eight = new NodeConfig(read.nodeId(), read.env(), read.admin(), read.dataDir(), read.stopDeadline(), read.maxPackageBytes(),
                read.pg(), read.blobs());
        assertEquals(Secrets.fromEnv(Map.of()), eight.secrets());
        assertEquals(Optional.empty(), eight.secrets().resolve("secret://a"));
        assertEquals(read, eight, "an env without RAIL8_SECRET_* reads as no secrets");
    }
}
