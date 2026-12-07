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
import dev.rail8.runtime.refusal.RefusalCode;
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
import java.util.function.BooleanSupplier;

import static dev.rail8.runtime.deploy.DeploymentsOpeningTest.parked;
import static dev.rail8.runtime.deploy.DeploymentsRedeployTest.reachedWhile;
import static dev.rail8.runtime.deploy.DeploymentsTest.joinRefused;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A flow from the sftp adapter in rounds on a node alone ({@link OneNodeInputs}, whose start barrier never bars), redeployed
 * with a lower size limit whose save is refused: the candidate's rounds never run while its record is written, so a file between
 * the two limits is never opened, moved or deleted by it, and once the save is refused the old revision's fresh generation takes
 * that file in.
 */
@Timeout(60)
class DeploymentsSftpOpeningTest {

    static final Map<String, String> KEY = Map.of("RAIL8_SECRETS_KEY", "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=");

    @TempDir Path tmp;
    @TempDir Path served;

    final FakeRuntime rt = FakeRuntime.create();
    final MemorySecretStores stores = new MemorySecretStores();
    final Doors doors = new Doors().describe(DeploymentsConnectionsTest.CONNECTION);
    final InMemoryEnvironment environment = new InMemoryEnvironment("dev");
    final Ledger records = new Ledger(line -> {}, new InMemoryDeploymentStore(new InMemoryMembership(rt.clock())));
    Vertx vertx;
    EmbeddedSftp sftp;
    GitRepos repos;
    Deployments deployments;

