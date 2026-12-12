package dev.rail8.runtime.store;

import dev.rail8.runtime.journal.Journal;
import dev.rail8.runtime.journal.JournalConfig;
import dev.rail8.runtime.journal.JournalFiles;
import dev.rail8.testkit.FakeClock;
import dev.rail8.testkit.FakeTimer;
import dev.rail8.testkit.PostgresImage;
import io.vertx.core.Vertx;
import io.vertx.pgclient.PgBuilder;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.Tuple;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** A retained physical generation has an independent reference on each entitled visit. */
class VisitRetentionIT {
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(PostgresImage.name());
    private static final AtomicInteger CASE = new AtomicInteger();
    private static final Retention.Config POLICY = new Retention.Config(Duration.ofDays(7), Duration.ofHours(1), 2);
    private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-04-15T12:00:00Z");
    private static final OffsetDateTime OLD = NOW.minusDays(8);
    private static Vertx vertx;
    private final FakeClock clock = FakeClock.at(NOW.toInstant());
    private final FakeTimer timer = new FakeTimer(clock);
    @TempDir Path directory;
    private JournalConfig config;
    private Journal journal;
    private Pool db;

    @BeforeAll static void start() { POSTGRES.start(); vertx = Vertx.vertx(); }
    @AfterAll static void stop() { vertx.close().await(); POSTGRES.stop(); }

    @BeforeEach void open() throws Exception {
        String database = PgIntakeIT.caseDatabase(POSTGRES, "trace_retention_" + CASE.incrementAndGet());
        var options = new io.vertx.pgclient.PgConnectOptions().setHost(POSTGRES.getHost()).setPort(POSTGRES.getMappedPort(5432))
                .setDatabase(database).setUser(POSTGRES.getUsername()).setPassword(POSTGRES.getPassword());
        db = PgBuilder.pool().connectingTo(options).with(new PoolOptions().setMaxSize(4)).using(vertx).build();
        config = new JournalConfig(directory, 1 << 20, 20, Duration.ofSeconds(1), 8192, Duration.ofSeconds(1), 4096,
                "owner", 1 << 20, 4);
        journal = Journal.open(config, clock, timer, ignored -> null, JournalFiles.real());
        db.preparedQuery("insert into journal_nodes(node,journal_id) values ($1,$2)").execute(Tuple.of(journal.node(), journal.id())).await();
        Files.createDirectory(directory.resolve("trace"));
    }

    @AfterEach void close() throws Exception {
        try { if (journal != null) journal.close(); }
        finally { if (db != null) db.close().await(); }
    }

    private Path file(long id, String extension) { return directory.resolve("trace").resolve(id + extension); }

    private void version(long id) throws Exception {
        Files.write(file(id, ".rec"), new byte[]{(byte) id, 42});
        db.preparedQuery("""
                insert into trace_versions(id,node,journal_id,segment,position,length,body_id,step,part,source_segment,source_position,tenant_key)
                overriding system value values ($1,$2,$3,$1,0,2,'body',1,'main',$1,0,1)
                """).execute(Tuple.of(id, journal.node(), journal.traceId())).await();
    }

    private void visit(String owner, String child, OffsetDateTime at) {
        db.preparedQuery("""
                insert into trace_visits(id,flow,message_id,output_message,ordinal,step,path,kind,started_at,duration_ns,outcome,discarded)
                values ($1,'orders',$1,$2,1,1,'1','step',$3,0,'forwarded',false)
                """).execute(Tuple.of(owner, child, at)).await();
    }

    private static final String REFERENCE = "insert into trace_details(visit,input,input_version,log) values ($1,'{}',$2,'{}')";
    private int count(String table) { return db.query("select count(*) from " + table).execute().await().iterator().next().getInteger(0); }
    private void sweep() throws Exception { VisitRetention.expireOnly(db, config, POLICY, clock); }

    @Test void expiringParentThenChildKeepsTheSharedGenerationUntilLastOwner() throws Exception {
        expireBoth("parent", "child");
    }

    @Test void expiringChildThenParentKeepsTheSharedGenerationUntilLastOwner() throws Exception {
        expireBoth("child", "parent");
    }

    private void expireBoth(String first, String last) throws Exception {
        version(1);
        visit("parent", "child", first.equals("parent") ? OLD : NOW);
        visit("child", null, first.equals("child") ? OLD : NOW);
        db.preparedQuery(REFERENCE).execute(Tuple.of(first, 1)).await();
        db.preparedQuery(REFERENCE).execute(Tuple.of(last, 1)).await();
        sweep();
        assertEquals(last, db.query("select visit from trace_details").execute().await().iterator().next().getString(0));
        assertArrayEquals(new byte[]{1, 42}, Files.readAllBytes(file(1, ".rec")));
        clock.advance(Duration.ofDays(8));
        sweep();
        assertEquals(0, count("trace_details"));
        assertEquals(0, count("trace_versions"));
        assertFalse(Files.exists(file(1, ".rec")));
    }

