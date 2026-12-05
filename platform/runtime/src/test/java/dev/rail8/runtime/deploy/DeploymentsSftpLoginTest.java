package dev.rail8.runtime.deploy;

import dev.rail8.api.Component;
import dev.rail8.api.Runtime;
import dev.rail8.api.plugin.ComponentContext;
import dev.rail8.api.plugin.HttpIngress;
import dev.rail8.components.sftp.EmbeddedSftp;
import dev.rail8.components.sftp.SftpAdapter;
import dev.rail8.core.admission.Targets;
import dev.rail8.core.cache.InMemoryCache;
import dev.rail8.core.dlq.InMemoryDlq;
import dev.rail8.core.flow.SequentialIntake;
import dev.rail8.core.flow.WorkSignals;
import dev.rail8.core.flow.Workers;
import dev.rail8.core.node.InMemoryMembership;
import dev.rail8.core.queue.InMemoryWorkQueue;
import dev.rail8.core.record.InMemoryMessageStore;
import dev.rail8.runtime.adapter.AdapterComponent;
import dev.rail8.runtime.config.ConnectionState;
import dev.rail8.runtime.config.InMemoryEnvironment;
import dev.rail8.runtime.node.NodeConfig;
import dev.rail8.runtime.node.OnVirtualThread;
import dev.rail8.runtime.secret.MemorySecretStores;
import dev.rail8.runtime.secret.SecretStore;
import dev.rail8.testkit.FakeRuntime;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A flow from the sftp adapter in rounds over a connection without {@code user}, whose {@code password} names credentials in the
 * node's secret store: the deploy takes it, the node's round logs in by the credentials' user and password against an embedded
 * SFTP server, and a round after an overwrite of the credentials logs in by the new ones, with no build of the flow in between.
 */
@Timeout(60)
class DeploymentsSftpLoginTest {

    static final Map<String, String> KEY = Map.of("RAIL8_SECRETS_KEY", "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=");

    @TempDir Path tmp;
    @TempDir Path served;

    final FakeRuntime rt = FakeRuntime.create();
    final MemorySecretStores stores = new MemorySecretStores();
    final Doors doors = new Doors().describe(DeploymentsConnectionsTest.CONNECTION);
    final InMemoryEnvironment environment = new InMemoryEnvironment("dev");
    Vertx vertx;
    EmbeddedSftp sftp;
    GitRepos repos;
    SecretStore store;
    Deployments deployments;

    @BeforeEach
    void up() throws IOException {
        sftp = EmbeddedSftp.start(served);
        sftp.mkdir("/inbox");
        repos = new GitRepos(tmp.resolve("repos"));
        Map<String, String> env = new HashMap<>(KEY);
        env.put("RAIL8_ENV", "dev");
        env.put("RAIL8_NODE_ID", "node-1");
        env.put("RAIL8_DATA_DIR", tmp.resolve("data").toString());
        env.put("RAIL8_GIT_BASE", repos.base().toString());
        store = stores.start("node-1", env, rt.clock(), rt.timer());
        NodeConfig config = NodeConfig.from(env);
        config = config.withSecrets(config.secrets().withStore(store));
        vertx = Vertx.vertx();
        Map<String, Component> components = Map.of(Doors.SCHEME, doors, "sftp",
                AdapterComponent.begun(new SftpAdapter(), new ComponentContext(vertx, rt.blobs(), rt.ids(), rt.timer(), rt.clock(), HttpIngress.NONE)));
        Runtime runtime = new Runtime(rt.clock(), rt.timer(), rt.ids(), rt.blobs(), rt.hasher(), components);
        InMemoryMessageStore messages = new InMemoryMessageStore();
        InMemoryWorkQueue queue = new InMemoryWorkQueue(rt.clock());
        Workers workers = new Workers();
        deployments = new Deployments(config, runtime, components, rt.clock(), rt.timer(), List.of(), List.of(), messages, new InMemoryDlq(), queue,
                () -> 0L, new InMemoryDeploymentStore(new InMemoryMembership(rt.clock())), new SequentialIntake(messages, queue, workers, "node-1"),
                new OneNodeInputs(rt.clock()), new Targets(config.targets().defaults(), config.targets().overrides(), rt.timer()), () -> true, workers,
                WorkSignals.NONE, new InMemoryCache(rt.clock(), InMemoryCache.MAX_ENTRIES, InMemoryCache.MAX_BYTES), 0, environment, () -> 0L);
        environment.connection("acme/drop/inbox", new ConnectionState.Values("sftp", 1, Map.of("host", "127.0.0.1", "port", (long) sftp.port(),
                        "password", "secret://partner-login", "hostKey", "secret://partner-host-key"), Optional.empty()))
                .connection("acme/drop/rest", DeploymentsConnectionsTest.values(2, "rec://rest")).instanceName("acme/drop", "ACME-DROP-DEV");
        MemorySecretStores.createValue(store, "partner-host-key", sftp.hostKey());
    }

