package dev.rail8.runtime.plugin;

import dev.rail8.api.Ack;
import dev.rail8.api.Component;
import dev.rail8.api.Consumer;
import dev.rail8.api.Envelope;
import dev.rail8.api.Inbound;
import dev.rail8.api.plugin.ComponentContext;
import dev.rail8.api.plugin.HttpIngress;
import dev.rail8.runtime.plugin.fixture.PluginFixtures;
import dev.rail8.testkit.FakeRuntime;
import dev.rail8.testkit.PluginJars;
import dev.rail8.testkit.Ports;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A receive-only adapter loaded from a plugin jar runs on the node's own receive path: its listener's requests arrive on the
 * endpoint the node hands it, their bodies stream into the blob store, the flow gets each message once, and the caller gets
 * the flow's answer, all over a real socket.
 */
@Timeout(60)
class NativeReceiveTest {

    static Vertx vertx;

    final FakeRuntime rt = FakeRuntime.create();
    @TempDir Path dir;

    @BeforeAll
    static void startVertx() {
        vertx = Vertx.vertx();
    }

    @AfterAll
    static void closeVertx() {
        vertx.close().await();
    }

    @Test
    void aRequestToAnAdapterFromAJarReachesTheFlowThroughTheNodesEndpoint() throws Exception {
        PluginJars.write(dir.resolve("inlet.jar"), "1.0.0", List.of(), List.of(PluginFixtures.Inlet.class.getName()), PluginFixtures.classes());
        int port = Ports.free();
        List<Envelope> received = new CopyOnWriteArrayList<>();
        List<String> bodies = new CopyOnWriteArrayList<>();
        try (Plugins plugins = Plugins.load(PluginsTest.NO_MODULES, Optional.of(dir), Map.of())) {
            Component inlet = plugins.components(new ComponentContext(vertx, rt.blobs(), rt.ids(), rt.timer(), rt.clock(), HttpIngress.NONE)).getFirst();
            Consumer consumer = inlet.consumer(new Inbound("shop/orders", Optional.empty(), Map.of("host", "127.0.0.1", "port", port), 64),
                    e -> {
                        received.add(e);
                        bodies.add(e.body().whole().toString(StandardCharsets.UTF_8));
                        return Future.succeededFuture(new Ack.Accepted(e.id()));
                    });
            HttpClient client = vertx.createHttpClient();
            try {
                consumer.start().await();

                assertEquals(202, post(client, port, "7", "an order"));
                assertEquals(1, received.size());
                assertEquals("shop/orders", received.getFirst().flow());
                assertEquals(Optional.of("7"), Optional.ofNullable(received.getFirst().headers().asMap().get("x-order")));
                assertEquals(List.of("an order"), bodies);

                assertEquals(413, post(client, port, "8", "x".repeat(65)), "a body over the flow's limit is not taken");
                assertEquals(1, received.size(), "and the flow never gets it");
            } finally {
                consumer.stop().await();
                client.close().await();
            }
            assertTrue(vertx.createNetClient().connect(port, "127.0.0.1").otherwiseEmpty().await() == null,
                    "the stop closed the adapter's listener");
        }
    }

    private static int post(HttpClient client, int port, String order, String body) {
        HttpClientResponse response = client.request(new RequestOptions().setMethod(HttpMethod.POST).setHost("127.0.0.1").setPort(port).setURI("/")
                        .putHeader("x-order", order))
                .compose(req -> req.send(Buffer.buffer(body))).await();
        response.body().await();
        return response.statusCode();
    }
}
