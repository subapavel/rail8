package dev.rail8.components.sftp;

import dev.rail8.api.Secret;
import dev.rail8.api.adapter.Adapter;
import dev.rail8.api.adapter.Receives;
import dev.rail8.api.settings.Direction;
import dev.rail8.testkit.AdapterContract;
import io.vertx.core.buffer.Buffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * The sftp adapter passes the adapter contract suite as an adapter that receives in rounds, against an embedded MINA SSHD
 * server on the loopback interface: the partner leaves each message as a file in the directory the input reads.
 */
class SftpAdapterContractTest extends AdapterContract {

    @TempDir
    Path root;

    private final AtomicInteger left = new AtomicInteger();
    private EmbeddedSftp server;

    @BeforeEach
    void up() throws IOException {
        server = EmbeddedSftp.start(root);
        server.mkdir("/inbox");
    }

    @AfterEach
    void down() throws IOException {
        server.close();
    }

    @Override protected Adapter adapter() { return new SftpAdapter(); }

    @Override
    protected Map<String, Object> values() {
        return values(server.port(), server::hostKey);
    }

    /** The values of every case's input: the server on {@code port} of the loopback interface, its key {@code hostKey}. */
    static Map<String, Object> values(int port, Supplier<String> hostKey) {
        return input(Map.of(SftpAdapter.HOST.name(), "127.0.0.1", SftpAdapter.PORT.name(), (long) port,
                SftpAdapter.USER.name(), EmbeddedSftp.USER,
                SftpAdapter.PASSWORD.name(), Secret.of("secret://sftp-password", () -> EmbeddedSftp.PASSWORD),
                SftpAdapter.HOST_KEY.name(), Secret.of("secret://sftp-host-key", hostKey),
                SftpAdapter.DIR.name(), "/inbox"));
    }

    /** The values of an input: both forms' defaults for the in direction, as the node fills them in, then {@code given}. */
    static Map<String, Object> input(Map<String, Object> given) {
        Map<String, Object> values = new HashMap<>(SftpAdapter.DESCRIPTION.forms().connection().defaults(Direction.IN));
        values.putAll(SftpAdapter.DESCRIPTION.forms().flow().defaults(Direction.IN));
        values.putAll(given);
        return values;
    }

    @Override
    protected void leave(Receives adapter, String body) {
        server.drop("/inbox", "message-" + left.incrementAndGet() + ".txt", Buffer.buffer(body));
    }
}