    @Test void heldWorkAndDlqPreventExpiryWhileRecoveryRemainsParked() throws Exception {
        version(2);
        visit("held", null, OLD);
        visit("parked", null, OLD);
        db.preparedQuery(REFERENCE).execute(Tuple.of("held", 2)).await();
        db.preparedQuery(REFERENCE).execute(Tuple.of("parked", 2)).await();
        db.query("insert into work(id,flow,step,held_at) values ('held','orders',0,now())").execute().await();
        db.query("insert into dlq(id,flow,stage,step,error) values ('parked','orders','step',1,'failed')").execute().await();
        sweep();
        assertEquals(2, count("trace_visits"));
        db.query("delete from work where id='held'").execute().await();
        sweep();
        assertEquals(1, count("trace_visits"));
        assertTrue(Files.exists(file(2, ".rec")));
        db.query("delete from dlq where id='parked'").execute().await();
        sweep();
        assertFalse(Files.exists(file(2, ".rec")));
    }

    @Test void sweepWaitsForAcquisitionAndHonoursTheCommittedReference() throws Exception {
        version(3);
        visit("acquiring", null, NOW);
        var writer = db.getConnection().await();
        try (var thread = Executors.newVirtualThreadPerTaskExecutor()) {
            var tx = writer.begin().await();
            writer.query("select id from trace_versions where id=3 for key share").execute().await();
            var sweep = thread.submit(() -> { sweep(); return true; });
            try {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                boolean waiting;
                do {
                    waiting = db.query("""
                            select exists(select 1 from pg_stat_activity where datname=current_database() and wait_event_type='Lock'
                                and query like '%from trace_versions%for update%') as waiting
                            """).execute().await().iterator().next().getBoolean(0);
                } while (!waiting && System.nanoTime() < deadline);
                assertTrue(waiting, "the sweeper reached the locked version");
                writer.preparedQuery(REFERENCE).execute(Tuple.of("acquiring", 3)).await();
                tx.commit().await();
            } finally { writer.close().await(); }
            assertTrue(sweep.get(10, TimeUnit.SECONDS));
        }
        assertTrue(Files.exists(file(3, ".rec")));
        assertEquals(1, count("trace_details"));
    }

    @Test void uncommittedStagingIsFencedAndAnAbandonedFileIsEventuallyRemoved() throws Exception {
        Files.write(file(4, ".stage"), new byte[]{2, 1});
        var writer = db.getConnection().await();
        try {
            var tx = writer.begin().await();
            writer.query("select pg_advisory_xact_lock(-4::bigint)").execute().await();
            sweep();
            assertTrue(Files.exists(file(4, ".stage")));
            tx.rollback().await();
        } finally { writer.close().await(); }
        sweep();
        assertFalse(Files.exists(file(4, ".stage")));
    }

    @Test void staleMountOrWrongDatabaseCannotExpireEvenAnUnreferencedGeneration() throws Exception {
        version(5);
        db.query("update trace_versions set node='another-holder' where id=5").execute().await();
        sweep();
        assertTrue(Files.exists(file(5, ".rec")));
        db.preparedQuery("update journal_nodes set journal_id=$1").execute(Tuple.of(UUID.randomUUID())).await();
        assertThrows(java.io.IOException.class, this::sweep);
        assertTrue(Files.exists(file(5, ".rec")));
    }

    @Test void aMissingFileKeepsItsEntitledCatalogRowAndExpiresAfterItsLastVisit() throws Exception {
        version(6);
        Files.delete(file(6, ".rec"));
        visit("delayed", null, NOW);
        db.preparedQuery(REFERENCE).execute(Tuple.of("delayed", 6)).await();
        sweep();
        assertEquals(1, count("trace_versions"));
        clock.advance(Duration.ofDays(8));
        sweep();
        assertEquals(0, count("trace_versions"));
    }

    @Test void aMisconfiguredTraceDirectoryRefusesMaintenance() throws Exception {
        version(7);
        Files.delete(file(7, ".rec"));
        Path trace = directory.resolve("trace");
        Files.delete(trace);
        Files.writeString(trace, "misconfigured mount");
        assertThrows(java.io.IOException.class, this::sweep);
        assertEquals(1, count("trace_versions"));
    }
}
