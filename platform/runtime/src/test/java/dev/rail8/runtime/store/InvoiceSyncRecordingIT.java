package dev.rail8.runtime.store;

import dev.rail8.api.EndpointConfig;
import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.core.batch.BatchingWriter;
import dev.rail8.core.flow.FlowBuilder;
import dev.rail8.core.flow.FlowDefinition;
import dev.rail8.core.flow.Runs;
import dev.rail8.core.record.MessageStore;
import dev.rail8.core.record.Meter;
import dev.rail8.core.record.Page;
import dev.rail8.core.record.Snapshot;
import dev.rail8.runtime.db.Migrations;
import dev.rail8.runtime.time.VertxTimer;
import dev.rail8.schemas.Documents;
import dev.rail8.schemas.Schemas;
import dev.rail8.steps.validate.XsdValidate;
import dev.rail8.steps.xslt.SaxonXml;
import dev.rail8.testkit.FakeRuntime;
import dev.rail8.testkit.FakeTimer;
import dev.rail8.testkit.SharedPostgres;
import dev.rail8.testkit.RecordingComponent;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** BACKLOG P1-04 acceptance: the milestone-1 flow leaves a snapshot per step in Postgres, queryable by business key (GATE check 6). */
class InvoiceSyncRecordingIT {

    static final Path DEMO = Path.of("../../examples/demo");
    static final SharedPostgres pg = SharedPostgres.database();
    static Vertx vertx;
    static Pool pool;
    static Buffer invoice;
    static Map<String, EndpointConfig> endpoints;
    static JsonObject flowDoc;

    final FakeRuntime rt = FakeRuntime.create();
    final RecordingComponent http = new RecordingComponent("http");
    PgMessageStore store;

