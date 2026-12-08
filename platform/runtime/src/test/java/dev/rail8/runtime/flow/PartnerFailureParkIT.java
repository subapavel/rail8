package dev.rail8.runtime.flow;

import dev.rail8.api.Ack;
import dev.rail8.api.BlobKey;
import dev.rail8.api.Body;
import dev.rail8.api.Component;
import dev.rail8.api.Consumer;
import dev.rail8.api.EndpointConfig;
import dev.rail8.api.Envelope;
import dev.rail8.api.Hasher;
import dev.rail8.api.Headers;
import dev.rail8.api.Health;
import dev.rail8.api.Producer;
import dev.rail8.api.Runtime;
import dev.rail8.api.Stage;
import dev.rail8.api.StepConfig;
import dev.rail8.api.StepFactory;
import dev.rail8.api.StepResources;
import dev.rail8.api.Timer;
import dev.rail8.api.adapter.RetryCondition;
import dev.rail8.api.plugin.ComponentContext;
import dev.rail8.api.plugin.HttpIngress;
import dev.rail8.components.http.HttpAdapter;
import dev.rail8.runtime.adapter.AdapterComponent;
import dev.rail8.core.batch.BatchingWriter;
import dev.rail8.core.dlq.Parked;
import dev.rail8.core.flow.FlowBuilder;
import dev.rail8.core.flow.FlowDefinition;
import dev.rail8.core.flow.FlowWorker;
import dev.rail8.core.flow.Runs;
import dev.rail8.core.flow.WorkerPolicy;
import dev.rail8.core.record.Meter;
import dev.rail8.runtime.blob.TieredBlobStore;
import dev.rail8.runtime.db.Migrations;
import dev.rail8.runtime.journal.JournalRef;
import dev.rail8.runtime.journal.TestJournals;
import dev.rail8.runtime.queue.PgWorkQueue;
import dev.rail8.runtime.store.PgDlq;
import dev.rail8.runtime.store.PgMessageStore;
import dev.rail8.runtime.time.VertxTimer;
import dev.rail8.testkit.FakeRuntime;
import dev.rail8.testkit.FakeTimer;
import dev.rail8.testkit.Ports;
import dev.rail8.testkit.SharedPostgres;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServer;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * FIX-107 (GATE run 1, check 7): an at-least-once flow on the Postgres work queue whose {@code to} step sends through the real
 * {@link HttpAdapter} connection. A partner that refuses the connection (a loopback port bound, then closed: nothing listens)
 * is the partner's failure like a 503 is: the step is retried by the flow's policy, then (CORE-14a, P6: the worker has no
 * per-step park; the node's retries at count 0) the message is parked by its ingress at step 1 with prop {@code attempt} 1 —
 * one DLQ row — and its work item is completed by the claim that ran it, with no WARNING "left to its lease". The 503
 * partner is the control.
 *
 * <p>Flow {@code orders}: {@code stamp} (hands on a new body written into the runtime's store, so the {@code to} step's input
 * is not the ingress), then {@code to partner}, retryable, retry 3 × from 100 ms. The fake clock and timer drive the retry
 * delays: the test advances the clock by the delay each retry scheduled, never waits on wall time but the spins' bounds. The
 * partner component is the real http component behind a decorator at the SPI boundary that records each send's failure.
 */
class PartnerFailureParkIT {

    static final Path NO_FILES = Path.of("");
    static final Buffer ORDER = Buffer.buffer("<order id=\"1\"/>");
    static final long MIB = 1L << 20;
    static final Duration LEASE = Duration.ofSeconds(30);
    static final int RETRIES = 3;
    static final SharedPostgres pg = SharedPostgres.database();
    static Vertx vertx;
    static Pool admin;   // the test's own sessions: truncate, counts, rows as another session sees them

    final FakeRuntime rt = FakeRuntime.create();
    /** Every task scheduled on the runtime's timer, in schedule order, with the thread that scheduled it. */
    final List<Scheduled> scheduled = new CopyOnWriteArrayList<>();
    final List<Pool> pools = new CopyOnWriteArrayList<>();
    final List<PgMessageStore> messageStores = new CopyOnWriteArrayList<>();
    final List<TestJournals.Opened> journals = new CopyOnWriteArrayList<>();
    final List<FlowWorker> workers = new CopyOnWriteArrayList<>();
    final List<HttpServer> servers = new CopyOnWriteArrayList<>();
    /** The bytes every {@code stamp} run handed on, in run order. */
    final List<Buffer> stamped = new CopyOnWriteArrayList<>();
    final List<LogRecord> warnings = new CopyOnWriteArrayList<>();
    final Logger core = Logger.getLogger("dev.rail8.core");   // a strong reference: JUL holds loggers weakly
    final Handler capture = new Handler() {
        @Override public void publish(LogRecord r) { if (r.getLevel().intValue() >= Level.WARNING.intValue()) warnings.add(r); }
        @Override public void flush() { }
        @Override public void close() { }
    };
    @TempDir Path data;

    @BeforeAll
    static void start() {
        pg.start();
        vertx = Vertx.vertx();
        admin = PgBuilder.pool().connectingTo(connectOptions()).with(new PoolOptions().setMaxSize(4)).using(vertx).build();
        Migrations.migrate(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
    }

    @AfterAll
    static void stop() {
        admin.close().await();
        vertx.close().await();
        pg.stop();
    }

    @BeforeEach
    void empty() {
        // the case's node journal lives in its own temp dir: its node row and segment rows go with the case
        admin.query("truncate message_keys, messages, dlq, work, bodies, body_refs, journal_segments, journal_nodes").execute().await();
        capture.setLevel(Level.ALL);
        core.addHandler(capture);
    }

    @AfterEach
    void close() {
        core.removeHandler(capture);
        workers.forEach(FlowWorker::stop);
        List<Future<Void>> closes = workers.stream().map(FlowWorker::close).toList();
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!closes.stream().allMatch(Future::isComplete)) {   // a run a failed case left in a retry wait: the fake clock lets it end
            if (System.nanoTime() > deadline) fail("the workers did not close within 20 s; pending timer tasks " + rt.timer().pending());
            if (rt.timer().pending() > 0) rt.clock().advance(rt.timer().nextDelay());
            Thread.onSpinWait();
            Thread.yield();
        }
        messageStores.forEach(PgMessageStore::close);
        for (TestJournals.Opened j : journals) {
            try {
                j.close();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        for (Pool p : pools) p.close().await();
        for (HttpServer s : servers) s.close().await();
    }

    // --- fixture

    static PgConnectOptions connectOptions() {
        return new PgConnectOptions().setHost(pg.getHost()).setPort(pg.getMappedPort(5432)).setDatabase(pg.getDatabaseName())
                .setUser(pg.getUsername()).setPassword(pg.getPassword());
    }

    /** At-least-once flow {@code orders}: {@code stamp}, then {@code to partner}, retryable, retry {@value #RETRIES} × from 100 ms. */
    static FlowDefinition flow() {
        Map<String, Object> doc = new HashMap<>();
        doc.put("schemaVersion", 1);
        doc.put("kind", "flow");
        doc.put("id", "orders");
        doc.put("version", "0.1.0");
        doc.put("from", Map.of("endpoint", "in"));
        doc.put("delivery", Map.of("mode", "at-least-once"));
        doc.put("limits", Map.of("maxBodyBytes", 65_536, "maxInFlight", 4));
        doc.put("retry", Map.of("attempts", RETRIES, "initial", "100ms", "max", "2s"));
        doc.put("steps", List.of(Map.of("type", "stamp", "id", "a00001"),
                Map.of("type", "to", "id", "a00002", "name", "partner", "endpoint", "partner", "retryable", true)));
        return FlowDefinition.from(doc);
    }

    /** {@code stamp}: hands on a new body ({@code <stamped of='id'/>}) written into the runtime's store under the next step's key. */
    StepFactory stamp() {
        return new StepFactory() {
            @Override public String type() { return "stamp"; }
            @Override public String configSchema() { return "{}"; }
            @Override public Stage create(StepConfig step, StepResources res) {
                return Stage.of(e -> {
                    Buffer bytes = Buffer.buffer("<stamped of='" + e.id() + "' n='" + (stamped.size() + 1) + "'/>");
                    Body body = res.blobs().write(BlobKey.body(e.id(), e.step() + 1), bytes, res.maxBodyBytes()).await();
                    stamped.add(bytes);
                    return e.next(body);
                });
            }
        };
    }

    record Scheduled(String thread, Duration delay) {}

    /** The runtime's timer, every task scheduled on it recorded with its delay and the scheduling thread. */
    Timer recordingTimer() {
        Timer inner = rt.timer();
        return (delay, task) -> {
            Timer.Cancellable pending = inner.schedule(delay, task);
            scheduled.add(new Scheduled(Thread.currentThread().getName(), delay));   // recorded once pending: a test that sees it can fire it
            return pending;
        };
    }

    /**
     * The delays a run scheduled on its own thread — a retry's wait (the worker names a run's virtual thread
     * {@code rail8-worker-<worker>-<seq>}); the lease's renewals and the delivery's save deadline are scheduled elsewhere.
     */
    List<Duration> retryDelays() {
        return scheduled.stream().filter(s -> s.thread().startsWith("rail8-worker-")).map(Scheduled::delay).toList();
    }

    /** The real http component behind a decorator at the SPI boundary: each send counted, each failure recorded as the future carried it. */
    static final class Watched implements Component {
        final Component inner;
        final AtomicInteger sends = new AtomicInteger();
        final List<Throwable> failures = new CopyOnWriteArrayList<>();

        Watched(Component inner) { this.inner = inner; }

        @Override public String scheme() { return inner.scheme(); }
        @Override public dev.rail8.api.settings.Forms forms() { return inner.forms(); }
        @Override public Consumer consumer(dev.rail8.api.Inbound in, Function<Envelope, Future<Ack>> handler) { return inner.consumer(in, handler); }
        @Override public Future<Health> health() { return inner.health(); }

        @Override public Producer producer(dev.rail8.api.Outbound out) {
            Producer p = inner.producer(out);
            return new Producer() {
                @Override public Future<Envelope> send(Envelope e, dev.rail8.api.Call call) {
                    sends.incrementAndGet();
                    return p.send(e, call).onFailure(failures::add);
                }

                @Override public Future<Void> close() { return p.close(); }
            };
        }

        String describe() {
            return sends.get() + " sends, failures " + failures.stream().map(t -> t.getClass().getName() + ": " + t.getMessage()
                    + " (RuntimeException: " + (t instanceof RuntimeException) + ")").toList();
        }
    }

    /**
     * One node's stores over a pool of its own — its journal under {@code <data>/journal}, the tiered store over it (CORE-4c2: no
     * spool, no {@code bodies} rows) — the http partner at {@code partnerUri}, and a worker of flow {@code orders}.
     */
    final class Node {
        final TestJournals.Opened journal;
        final TieredBlobStore blobs;
        final Watched http;
        final FlowBuilder builder;
        final FlowDefinition def = flow();
        final FlowWorker worker;

        Node(URI partnerUri) {
            Pool pool = PgBuilder.pool().connectingTo(connectOptions()).with(new PoolOptions().setMaxSize(4)).using(vertx).build();
            pools.add(pool);
            try {
                journal = TestJournals.open(pool, Files.createDirectories(data.resolve("journal")), "node-a");
            } catch (Exception e) {
                throw new IllegalStateException("fixture: the node's journal did not open", e);
            }
            journals.add(journal);
            blobs = new TieredBlobStore(new TieredBlobStore.Config(MIB, 1024, 16 * MIB, 4096), Hasher.sha256(), journal.journal(), journal.tenant(), pool);
            PgMessageStore messages = new PgMessageStore(pool, new VertxTimer(vertx), new BatchingWriter.Options(100, Duration.ofMillis(10), 2, 1000));
            messageStores.add(messages);
            http = new Watched(AdapterComponent.begun(new HttpAdapter(), new ComponentContext(vertx, blobs, rt.ids(), new VertxTimer(vertx), rt.clock(), HttpIngress.NONE)));
            Runtime runtime = new Runtime(rt.clock(), recordingTimer(), rt.ids(), blobs, rt.hasher(), Map.of(http.scheme(), http));
            Map<String, EndpointConfig> endpoints = Map.of("partner", new EndpointConfig("partner", partnerUri, Map.of("url", partnerUri.toString(), "maxBodyBytes", 65_536L)));
            builder = new FlowBuilder(runtime, List.of(stamp()), List.of(), endpoints)
                    .recording(messages, Meter.system()).queue(new PgWorkQueue(pool, "node-a")).dlq(new PgDlq(pool))
                    // the runs' time limits on a timer of their own over the same clock: the recorded timer holds the retries'
                    // waits, the lease's renewals and the save deadline only
                    .runs(new Runs(rt.clock(), new FakeTimer(rt.clock()), LEASE));
            worker = builder.retries(new dev.rail8.core.flow.RetryPolicy(0, Duration.ofHours(1), Duration.ofHours(1), 1.0))   // CORE-14a (P6): count 0, the run's failure parks at once
                    .worker(def, NO_FILES, "w-1", new WorkerPolicy(LEASE, Duration.ofSeconds(1)));
            workers.add(worker);
        }

        /** Message {@code id} through the flow's at-least-once delivery: its ingress persisted, saved and queued; nothing run. */
        String deliver(String id) {
            Body body = blobs.write(BlobKey.body(id, 0), ORDER, def.maxBodyBytes()).await();
            Envelope in = Envelope.ingress(id, def.id(), Headers.empty().with(Envelope.H_CONTENT_TYPE, "application/xml"), body);
            assertEquals(new Ack.Accepted(id), builder.delivery(def, NO_FILES).apply(in).await(), "fixture: accepted");
            return id;
        }

        /**
         * One poll of the worker, its run driven to its end: each retry wait the run schedules is fired by advancing the fake
         * clock by exactly its delay (the earliest task: the lease renews after {@code LEASE / 3}, longer than every retry
         * delay together). Returns the poll's count.
         */
        int pollDrivingRetries() {
            Future<Integer> round = worker.poll();
            int fired = 0;
            while (true) {
                int done = fired;
                until(() -> round.isComplete() || retryDelays().size() > done, "the run ends or schedules a retry (" + done + " fired so far; scheduled " + scheduled + ")");
                if (retryDelays().size() > fired) {
                    if (fired >= RETRIES + 2) fail("more retries than the policy's " + RETRIES + ": " + scheduled);
                    Duration delay = retryDelays().get(fired);
                    assertEquals(delay, rt.timer().nextDelay(), "fixture: the retry's wait is the earliest task; scheduled " + scheduled);
                    rt.clock().advance(delay);
                    fired++;
                    continue;
                }
                return round.await();
            }
        }
    }

    /** A loopback port that was bound and is closed again: a connection to it is refused. */
    static int refusingPort() throws IOException {
        return Ports.free();
    }

    /** A partner that answers every request 503, recording each request's body. */
    HttpServer unavailablePartner(List<String> saw) {
        HttpServer server = vertx.createHttpServer().requestHandler(req -> req.body().onSuccess(b -> {
            saw.add(b.toString(StandardCharsets.UTF_8));
            req.response().setStatusCode(503).end("partner down");
        })).listen(0, "127.0.0.1").await();
        servers.add(server);
        return server;
    }

    /**
     * The bytes of the record {@code key}'s {@code body_refs} row names, read through {@code node}'s journal, or empty
     * (CORE-4c2: a durable body is a kept ref to a journal record, no {@code bodies} row).
     */
    static Optional<Buffer> kept(Node node, BlobKey key) {
        for (Row r : admin.preparedQuery("select segment, position, length from body_refs where message_id = $1 and step = $2 and part = $3")
                .execute(Tuple.of(key.messageId(), key.step(), key.part())).await()) {
            try {
                return Optional.of(Buffer.buffer(node.journal.journal().read(new JournalRef(r.getLong(0), r.getLong(1), r.getLong(2)))));
            } catch (IOException e) {
                throw new UncheckedIOException("the kept ref of " + key + " does not read", e);
            }
        }
        return Optional.empty();
    }

    static List<Parked> dlqRows() {
        List<Parked> rows = new ArrayList<>();
        for (Row r : admin.query("select id from dlq order by id").execute().await()) rows.add(new PgDlq(admin).get(r.getString(0)).await().orElseThrow());
        return rows;
    }

    static long count(String from) {
        return admin.query("select count(*) from " + from).execute().await().iterator().next().getLong(0);
    }

    /** Spins (yielding, never sleeping) until {@code condition} holds; fails after 20 s naming what never happened. */
    static void until(BooleanSupplier condition, String what) {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) fail("not within 20 s: " + what);
            Thread.onSpinWait();
            Thread.yield();
        }
    }

    /** The WARNING (and above) records under dev.rail8.core: message, then each thrown's class and stack top. */
    String describeWarnings() {
        List<String> out = new ArrayList<>();
        for (LogRecord r : warnings) {
            StringWriter trace = new StringWriter();
            if (r.getThrown() != null) r.getThrown().printStackTrace(new PrintWriter(trace));
            String[] lines = trace.toString().split("\n");
            out.add(r.getLevel() + " " + r.getLoggerName() + ": " + r.getMessage() + (lines.length > 1 ? " | " + String.join(" | ", List.of(lines).subList(0, Math.min(lines.length, 12))) : ""));
        }
        return out.toString();
    }

    /**
     * What both partners' failures end in: after the step's retries, one DLQ row by the ingress at step 1 ({@code stamp}) with
     * prop {@code attempt} 1 (CORE-14a, P6), the item completed by the one claim that ran it, no WARNING logged.
     */
    void assertParkedByTheIngress(Node node, String id, int polled) {
        String seen = node.http.describe() + "; scheduled " + scheduled + "; warnings " + describeWarnings();
        List<Parked> rows = dlqRows();
        assertEquals(1, rows.size(), "one DLQ row after the retries: " + rows + "; " + seen);
        Parked parked = rows.get(0);
        assertEquals(id, parked.messageId(), seen);
        assertEquals("stamp", parked.stepName(), "parked at the first step, by its name: " + parked + "; " + seen);
        assertEquals(1, parked.step(), "parked at the first step, by its index: " + parked + "; " + seen);
        assertEquals(Optional.of(1), parked.props().get(Envelope.ATTEMPT), "with the attempt it failed at: " + parked);
        assertFalse(parked.error().contains("AttemptsExhaustedException"), "the partner's failure, not the attempts bound: " + parked.error());
        assertEquals(BlobKey.body(id, 0), parked.bodyKey(), "by the ingress: " + parked);
        assertEquals(List.of(stamped.get(0)), stamped, "stamp ran once: the retries re-ran only the to step");
        assertEquals(Optional.of(ORDER), kept(node, BlobKey.body(id, 0)), "the parked ingress is durable, byte-equal to what was delivered");
        assertEquals(0, count("bodies"), "a kept ref, no bodies row (CORE-4c2)");
        assertEquals(1, polled, "one claim ran it");
        assertEquals(1 + RETRIES, node.http.sends.get(), "the partner was tried once and retried " + RETRIES + " times: " + seen);
        assertEquals(List.of(node.def.retry().delayBefore(1), node.def.retry().delayBefore(2), node.def.retry().delayBefore(3)),
                retryDelays(), "the retries waited the policy's delays, on the runtime's timer");
        assertEquals(0, count("work"), "parked: the item was completed by the claim that ran it");
        assertEquals(List.of(), warnings.stream().map(LogRecord::getMessage).toList(), "nothing was left to its lease: no WARNING; " + seen);
        assertEquals(0, node.worker.poll().await(), "nothing left to claim");
        assertEquals(1 + RETRIES, node.http.sends.get(), "and nothing sent again");
    }

    // --- cases

    @Test
    void aRefusedPartnerParksTheIngressAfterTheRetries() throws IOException {
        Node node = new Node(URI.create("http://127.0.0.1:" + refusingPort() + "/partner"));
        String id = node.deliver("refused-1");

        int polled = node.pollDrivingRetries();

        assertParkedByTheIngress(node, id, polled);
        assertTrue(node.http.failures.stream().allMatch(f -> f.getCause() instanceof RetryCondition.Met met
                        && met.condition().equals("connection")
                        && f.getCause().getCause() != null && String.valueOf(f.getCause().getCause().getMessage()).contains("Connection refused")),
                "fixture: every send was refused at the connection: " + node.http.describe());
    }

    @Test
    void a503PartnerStillParksTheIngress() {
        List<String> saw = new CopyOnWriteArrayList<>();
        HttpServer partner = unavailablePartner(saw);
        Node node = new Node(URI.create("http://127.0.0.1:" + partner.actualPort() + "/partner"));
        String id = node.deliver("unavailable-1");

        int polled = node.pollDrivingRetries();

        assertParkedByTheIngress(node, id, polled);
        assertEquals(1 + RETRIES, saw.size(), "the partner saw each try: " + saw);
        assertTrue(saw.stream().allMatch(b -> b.equals(stamped.get(0).toString(StandardCharsets.UTF_8))), "each try sent the step's input: " + saw);
        assertTrue(dlqRows().get(0).error().contains("503"), "the row names the partner's answer: " + dlqRows().get(0).error());
    }
}
