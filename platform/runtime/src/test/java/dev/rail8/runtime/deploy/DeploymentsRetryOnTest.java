package dev.rail8.runtime.deploy;

import dev.rail8.api.Component;
import dev.rail8.api.Runtime;
import dev.rail8.api.plugin.ComponentContext;
import dev.rail8.components.http.HttpAdapter;
import dev.rail8.core.admission.Targets;
import dev.rail8.core.cache.InMemoryCache;
import dev.rail8.core.dlq.InMemoryDlq;
import dev.rail8.core.flow.SequentialIntake;
import dev.rail8.core.flow.WorkSignals;
import dev.rail8.core.flow.Workers;
import dev.rail8.core.record.InMemoryMessageStore;
import dev.rail8.ingress.SharedHttpPort;
import dev.rail8.runtime.adapter.AdapterComponent;
import dev.rail8.runtime.config.ConnectionState;
import dev.rail8.runtime.config.InMemoryEnvironment;
import dev.rail8.runtime.node.NodeConfig;
import dev.rail8.runtime.node.OnVirtualThread;
import dev.rail8.testkit.FakeRuntime;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A send step's {@code retryOn} is checked against the conditions the node's adapter of the step offers, as a package is
 * checked: the http adapter's {@code status} with codes in its bounds is taken, a condition it does not offer is refused, and
 * so is any list on a step to a component that offers none.
 */
@Timeout(60)
class DeploymentsRetryOnTest {

    @TempDir Path tmp;

    final FakeRuntime rt = FakeRuntime.create();
    final Doors doors = new Doors().describe(DeploymentsConnectionsTest.CONNECTION);
    final InMemoryEnvironment environment = new InMemoryEnvironment("dev");
    Vertx vertx;
    SharedHttpPort port;
    GitRepos repos;
    Deployments deployments;

    @BeforeEach
    void up() {
        repos = new GitRepos(tmp.resolve("repos"));
        Map<String, String> env = new HashMap<>();
        env.put("RAIL8_ENV", "dev");
        env.put("RAIL8_INSTALLATION", "test");
        env.put("RAIL8_NODE_ID", "node-1");
        env.put("RAIL8_DATA_DIR", tmp.resolve("data").toString());
        env.put("RAIL8_GIT_BASE", repos.base().toString());
        NodeConfig config = NodeConfig.from(env);
        vertx = Vertx.vertx();
        port = SharedHttpPort.loopback(vertx, Map.of("http", HttpAdapter.PREFIX)).await();
        Map<String, Component> components = Map.of(Doors.SCHEME, doors, "http",
                AdapterComponent.begun(new HttpAdapter(), new ComponentContext(vertx, rt.blobs(), rt.ids(), rt.timer(), rt.clock(), port)));
        Runtime runtime = new Runtime(rt.clock(), rt.timer(), rt.ids(), rt.blobs(), rt.hasher(), components);
        InMemoryMessageStore messages = new InMemoryMessageStore();
        CountingQueue queue = new CountingQueue(rt.clock());
        Workers workers = new Workers();
        deployments = new Deployments(config, runtime, components, rt.clock(), rt.timer(), List.of(), List.of(), messages, new InMemoryDlq(), queue,
                () -> 0L, new Ledger(line -> {}), new SequentialIntake(messages, queue, workers, "node-1"),
                new OneNodeInputs(rt.clock()), new Targets(config.targets().defaults(), config.targets().overrides(), rt.timer()), () -> true, workers,
                WorkSignals.NONE, new InMemoryCache(rt.clock(), InMemoryCache.MAX_ENTRIES, InMemoryCache.MAX_BYTES), 0, environment, () -> 0L);
        environment.connection("acme/shop/rest", DeploymentsConnectionsTest.values(1, "rec://rest"))
                .connection("acme/shop/api", new ConnectionState.Values("http", 1, Map.of("url", "https://shop.example/api"), Optional.empty()))
                .instanceName("acme/shop", "ACME-SHOP-DEV");
    }

    @AfterEach
    void down() throws Exception {
        OnVirtualThread.call(() -> {
            deployments.close();
            return null;
        });
        port.close().await();
        vertx.close().await();
    }

    /** {@code shop} 1.0.0: a sync flow from {@code /http/orders} whose one step sends through {@code adapter}'s {@code connection}, listing {@code retryOn}. */
    static PackageDraft shop(String adapter, String connection, JsonArray retryOn) {
        JsonObject flow = new JsonObject().put("schemaVersion", 2).put("kind", "flow").put("title", "Orders").put("id", "orders").put("version", "1.0.0")
                .put("from", new JsonObject().put("adapter", "http").put("settings", new JsonObject().put("address", "/orders")))
                .put("delivery", new JsonObject().put("mode", "sync")).put("limits", new JsonObject().put("maxBodyBytes", 4096))
                .put("steps", new JsonArray().add(new JsonObject().put("type", "to").put("id", "a00001").put("name", "send").put("adapter", adapter)
                        .put("connection", connection).put("retryOn", retryOn)));
        return PackageDraft.of("shop", "1.0.0").file("flows/orders.yaml", flow.encodePrettily());
    }

    DeployResult check(PackageDraft draft) throws Exception {
        String commit = repos.commit(draft);
        return OnVirtualThread.call(() -> deployments.check("shop", commit, Deployments.ANY));
    }

    String refusal(PackageDraft draft) throws Exception {
        String commit = repos.commit(draft);
        return assertThrows(DeployRefusedException.class, () -> OnVirtualThread.call(() -> deployments.check("shop", commit, Deployments.ANY))).getMessage();
    }

    @Test
    void theHttpAdaptersConditionsAreTaken() throws Exception {
        JsonArray retryOn = new JsonArray().add(new JsonObject().put("on", "connection")).add(new JsonObject().put("on", "timeout"))
                .add(new JsonObject().put("on", "status").put("codes", "429,500-599"));
        assertEquals(List.of("shop/orders"), check(shop("http", "acme/shop/api", retryOn)).added());
    }

    @Test
    void aConditionTheHttpAdapterDoesNotOfferIsRefused() throws Exception {
        String refused = refusal(shop("http", "acme/shop/api", new JsonArray().add(new JsonObject().put("on", "status").put("codes", "600"))));
        assertTrue(refused.contains("retryOn[0] codes: 'status' of the adapter 'http' takes codes from 100 to 599, not 600"), refused);
    }

    @Test
    void anyListOnAStepToAComponentThatOffersNoneIsRefused() throws Exception {
        String refused = refusal(shop(Doors.SCHEME, "acme/shop/rest", new JsonArray()));
        assertTrue(refused.contains("retryOn: the adapter '" + Doors.SCHEME + "' offers no retry condition"), refused);
    }
}
