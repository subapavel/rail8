package dev.rail8.runtime.journal;

import dev.rail8.api.BlobKey;
import dev.rail8.api.Body;
import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.Stage;
import dev.rail8.core.flow.FlowBuilder;
import dev.rail8.core.flow.FlowDefinition;
import dev.rail8.core.record.InMemoryMessageStore;
import dev.rail8.core.record.StepLog;
import dev.rail8.core.record.VisitSink;
import dev.rail8.runtime.access.AccessRefused;
import dev.rail8.runtime.blob.RemoteBodies;
import dev.rail8.runtime.blob.RemoteBodyException;
import dev.rail8.runtime.blob.TieredBlobStore;
import dev.rail8.runtime.journal.peer.PeerConfig;
import dev.rail8.runtime.journal.peer.PeerIdentity;
import dev.rail8.runtime.journal.peer.PeerReads;
import dev.rail8.runtime.journal.peer.PeerServer;
import dev.rail8.runtime.store.PgVisits;
import dev.rail8.testkit.SharedPostgres;
import dev.rail8.testkit.FakeRuntime;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.pgclient.PgBuilder;
import io.vertx.sqlclient.PoolOptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class VisitPeerIT {
    private static PgVisits catalog(Vertx vertx, CaseDatabase db, JournalWorld node, RemoteBodies peers) {
        var pool = PgBuilder.pool().connectingTo(db.options()).with(new PoolOptions().setMaxSize(3)).using(vertx).build();
        return new PgVisits(pool, node.journal, peers, Map.of("orders", new PgVisits.Setting(VisitSink.Level.TRACE, Instant.MAX)));
    }

    private static List<String> buffered(JournalWorld node, Path folder, Body input, PgVisits history) {
        var fake = FakeRuntime.create();
        var runtime = new dev.rail8.api.Runtime(fake.clock(), fake.timer(), fake.ids(), node.blobs, fake.hasher(), Map.of());
        var reads = new ArrayList<String>();
        var send = VisitProgressIT.step("sendTwo", (e, rest) -> {
            reads.add(e.body().whole().toString());
            for (String value : List.of("AA", "BB")) {
                var body = node.blobs.write(e.nextKey(), Buffer.buffer(value), 50).await();
                rest.apply(e.next(body).withHeader("label", value));
            }
            return e;
        });
        var accept = VisitProgressIT.step("accept", Stage.of(e -> {
            reads.add(e.body().whole().toString());
            return e;
        }));
        var builder = new FlowBuilder(runtime, List.of(send, accept), List.of(), Map.of()).recording(new InMemoryMessageStore(), () -> 0);
        if (history != null) builder.visits(history, () -> java.util.UUID.randomUUID().toString());
        var doc = FlowDefinition.from(Map.of("schemaVersion", 1, "kind", "flow", "id", "orders", "version", "1.0.0",
                "from", Map.of("endpoint", "in"), "delivery", Map.of("mode", "sync"), "limits", Map.of("maxBodyBytes", 4096),
                "recording", Map.of("level", "all", "payload", "keep"),
                "retry", Map.of("attempts", 2, "initial", "10ms", "max", "20ms"),
                "steps", List.of(Map.of("type", "sendTwo", "id", "s00001", "retryable", true), Map.of("type", "accept", "id", "s00002"))));
        builder.build(doc, folder).apply(Envelope.ingress("buffered", "orders", Headers.empty(), input));
        return reads;
    }

    private static VisitSink.Side side(String role, Body body) {
        return new VisitSink.Side(role, "message", Map.of(), Map.of(), "text/fixture", body.size(), false, "eligible", Optional.of(body));
    }

    private static VisitSink.Visit visit(int ordinal, Body input, Body output) {
        return new VisitSink.Visit("v" + ordinal, "run", "orders", ordinal, "message", 1, "step", "map", JournalFixture.START, 0,
                "forwarded", Optional.of("message"), false, Optional.empty(), StepLog.EMPTY,
                Optional.of(side("input", input)), Optional.of(side("first-forwarded", output)));
    }

    @Test @Timeout(120) @EnabledOnOs(OS.LINUX)
    void tiedVisitsKeepEachEntitledSideAcrossSlotReuseAndHolderRestart(@TempDir Path temp) throws Exception {
        Path own = Files.createTempDirectory(Path.of("/dev/shm"), "rail8-visit-");
        var pg = SharedPostgres.database();
        pg.start();
        var vertx = Vertx.vertx();
        try {
            long maximum = 4L << 20;
            TraceProvision.provision(own, maximum, 2, Files.getFileStore(own).getBlockSize());
            try (var db = CaseDatabase.create(pg, vertx, "trace_peer_").migrated();
                 var a = JournalWorld.open(vertx, db.pool(), db.pool(), own, "node-a",
                         settings -> settings.maxBytes(maximum).segmentBytes(1L << 20),
                         new TieredBlobStore.Config(1L << 20, 1L << 20, 4L << 20, maximum));
                 var b = JournalWorld.open(vertx, db.pool(), db.pool(), temp, "node-b")) {
                var config = new PeerConfig("127.0.0.1", 0, "127.0.0.1", Duration.ofSeconds(2), 4);
                var first = new PeerIdentity("node-a", 1, a.journal.id(), List.of(TestJournals.MASTER));
                var second = new PeerIdentity("node-b", 1, b.journal.id(), List.of(TestJournals.MASTER));
                var address = new AtomicReference<String>();
                var peer = new PeerReads(vertx, config, second, b.journal, b.opened.timer(), owner -> Optional.ofNullable(address.get()));
                var holder = PeerServer.listen(vertx, config, first, a.journal, a.opened.timer()).await();
                address.set("127.0.0.1:" + holder.port());
                var opens = new AtomicInteger();
                try (var reader = catalog(vertx, db, b, (key, owner, journal, ref) -> {
                    opens.incrementAndGet();
                    return peer.open(key, owner, journal, ref);
                })) {
                    var key = BlobKey.body("message", 1);
                    Body mutable = a.blobs.write(key, Buffer.buffer("AA"), 20).await();
                    var forced = a.blobs.forced(key).await();
                    try {
                        Body immutable = forced.generation(mutable).orElseThrow();
                        a.blobs.write(key, Buffer.buffer("BB"), 20).await();
                        byte[] consumed = immutable.whole().getBytes();
                        assertEquals("BB", mutable.whole().toString());
                        // Larger than either provisioned slot, but eligible for diagnostic capture.
                        Body large = a.blobs.write(BlobKey.body("large", 1), Buffer.buffer(new byte[8192]), 8192).await();
                        var largeSave = a.blobs.forced(large.key()).await();
                        try (var writer = catalog(vertx, db, a, null)) {
                            Body unavailable = largeSave.generation(large).orElseThrow();
                            writer.visit(visit(1, mutable, immutable));
                            writer.visit(visit(1, mutable, immutable));
                            writer.visit(visit(2, immutable, unavailable));
                            writer.visit(visit(3, unavailable, immutable));
                        } finally { largeSave.rolledBack(); }
                        assertEquals(3, db.count("select count(*) from trace_details"));
                        assertEquals(1, db.count("select count(*) from trace_versions"));
                        assertEquals(List.of("v1", "v2", "v3"), reader.visits("message", "run", Optional.empty(), 50)
                                .items().stream().map(row -> row.getString("id")).toList());
                        assertTrue(reader.payload("message", "run", "v1", "input").isEmpty());
                        for (var entry : Map.of("v1", "output", "v2", "input", "v3", "output").entrySet()) {
                            var payload = reader.payload("message", "run", entry.getKey(), entry.getValue()).orElseThrow();
                            assertEquals("text/fixture", payload.mediaType());
                            assertArrayEquals(consumed, reader.read(payload, () -> {}));
                        }
                        for (var entry : Map.of("v2", "output", "v3", "input").entrySet()) {
                            assertEquals("failed-capture", reader.observation("message", "run", entry.getKey()).orElseThrow()
                                    .getJsonObject(entry.getValue()).getString("availability"));
                        }
                        var normal = buffered(a, temp, immutable, null);
                        assertEquals(List.of("AA", "BB", "BB"), normal);
                        try (var writer = catalog(vertx, db, a, null)) {
                            assertEquals(normal, buffered(a, temp, immutable, writer));
                        }
                        String run = reader.executions("buffered").getJsonObject(0).getString("id");
                        var entries = reader.visits("buffered", run, Optional.empty(), 50).items();
                        assertEquals(List.of(0, 1, 2, 2), entries.stream().map(v -> v.getInteger("step")).toList());
                        for (var summary : entries) {
                            int step = summary.getInteger("step");
                            String visit = summary.getString("id");
                            var observed = reader.observation("buffered", run, visit).orElseThrow();
                            for (String role : List.of("input", "output")) {
                                if (!observed.containsKey(role)) continue;
                                var payload = reader.payload("buffered", run, visit, role);
                                if (step <= 1 && role.equals("input")) {
                                    assertArrayEquals(consumed, reader.read(payload.orElseThrow(), () -> {}));
                                } else {
                                    assertTrue(payload.isEmpty());
                                    assertEquals("unavailable", observed.getJsonObject(role).getString("availability"));
                                }
                            }
                        }
                        var selected = reader.payload("message", "run", "v1", "output").orElseThrow();
                        int before = opens.get();
                        assertThrows(AccessRefused.class, () -> reader.read(selected, () -> { throw AccessRefused.unaudited("audit unavailable"); }));
                        assertEquals(before, opens.get());
                        address.set(null);
                        holder.close().await();
                        holder = null;
                        assertThrows(RemoteBodyException.class, () -> reader.read(selected, () -> {}));
                        holder = PeerServer.listen(vertx, config, first, a.journal, a.opened.timer()).await();
                        address.set("127.0.0.1:" + holder.port());
                        assertArrayEquals(consumed, reader.read(selected, () -> {}));
                        db.pool().preparedQuery("delete from journal_keys where key_id=$1")
                                .execute(io.vertx.sqlclient.Tuple.of(a.opened.tenant())).await();
                        assertTrue(reader.payload("message", "run", "v1", "output").orElseThrow().lost());
                        assertEquals("lost", reader.observation("message", "run", "v1").orElseThrow().getJsonObject("output").getString("availability"));
                    } finally { forced.rolledBack(); }
                } finally {
                    if (holder != null) holder.close().await();
                    peer.close().await(20, TimeUnit.SECONDS);
                }
            }
        } finally {
            vertx.close().await();
            pg.stop();
            try (var files = Files.walk(own)) {
                for (Path path : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }
}
