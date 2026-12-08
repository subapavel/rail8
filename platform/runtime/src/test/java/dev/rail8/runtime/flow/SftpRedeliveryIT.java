package dev.rail8.runtime.flow;

import dev.rail8.api.Ack;
import dev.rail8.api.Connection;
import dev.rail8.api.EndpointConfig;
import dev.rail8.api.Envelope;
import dev.rail8.api.Inbound;
import dev.rail8.api.Runtime;
import dev.rail8.api.Secret;
import dev.rail8.api.plugin.ComponentContext;
import dev.rail8.api.plugin.HttpIngress;
import dev.rail8.components.sftp.EmbeddedSftp;
import dev.rail8.components.sftp.SftpAdapter;
import dev.rail8.core.batch.BatchingWriter;
import dev.rail8.core.flow.Delivery;
import dev.rail8.core.flow.FlowBuilder;
import dev.rail8.core.flow.FlowDefinition;
import dev.rail8.core.flow.FlowWorker;
import dev.rail8.core.record.Meter;
import dev.rail8.runtime.adapter.AdapterComponent;
import dev.rail8.runtime.adapter.InputGate;
import dev.rail8.runtime.adapter.RoundsInput;
import dev.rail8.runtime.blob.TieredBlobStore;
import dev.rail8.runtime.db.Migrations;
import dev.rail8.runtime.journal.TestJournals;
import dev.rail8.runtime.node.OnVirtualThread;
import dev.rail8.runtime.queue.PgWorkQueue;
import dev.rail8.runtime.store.PgDlq;
import dev.rail8.runtime.store.PgIntake;
import dev.rail8.runtime.store.PgMessageStore;
import dev.rail8.runtime.time.VertxTimer;
import dev.rail8.testkit.FakeIds;
import dev.rail8.testkit.FakeRuntime;
import dev.rail8.testkit.SharedPostgres;
import dev.rail8.testkit.RecordingComponent;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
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
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.security.Security;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The node deduplicates nothing: a file the real sftp adapter delivers again is a new message, saved, queued and sent again.
 * The node's own pieces: the runtime's tiered body store over the node's journal, {@code PgIntake} over Postgres, an
 * at-least-once flow and its worker over the Postgres queue, a mock partner. A file is delivered again when its removal failed
 * after its save, and when someone uploads it again after it was removed.
 */
@Timeout(120)
class SftpRedeliveryIT {

    static final Path DEMO = Path.of("../../examples/demo");
    static final SharedPostgres pg = SharedPostgres.database();
    static Vertx vertx;
    static Pool pool;

    @TempDir Path root;
    @TempDir Path data;
    TestJournals.Opened journal;

    final FakeRuntime rt = FakeRuntime.create();
    final RecordingComponent partner = new RecordingComponent("mock");
    final List<Ack> answers = new CopyOnWriteArrayList<>();
    EmbeddedSftp sftp;
    PgMessageStore messages;
    dev.rail8.api.Consumer consumer;
    FlowDefinition def;
    FlowBuilder builder;
    Delivery delivery;
    FlowWorker worker;

