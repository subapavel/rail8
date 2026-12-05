package dev.rail8.components.sftp;

import dev.rail8.api.Ack;
import dev.rail8.api.Envelope;
import dev.rail8.api.Secret;
import dev.rail8.testkit.FakeRuntime;
import dev.rail8.testkit.ReceiveRun;
import dev.rail8.testkit.TestScopes;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import org.apache.sshd.common.config.keys.PublicKeyEntry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The login of the {@code sftp} adapter's rounds by each kind of secret against the SFTP server the compose stack runs (the same
 * image, pinned by digest, user {@code demo} with the directory {@code inbox}): a plain password, credentials, an OpenSSH key
 * as text, and a key pair with no certificate, overwritten between two sessions while the server switches the key it takes.
 * The server's RSA host key is the one the client negotiates; its fingerprint is the input's {@code hostKey}.
 */
@Timeout(120)
class SftpAtmozIT {

    static final String IMAGE = "atmoz/sftp:alpine@sha256:43dd1c023cf1bae487127d4b54660b0aee6e94c188a6599be36fb89ba115f961";
    static final String PASSWORD = "demo-password";

    @SuppressWarnings("resource")   // stopped in stop()
    static final GenericContainer<?> server = new GenericContainer<>(DockerImageName.parse(IMAGE))
            .withCommand("demo:" + PASSWORD + ":1001:100:inbox")
            .withExposedPorts(22);
    static String hostKey;

    static Vertx vertx;

    final FakeRuntime rt = FakeRuntime.create();
    final TestScopes scopes = new TestScopes(rt, vertx);
    final SftpAdapter adapter = new SftpAdapter();
    private final List<ReceiveRun> runs = new CopyOnWriteArrayList<>();
    private final List<TcpRelay> relays = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void start() throws Exception {
        vertx = Vertx.vertx();
        server.start();
        String printed = run("ssh-keygen -l -f /etc/ssh/ssh_host_rsa_key.pub");
        hostKey = printed.split(" ")[1];
        assertTrue(hostKey.startsWith("SHA256:"), printed);
    }

    @AfterAll
    static void stop() {
        server.stop();
        vertx.close().await();
    }

    @AfterEach
    void down() throws Exception {
        for (ReceiveRun r : runs) r.stop().otherwiseEmpty().await(10, TimeUnit.SECONDS);
        for (TcpRelay r : relays) r.close();
        run("rm -f /home/demo/inbox/* /home/demo/.ssh/authorized_keys");
    }

    /** Runs {@code command} in the server's container as root; its output, or a failure naming its exit code and error. */
    static String run(String command) throws IOException, InterruptedException {
        Container.ExecResult result = server.execInContainer("sh", "-c", command);
        if (result.getExitCode() != 0) throw new IllegalStateException(command + ": exit " + result.getExitCode() + ": " + result.getStderr());
        return result.getStdout().trim();
    }

    /** Puts the file {@code name} into the user's {@code inbox}, owned by the user, so a delivery may delete it. */
    static void drop(String name) throws IOException, InterruptedException {
        run("printf '<x/>' > /home/demo/inbox/" + name + " && chown 1001:100 /home/demo/inbox/" + name);
    }

    /** From now on the server takes a public-key login of {@code demo} by {@code key} alone. */
    static void authorize(KeyPair key) throws IOException, InterruptedException {
        run("mkdir -p /home/demo/.ssh && printf '%s\\n' '" + PublicKeyEntry.toString(key.getPublic()) + "' > /home/demo/.ssh/authorized_keys"
                + " && chown -R 1001:100 /home/demo/.ssh && chmod 700 /home/demo/.ssh && chmod 600 /home/demo/.ssh/authorized_keys");
    }

