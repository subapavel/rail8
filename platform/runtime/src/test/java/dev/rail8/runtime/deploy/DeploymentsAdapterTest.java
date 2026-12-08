package dev.rail8.runtime.deploy;

import dev.rail8.api.Ack;
import dev.rail8.api.Component;
import dev.rail8.api.Headers;
import dev.rail8.api.Presented;
import dev.rail8.api.Runtime;
import dev.rail8.api.adapter.Receives;
import dev.rail8.api.plugin.ComponentContext;
import dev.rail8.api.plugin.HttpIngress;
import dev.rail8.core.dlq.InMemoryDlq;
import dev.rail8.core.queue.InMemoryWorkQueue;
import dev.rail8.core.record.InMemoryMessageStore;
import dev.rail8.runtime.adapter.AdapterComponent;
import dev.rail8.runtime.node.NodeConfig;
import dev.rail8.runtime.node.OnVirtualThread;
import dev.rail8.runtime.plugin.fixture.PluginFixtures;
import dev.rail8.testkit.ChunkedReadStream;
import dev.rail8.testkit.FakeRuntime;
import dev.rail8.testkit.InMemoryAdapter;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A flow whose from endpoint is an adapter's runs on the node's receive path: the deploy builds the adapter's receive part over
 * the node's endpoint, and a message of its partner reaches the flow. A deploy refuses a flow whose delivery mode the adapter's
 * exchange cannot carry. The node runs the in-memory adapter (type {@code memory}, both exchanges) and the one-way fixture
 * adapter {@code hook}; every flow sends to the out endpoint {@code partner} of {@link Doors}.
 */
class DeploymentsAdapterTest {

    @TempDir Path tmp;
    final FakeRuntime rt = FakeRuntime.create();
    final Doors doors = new Doors();
    final InMemoryAdapter memory = new InMemoryAdapter();
    Vertx vertx;
    Deployments deployments;

    @BeforeEach
    void wire() {
        vertx = Vertx.vertx();
        Map<String, Component> byScheme = Map.of(Doors.SCHEME, doors, "memory", adapter(memory), "hook", adapter(new PluginFixtures.Hook()));
        Runtime runtime = new Runtime(rt.clock(), rt.timer(), rt.ids(), rt.blobs(), rt.hasher(), byScheme);
        Map<String, String> env = Map.of("RAIL8_ENV", "dev", "RAIL8_INSTALLATION", "test", "RAIL8_NODE_ID", "node-1", "RAIL8_DATA_DIR", tmp.resolve("node-1").toString(),
                "RAIL8_BLOB_DURABLE_MAX", "4096");
        deployments = new Deployments(dev.rail8.runtime.secret.MemorySecretStores.imported(NodeConfig.from(env), env, rt.clock(), rt.timer()), runtime,
                byScheme, rt.clock(), rt.timer(), List.of(), List.of(), new InMemoryMessageStore(), new InMemoryDlq(), new InMemoryWorkQueue(rt.clock()),
                () -> 0L, new InMemoryDeploymentStore());
    }

    @AfterEach
    void close() throws Exception {
        OnVirtualThread.call(() -> { deployments.close(); return null; });
        vertx.close().await();
    }

    private AdapterComponent adapter(Receives adapter) {
        return new AdapterComponent(adapter, adapter.describe(), new ComponentContext(vertx, rt.blobs(), rt.ids(), rt.timer(), rt.clock(), HttpIngress.NONE));
    }

    /** {@code shop}: the sync flow {@code orders} from its own in endpoint {@code orders-in} of {@code type} with {@code config}. */
    static PackageDraft shop(String type, JsonObject config) {
        return DeploymentsListenerTest.listening(DeploymentsListenerTest.pkg("shop"), "orders", type, config);
    }

    @Test
    void aMessageOfTheAdaptersPartnerReachesTheDeployedFlow() throws Exception {
        PackageDraft shop = shop("memory", new JsonObject().put("queue", "orders"));
        OnVirtualThread.call(() -> deployments.deploy("shop", shop.folderIn(tmp.resolve("uploads"))));

        Ack ack = memory.send("orders", new Presented.Nothing(Presented.Via.of("", false)), Headers.empty(),
                new ChunkedReadStream(List.of(Buffer.buffer("an order")))).await();

        assertInstanceOf(Ack.Reply.class, ack, "the sync flow answers with its partner's reply");
        assertEquals(1, doors.partner().sent().size(), "the flow sent the message on once");
        assertEquals("an order", doors.partner().sent().getFirst().body().whole().toString());
    }

    @Test
    void aSyncFlowOverAnAdapterThatReceivesOneWayIsRefused() {
        PackageDraft shop = shop("hook", new JsonObject());
        DeployRefusedException refused = assertThrows(DeployRefusedException.class,
                () -> OnVirtualThread.call(() -> deployments.deploy("shop", shop.folderIn(tmp.resolve("uploads")))));
        assertEquals(List.of("flow 'orders' is sync, but adapter 'hook' receives one way: it has no answer to give its caller"), refused.problems());
    }
}