    @BeforeEach
    void up() throws IOException {
        sftp = EmbeddedSftp.start(served);
        sftp.mkdir("/inbox");
        sftp.mkdir("/error");
        repos = new GitRepos(tmp.resolve("repos"));
        Map<String, String> env = new HashMap<>(KEY);
        env.put("RAIL8_ENV", "dev");
        env.put("RAIL8_NODE_ID", "node-1");
        env.put("RAIL8_DATA_DIR", tmp.resolve("data").toString());
        env.put("RAIL8_GIT_BASE", repos.base().toString());
        env.put("RAIL8_STOP_DEADLINE", "PT1M");
        SecretStore store = stores.start("node-1", env, rt.clock(), rt.timer());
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
                () -> 0L, records, new SequentialIntake(messages, queue, workers, "node-1"),
                new OneNodeInputs(rt.clock()), new Targets(config.targets().defaults(), config.targets().overrides(), rt.timer()), () -> true, workers,
                WorkSignals.NONE, new InMemoryCache(rt.clock(), InMemoryCache.MAX_ENTRIES, InMemoryCache.MAX_BYTES), 0, environment, () -> 0L);
        sftp.login("partner", "the-password");
        MemorySecretStores.createCredentials(store, "partner-login", "partner", "the-password");
        MemorySecretStores.createValue(store, "partner-host-key", sftp.hostKey());
        environment.connection("acme/drop/inbox", new ConnectionState.Values("sftp", 1, Map.of("host", "127.0.0.1", "port", (long) sftp.port(),
                        "password", "secret://partner-login", "hostKey", "secret://partner-host-key"), Optional.empty()))
                .connection("acme/drop/rest", DeploymentsConnectionsTest.values(2, "rec://rest")).instanceName("acme/drop", "ACME-DROP-DEV");
    }

    @AfterEach
    void down() throws Exception {
        doors.releaseAll();
        records.releaseAll();
        OnVirtualThread.call(() -> {
            deployments.close();
            return null;
        });
        sftp.close();
        vertx.close().await();
    }

    /**
     * {@code drop} at {@code version}: the system {@code acme/drop} and the flow {@code feed}, at most {@code maxBodyBytes} a
     * message, from its sftp connection {@code inbox}, read every second in {@code /inbox}, a refused file moved to {@code /error},
     * to its {@code rest}.
     */
    static PackageDraft drop(String version, int maxBodyBytes) {
        JsonObject system = new JsonObject().put("schemaVersion", 1).put("kind", "system").put("partner", "acme").put("name", "drop")
                .put("connections", new JsonObject().put("inbox", new JsonObject().put("adapter", "sftp"))
                        .put("rest", new JsonObject().put("adapter", Doors.SCHEME)));
        JsonObject flow = new JsonObject().put("schemaVersion", 2).put("kind", "flow").put("title", "Feed").put("id", "feed").put("version", version)
                .put("from", new JsonObject().put("adapter", "sftp").put("connection", "acme/drop/inbox")
                        .put("settings", new JsonObject().put("dir", "/inbox").put("errorDir", "/error")).put("schedule", new JsonObject().put("every", "1s")))
                .put("delivery", new JsonObject().put("mode", "at-most-once")).put("limits", new JsonObject().put("maxBodyBytes", maxBodyBytes))
                .put("steps", new JsonArray().add(new JsonObject().put("type", "to").put("name", "send").put("adapter", Doors.SCHEME)
                        .put("connection", "acme/drop/rest").put("settings", new JsonObject().put("level", "high"))));
        return PackageDraft.of("drop", version).file("systems/acme-drop.yaml", system.encodePrettily()).file("flows/feed.yaml", flow.encodePrettily());
    }

    /**
     * Moves the fake clock a second at a time until {@code done}, within a bound of real time; after each move it gives the node's
     * other threads (a round's session, a holding's answer) up to 100 ms to act on it.
     */
    void until(BooleanSupplier done, String what) {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (!done.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, what);
            step(done);
        }
    }

    /** Moves the fake clock a second at a time, {@code seconds} times, each move followed by 100 ms for the node's threads. */
    void walk(int seconds) {
        for (int i = 0; i < seconds; i++) step(() -> false);
    }

    private void step(BooleanSupplier done) {
        rt.clock().advance(Duration.ofSeconds(1));
        long settle = System.nanoTime() + Duration.ofMillis(100).toNanos();
        while (!done.getAsBoolean() && System.nanoTime() < settle) Thread.onSpinWait();
    }

    /** What the server saw of {@code name} in {@code /inbox}: each open, read, close, move or remove of it. */
    List<String> touched(String name) {
        return sftp.events().stream().filter(e -> e.contains("inbox/" + name)).toList();
    }

    @Test
    void aLowerLimitWhoseSaveIsRefusedNeverTouchesAFileBetweenTheLimitsAndTheOldRevisionTakesItIn() throws Exception {
        OnVirtualThread.call(() -> deployments.deploy("drop", repos.commit(drop("1.0.0", 4096)), Deployments.ANY, TestActors.named("test")));
        sftp.drop("/inbox", "a.xml", Buffer.buffer("<a/>"));
        until(() -> doors.partner().sent().size() == 1, "v1 takes a file in");

        Ledger.Hold save = records.holdNextSave();
        String lower = repos.commit(drop("2.0.0", 1024));
        OnVirtualThread.Call<DeployResult> d = OnVirtualThread.start(() -> deployments.deploy("drop", lower, Deployments.ANY, TestActors.named("test")));
        reachedWhile(d, save.reached(), "the redeploy saves its record");
        parked(d, "the redeploy waits for its record");
        sftp.drop("/inbox", "b.xml", Buffer.buffer("<b>" + "x".repeat(2040) + "</b>"));   // above 1 KiB, within 4 KiB
        walk(10);   // ten rounds' worth of the schedule
        assertEquals(List.of(), touched("b.xml"), "no round of the candidate opened, moved or deleted the file while its record is written");
        assertTrue(sftp.files("/inbox").contains("b.xml"), "the file stays where it was");

        save.fail("connection reset by peer");
        DeployRefusedException refused = joinRefused(d, "the save is refused");
        assertEquals(RefusalCode.ROLLED_BACK_UNRECORDED, refused.code(), refused.getMessage());
        until(() -> doors.partner().sent().size() == 2, "the old revision's fresh generation takes the file in: " + sftp.events());
        assertEquals(java.util.Set.of(), sftp.files("/error"), "nothing was refused as too large");
    }
}