    @BeforeAll
    static void start() throws IOException {
        pg.start();
        vertx = Vertx.vertx();
        PgConnectOptions connect = new PgConnectOptions().setHost(pg.getHost()).setPort(pg.getMappedPort(5432))
                .setDatabase(pg.getDatabaseName()).setUser(pg.getUsername()).setPassword(pg.getPassword()).setCachePreparedStatements(true);
        pool = PgBuilder.pool().connectingTo(connect).with(new PoolOptions().setMaxSize(8)).using(vertx).build();
        Migrations.migrate(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
        flowDoc = Documents.read(DEMO.resolve("flows/invoice-sync.yaml"));
        assertTrue(Schemas.FLOW.validate(flowDoc).valid());
        endpoints = new HashMap<>();
        try (Stream<Path> files = Files.list(DEMO.resolve("endpoints"))) {
            for (Path file : files.toList()) {
                JsonObject ep = Documents.read(file);
                endpoints.put(ep.getString("id"), new EndpointConfig(ep.getString("id"), URI.create(ep.getString("scheme") + "://" + ep.getString("id")), ep.getJsonObject("config").getMap()));
            }
        }
        invoice = Buffer.buffer(Files.readAllBytes(DEMO.resolve("fixtures/sample-invoice.xml")));
    }

    @AfterAll
    static void stop() {
        pool.close().await();
        vertx.close().await();
        pg.stop();
    }

    @BeforeEach
    void open() {
        pool.query("truncate message_keys, messages").execute().await();
        store = new PgMessageStore(pool, new VertxTimer(vertx), new BatchingWriter.Options(100, Duration.ofMillis(10), 2, 1000));
        rt.withComponent(http);
    }

    @AfterEach
    void close() { store.close(); }

    dev.rail8.api.Pipeline pipeline(JsonObject doc) {
        SaxonXml xml = new SaxonXml();
        return new FlowBuilder(rt.runtime(), Stream.concat(new XsdValidate().steps().stream(), xml.steps().stream()).toList(), xml.languages(), endpoints).recording(store, Meter.system())
                .runs(new Runs(rt.clock(), new FakeTimer(rt.clock()), Duration.ofSeconds(30)))   // the runs' time limits on a timer of their own over the same clock: the loop that drives the clock fires the retries' waits only
                .build(FlowDefinition.from(doc.getMap()), DEMO);
    }

    @Test
    void theDomesticInvoiceLeavesSixSnapshotsAndIsFoundByItsInvoiceId() {
        Envelope in = rt.ingress("invoice-sync", Headers.empty().with(Envelope.H_CONTENT_TYPE, "application/xml"), invoice);
        Envelope out = pipeline(flowDoc).apply(in);
        store.flush().await();
        List<Snapshot> t = store.timeline(in.id()).await();
        assertEquals(List.of("", "a00001", "a00002", "b00001", "a00004", "a00005"), t.stream().map(Snapshot::stepPath).toList(),
                "the router's row is written under the path of the way it took, Domestic");
        assertTrue(t.stream().allMatch(s -> s.outcome() == Snapshot.Outcome.OK && s.versions().equals(Map.of("flow", "invoice-sync@0.1.0"))));
        assertEquals(null, t.get(1).keys().get("invoiceId"), "no key before extractKey");
        assertEquals("4711", t.get(2).keys().get("invoiceId"));
        assertEquals(in.body().hash(), t.get(3).bodyHash(), "route changed no body");
        assertTrue(!t.get(4).bodyHash().equals(in.body().hash()), "the xslt step wrote a new body");
        assertEquals(Optional.of(dev.rail8.api.BlobKey.body(in.id(), 4)), t.get(4).bodyKey());
        assertEquals(out.body().hash(), t.get(5).bodyHash(), "the partner's reply is step 5's body");
        assertEquals(List.of(in.id()), store.findByKey("invoiceId", "4711", Optional.empty(), Page.MAX_LIMIT).await().items().stream().map(MessageStore.Found::id).toList(), "GATE check 6: found by business key");
        assertEquals(0, store.failed());
    }

    @Test
    void anInvoiceIdOver256CharactersFailsThatMessageAtExtractKeyAndTheOthersAreStillRecorded() {
        dev.rail8.api.Pipeline p = pipeline(flowDoc);
        Envelope tooLong = rt.ingress("invoice-sync", Headers.empty(), Buffer.buffer(invoice.toString().replace("<Id>4711</Id>", "<Id>" + "9".repeat(257) + "</Id>")));
        Envelope fine = rt.ingress("invoice-sync", Headers.empty(), invoice);
        java.util.concurrent.atomic.AtomicReference<Object> refused = new java.util.concurrent.atomic.AtomicReference<>();
        Thread t = Thread.ofVirtual().start(() -> { try { refused.set(p.apply(tooLong)); } catch (Throwable x) { refused.set(x); } });
        while (t.isAlive()) { if (rt.timer().pending() > 0) rt.clock().advance(rt.timer().nextDelay()); Thread.onSpinWait(); Thread.yield(); }
        assertTrue(refused.get() instanceof dev.rail8.api.Fault f && f.kind() == dev.rail8.api.Fault.Kind.INVALID, "refused as the message's own fault: " + refused.get());
        p.apply(fine);
        store.flush().await();
        List<Snapshot> failed = store.timeline(tooLong.id()).await();
        assertEquals(List.of("", "a00001", "a00002"), failed.stream().map(Snapshot::stepPath).toList(), "the message ends at extractKey");
        Snapshot atKey = failed.get(2);
        assertEquals(Snapshot.Outcome.FAILED, atKey.outcome());
        assertEquals("key-long", atKey.phrase().get("code"));
        assertEquals(Map.of(), atKey.keys().asMap(), "the row keeps the keys the message had before the step: none");
        assertEquals(6, store.timeline(fine.id()).await().size(), "the next invoice ran every step");
        assertEquals(List.of(fine.id()), store.findByKey("invoiceId", "4711", Optional.empty(), Page.MAX_LIMIT).await().items().stream().map(MessageStore.Found::id).toList(),
                "and is found by its key");
        assertEquals(0, store.failed(), "no write of the store failed");
    }

    @Test
    void everyDeployedStepHasCpuUnknown() throws InterruptedException {
        Envelope in = rt.ingress("invoice-sync", Headers.empty().with(Envelope.H_CONTENT_TYPE, "application/xml"), invoice);
        dev.rail8.api.Pipeline p = pipeline(flowDoc);
        java.util.concurrent.atomic.AtomicReference<Object> outcome = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicBoolean onVirtual = new java.util.concurrent.atomic.AtomicBoolean();
        Thread run = Thread.ofVirtual().start(() -> {   // as deployed: one virtual thread per message
            onVirtual.set(Thread.currentThread().isVirtual());
            try { outcome.set(p.apply(in)); } catch (Throwable x) { outcome.set(x); }
        });
        assertTrue(run.join(Duration.ofSeconds(30)), "the message's thread did not end within 30 s, at " + java.util.Arrays.toString(run.getStackTrace()));
        assertTrue(onVirtual.get(), "fixture: the pipeline ran on a virtual thread");
        assertTrue(outcome.get() instanceof Envelope, "the invoice went through: " + outcome.get());
        store.flush().await();
        List<Snapshot> t = store.timeline(in.id()).await();
        assertEquals(List.of(0, 1, 2, 3, 4, 5), t.stream().map(Snapshot::step).toList());
        assertEquals(java.util.Collections.nCopies(6, Snapshot.CPU_UNKNOWN), t.stream().map(Snapshot::cpuNanos).toList(),
                "F-21: every step on the message's virtual thread records CPU unknown, step 0 included: never 0, never a reading");
        List<Long> stored = new java.util.ArrayList<>();
        for (io.vertx.sqlclient.Row r : pool.preparedQuery("select cpu_ns from messages where id = $1 order by step").execute(io.vertx.sqlclient.Tuple.of(in.id())).await()) {
            stored.add(r.getLong("cpu_ns"));
        }
        assertEquals(java.util.Collections.nCopies(6, (Long) null), stored, "in Postgres every row's cpu_ns is NULL");
    }

    @Test
    void recordingEndsKeepsIngressAndTheLastStepAndAPartnerDownIsAFailedLastRow() {
        JsonObject ends = new JsonObject(new HashMap<>(flowDoc.getMap())).put("recording", Map.of("level", "ends"));   // nested values stay plain maps
        Envelope in = rt.ingress("invoice-sync", Headers.empty(), invoice);
        pipeline(ends).apply(in);
        store.flush().await();
        assertEquals(List.of(0, 3, 5), store.timeline(in.id()).await().stream().map(Snapshot::step).toList(),
                "ends keeps the arrival, the router's decision and the last step");
        http.failNext(4, () -> new IllegalStateException("503 from partner"));
        Envelope down = rt.ingress("invoice-sync", Headers.empty(), invoice);
        dev.rail8.api.Pipeline p = pipeline(flowDoc);
        java.util.concurrent.atomic.AtomicReference<Object> outcome = new java.util.concurrent.atomic.AtomicReference<>();
        Thread t = Thread.ofVirtual().start(() -> { try { outcome.set(p.apply(down)); } catch (Throwable x) { outcome.set(x); } });
        while (t.isAlive()) { if (rt.timer().pending() > 0) rt.clock().advance(rt.timer().nextDelay()); Thread.onSpinWait(); Thread.yield(); }
        assertTrue(outcome.get() instanceof IllegalStateException, "the partner stayed down: " + outcome.get());
        store.flush().await();
        List<Snapshot> timeline = store.timeline(down.id()).await();
        assertEquals(List.of(0, 1, 2, 3, 4, 5), timeline.stream().map(Snapshot::step).toList());
        assertEquals(Snapshot.Outcome.FAILED, timeline.get(5).outcome());
        assertTrue(timeline.get(5).error().orElseThrow().contains("503 from partner"));
        assertTrue(timeline.subList(0, 5).stream().allMatch(s -> s.outcome() == Snapshot.Outcome.OK));
    }
}