    static KeyPair rsaKey() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(3072);
        return generator.generateKeyPair();
    }

    /**
     * The values of an input reading {@code /inbox} through {@code relay} (which tells when the client closed its session),
     * logging in by {@code login}, which may also set {@code ioTimeoutMs}; the fake clock moved past the files' real mtimes.
     */
    Map<String, Object> input(TcpRelay relay, Map<String, Object> login) {
        rt.clock().advance(Duration.between(rt.clock().instant(), Instant.now()).plusHours(1));
        Map<String, Object> values = new HashMap<>(Map.of("host", "127.0.0.1", "port", (long) relay.port(),
                "hostKey", Secret.of("secret://sftp-host-key", () -> hostKey), "dir", "/inbox"));
        login.forEach((name, value) -> values.put(name, value instanceof String text && !name.equals("user") ? Secret.of("secret://" + name.toLowerCase(Locale.ROOT), () -> text)
                : value instanceof Integer n ? (Object) n.longValue() : value));
        return SftpAdapterContractTest.input(values);
    }

    TcpRelay relay() throws IOException {
        TcpRelay relay = new TcpRelay(server.getMappedPort(22));
        relays.add(relay);
        return relay;
    }

    /** A started part of an input with {@code values}, whose flow accepts every message and adds it to {@code seen}. */
    ReceiveRun started(Map<String, Object> values, List<Envelope> seen) {
        adapter.begin(scopes.adapter(adapter, adapter.describe()));
        ReceiveRun run = scopes.receive(adapter, adapter.describe(), "sftp/in", values, 1_000_000, e -> {
            seen.add(e);
            return Future.succeededFuture(new Ack.Accepted(e.id()));
        });
        runs.add(run);
        run.start().await();
        return run;
    }

    static void round(ReceiveRun run) throws Exception {
        run.round(() -> true).await(30, TimeUnit.SECONDS);
    }

    static List<String> files(List<Envelope> seen) {
        return seen.stream().map(e -> e.get(SftpAdapter.FILE).orElseThrow()).toList();
    }

    void delivers(Map<String, Object> login, String file) throws Exception {
        drop(file);
        List<Envelope> seen = new CopyOnWriteArrayList<>();
        round(started(input(relay(), login), seen));
        assertEquals(List.of(file), files(seen), "logged in and delivered: " + login.keySet());
        assertEquals("", run("ls /home/demo/inbox"), "and deleted it");
    }

    @Test
    void aPlainPasswordLogsIn() throws Exception {
        delivers(Map.of("user", "demo", "password", PASSWORD), "by-password.xml");
    }

    @Test
    void credentialsLogIn() throws Exception {
        delivers(Map.of("password", Secret.credentials("secret://partner-login", () -> new Secret.Credentials("demo", PASSWORD))), "by-credentials.xml");
    }

    @Test
    void anOpenSshKeyAsTextLogsIn() throws Exception {
        KeyPair key = rsaKey();
        authorize(key);
        delivers(Map.of("user", "demo", "privateKey", EmbeddedSftp.openSsh(key)), "by-openssh-key.xml");
    }

    @Test
    void aKeyPairWithNoCertificateLogsInAndAnOverwriteIsTheNextSessionsKey() throws Exception {
        KeyPair first = rsaKey();
        KeyPair second = rsaKey();
        AtomicReference<KeyPair> held = new AtomicReference<>(first);
        Secret pair = Secret.keyPair("secret://partner-key", () -> new Secret.KeyPair(held.get().getPrivate(), held.get().getPublic(), List.of()));
        authorize(first);
        drop("a.xml");
        TcpRelay relay = relay();
        List<Envelope> seen = new CopyOnWriteArrayList<>();
        // a session idle for 2 s is closed, so the next round opens a second one
        ReceiveRun run = started(input(relay, Map.of("user", "demo", "privateKey", pair, "ioTimeoutMs", 2_000)), seen);
        round(run);
        assertEquals(List.of("a.xml"), files(seen), "the first session logged in by the first key");
        assertTrue(EmbeddedSftp.soon(() -> relay.clientsClosed() == 1), "the client closed its session idle for ioTimeoutMs");

        authorize(second);
        held.set(second);
        drop("b.xml");
        round(run);
        assertEquals(List.of("a.xml", "b.xml"), files(seen), "the second session logged in by the new key, which alone the server takes now");
    }
}
