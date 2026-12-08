package dev.rail8.runtime.admin;

import dev.rail8.api.EndpointConfig;
import dev.rail8.api.Envelope;
import dev.rail8.api.NackException;
import dev.rail8.api.Expressions;
import dev.rail8.core.dlq.InMemoryDlq;
import dev.rail8.core.queue.InMemoryWorkQueue;
import dev.rail8.runtime.deploy.Deployments;
import dev.rail8.runtime.deploy.Doors;
import dev.rail8.runtime.deploy.PackageDraft;
import dev.rail8.runtime.node.NodeConfig;
import dev.rail8.runtime.node.OnVirtualThread;
import io.vertx.core.json.JsonArray;
import org.junit.jupiter.api.io.TempDir;
import java.util.function.Function;
import java.util.function.Predicate;
import dev.rail8.api.Headers;
import dev.rail8.api.Key;
import dev.rail8.api.Props;
import dev.rail8.api.Stage;
import dev.rail8.api.StepConfig;
import dev.rail8.api.StepFactory;
import dev.rail8.api.StepResources;
import dev.rail8.core.dlq.Parked;
import dev.rail8.core.flow.FlowBuilder;
import dev.rail8.core.flow.FlowDefinition;
import dev.rail8.core.flow.FlowWorker;
import dev.rail8.core.flow.WorkSignals;
import dev.rail8.core.flow.WorkerPolicy;
import dev.rail8.core.flow.Workers;
import dev.rail8.core.record.InMemoryMessageStore;
import dev.rail8.core.record.Meter;
import dev.rail8.core.record.Recorder;
import dev.rail8.core.record.RecordingPolicy;
import dev.rail8.runtime.db.Migrations;
import dev.rail8.runtime.queue.ParkedRows;
import dev.rail8.runtime.queue.PgFailedMessages;
import dev.rail8.runtime.queue.PgWorkQueue;
import dev.rail8.runtime.store.PgDlq;
import dev.rail8.testkit.FakeRuntime;
import dev.rail8.testkit.SharedPostgres;
import dev.rail8.testkit.RecordingComponent;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClientAgent;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.json.JsonObject;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.Row;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FIX-138a (P1, decision-driven move of CORE-14b's cases): the same-id restart is {@code POST /admin/dlq/{id}/retry}; the
 * {@code /restart} route is gone (404, the router's "no such route", nothing changed); FIX-263 (D-156): every 422 says why
 * and names no other route. A3 (F-29 F4.1): a {@code /retry} whose restart transaction fails (a trigger refusing the DLQ delete, then one
 * refusing the work insert) is 500 and leaves the DLQ row and no work row; the next {@code /retry} is 202 under the same id, and a
 * partner that applied the first send (its answer lost) and deduplicates by message id records one effect.
 *
 * <p>CORE-14b P8 (D-135) over the admin API and a real Postgres: {@code POST /admin/dlq/{id}/retry} of a row the worker parked
 * (step 1, prop {@code attempt} k, whatever other prop it carries — FIX-265) answers 202 {@code {id, attempt: k + 1}}, its DLQ row
 * gone and one work row of the same id at step 1 with {@code max_attempts} k + 1; a second restart is 404. No DLQ row: 404. A row the
 * worker did not park — at a step other than 1 (a pre-D-135 park or a sync flow's), or without an {@code attempt} — is 422, its DLQ
 * row kept, nothing written. The restarted item runs once, as attempt k + 1 (here 6, past the flow's bound of 4: only the row's own bound runs it),
 * on the node whose journal holds its body (node-a) — though the admin call landed on node-b, whose worker claims nothing of it
 * (O6: until CORE-5 a node claims only rows whose body its journal holds).
 *
 * <p>O7 (the DLQ row keeps the partition key, V17 {@code dlq.partition_key}): a restart enqueues under the kept key; a row of a keyed
 * flow ({@code partitionBy} set, as deployed here) whose key is empty — parked before V17 — is 422 "parked before its key was kept",
 * its DLQ row kept, nothing written; an unkeyed flow's empty key restarts (the first case).
 *
 * <p>Seams: the {@link AdminServer} over the {@link PgDlq}, node-b's {@link PgWorkQueue} and a real {@code Deployments} of package
 * {@code shop} ({@code shop/orders} unkeyed, {@code shop/keyed} by {@code customer}; its own workers run over an in-memory queue of
 * their own, so they never see a Postgres row);
 * the workers of node-a and node-b over their own queues, never started and in no {@link Workers} of the server — each round is
 * the test's {@link FlowWorker#poll}, whose future completes once its runs settled; the DLQ rows and kept refs from
 * {@link ParkedRows}.
 *
 * <p>The API assumed (test-author): the route is served with the held-work routes and the node's {@code Deployments}, from which it
 * tells whether the row's flow is keyed; {@code Optional<String> Parked.partitionKey()} (see {@code ParkedRows}); 202
 * {@code {id, attempt}} exactly; 404 and 422 {@code {error}} naming the message; the store method {@code WorkQueue.restart}
 * (see {@code WorkQueueContract}, {@code DlqRestartIT}).
 */
@Timeout(120)
class AdminDlqRestartIT {

    static final String TOKEN = "s3cret-token";
    static final String AUTH = "Bearer " + TOKEN;
    static final Duration LEASE = Duration.ofSeconds(30);

    static final SharedPostgres pg = SharedPostgres.database();
    static Vertx vertx;
    static Pool pool;
    static HttpClientAgent client;

    final FakeRuntime rt = FakeRuntime.create();
    final InMemoryMessageStore store = new InMemoryMessageStore();
    /** Every run of the {@code probe} step: {@code <id>@<attempt>}. */
    final List<String> runs = new CopyOnWriteArrayList<>();
    final StepFactory probe = new StepFactory() {
        @Override public String type() { return "probe"; }
        @Override public String configSchema() { return "{}"; }
        @Override public Stage create(StepConfig step, StepResources resources) {
            return Stage.of(e -> {
                runs.add(e.id() + "@" + e.get(Envelope.ATTEMPT).orElse(1));
                return e;
            });
        }
    };
    final List<FlowWorker> workers = new CopyOnWriteArrayList<>();
    final Doors doors = new Doors();
    @TempDir Path tmp;
    Deployments deployments;
    AdminServer server;
    int port;

    @BeforeAll
    static void up() {
        pg.start();
        vertx = Vertx.vertx();
        Migrations.migrate(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
        pool = PgBuilder.pool().connectingTo(new PgConnectOptions().setHost(pg.getHost()).setPort(pg.getMappedPort(5432))
                .setDatabase(pg.getDatabaseName()).setUser(pg.getUsername()).setPassword(pg.getPassword()))
                .with(new PoolOptions().setMaxSize(8)).using(vertx).build();
        client = vertx.createHttpClient();
    }

    @AfterAll
    static void down() {
        client.close().await();
        pool.close().await();
        vertx.close().await();
        pg.stop();
    }

    @BeforeEach
    void wire() throws Exception {
        pool.query("truncate work, dlq, body_refs, journal_segments").execute().await();
        Map<String, String> env = new HashMap<>();
        env.put("RAIL8_ENV", "dev");
        env.put("RAIL8_INSTALLATION", "test");
        env.put("RAIL8_NODE_ID", "node-b");
        env.put("RAIL8_DATA_DIR", tmp.resolve("data").toString());
        rt.withComponent(doors);
        deployments = new Deployments(NodeConfig.from(env), rt.runtime(), Map.of(Doors.SCHEME, doors), rt.clock(), rt.timer(), List.of(probe), List.of(HEADER),
                store, new InMemoryDlq(), new InMemoryWorkQueue(rt.clock()), () -> 0L);
        OnVirtualThread.call(() -> deployments.deploy("shop", shop().folderIn(tmp.resolve("folders"))));
        PgWorkQueue queue = new PgWorkQueue(pool, "node-b");
        server = new AdminServer(new AdminServer.Config("127.0.0.1", 0, Optional.of(TOKEN), new AdminServer.Identity("test", "node-1")), store, new PgDlq(pool), rt.blobs(),
                new AdminServer.HealthProbe(Map.of(), () -> 0L), Optional.of(deployments), queue, new PgFailedMessages(pool, queue), Optional.empty(), new Workers(),
                WorkSignals.NONE);
        port = server.start(vertx).await(10, TimeUnit.SECONDS);
    }

    @AfterEach
    void stop() throws Exception {
        pool.query("drop trigger if exists refuse_delete on dlq").execute().await();
        pool.query("drop trigger if exists refuse_insert on work").execute().await();
        workers.forEach(FlowWorker::stop);
        server.stop().await(10, TimeUnit.SECONDS);
        doors.releaseAll();
        OnVirtualThread.call(() -> { deployments.close(); return null; });
    }

    /** The test's {@code header} language: an expression is a header name, its value the header's (core's BuiltInStepsTest.HEADERS). */
    static final Expressions HEADER = new Expressions() {
        @Override public String language() { return "header"; }
        @Override public Predicate<Envelope> predicate(String expression, StepResources resources) {
            throw new UnsupportedOperationException("no conditions in this test");
        }
        @Override public Function<Envelope, Optional<String>> value(String expression, StepResources resources) {
            return e -> e.header(expression);
        }
    };

    /** {@code shop} 1.0.0: at-least-once {@code orders} (one probe, no key) and {@code keyed} (extractKey customer, probe; partitionBy customer). */
    static PackageDraft shop() {
        PackageDraft p = PackageDraft.of("shop", "1.0.0");
        p.endpoint("orders-in", "in", new JsonObject().put("path", "/orders"))
                .flow("orders", "1.0.0", "at-least-once", "orders-in", 65_536, new JsonArray().add(new JsonObject().put("type", "probe").put("name", "probe")));
        p.endpoint("keyed-in", "in", new JsonObject().put("path", "/keyed")).flow("keyed", "1.0.0", "at-least-once", "keyed-in", 65_536, new JsonArray()
                .add(new JsonObject().put("type", "extractKey").put("name", "key").put("language", "header").put("key", "customer").put("xpath", "x-customer"))
                .add(new JsonObject().put("type", "probe").put("name", "probe")));
        p.flowDoc("keyed").put("partitionBy", "customer");
        return p;
    }

    /** At-least-once {@code shop/orders} as deployed: one {@code probe}; no {@code delivery.retries}: the builder's default 3, a bound of 4. */
    static FlowDefinition flow() {
        Map<String, Object> doc = new HashMap<>();
        doc.put("schemaVersion", 1);
        doc.put("kind", "flow");
        doc.put("id", "shop/orders");
        doc.put("version", "0.1.0");
        doc.put("from", Map.of("endpoint", "in"));
        doc.put("delivery", Map.of("mode", "at-least-once", "timeout", "1h"));
        doc.put("limits", Map.of("maxBodyBytes", 65_536, "maxInFlight", 2));
        doc.put("steps", List.of(Map.of("type", "probe", "id", "a00001")));
        return FlowDefinition.from(doc);
    }

    /** {@code node}'s worker of {@code orders} over its own queue (a node claims the rows whose body its journal holds). */
    FlowWorker worker(String node) {
        FlowWorker w = new FlowBuilder(rt.runtime(), List.of(probe), List.of(), Map.of()).recording(store, Meter.system())
                .queue(new PgWorkQueue(pool, node)).dlq(new PgDlq(pool)).worker(flow(), Path.of(""), node, new WorkerPolicy(LEASE, Duration.ofDays(7)));
        workers.add(w);
        return w;
    }

    /** A message of {@code shop/orders} whose ingress is recorded; nothing queued. */
    Envelope recorded() {
        return recorded("shop/orders");
    }

    /** A message of {@code flow} whose ingress is recorded; nothing queued. */
    Envelope recorded(String flow) {
        Envelope in = rt.ingress(flow, Headers.empty().with(Envelope.H_CONTENT_TYPE, "application/xml"), Buffer.buffer("<order id=\"1\"/>"));
        store.record(new Recorder(store, rt.clock(), Meter.system(), Map.of()).startSnapshot(in, Recorder.INGRESS, RecordingPolicy.DEFAULT)).await();
        return in;
    }

    record Answer(int status, Buffer body) {
        JsonObject json() { return new JsonObject(body); }
    }

    /** {@code POST /admin/dlq/{id}/retry}: the same-id restart (FIX-138a). */
    Answer retry(String id) {
        return post(id, "retry");
    }

    /** {@code POST /admin/dlq/{id}/<route>}. */
    Answer post(String id, String route) {
        return client.request(new RequestOptions().setMethod(HttpMethod.POST).setAbsoluteURI("http://127.0.0.1:" + port + "/admin/dlq/" + id + "/" + route))
                .compose(req -> {
                    req.putHeader("Authorization", AUTH);
                    req.response().onSuccess(HttpClientResponse::pause);
                    return req.send();
                })
                .compose(res -> {
                    var body = res.body();
                    res.resume();
                    return body.map(b -> new Answer(res.statusCode(), b));
                })
                .await();
    }

    long count(String sql, Object... params) {
        return ParkedRows.count(pool, sql, params);
    }

    Optional<Parked> dlqRow(String id) {
        return new PgDlq(pool).get(id).await();
    }

    /**
     * FIX-263 (D-156): a 422 of {@code /retry} names no other route — no {@code /replay}, no "use /..." pointer, no
     * {@code /admin} path at all (a pointer to a route names its path, whatever its wording) — and never the route it was
     * refused on.
     */
    static void namesNoOtherRoute(Answer a, String what) {
        String error = a.json().getString("error");
        assertTrue(error != null && !error.contains("/replay"), what + ": no pointer to /replay: " + a.body());
        assertTrue(!error.contains("use /"), what + ": no route to use instead: " + error);
        assertTrue(!error.contains("/retry"), what + ": never the route it was refused on: " + error);
        assertTrue(!error.contains("/admin"), what + ": no pointer to any admin route: " + error);
    }

    void refusedNaming(Answer a, int status, String id, String what) {
        assertEquals(status, a.status(), what + ": " + a.body());
        String error = a.json().getString("error");
        assertTrue(error != null && error.contains(id), what + ": the error names the message: " + a.body());
    }

    @Test
    void retryAnswers202AndRunsTheItemOnceUnderItsIdOnTheNodeHoldingItsBody() throws Exception {
        Envelope in = recorded();
        ParkedRows.park(pool, ParkedRows.byTheWorker(in.id(), "shop/orders", 5), "node-a");
        FlowWorker a = worker("node-a");
        FlowWorker b = worker("node-b");

        Answer answer = retry(in.id());
        assertEquals(202, answer.status(), "restarted: " + answer.body());
        assertEquals(new JsonObject().put("id", in.id()).put("attempt", 6), answer.json(), "the same id, its next attempt k + 1");
        assertEquals(Optional.empty(), dlqRow(in.id()), "its DLQ row is gone");
        Row row = pool.query("select id, step, max_attempts from work").execute().await().iterator().next();
        assertEquals(Arrays.asList(in.id(), 1, 6), Arrays.asList(row.getString(0), row.getInteger(1), row.getInteger(2)),
                "one work row: same id, step 1, max_attempts k + 1");
        assertEquals(1, count("select count(*) from work"));
        refusedNaming(retry(in.id()), 404, in.id(), "a second retry: no DLQ row any more");
        assertEquals(1, count("select count(*) from work"), "the second retry wrote nothing");

        assertEquals(0, b.poll().await(20, TimeUnit.SECONDS), "node-b, where the call landed, does not hold its body: it claims nothing");
        assertEquals(List.of(), runs);
        assertEquals(1, a.poll().await(20, TimeUnit.SECONDS), "node-a, whose journal holds its body, claims it");
        assertEquals(List.of(in.id() + "@6"), runs, "run once, under its id, as attempt 6 — past the flow's bound of 4");
        assertEquals(0, count("select count(*) from work"), "completed");
        assertEquals(Optional.empty(), dlqRow(in.id()), "not parked again");
    }

    @Test
    void noDlqRowIs404() {
        refusedNaming(retry("m-404"), 404, "m-404", "no DLQ row");
        assertEquals(0, count("select count(*) from work"), "nothing written");
    }

    @Test
    void aRowTheWorkerDidNotParkIs422() {
        Envelope atStep2 = recorded();
        Parked step2 = ParkedRows.row(atStep2.id(), "shop/orders", 2, Props.empty().with(Envelope.ATTEMPT, 1));
        ParkedRows.park(pool, step2, "node-a");
        Envelope noAttempt = recorded();
        Parked unattempted = ParkedRows.row(noAttempt.id(), "shop/orders", 1, Props.empty().with(RETIRED, "m-original"));
        ParkedRows.park(pool, unattempted, "node-a");

        Answer atStep2Refused = retry(atStep2.id());
        refusedNaming(atStep2Refused, 422, atStep2.id(), "parked at step 2, not by the worker");
        assertEquals("message " + atStep2.id() + " was not parked by its flow's worker (step 2, attempt 1): it cannot be restarted",
                atStep2Refused.json().getString("error"), "the error says exactly why, with the row's step and attempt");
        namesNoOtherRoute(atStep2Refused, "parked at step 2");
        Answer noAttemptRefused = retry(noAttempt.id());
        refusedNaming(noAttemptRefused, 422, noAttempt.id(), "a row without an attempt");
        assertEquals("message " + noAttempt.id() + " was not parked by its flow's worker (step 1, attempt null): it cannot be restarted",
                noAttemptRefused.json().getString("error"), "the error says exactly why; the retired prop on the row adds no words");
        namesNoOtherRoute(noAttemptRefused, "a row without an attempt");
        assertEquals(Optional.of(step2), dlqRow(atStep2.id()), "its DLQ row kept");
        assertEquals(Optional.of(unattempted), dlqRow(noAttempt.id()), "its DLQ row kept");
        assertEquals(0, count("select count(*) from work"), "nothing written");

        Envelope witness = recorded();
        ParkedRows.park(pool, ParkedRows.byTheWorker(witness.id(), "shop/orders", 1), "node-a");
        assertEquals(202, retry(witness.id()).status(), "witness: a row the worker parked, on the same wiring, restarts");
    }

    /** A prop a removed feature wrote (replay, gone with D-156); inert since D-156: a DLQ row written before keeps it as data. */
    static final Key<String> RETIRED = new Key<>("replayOf");

    /**
     * FIX-265 (D-156): a row the worker parked at step 1 after attempt 1 that also carries the retired prop is restarted like any
     * worker's park — 202 {@code {id, attempt: 2}}, its DLQ row gone, one work row of the id at step 1 with {@code max_attempts} 2.
     */
    @Test
    void aWorkersParkCarryingAnotherPropIs202() {
        Envelope in = recorded();
        ParkedRows.park(pool, ParkedRows.row(in.id(), "shop/orders", 1, Props.empty().with(Envelope.ATTEMPT, 1).with(RETIRED, "m-original")), "node-a");
        Answer answer = retry(in.id());
        assertEquals(202, answer.status(), "restarted, whatever else the row carries: " + answer.body());
        assertEquals(new JsonObject().put("id", in.id()).put("attempt", 2), answer.json(), "the same id, as attempt 2");
        assertEquals(Optional.empty(), dlqRow(in.id()), "its DLQ row is gone");
        assertEquals(1, count("select count(*) from work"), "one work row");
        assertEquals(1, count("select count(*) from work where id = $1 and step = 1 and attempts = 1 and max_attempts = 2", in.id()),
                "the id's row at step 1, attempts k = 1, max_attempts k + 1 = 2");
    }

    @Test
    void aKeyedFlowsRowParkedBeforeItsKeyWasKeptIs422AndAKeptKeyRestartsUnderIt() {
        Envelope old = recorded("shop/keyed");
        Parked before = ParkedRows.byTheWorker(old.id(), "shop/keyed", 1);   // no key: a row of a keyed flow parked before V17
        ParkedRows.park(pool, before, "node-a");
        Answer refused = retry(old.id());
        refusedNaming(refused, 422, old.id(), "a keyed flow's row without its key");
        String error = refused.json().getString("error");
        assertTrue(error.contains("parked before its key was kept"), "the error says why: " + error);
        namesNoOtherRoute(refused, "a keyed flow's row without its key");
        assertEquals(Optional.of(before), dlqRow(old.id()), "its DLQ row kept");
        assertEquals(0, count("select count(*) from work"), "nothing written");

        Envelope kept = recorded("shop/keyed");
        ParkedRows.park(pool, ParkedRows.byTheWorker(kept.id(), "shop/keyed", 1, Optional.of("c1")), "node-a");
        Answer restarted = retry(kept.id());
        assertEquals(202, restarted.status(), "witness: the same flow's row with its key kept restarts: " + restarted.body());
        assertEquals(1, count("select count(*) from work where id = $1 and partition_key = 'c1'", kept.id()), "enqueued under the kept key c1");
    }

    /**
     * A1: {@code POST /admin/dlq/{id}/restart} is gone: the router's 404 "no such route" (not the handler's "no DLQ row"), the row
     * the worker parked kept and nothing queued; the same row restarts through {@code /retry} (the witness: the row was restartable).
     */
    @Test
    void theRestartRouteIsGone404AndChangesNothing() {
        Envelope in = recorded();
        Parked row = ParkedRows.byTheWorker(in.id(), "shop/orders", 1);
        ParkedRows.park(pool, row, "node-a");

        Answer gone = post(in.id(), "restart");
        assertEquals(404, gone.status(), "the route is gone: " + gone.body());
        assertEquals(new JsonObject().put("error", "no such route").put("code", "no-route").put("values", new JsonObject()), gone.json(), "the router's 404, not a handler's");
        assertEquals(Optional.of(row), dlqRow(in.id()), "its DLQ row kept");
        assertEquals(0, count("select count(*) from work"), "nothing written");

        Answer witness = retry(in.id());
        assertEquals(new JsonObject().put("id", in.id()).put("attempt", 2), witness.json(), "witness: the same row restarts through /retry: " + witness.body());
    }

    /** The trigger function refusing whatever it is put on (create or replace: the container is shared by the class). */
    static void refuseFunction() {
        pool.query("create or replace function refuse_test() returns trigger language plpgsql as $$ begin raise exception 'injected failure (test)'; end $$")
                .execute().await();
    }

    /** At-least-once {@code shop/orders} as node-a's worker runs it here: one {@code to partner}; {@code delivery.retries} count 0. */
    static FlowDefinition partnerFlow() {
        Map<String, Object> doc = new HashMap<>();
        doc.put("schemaVersion", 1);
        doc.put("kind", "flow");
        doc.put("id", "shop/orders");
        doc.put("version", "1.0.0");
        doc.put("from", Map.of("endpoint", "in"));
        doc.put("delivery", Map.of("mode", "at-least-once", "timeout", "1h", "retries", Map.of("count", 0, "interval", "1m")));
        doc.put("limits", Map.of("maxBodyBytes", 65_536, "maxInFlight", 2));
        doc.put("steps", List.of(Map.of("type", "to", "id", "a00002", "name", "partner", "endpoint", "partner")));
        return FlowDefinition.from(doc);
    }

    /**
     * A3 (BACKLOG FIX-138, F-29 F4.1): the partner applies the first send but its answer is lost, so the worker parks the message
     * (attempt 1). A {@code /retry} whose restart transaction fails — the DLQ delete refused, then the work insert refused — is 500
     * each time and leaves the DLQ row as it was and no work row. The next {@code /retry} is 202 {@code {id, attempt: 2}} under the
     * parked id; node-a's worker sends it once more under that id, as attempt 2, and a partner deduplicating by message id records
     * one effect (today's new copy would be a second id, a second effect).
     */
    @Test
    void aRetryWhoseRestartTransactionFailsKeepsTheRowAndTheNextRetrySendsTheSameIdOnce() throws Exception {
        RecordingComponent partner = new RecordingComponent("mock");
        rt.withComponent(partner);
        Map<String, EndpointConfig> endpoints = Map.of("partner", new EndpointConfig("partner", URI.create("mock://partner"), Map.of()));
        FlowWorker a = new FlowBuilder(rt.runtime(), List.of(), List.of(), endpoints).recording(store, Meter.system())
                .queue(new PgWorkQueue(pool, "node-a")).dlq(new PgDlq(pool)).worker(partnerFlow(), Path.of(""), "node-a", new WorkerPolicy(LEASE, Duration.ofDays(7)));
        workers.add(a);
        partner.failNext(1, () -> new NackException("applied, its answer lost (test)", true));
        Envelope in = recorded();
        ParkedRows.keepRef(pool, in.id(), "node-a");
        new PgWorkQueue(pool, "node-a").enqueue(in.id(), "shop/orders", 1, null).await();
        assertEquals(1, a.poll().await(20, TimeUnit.SECONDS), "fixture: the first run");
        assertEquals(List.of(in.id()), partner.sent().stream().map(Envelope::id).toList(), "fixture: the partner got (and applied) the first send");
        Parked before = dlqRow(in.id()).orElseThrow(() -> new AssertionError("fixture: count 0, the failure parks at once"));
        assertEquals(Optional.of(1), before.props().get(Envelope.ATTEMPT), "fixture: parked after attempt 1");
        assertEquals(0, count("select count(*) from work"), "fixture: its work row completed by the park");

        refuseFunction();
        pool.query("create trigger refuse_delete before delete on dlq for each row execute function refuse_test()").execute().await();
        Answer refusedDelete = retry(in.id());
        assertEquals(500, refusedDelete.status(), "the restart's DLQ delete failed: " + refusedDelete.body());
        assertEquals(Optional.of(before), dlqRow(in.id()), "the DLQ row stays as it was");
        assertEquals(0, count("select count(*) from work"), "no work row");
        pool.query("drop trigger refuse_delete on dlq").execute().await();
        pool.query("create trigger refuse_insert before insert on work for each row execute function refuse_test()").execute().await();
        Answer refusedInsert = retry(in.id());
        assertEquals(500, refusedInsert.status(), "the restart's work insert failed: " + refusedInsert.body());
        assertEquals(Optional.of(before), dlqRow(in.id()), "the DLQ row stays as it was");
        assertEquals(0, count("select count(*) from work"), "no work row");
        pool.query("drop trigger refuse_insert on work").execute().await();
        assertEquals(1, partner.sent().size(), "neither failed retry sent anything");

        Answer again = retry(in.id());
        assertEquals(202, again.status(), "the next retry goes through: " + again.body());
        assertEquals(new JsonObject().put("id", in.id()).put("attempt", 2), again.json(), "under the parked id, as attempt 2");
        assertEquals(Optional.empty(), dlqRow(in.id()), "its DLQ row is gone");
        assertEquals(1, count("select count(*) from work where id = $1", in.id()), "one work row under the same id");

        assertEquals(1, a.poll().await(20, TimeUnit.SECONDS), "node-a claims the restarted row");
        assertEquals(List.of(in.id(), in.id()), partner.sent().stream().map(Envelope::id).toList(), "sent once more, under the same message id");
        assertEquals(Optional.of(2), partner.sent().get(1).get(Envelope.ATTEMPT), "as attempt 2");
        assertEquals(1, partner.sent().stream().map(Envelope::id).distinct().count(), "a partner deduplicating by message id: one effect");
        assertEquals(0, count("select count(*) from work"), "completed");
        assertEquals(Optional.empty(), dlqRow(in.id()), "not parked again");
    }
}
