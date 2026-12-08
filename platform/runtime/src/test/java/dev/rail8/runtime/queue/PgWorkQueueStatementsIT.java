package dev.rail8.runtime.queue;

import dev.rail8.core.node.NodeLease;
import dev.rail8.core.queue.WorkQueue;
import dev.rail8.runtime.journal.PgWire;
import dev.rail8.runtime.node.PgMembership;
import dev.rail8.testkit.FakeClock;
import dev.rail8.testkit.FakeTimer;
import dev.rail8.testkit.SharedPostgres;
import io.vertx.core.Vertx;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.pgclient.PgConnection;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P2-15a acceptance 5 (D-101 (1), architect decision 1): the node lease costs no statement per message and one renew per
 * period, counted at the client by {@link PgWire} relays — one in front of the queue's pool, one in front of the lease's
 * dedicated connection. The lease runs on a fake clock and the fake timer; the database measures its own time.
 *
 * <p>A statement is a simple Query or an Execute ({@link PgWire}). To count everything the lease sent, the case runs two
 * {@code select 1} sentinels one after the other on the lease's connection (commands on one connection run in order, so a
 * statement the lease sends on an earlier answer is sent before the second sentinel) and counts what came before them.
 *
 * <p>At most one renew is in flight (P2-15a reading (5)): a period that finds the last renew unanswered sends nothing. The
 * fake timer fires a due tick inside {@code clock.advance}, on the test thread, and the renew is handed to the lease's
 * connection there; so each case lets the renew answer before the next period by one sentinel round trip on that connection
 * ({@link #renewAnswered}) — commands on one connection are answered in order, so the sentinel's answer comes after the renew's.
 *
 * <p>The API assumed: {@code NodeLease} as in core's {@code NodeLeaseTest}; {@code new PgMembership(SqlConnection)}.
 */
class PgWorkQueueStatementsIT {

    static final SharedPostgres pg = SharedPostgres.database();
    static final Instant T0 = Instant.parse("2026-11-05T08:00:00Z");
    static final Duration L = Duration.ofSeconds(30);
    static final Duration R = Duration.ofSeconds(5);
    static final Duration ITEM_LEASE = Duration.ofSeconds(30);
    static final String SENTINEL = "select 1";
    static Vertx vertx;

    PgWire queueWire;
    PgWire leaseWire;
    Pool pool;
    PgConnection leaseConnection;
    final FakeClock clock = FakeClock.at(T0);
    final FakeTimer timer = new FakeTimer(clock);
    final LongSupplier nanos = () -> Duration.between(T0, clock.instant()).toNanos();
    final AtomicInteger halts = new AtomicInteger();
    NodeLease lease;

    @BeforeAll
    static void start() {
        pg.start();
        vertx = Vertx.vertx();
        dev.rail8.runtime.db.Migrations.migrate(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
    }

    @AfterAll
    static void stop() { vertx.close().await(); pg.stop(); }

    static PgConnectOptions through(PgWire wire) {
        return new PgConnectOptions().setHost("127.0.0.1").setPort(wire.port()).setDatabase(pg.getDatabaseName())
                .setUser(pg.getUsername()).setPassword(pg.getPassword()).setCachePreparedStatements(true);
    }

    @BeforeEach
    void open() throws Exception {
        queueWire = new PgWire(pg.getHost(), pg.getMappedPort(5432));
        leaseWire = new PgWire(pg.getHost(), pg.getMappedPort(5432));
        pool = PgBuilder.pool().connectingTo(through(queueWire)).with(new PoolOptions().setMaxSize(1)).using(vertx).build();
        pool.query("truncate work, nodes").execute().await();
        leaseConnection = PgConnection.connect(vertx, through(leaseWire)).await();
        lease = new NodeLease("n1", new PgMembership(leaseConnection), L, R, nanos, timer, halts::incrementAndGet);
        lease.start().await(10, SECONDS);
    }

    @AfterEach
    void close() throws Exception {
        lease.close();
        leaseConnection.close().await();
        pool.close().await();
        queueWire.close();
        leaseWire.close();
    }

    /** The statements {@code wire} relayed after {@code mark}, trimmed and on one line. */
    static List<String> statements(PgWire wire, int mark) {
        return wire.since(mark).stream().filter(s -> s.type() == 'Q' || s.type() == 'E').map(s -> s.sql().strip().replaceAll("\\s+", " ")).toList();
    }

    /** Advances the lease's clock by {@code step}; a renew that came due is answered when this returns (a sentinel round trip behind it). */
    void advanceAndLetRenewAnswer(Duration step) throws Exception {
        clock.advance(step);
        renewAnswered();
    }

    /** One sentinel round trip on the lease's connection: everything sent on it before has been answered. */
    void renewAnswered() throws Exception {
        leaseConnection.query(SENTINEL).execute().await(10, SECONDS);
    }

    /** What the lease sent after {@code mark}, once two sentinels in a row came back on its connection; the sentinels left out. */
    List<String> leaseStatements(int mark) throws Exception {
        leaseConnection.query(SENTINEL).execute().await(10, SECONDS);
        leaseConnection.query(SENTINEL).execute().await(10, SECONDS);
        return statements(leaseWire, mark).stream().filter(s -> !s.equalsIgnoreCase(SENTINEL)).toList();
    }

    @Test
    void theNodeLeaseAddsNoStatementPerMessage() throws Exception {
        int n = 20;
        PgWorkQueue queue = new PgWorkQueue(pool);
        int queueMark = queueWire.mark();
        int leaseMark = leaseWire.mark();
        for (int i = 0; i < n; i++) {
            queue.enqueue("m-" + i, "f", 1, null).await();
            advanceAndLetRenewAnswer(R.dividedBy(4));   // 20 messages over 25 s of the lease's clock: renews at +5, +10, +15, +20, +25 s
        }
        List<WorkQueue.Item> items = queue.claim("n1", "f", n, ITEM_LEASE).await();
        assertEquals(n, items.size(), "fixture: every message claimed in one round");
        for (WorkQueue.Item item : items) assertEquals(true, queue.complete(item.seq(), item.attempts()).await(), "fixture: completed");

        List<String> perMessage = statements(queueWire, queueMark);
        assertEquals(2 * n + 1, perMessage.size(), "an enqueue and a complete per message and one claim — nothing per message for the lease: " + perMessage);
        List<String> renews = leaseStatements(leaseMark);
        assertEquals(5, renews.size(), "the lease's connection: one renew per period over the 25 s, whatever the messages: " + renews);
        assertEquals(1, Set.copyOf(renews).size(), "one statement per renew (renew and detect together): " + renews);
        assertEquals(0, halts.get());
    }

    @Test
    void anIdleNodeIssuesOneRenewPerPeriod() throws Exception {
        int leaseMark = leaseWire.mark();
        for (int period = 1; period <= 12; period++) advanceAndLetRenewAnswer(R);   // each renew answered before the next is due
        clock.advance(R.dividedBy(2));   // half a period more: no renew is due
        List<String> renews = leaseStatements(leaseMark);
        assertEquals(12, renews.size(), "twelve periods, twelve renews: " + renews);
        assertEquals(1, renews.stream().collect(Collectors.toSet()).size(), "each a single statement, the same one: " + renews);
        assertEquals(List.of(), statements(queueWire, 0).stream().filter(s -> !s.startsWith("truncate")).toList(),
                "an idle node sends nothing else: nothing on the queue's pool");
        assertEquals(0, halts.get());
    }

    @org.junit.jupiter.api.io.TempDir java.nio.file.Path journalDir;

    /**
     * P2-16a (D-121 A1, A2, A6; BACKLOG P2-16 "a saved message runs on its node with no claim statement"): node {@code n-h}'s started
     * worker has a slot, so the message its intake saves is written leased to the node and run by it — the queue's pool, counted at
     * the wire, carries the save's insert and the completion's delete but no claim statement (a statement locking with
     * {@code for update skip locked}); the start claim before the mark is one, so the filter sees claims.
     *
     * <p>The API assumed (test-author's choice where the packet names none): {@code new PgIntake(Pool, TieredBlobStore, PgMessageStore,
     * PgWorkQueue, Workers)}; {@code new dev.rail8.core.flow.Workers()}; {@code FlowBuilder.workers(Workers)}.
     */
    @Test
    void aHandedOffMessageIssuesNoClaimStatement() throws Exception {
        String node = "n-h";
        Pool rows = PgBuilder.pool().connectingTo(new PgConnectOptions().setHost(pg.getHost()).setPort(pg.getMappedPort(5432))
                .setDatabase(pg.getDatabaseName()).setUser(pg.getUsername()).setPassword(pg.getPassword())).with(new PoolOptions().setMaxSize(2)).using(vertx).build();
        dev.rail8.runtime.journal.TestJournals.Opened journal = dev.rail8.runtime.journal.TestJournals.open(rows, journalDir, node);
        dev.rail8.runtime.store.PgMessageStore messages = new dev.rail8.runtime.store.PgMessageStore(pool, new dev.rail8.runtime.time.VertxTimer(vertx),
                dev.rail8.core.batch.BatchingWriter.Options.defaults());
        dev.rail8.core.flow.FlowWorker worker = null;
        try {
            dev.rail8.runtime.blob.TieredBlobStore blobs = new dev.rail8.runtime.blob.TieredBlobStore(
                    new dev.rail8.runtime.blob.TieredBlobStore.Config(1L << 20, 1L << 20, 8L << 20, 4L << 20), dev.rail8.api.Hasher.sha256(),
                    journal.journal(), journal.tenant(), pool);
            PgWorkQueue queue = new PgWorkQueue(pool, node);
            dev.rail8.core.flow.Workers workers = new dev.rail8.core.flow.Workers();
            dev.rail8.runtime.store.PgIntake intake = new dev.rail8.runtime.store.PgIntake(pool,
                    dev.rail8.runtime.store.PgIntake.connecting(vertx, through(queueWire), new dev.rail8.runtime.time.VertxTimer(vertx), java.time.Duration.ofSeconds(5)), blobs, messages, queue, workers);
            dev.rail8.testkit.FakeRuntime rt = dev.rail8.testkit.FakeRuntime.create();
            dev.rail8.api.Runtime runtime = new dev.rail8.api.Runtime(rt.clock(), rt.timer(), rt.ids(), blobs, rt.hasher(), java.util.Map.of());
            dev.rail8.api.StepFactory pass = new dev.rail8.api.StepFactory() {
                @Override public String type() { return "pass"; }
                @Override public String configSchema() { return "{}"; }
                @Override public dev.rail8.api.Stage create(dev.rail8.api.StepConfig step, dev.rail8.api.StepResources res) { return dev.rail8.api.Stage.of(e -> e); }
            };
            java.util.Map<String, Object> doc = new java.util.HashMap<>();
            doc.put("schemaVersion", 1);
            doc.put("kind", "flow");
            doc.put("id", "f");
            doc.put("version", "0.1.0");
            doc.put("from", java.util.Map.of("endpoint", "in"));
            doc.put("delivery", java.util.Map.of("mode", "at-least-once", "timeout", "1h"));
            doc.put("limits", java.util.Map.of("maxBodyBytes", 65_536, "maxInFlight", 2));
            doc.put("steps", List.of(java.util.Map.of("type", "pass", "id", "a00001")));
            dev.rail8.core.flow.FlowDefinition def = dev.rail8.core.flow.FlowDefinition.from(doc);
            worker = new dev.rail8.core.flow.FlowBuilder(runtime, List.of(pass), List.of(), java.util.Map.of())
                    .recording(messages, dev.rail8.core.record.Meter.system()).queue(queue).dlq(new dev.rail8.core.dlq.InMemoryDlq()).workers(workers)
                    .worker(def, java.nio.file.Path.of(""), node, new dev.rail8.core.flow.WorkerPolicy(ITEM_LEASE, Duration.ofMinutes(10)));
            int beforeStart = queueWire.mark();
            worker.start();
            dev.rail8.core.flow.FlowWorker started = worker;
            queue.hasItems("f").await(10, SECONDS);   // one round trip on the pool's one connection: a start claim sent before it was answered
            assertEquals(1, statements(queueWire, beforeStart).stream().filter(PgWorkQueueStatementsIT::isClaim).count(),
                    "the worker's one start claim crossed the wire (A6): the filter sees claims: " + statements(queueWire, beforeStart));
            int mark = queueWire.mark();

            dev.rail8.api.Body body = blobs.write(dev.rail8.api.BlobKey.body("m-h", 0), io.vertx.core.buffer.Buffer.buffer("<order/>"), 65_536).await();
            dev.rail8.api.Envelope in = dev.rail8.api.Envelope.ingress("m-h", "f",
                    dev.rail8.api.Headers.empty().with(dev.rail8.api.Envelope.H_CONTENT_TYPE, "application/xml"), body);
            dev.rail8.core.record.Snapshot ingress = new dev.rail8.core.record.Recorder(new dev.rail8.core.record.InMemoryMessageStore(),
                    java.time.Clock.fixed(T0, java.time.ZoneOffset.UTC), dev.rail8.core.record.Meter.system(), java.util.Map.of())
                    .startSnapshot(in, dev.rail8.core.record.Recorder.INGRESS, dev.rail8.core.record.RecordingPolicy.DEFAULT);
            assertEquals("m-h", intake.save(in, ingress, "f", null, false, io.vertx.core.Promise.promise().future()).await(20, SECONDS));
            awaitTrue(() -> rows.query("select count(*) from work").execute().await().iterator().next().getLong(0) == 0 && started.unsettled() == 0,
                    "the handed-off message ran and completed");
            queue.hasItems("f").await(10, SECONDS);   // whatever the chain end sent went before this round trip

            List<String> sent = statements(queueWire, mark);
            assertEquals(List.of(), sent.stream().filter(PgWorkQueueStatementsIT::isClaim).toList(), "no claim statement for a handed-off message: " + sent);
            assertTrue(sent.stream().anyMatch(t -> t.toLowerCase(java.util.Locale.ROOT).startsWith("insert into work")), "the save's insert crossed this wire: " + sent);
            assertTrue(sent.stream().anyMatch(t -> t.toLowerCase(java.util.Locale.ROOT).startsWith("delete from work")), "and the completion: " + sent);
        } finally {
            if (worker != null) worker.stop();
            messages.close();
            journal.close();
            rows.close().await();
        }
    }

    /** A claim: the claim's or the fast path's locking take. */
    static boolean isClaim(String statement) {
        return statement.toLowerCase(java.util.Locale.ROOT).contains("for update skip locked");
    }

    static void awaitTrue(java.util.function.BooleanSupplier condition, String what) {
        long deadline = System.nanoTime() + SECONDS.toNanos(20);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() - deadline > 0) throw new AssertionError("not within 20 s: " + what);
            Thread.onSpinWait();
        }
    }
}
