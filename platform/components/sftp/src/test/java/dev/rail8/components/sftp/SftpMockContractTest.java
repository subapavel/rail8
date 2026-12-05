package dev.rail8.components.sftp;

import dev.rail8.api.Secret;
import dev.rail8.api.adapter.Receives;
import dev.rail8.testkit.AdapterContract;
import dev.rail8.testkit.InMemoryAdapter;
import io.vertx.core.buffer.Buffer;

import java.util.Map;

/**
 * The sftp adapter's mock passes the same contract suite as the adapter: the testkit's in-memory adapter under the sftp
 * adapter's description, each round of an input delivering the messages left at the server its connection names. A test
 * that needs the sftp adapter without a server takes the mock.
 */
class SftpMockContractTest extends AdapterContract {

    static final String SERVER = "sftp.example";

    /** The sftp adapter's mock. */
    static InMemoryAdapter mock() {
        return new InMemoryAdapter(SftpAdapter.DESCRIPTION, SftpAdapter.HOST, InMemoryAdapter.PARTNER);
    }

    @Override protected InMemoryAdapter adapter() { return mock(); }

    @Override
    protected Map<String, Object> values() {
        return SftpAdapterContractTest.input(Map.of(SftpAdapter.HOST.name(), SERVER, SftpAdapter.USER.name(), "rail8",
                SftpAdapter.PASSWORD.name(), Secret.of("secret://sftp-password", () -> "unused"),
                SftpAdapter.HOST_KEY.name(), Secret.of("secret://sftp-host-key", () -> "SHA256:unused"),
                SftpAdapter.DIR.name(), "/inbox"));
    }

    @Override protected void leave(Receives adapter, String body) { ((InMemoryAdapter) adapter).leave(SERVER, Buffer.buffer(body)); }
}
