package dev.rail8.components.sftp;

import dev.rail8.api.Secret;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Settings;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The sftp adapter's own rules on the values of its two forms, as the node checks them before it builds a part: the
 * connection names the server, its key and one way to log in; the flow names a directory to move into when it moves.
 */
class SftpAdapterSettingsTest {

    static final Settings CONNECTION = SftpAdapter.DESCRIPTION.forms().connection();
    static final Settings FLOW = SftpAdapter.DESCRIPTION.forms().flow();
    static final Map<String, Object> LOGIN = Map.of("host", "sftp.example", "user", "rail8", "password", "s3cret",
            "hostKey", "SHA256:zuCbj2cX0buHOs3UvKwKc/FsR3hTNWRKrSBVsfc5gzU");

    @Test
    void theConnectionFormTakesAHostKeyAndExactlyOneOfPasswordAndPrivateKeyOnAPortFromOneTo65535() {
        assertValid(CONNECTION, LOGIN, "host, user, password and hostKey");
        assertValid(CONNECTION, with(without(LOGIN, "password"), "privateKey", "secret://sftp-key"), "a private key instead of the password");
        assertValid(CONNECTION, with(LOGIN, "port", 1), "port 1");
        assertValid(CONNECTION, with(LOGIN, "port", 65535), "port 65535");
        assertRefused(CONNECTION, without(LOGIN, "hostKey"), "no hostKey: never accept-all");
        assertRefused(CONNECTION, with(LOGIN, "privateKey", "secret://sftp-key"), "both password and privateKey");
        assertRefused(CONNECTION, without(LOGIN, "password"), "neither password nor privateKey");
        assertRefused(CONNECTION, with(LOGIN, "port", 0), "port 0");
        assertRefused(CONNECTION, with(LOGIN, "port", 65536), "port 65536");
    }

    @Test
    void theFlowFormTakesAMoveOnlyWithADirectoryToMoveInto() {
        assertValid(FLOW, Map.of(), "none: the login directory, every file, deleted after success");
        assertValid(FLOW, Map.of("afterSuccess", "move", "moveTo", "/done"), "a move into /done");
        assertRefused(FLOW, Map.of("afterSuccess", "move"), "a move without moveTo");
    }

    @Test
    void theValuesOfTheContractsInputPassBothForms() {
        for (Map<String, Object> values : List.of(SftpAdapterContractTest.values(2222, () -> "unused"), new SftpMockContractTest().values())) {
            Map<String, Object> connection = new HashMap<>();
            Map<String, Object> flow = new HashMap<>();
            values.forEach((name, value) -> {
                Object given = value instanceof Secret secret ? secret.reference() : value;   // as the node checks it: by its reference
                if (CONNECTION.has(name)) connection.put(name, given);
                else if (FLOW.has(name)) flow.put(name, given);
                else throw new AssertionError("no form has the setting '" + name + "'");
            });
            assertEquals(List.of(), CONNECTION.check(connection, Direction.IN), "the connection's values");
            assertEquals(List.of(), FLOW.check(flow, Direction.IN), "the flow's values");
        }
    }

    private static Map<String, Object> with(Map<String, Object> values, String name, Object value) {
        Map<String, Object> m = new HashMap<>(values);
        m.put(name, value);
        return m;
    }

    private static Map<String, Object> without(Map<String, Object> values, String name) {
        Map<String, Object> m = new HashMap<>(values);
        m.remove(name);
        return m;
    }

    private static void assertValid(Settings form, Map<String, Object> values, String what) {
        List<Settings.Problem> problems = form.check(values, Direction.IN);
        assertTrue(problems.isEmpty(), what + ": valid, but refused with " + problems);
    }

    private static void assertRefused(Settings form, Map<String, Object> values, String what) {
        assertFalse(form.check(values, Direction.IN).isEmpty(), what + ": refused, but valid: " + values);
    }
}
