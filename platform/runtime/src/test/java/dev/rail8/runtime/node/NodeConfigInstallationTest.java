package dev.rail8.runtime.node;

import dev.rail8.runtime.admin.AdminServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code RAIL8_INSTALLATION}, the installation's name, is required: lower-case letters, digits and dashes, a letter or a digit
 * first, at most 63. The node answers its admin port as that installation and as its node id.
 */
class NodeConfigInstallationTest {

    static Map<String, String> env(String installation) {
        Map<String, String> env = new HashMap<>();
        env.put("RAIL8_ENV", "ci");
        env.put("RAIL8_NODE_ID", "node-1");
        if (installation != null) env.put("RAIL8_INSTALLATION", installation);
        return env;
    }

    @Test
    void aNodeWithoutTheNameIsRefused() {
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> NodeConfig.from(env(null)));
        assertTrue(refused.getMessage().startsWith("RAIL8_INSTALLATION"), refused.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "Acme", "-acme", "acme_prod", "acme.prod", "acme prod", "ácme",
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"})
    void aNameOutsideTheFormIsRefused(String name) {
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> NodeConfig.from(env(name)));
        assertTrue(refused.getMessage().startsWith("RAIL8_INSTALLATION"), refused.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"a", "0", "acme-prod", "acme-", "a--b", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"})
    void theAdminPortAnswersAsTheInstallationAndTheNode(String name) {
        NodeConfig config = NodeConfig.from(env(name));
        assertEquals(new AdminServer.Identity(name, "node-1"), config.admin().identity());
    }

    @Test
    void anIdentityOfAnotherNodeIsRefused() {
        NodeConfig read = NodeConfig.from(env("acme"));
        AdminServer.Config other = new AdminServer.Config("127.0.0.1", 0, java.util.Optional.empty(), new AdminServer.Identity("acme", "node-2"));
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> new NodeConfig(read.nodeId(), read.env(), other,
                read.dataDir(), read.stopDeadline(), read.maxPackageBytes(), read.pg(), read.blobs()));
        assertTrue(refused.getMessage().contains("node-2"), refused.getMessage());
    }
}
