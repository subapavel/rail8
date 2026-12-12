package dev.rail8.runtime.journal;

import dev.rail8.api.*;
import dev.rail8.api.Runtime;
import dev.rail8.core.dlq.InMemoryDlq;
import dev.rail8.core.flow.*;
import dev.rail8.core.record.Meter;
import dev.rail8.runtime.store.PgIntake;
import dev.rail8.runtime.store.PgVisits;
import dev.rail8.testkit.FakeRuntime;
import dev.rail8.testkit.SharedPostgres;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.pgclient.PgBuilder;
import io.vertx.sqlclient.PoolOptions;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

class VisitProgressIT {
    private static final SharedPostgres PG = SharedPostgres.database();
    private static Vertx vertx;
    @TempDir Path tmp;

    @BeforeAll static void start() { PG.start(); vertx = Vertx.vertx(); }
    @AfterAll static void close() { vertx.close().await(); PG.stop(); }

    private static FlowDefinition flow(String id, String mode, boolean fan) {
        var steps = new ArrayList<Map<String, Object>>();
        if (fan) steps.add(Map.of("type", "fan", "id", "f00001"));
        steps.add(Map.of("type", "receive", "id", "s00001"));
        return FlowDefinition.from(Map.of("schemaVersion", 1, "kind", "flow", "id", id, "version", "1.0.0",
                "from", Map.of("endpoint", "in"), "delivery", Map.of("mode", mode),
                "recording", Map.of("level", "all", "payload", "metadata-only"), "steps", steps));
    }

    static StepFactory step(String type, Stage stage) {
        return new StepFactory() {
            public String type() { return type; }
            public String configSchema() { return "{}"; }
            public Stage create(StepConfig config, StepResources resources) { return stage; }
        };
    }

    private static void until(BooleanSupplier done) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!done.getAsBoolean()) {
            if (System.nanoTime() >= deadline) fail("timed out waiting for the database observation");
            Thread.yield();
        }
    }

    @Test @Timeout(120)
    void aBlockedTraceWriteDoesNotHoldTheLegacyFlushSyncReplyOrWorkerSettlement() throws Exception {
        var fake = FakeRuntime.create();
        try (var db = CaseDatabase.create(PG, vertx, "visits_").migrated();
             var node = JournalWorld.open(vertx, db.pool(), db.pool(), tmp, "node-a")) {
            var diagnostics = PgBuilder.pool().connectingTo(db.options()).with(new PoolOptions().setMaxSize(3)).using(vertx).build();
            try (var history = new PgVisits(diagnostics, node.journal, null, Map.of())) {
                var accepted = new CountDownLatch(1);
                var fan = step("fan", (input, rest) -> {
                    for (int i = 0; i < 257; i++) rest.apply(input.withId(input.id() + "-" + i));
                    return input;
                });
                var receive = step("receive", Stage.of(in -> {
                    if (in.flow().equals("orders")) accepted.countDown();
                    return in;
                }));
                var runtime = new Runtime(fake.clock(), fake.timer(), fake.ids(), node.blobs, fake.hasher(), Map.of());
                var workers = new Workers();
                var intake = new PgIntake(db.pool(), JournalWorld.committing(vertx, db.options()), node.blobs, node.messages, node.queue, workers);
                intake.visits(history);
                var builder = new FlowBuilder(runtime, List.of(fan, receive), List.of(), Map.of())
                        .recording(node.messages, Meter.system()).queue(node.queue).dlq(new InMemoryDlq()).workers(workers)
                        .intake(intake).visits(history, () -> UUID.randomUUID().toString());
                var busy = builder.delivery(flow("busy", "sync", true), tmp);
                var other = builder.delivery(flow("other", "sync", false), tmp);
                var durable = flow("orders", "at-least-once", false);
                var incoming = builder.delivery(durable, tmp);
                var worker = builder.worker(durable, tmp, "node-a", new WorkerPolicy(Duration.ofSeconds(30), Duration.ofMinutes(10)));
                worker.start();
                try {
                    var session = db.pool().getConnection().await();
                    try {
                        var lock = session.begin().await();
                        session.query("lock table trace_details in access exclusive mode").execute().await();
                        assertInstanceOf(Ack.Reply.class, busy.apply(fake.ingress("busy", Headers.empty(), Buffer.buffer("first"))).await());
                        assertTrue(db.count("select count(*) from messages where flow='busy'") >= 257);
                        until(() -> db.count("select count(*) from pg_locks where relation='trace_details'::regclass and not granted") > 0);
                        var ack = incoming.apply(node.arrive("durable", Buffer.buffer("queued"))).await();
                        assertInstanceOf(Ack.Accepted.class, ack);
                        assertTrue(accepted.await(20, TimeUnit.SECONDS));
                        until(() -> db.count("select count(*) from work where id='durable'") == 0);
                        var measurements = new ArrayList<Long>();
                        for (int i = 0; i < 100; i++) {
                            long start = System.nanoTime();
                            assertInstanceOf(Ack.Reply.class, other.apply(fake.ingress("other", Headers.empty(), Buffer.buffer("independent"))).await());
                            measurements.add(System.nanoTime() - start);
                        }
                        measurements.sort(Long::compare);
                        System.out.printf("Sync reply while trace stalled, n=%d p95=%dns p99=%dns%n",
                                measurements.size(), measurements.get(94), measurements.get(98));
                        var pressure = history.omissions();
                        assertTrue(pressure.getInteger("queuedDetails") <= 1024);
                        assertTrue(pressure.getLong("queuedDetailBytes") <= 16L << 20);
                        assertTrue(db.count("select count(*) from pg_locks where relation='trace_details'::regclass and not granted") > 0);
                        lock.rollback().await();
                    } finally { session.close().await(); }
                } finally {
                    worker.stop();
                    incoming.close().await();
                    other.close().await();
                    busy.close().await();
                }
            }
        }
    }
}
