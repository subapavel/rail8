package dev.rail8.runtime.plugin;

import dev.rail8.api.Call;
import dev.rail8.api.Component;
import dev.rail8.api.Connection;
import dev.rail8.api.Deadline;
import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.NackException;
import dev.rail8.api.Outbound;
import dev.rail8.api.Producer;
import dev.rail8.api.plugin.ComponentContext;
import dev.rail8.api.plugin.HttpIngress;
import dev.rail8.runtime.adapter.SendGeneration;
import dev.rail8.runtime.plugin.fixture.PluginFixtures;
import dev.rail8.testkit.FakeRuntime;
import dev.rail8.testkit.PluginJars;
import dev.rail8.testkit.Ports;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerRequest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A send-only adapter loaded from a plugin jar runs as the node's producer of a connection: each send reaches the partner
 * over a real socket with the message's id and body, its answer settles the send, a send the partner holds is cut at its
 * deadline on the node's clock, and a partner it cannot reach marks the connection broken.
 */
@Timeout(60)
@SuppressWarnings("deprecation")   // the node's producer of a connection, as its sends run it
class NativeSendTest {

    static Vertx vertx;

    final FakeRuntime rt = FakeRuntime.create();
    final List<HttpServerRequest> held = new CopyOnWriteArrayList<>();
    final CompletableFuture<Void> holding = new CompletableFuture<>();
    final List<String> ids = new CopyOnWriteArrayList<>();
    final List<String> bodies = new CopyOnWriteArrayList<>();
    @TempDir Path dir;
    HttpServer partner;
    int port;
    Plugins plugins;
    Component outlet;

    @BeforeAll
    static void startVertx() {
        vertx = Vertx.vertx();
    }

    @AfterAll
    static void closeVertx() {
        vertx.close().await();
    }

    /** A partner that answers with the status the path names, and holds a request to {@code /hold}. */
    @BeforeEach
    void startPartner() throws Exception {
        port = Ports.free();
        partner = vertx.createHttpServer().requestHandler(req -> req.body().onSuccess(body -> {
            ids.add(req.getHeader(Envelope.H_MESSAGE_ID));
            bodies.add(body.toString(StandardCharsets.UTF_8));
            if (req.path().equals("/hold")) {
                held.add(req);
                holding.complete(null);
            } else {
                req.response().setStatusCode(Integer.parseInt(req.path().substring(1))).end();
            }
        })).listen(port, "127.0.0.1").await();
        PluginJars.write(dir.resolve("outlet.jar"), "1.0.0", List.of(), List.of(PluginFixtures.Outlet.class.getName()), PluginFixtures.classes());
        plugins = Plugins.load(PluginsTest.NO_MODULES, Optional.of(dir), Map.of());
        outlet = plugins.components(new ComponentContext(vertx, rt.blobs(), rt.ids(), rt.timer(), rt.clock(), HttpIngress.NONE)).getFirst();
    }

    @AfterEach
    void stopPartner() {
        held.forEach(req -> req.response().setStatusCode(204).end());
        partner.close().await();
        plugins.close();
    }

    @Test
    void eachSendReachesThePartnerWithItsMessageIdAndBodyAndSettlesAsThePartnerAnswers() {
        Producer producer = producer("http://127.0.0.1:" + port + "/204");
        Envelope order = rt.ingress("shop/out", Headers.empty().with(Envelope.H_MESSAGE_ID, "forwarded"), Buffer.buffer("an order"));

        Envelope sent = producer.send(order, call(), within(Duration.ofSeconds(5))).await();

        assertEquals(order.id(), sent.id());
        assertEquals(List.of(order.id()), ids, "the partner gets the message's own id, never a forwarded one");
        assertEquals(List.of("an order"), bodies);
        assertFalse(((SendGeneration) producer).broken());
        producer.close().await();

        Producer refusing = producer("http://127.0.0.1:" + port + "/503");
        NackException nack = nack(refusing.send(order, call(), within(Duration.ofSeconds(5))));
        assertTrue(nack.retryable(), "a 5xx is worth another try");
        refusing.close().await();
    }

    @Test
    void aSendThePartnerHoldsIsCutAtItsDeadlineOnTheNodesClockAndThePartClosesAfterIt() throws Exception {
        Producer producer = producer("http://127.0.0.1:" + port + "/hold");
        Envelope order = rt.ingress("shop/out", Headers.empty(), Buffer.buffer("an order"));

        Future<Envelope> sending = producer.send(order, call(), within(Duration.ofSeconds(5)));
        Future<Void> closing = producer.close();
        holding.get(10, TimeUnit.SECONDS);   // a real socket: the partner has the request
        assertFalse(sending.isComplete());
        assertFalse(closing.isComplete(), "the part closes only after the send it took");

        rt.clock().advance(Duration.ofSeconds(5));

        assertTrue(nack(sending).retryable(), "a send cut at its deadline may be tried again");
        closing.await();
    }

    @Test
    void aPartnerItCannotReachFailsTheSendRetryablyAndMarksTheConnectionBroken() {
        Producer producer = producer("http://127.0.0.1:" + Ports.free() + "/204");
        Envelope order = rt.ingress("shop/out", Headers.empty(), Buffer.buffer("an order"));

        assertTrue(nack(producer.send(order, call(), within(Duration.ofSeconds(5)))).retryable());
        assertTrue(((SendGeneration) producer).broken(), "the next send gets a fresh part");
        producer.close().await();
    }

    Producer producer(String url) {
        return outlet.producer(new Outbound(Optional.of(new Connection("shop/partner", Map.of("url", url), Map.of()))));
    }

    static Call call() {
        return new Call("shop/out", "post", Map.of(), 1024, Optional.empty());
    }

    /** A deadline {@code left} from now on the fake clock. */
    Deadline within(Duration left) {
        Instant until = rt.clock().instant().plus(left);
        return () -> Duration.between(rt.clock().instant(), until);
    }

    static NackException nack(Future<Envelope> send) {
        try {
            send.await();
        } catch (CompletionException | IllegalStateException wrapped) {
            return assertInstanceOf(NackException.class, wrapped.getCause());
        } catch (NackException nack) {
            return nack;
        }
        throw new AssertionError("the send succeeded");
    }
}
