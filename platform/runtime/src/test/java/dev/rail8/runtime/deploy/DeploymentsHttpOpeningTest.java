package dev.rail8.runtime.deploy;

import dev.rail8.api.BlobKey;
import dev.rail8.api.BlobStore;
import dev.rail8.api.Body;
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
import dev.rail8.runtime.config.InMemoryEnvironment;
import dev.rail8.runtime.node.NodeConfig;
import dev.rail8.runtime.node.OnVirtualThread;
import dev.rail8.runtime.refusal.RefusalCode;
import dev.rail8.testkit.FakeRuntime;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClientAgent;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.core.streams.ReadStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static dev.rail8.runtime.deploy.DeploymentsOpeningTest.parked;
import static dev.rail8.runtime.deploy.DeploymentsRedeployTest.reachedWhile;
import static dev.rail8.runtime.deploy.DeploymentsTest.joinRefused;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * A flow from the http adapter on the node's own HTTP port, deployed while its record is written: until the flow opens every
 * request gets 503 {@code busy} with {@code Retry-After}, before any byte of its body is read, and nothing reaches the partner
 * or the queue; once it opens the same input answers. A candidate with a lower size limit whose save is refused answers
 * {@code busy}, never 413, to a body between the limits, and the old version takes that body once the save is refused.
 */
@Timeout(60)
class DeploymentsHttpOpeningTest {

    static final long BOUND_SECONDS = 10;

    @TempDir Path tmp;

    final FakeRuntime rt = FakeRuntime.create();
    final Doors doors = new Doors().describe(DeploymentsConnectionsTest.CONNECTION);
    final InMemoryEnvironment environment = new InMemoryEnvironment("dev");
    final Ledger records = new Ledger(line -> {});
    final CountingQueue queue = new CountingQueue(rt.clock());
    final AtomicInteger blobWrites = new AtomicInteger();
    Vertx vertx;
    SharedHttpPort port;
    HttpClientAgent caller;
    GitRepos repos;
    Deployments deployments;

    @BeforeEach
    void up() {
        repos = new GitRepos(tmp.resolve("repos"));
        Map<String, String> env = new HashMap<>();
        env.put("RAIL8_ENV", "dev");
        env.put("RAIL8_NODE_ID", "node-1");
        env.put("RAIL8_DATA_DIR", tmp.resolve("data").toString());
        env.put("RAIL8_GIT_BASE", repos.base().toString());
        NodeConfig config = NodeConfig.from(env);
        vertx = Vertx.vertx();
        caller = vertx.createHttpClient();
        port = SharedHttpPort.loopback(vertx, Map.of("http", HttpAdapter.PREFIX)).await();
        BlobStore blobs = counted(rt.blobs());
        Map<String, Component> components = Map.of(Doors.SCHEME, doors, "http",
                AdapterComponent.begun(new HttpAdapter(), new ComponentContext(vertx, blobs, rt.ids(), rt.timer(), rt.clock(), port)));
        Runtime runtime = new Runtime(rt.clock(), rt.timer(), rt.ids(), blobs, rt.hasher(), components);
        InMemoryMessageStore messages = new InMemoryMessageStore();
        Workers workers = new Workers();
        deployments = new Deployments(config, runtime, components, rt.clock(), rt.timer(), List.of(), List.of(), messages, new InMemoryDlq(), queue,
                () -> 0L, records, new SequentialIntake(messages, queue, workers, "node-1"),
                new OneNodeInputs(rt.clock()), new Targets(config.targets().defaults(), config.targets().overrides(), rt.timer()), () -> true, workers,
                WorkSignals.NONE, new InMemoryCache(rt.clock(), InMemoryCache.MAX_ENTRIES, InMemoryCache.MAX_BYTES), 0, environment, () -> 0L);
        environment.connection("acme/shop/rest", DeploymentsConnectionsTest.values(2, "rec://rest")).instanceName("acme/shop", "ACME-SHOP-DEV");
    }

    @AfterEach
    void down() throws Exception {
        doors.releaseAll();
        records.releaseAll();
        OnVirtualThread.call(() -> {
            deployments.close();
            return null;
        });
        caller.close().await();
        port.close().await();
        vertx.close().await();
    }

    /** {@code blobs}, counting every write: a body the node read is a write. */
    BlobStore counted(BlobStore blobs) {
        return new BlobStore() {
            @Override public long treeLimit() { return blobs.treeLimit(); }
            @Override public Future<Body> write(BlobKey key, Buffer whole, long maxSize) {
                blobWrites.incrementAndGet();
                return blobs.write(key, whole, maxSize);
            }
            @Override public Future<Body> write(BlobKey key, ReadStream<Buffer> in, long maxSize) {
                blobWrites.incrementAndGet();
                return blobs.write(key, in, maxSize);
            }
            @Override public ReadStream<Buffer> open(BlobKey key) { return blobs.open(key); }
            @Override public Future<Buffer> read(BlobKey key) { return blobs.read(key); }
            @Override public Future<Void> persist(BlobKey key) { return blobs.persist(key); }
        };
    }