    @BeforeAll
    static void start() {
        pg.start();
        vertx = Vertx.vertx();
        pool = PgBuilder.pool().connectingTo(new PgConnectOptions().setHost(pg.getHost()).setPort(pg.getMappedPort(5432))
                .setDatabase(pg.getDatabaseName()).setUser(pg.getUsername()).setPassword(pg.getPassword()))
                .with(new PoolOptions().setMaxSize(4)).using(vertx).build();
        Migrations.migrate(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
    }

    @AfterAll
    static void stop() {
        pool.close().await();
        vertx.close().await();
        pg.stop();
    }

    @BeforeEach
    void open() throws IOException {
        sftp = EmbeddedSftp.start(root);
        sftp.mkdir("/inbox");
        journal = DeliveryModesIT.journal(data, pool);
        TieredBlobStore blobs = DeliveryModesIT.tiered(journal, pool);
        messages = new PgMessageStore(pool, new VertxTimer(vertx), BatchingWriter.Options.defaults());
        PgWorkQueue queue = new PgWorkQueue(pool, "node-a");
        rt.withComponent(partner);
        Map<String, Object> doc = new HashMap<>();
        doc.put("schemaVersion", 1);
        doc.put("kind", "flow");
        doc.put("id", "orders");
        doc.put("version", "0.1.0");
        doc.put("from", Map.of("endpoint", "sftp-in"));
        doc.put("delivery", Map.of("mode", "at-least-once"));
        doc.put("limits", Map.of("maxBodyBytes", 65_536));
        doc.put("steps", List.of(Map.of("type", "to", "id", "a00001", "name", "partner", "endpoint", "partner")));
        def = FlowDefinition.from(doc);
        Runtime runtime = new Runtime(rt.clock(), rt.timer(), rt.ids(), blobs, rt.hasher(), Map.of(partner.scheme(), partner));
        builder = new FlowBuilder(runtime, List.of(), List.of(), Map.of("partner", new EndpointConfig("partner", URI.create("mock://partner"), Map.of())))
                .recording(messages, Meter.system()).queue(queue).dlq(new PgDlq(pool)).intake(new PgIntake(pool, PgIntake.connecting(vertx, new PgConnectOptions().setHost(pg.getHost()).setPort(pg.getMappedPort(5432))
                .setDatabase(pg.getDatabaseName()).setUser(pg.getUsername()).setPassword(pg.getPassword()), new VertxTimer(vertx), Duration.ofSeconds(5)), blobs, messages, queue));
        AdapterComponent component = AdapterComponent.begun(new SftpAdapter(),
                new ComponentContext(vertx, blobs, new FakeIds("sd"), rt.timer(), rt.clock(), HttpIngress.NONE));
        Connection connection = new Connection("billing/sftp", Map.of("host", "127.0.0.1", "port", (long) sftp.port(), "user", EmbeddedSftp.USER),
                Map.of("password", Secret.of("secret://sftp-password", () -> EmbeddedSftp.PASSWORD), "hostKey", Secret.of("secret://sftp-host-key", sftp::hostKey)));
        Inbound in = new Inbound(def.id(), Optional.of(connection), Map.of("dir", "/inbox"), def.maxBodyBytes());
        delivery = builder.delivery(def, DEMO);
        worker = builder.worker(def, DEMO, "w1");
        Function<Envelope, Future<Ack>> recorded = e -> delivery.apply(e).onSuccess(answers::add);
        consumer = component.consumer(in, recorded);
        ((InputGate) consumer).gate(() -> true);   // the node's fence, always open: this node holds the input
        consumer.start().await();
    }

    @AfterEach
    void close() throws IOException {
        try {
            if (consumer != null) consumer.stop().await();
            if (messages != null) messages.close();
            if (journal != null) journal.close();
            pool.query("truncate message_keys, messages, dlq, work, bodies, body_refs, journal_segments, journal_nodes").execute().await();
        } finally {
            sftp.close();
        }
    }

    static boolean soon(BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) return false;
            Thread.onSpinWait();
            Thread.yield();
        }
        return true;
    }

    /**
     * Runs one round of the adapter's part as the node does, on a virtual thread, and waits until it closed: its file answered.
     * A round that failed after the answer (a refused removal) leaves its file for the next; the cases check what it left.
     */
    void round() throws Exception {
        int answered = answers.size();
        RoundsInput.Round round = ((RoundsInput) consumer).open(() -> true);
        try {
            OnVirtualThread.join(OnVirtualThread.start(round::run));
        } catch (IOException | IllegalStateException failed) {
            // the round failed; what it left is checked by the case
        }
        round.close().await();
        assertTrue(answers.size() > answered, "the round's file was answered");
    }

    static long count(String sql) {
        return pool.query(sql).execute().await().iterator().next().getLong(0);
    }

    static List<String> column(String sql) {
        List<String> out = new ArrayList<>();
        for (Row r : pool.query(sql).execute().await()) out.add(r.getString(0));
        return out;
    }

    long removes() {
        return sftp.events().stream().filter(e -> e.equals("remove /inbox/order.xml")).count();
    }

    /** Two messages saved and sent for the one file: two ingress rows, two items, two sends. */
    void assertTwoMessages() {
        assertEquals(List.of("sd-1", "sd-2"), column("select id from messages where step = 0 order by id"), "two ingress rows");
        assertEquals(List.of("sd-1", "sd-2"), column("select id from work order by seq"), "two work items");
        assertEquals(List.of("sd-1", "sd-2"), column("select distinct message_id from body_refs order by message_id"), "both bodies are durable");

        assertEquals(2, worker.poll().await(), "the worker runs both items");
        assertEquals(List.of("sd-1", "sd-2"), partner.sentTo("partner").stream().map(Envelope::id).sorted().toList(), "two sends to the partner");
        assertEquals(0, count("select count(*) from work"), "both items are completed");
    }

    /**
     * Bouncy Castle is on the node's classpath for the hash of the admin API's passwords. After a file went over SFTP no
     * provider of that name is registered with the JVM, so SSHD, and every cipher the node asks for, stay on the JDK's.
     */
    @Test
    void aFileOverSftpRegistersNoBouncyCastleProvider() throws Exception {
        Class.forName("org.bouncycastle.jce.provider.BouncyCastleProvider");   // fixture: the jar SSHD would register is here
        sftp.drop("/inbox", "order.xml", Buffer.buffer("<order id=\"1\"/>"));

        round();

        assertEquals(List.of(new Ack.Accepted("sd-1")), answers, "fixture: the file went over SFTP, saved as sd-1");
        assertNull(Security.getProvider("BC"), "no Bouncy Castle provider: " + List.of(Security.getProviders()));
    }

    @Test
    void aFileDeliveredAgainAfterItsRemovalFailedIsANewMessage() throws Exception {
        sftp.drop("/inbox", "order.xml", Buffer.buffer("<order id=\"1\"/>"));
        sftp.onNextRemoving((session, path) -> {
            throw new IOException("the test refuses the first removal");
        });

        round();
        assertEquals(List.of(new Ack.Accepted("sd-1")), answers, "round 1: the file was saved as sd-1 and accepted");
        assertEquals(1, removes(), "fixture: its removal was asked, and refused");
        assertEquals(Set.of("order.xml"), sftp.files("/inbox"), "the refused removal left the file");

        round();
        assertEquals(List.of(new Ack.Accepted("sd-1"), new Ack.Accepted("sd-2")), answers,
                "round 2: the file delivered again is saved as a message of its own, sd-2");
        assertEquals(2, removes(), "its removal asked again");
        assertTrue(soon(() -> sftp.files("/inbox").isEmpty()), "and the file is gone: " + sftp.files("/inbox"));
        assertTwoMessages();
    }

    @Test
    void aFileUploadedAgainIsANewMessage() throws Exception {
        sftp.drop("/inbox", "order.xml", Buffer.buffer("<order id=\"1\"/>"));
        round();
        assertEquals(List.of(new Ack.Accepted("sd-1")), answers, "round 1: saved as sd-1 and accepted");
        assertTrue(soon(() -> sftp.files("/inbox").isEmpty()), "and removed: " + sftp.files("/inbox"));

        sftp.drop("/inbox", "order.xml", Buffer.buffer("<order id=\"1\"/>"));   // the same name and the same bytes
        round();
        assertEquals(List.of(new Ack.Accepted("sd-1"), new Ack.Accepted("sd-2")), answers, "round 2: the same file uploaded again is sd-2");
        assertTrue(soon(() -> sftp.files("/inbox").isEmpty()), "and removed again: " + sftp.files("/inbox"));
        assertTwoMessages();
    }
}
