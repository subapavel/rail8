package dev.rail8.runtime.admin;

import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.Stage;
import dev.rail8.api.StepConfig;
import dev.rail8.api.StepFactory;
import dev.rail8.api.StepResources;
import dev.rail8.core.batch.BatchingWriter;
import dev.rail8.core.flow.FlowBuilder;
import dev.rail8.core.flow.FlowDefinition;
import dev.rail8.core.record.Meter;
import dev.rail8.core.record.VisitSink;
import dev.rail8.runtime.store.PgMessageStore;
import dev.rail8.runtime.store.PgVisits;
import dev.rail8.runtime.time.VertxTimer;
import dev.rail8.testkit.FakeRuntime;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;

/** Runs three synthetic pipelines against the local quickstart so its real admin server can show their terminal observations. */
public final class VisitRunsFixture {
    private VisitRunsFixture() {}

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(System.getenv().getOrDefault("RAIL8_PG_HOST_PORT", "5432"));
        var db = new PgConnectOptions().setHost("127.0.0.1").setPort(port).setDatabase("rail8").setUser("rail8").setPassword("rail8");
        var vertx = Vertx.vertx();
        var delivery = pool(vertx, db);
        try (var messages = new PgMessageStore(delivery, new VertxTimer(vertx), BatchingWriter.Options.defaults());
             var catalog = new PgVisits(pool(vertx, db), null, null, Map.of())) {
            run(messages, catalog, args[0], "returned");
            run(messages, catalog, args[1], "threw");
            run(messages, catalog, args[2], "unknown");
        } finally {
            delivery.close().await();
            vertx.close().await();
        }
    }

    private static Pool pool(Vertx vertx, PgConnectOptions db) {
        return PgBuilder.pool().connectingTo(db).with(new PoolOptions().setMaxSize(3)).using(vertx).build();
    }

    private static void run(PgMessageStore messages, PgVisits catalog, String message, String terminal) throws Exception {
        var rt = FakeRuntime.create();
        rt.clock().advance(Duration.between(rt.clock().instant(), Instant.now()));
        boolean retry = terminal.equals("returned");
        var tries = new AtomicInteger();
        var completed = new AtomicInteger();
        Stage source = (e, rest) -> {
            var answer = rest.apply(e);
            if (retry && tries.getAndIncrement() == 0) throw new IllegalStateException("discard buffered result");
            if (terminal.equals("threw")) throw new IllegalArgumentException("caller failed after continuation");
            return answer;
        };
        var steps = List.of(step("source", source), step("finish", Stage.of(e -> { completed.incrementAndGet(); return e; })));
        var flow = FlowDefinition.from(Map.of("schemaVersion", 1, "kind", "flow", "id", "visit-fixture", "version", "1.0.0",
                "from", Map.of("endpoint", "in"), "delivery", Map.of("mode", "sync"),
                "retry", Map.of("attempts", 2, "initial", "1ms", "max", "1ms"),
                "recording", Map.of("level", "all", "payload", "metadata-only"),
                "steps", List.of(Map.of("type", "source", "id", "s00001", "retryable", retry), Map.of("type", "finish", "id", "s00002"))));
        var builder = new FlowBuilder(rt.runtime(), steps, List.of(), Map.of()).recording(messages, Meter.system())
                .visits(terminal.equals("unknown") ? withoutTerminal(catalog) : catalog, () -> UUID.randomUUID().toString());
        var pipeline = builder.build(flow, Path.of("."));
        var input = rt.ingress("visit-fixture", Headers.empty(), Buffer.buffer("order")).withId(message);
        var task = new FutureTask<Envelope>(() -> pipeline.apply(input));
        Thread.ofVirtual().start(task);
        while (!task.isDone()) {
            if (rt.timer().pending() > 0) rt.clock().advance(rt.timer().nextDelay());
            Thread.yield();
        }
        try {
            task.get();
            if (terminal.equals("threw")) throw new AssertionError("the caller returned");
        } catch (ExecutionException failed) {
            if (!terminal.equals("threw") || !(failed.getCause() instanceof IllegalArgumentException)) throw failed;
        }
        if (completed.get() != 1) throw new AssertionError("continuations completed: " + completed.get());
    }

    private static StepFactory step(String type, Stage stage) {
        return new StepFactory() {
            public String type() { return type; }
            public String configSchema() { return "{}"; }
            public Stage create(StepConfig config, StepResources resources) { return stage; }
        };
    }

    private static VisitSink withoutTerminal(VisitSink catalog) {
        return new VisitSink() {
            public Level level(String flow, Instant at) { return catalog.level(flow, at); }
            public void start(Start s) { catalog.start(s); }
            public void visit(Visit v) { catalog.visit(v); }
            public void arrival(Arrival a) { catalog.arrival(a); }
            public void terminal(Terminal t) { throw new IllegalStateException("terminal sink unavailable"); }
        };
    }
}