    /**
     * {@code shop} at {@code version}: the system {@code acme/shop} and the flow {@code orders} in {@code mode}, at most
     * {@code maxBodyBytes} a message, from requests at {@code /http/orders}, to its {@code rest}.
     */
    static PackageDraft shop(String version, String mode, int maxBodyBytes) {
        JsonObject system = new JsonObject().put("schemaVersion", 1).put("kind", "system").put("partner", "acme").put("name", "shop")
                .put("connections", new JsonObject().put("rest", new JsonObject().put("adapter", Doors.SCHEME)));
        JsonObject flow = new JsonObject().put("schemaVersion", 2).put("kind", "flow").put("title", "Orders").put("id", "orders").put("version", version)
                .put("from", new JsonObject().put("adapter", "http").put("settings", new JsonObject().put("address", "/orders")))
                .put("delivery", new JsonObject().put("mode", mode)).put("limits", new JsonObject().put("maxBodyBytes", maxBodyBytes))
                .put("steps", new JsonArray().add(new JsonObject().put("type", "to").put("name", "send").put("adapter", Doors.SCHEME)
                        .put("connection", "acme/shop/rest").put("settings", new JsonObject().put("level", "high"))));
        return PackageDraft.of("shop", version).file("systems/acme-shop.yaml", system.encodePrettily()).file("flows/orders.yaml", flow.encodePrettily());
    }

    record Answer(int status, String retryAfter, String body) {}

    /** Posts {@code body} to {@code /http/orders}, its length declared, and returns the answer within {@link #BOUND_SECONDS}. */
    Answer post(Buffer body) throws Exception {
        return caller.request(new RequestOptions().setMethod(HttpMethod.POST).setAbsoluteURI("http://127.0.0.1:" + port.port() + "/http/orders"))
                .compose(req -> {
                    req.putHeader("content-type", "application/xml");
                    return req.send(body);
                })
                .compose(res -> res.body().map(b -> new Answer(res.statusCode(), res.getHeader("retry-after"), b.toString())))
                .toCompletionStage().toCompletableFuture().get(BOUND_SECONDS, TimeUnit.SECONDS);
    }

    /**
     * Posts {@code body} as a client that waits for an answer before it sends a large body ({@code Expect: 100-continue}): a shut
     * flow answers without reading, so a client still writing the body could see the connection close before the answer.
     */
    Answer postWaiting(Buffer body) throws Exception {
        return caller.request(new RequestOptions().setMethod(HttpMethod.POST).setAbsoluteURI("http://127.0.0.1:" + port.port() + "/http/orders"))
                .compose(req -> {
                    req.putHeader("content-type", "application/xml").putHeader("content-length", Long.toString(body.length()))
                            .putHeader("expect", "100-continue");
                    req.continueHandler(v -> req.end(body));
                    return req.sendHead().compose(v -> req.response());
                })
                .compose(res -> res.body().map(b -> new Answer(res.statusCode(), res.getHeader("retry-after"), b.toString())))
                .toCompletionStage().toCompletableFuture().get(BOUND_SECONDS, TimeUnit.SECONDS);
    }

    /** What a busy refusal answers. */
    static void busy(Answer a, String what) {
        assertEquals(503, a.status(), what + ": " + a);
        assertEquals("1", a.retryAfter(), what + ": " + a);
    }

    @ParameterizedTest
    @ValueSource(strings = {"sync", "at-least-once", "at-most-once"})
    void aNewFlowAnswersBusyToEveryRequestWhileItsRecordIsWrittenReadsNothingAndThenTheSameInputAnswers(String mode) throws Exception {
        Ledger.Hold save = records.holdNextSave();
        String first = repos.commit(shop("1.0.0", mode, 4096));
        OnVirtualThread.Call<DeployResult> d = OnVirtualThread.start(() -> deployments.deploy("shop", first, Deployments.ANY, TestActors.named("test")));
        reachedWhile(d, save.reached(), "the deploy saves its record");
        parked(d, "the deploy waits for its record");
        List<Answer> answers = new ArrayList<>();
        for (int i = 0; i < 100; i++) answers.add(post(Buffer.buffer("<order n='" + i + "'/>")));
        for (Answer a : answers) busy(a, "a request while the record is written");
        assertEquals(0, blobWrites.get(), "no body was read");
        assertEquals(List.of(), doors.partner().sent(), "nothing reached the partner");
        assertEquals(List.of(), queue.enqueued(), "no row");

        save.release();
        OnVirtualThread.join(d);
        Answer served = post(Buffer.buffer("<order/>"));
        assertNotEquals(503, served.status(), "the same input answers once the flow opens: " + served);
        assertEquals(1, blobWrites.get(), "one body read");
    }

    @Test
    void aLowerLimitWhoseSaveIsRefusedAnswersBusyNever413AndTheOldVersionTakesTheBodyAfterTheRefusal() throws Exception {
        OnVirtualThread.call(() -> deployments.deploy("shop", repos.commit(shop("1.0.0", "at-most-once", 2 << 20)), Deployments.ANY, TestActors.named("test")));
        Buffer between = Buffer.buffer("<b>" + "x".repeat(3 << 19) + "</b>");   // 1.5 MiB: above 1 MiB, within 2 MiB

        Ledger.Hold save = records.holdNextSave();
        String lower = repos.commit(shop("2.0.0", "at-most-once", 1 << 20));
        OnVirtualThread.Call<DeployResult> d = OnVirtualThread.start(() -> deployments.deploy("shop", lower, Deployments.ANY, TestActors.named("test")));
        reachedWhile(d, save.reached(), "the redeploy saves its record");
        parked(d, "the redeploy waits for its record");
        busy(postWaiting(between), "a body between the limits while the record is written");
        assertEquals(0, blobWrites.get(), "no body was read");

        save.fail("connection reset by peer");
        DeployRefusedException refused = joinRefused(d, "the save is refused");
        assertEquals(RefusalCode.ROLLED_BACK_UNRECORDED, refused.code(), refused.getMessage());
        Answer taken = post(between);
        assertEquals(202, taken.status(), "the old version takes the body: " + taken);
    }
}