    @AfterEach
    void down() throws Exception {
        doors.releaseAll();
        OnVirtualThread.call(() -> {
            deployments.close();
            return null;
        });
        sftp.close();
        vertx.close().await();
    }

    /**
     * {@code drop} 1.0.0: the system {@code acme/drop} and the flow {@code feed} from its sftp connection {@code inbox}, read every
     * second in {@code /inbox}, to its {@code rest}.
     */
    static PackageDraft drop() {
        JsonObject system = new JsonObject().put("schemaVersion", 1).put("kind", "system").put("partner", "acme").put("name", "drop")
                .put("connections", new JsonObject().put("inbox", new JsonObject().put("adapter", "sftp"))
                        .put("rest", new JsonObject().put("adapter", Doors.SCHEME)));
        JsonObject flow = new JsonObject().put("schemaVersion", 2).put("kind", "flow").put("title", "Feed").put("id", "feed").put("version", "1.0.0")
                .put("from", new JsonObject().put("adapter", "sftp").put("connection", "acme/drop/inbox")
                        .put("settings", new JsonObject().put("dir", "/inbox")).put("schedule", new JsonObject().put("every", "1s")))
                .put("delivery", new JsonObject().put("mode", "at-most-once")).put("limits", new JsonObject().put("maxBodyBytes", 4096))
                .put("steps", new JsonArray().add(new JsonObject().put("type", "to").put("name", "send").put("adapter", Doors.SCHEME)
                        .put("connection", "acme/drop/rest").put("settings", new JsonObject().put("level", "high"))));
        return PackageDraft.of("drop", "1.0.0").file("systems/acme-drop.yaml", system.encodePrettily()).file("flows/feed.yaml", flow.encodePrettily());
    }

    /**
     * Moves the fake clock to each next task of the node's timer until {@code done}, within a bound of real time; after each move
     * it gives the node's other threads (a lease's answer, the SFTP session) up to 100 ms to act on it before the next one.
     */
    void until(BooleanSupplier done, String what) {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (!done.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, what);
            Duration due = null;
            synchronized (rt.timer()) {   // one read of the timer: a task may be cancelled between two
                if (rt.timer().pending() > 0) due = rt.timer().nextDelay();
            }
            if (due != null) rt.clock().advance(due);
            long settle = System.nanoTime() + Duration.ofMillis(100).toNanos();
            while (!done.getAsBoolean() && System.nanoTime() < settle) Thread.onSpinWait();
        }
    }

    @Test
    void aFlowFromAnSftpConnectionLogsInByTheStoresCredentialsAndTheNextRoundByTheirOverwrite() throws Exception {
        sftp.login("partner", "first-password");
        MemorySecretStores.createCredentials(store, "partner-login", "partner", "first-password");
        CountDownLatch reached = new CountDownLatch(1);
        CountDownLatch changed = new CountDownLatch(1);
        // the first round logs in and reaches the file; its read waits until the credentials changed, then fails and the round
        // closes its session: the next round, whenever the clock brings it, logs in by the new credentials
        sftp.onNextReading((session, path) -> {
            reached.countDown();
            try {
                if (!changed.await(30, TimeUnit.SECONDS)) throw new IOException("the test changed no credentials");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            throw new IOException("the test failed the read of " + path);
        });
        sftp.drop("/inbox", "a.xml", Buffer.buffer("<a/>"));
        String commit = repos.commit(drop());
        OnVirtualThread.call(() -> deployments.deploy("drop", commit, Deployments.ANY, TestActors.named("test")));

        until(() -> reached.getCount() == 0, "the first session logged in as partner and reached the file");
        sftp.login("partner-2", "second-password");
        MemorySecretStores.overwriteCredentials(store, "partner-login", "partner-2", "second-password");
        changed.countDown();
        until(() -> sftp.sessionsClosed() == 1, "the round of the failed read closed its session");

        OnVirtualThread.call(() -> {
            deployments.follow();
            return null;
        });
        until(() -> !doors.partner().sent().isEmpty(), "the next session logged in by the new credentials and delivered the file");
        assertEquals(1, doors.partner().sent().size());
        assertEquals(2, sftp.sessionsCreated(), "two sessions, one a round, the flow never built again");
    }
}
