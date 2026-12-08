package dev.rail8.runtime.feed;

import dev.rail8.runtime.db.Migrations;
import dev.rail8.testkit.FakeClock;
import dev.rail8.testkit.FakeTimer;
import dev.rail8.testkit.SharedPostgres;
import io.vertx.core.Vertx;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The feed's migration and the index its holder builds, on a {@code messages} table that holds rows while writers insert under a
 * {@code lock_timeout} of one second: no insert fails, the table is not rewritten (its file stays the same and it grows by no
 * more than the writers' rows), the writers' rows carry their transaction, and the index is built valid.
 */
class FeedMigrationIT {

    static final int ROWS = 100_000;
    static final int WRITERS = 4;

    Vertx vertx;
    SharedPostgres pg;
    Pool db;
    final AtomicBoolean writing = new AtomicBoolean(true);
    final AtomicLong written = new AtomicLong();
    final AtomicReference<Throwable> failed = new AtomicReference<>();
    final List<Thread> writers = new ArrayList<>();

    @BeforeEach
    void start() {
        vertx = Vertx.vertx();
        pg = SharedPostgres.database();
        pg.start();
        Flyway.configure().dataSource(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword()).locations(Migrations.LOCATION).target("47").load().migrate();
        db = PgBuilder.pool().connectingTo(new PgConnectOptions().setHost(pg.getHost()).setPort(pg.getMappedPort(5432))
                .setDatabase(pg.getDatabaseName()).setUser(pg.getUsername()).setPassword(pg.getPassword()))
                .with(new PoolOptions().setMaxSize(WRITERS + 4)).using(vertx).build();
    }

    @AfterEach
    void stop() throws InterruptedException {
        writing.set(false);
        for (Thread t : writers) t.join();
        db.close().await();
        pg.stop();
        vertx.close().await();
    }

    long one(String sql) {
        return db.query(sql).execute().await().iterator().next().getLong(0);
    }

    /** {@value #WRITERS} writers, each on a session of its own with a lock_timeout of 1 s, inserting ten arrival rows a transaction. */
    void startWriters() {
        for (int w = 0; w < WRITERS; w++) {
            String prefix = "w" + w + "-";
            writers.add(Thread.ofVirtual().start(() -> {
                SqlConnection c = db.getConnection().await();
                try {
                    c.query("set lock_timeout = '1s'").execute().await();
                    for (long n = 0; writing.get(); n++) {
                        c.preparedQuery("insert into messages (id, step, attempt, flow, body_hash) select $1 || g, 0, 1, 'f', '\\x00'::bytea"
                                + " from generate_series($2::bigint, $2::bigint + 9) g").execute(Tuple.of(prefix, n * 10)).await();
                        written.addAndGet(10);
                    }
                } catch (Throwable t) {
                    failed.compareAndSet(null, t);
                } finally {
                    c.close().await();
                }
            }));
        }
    }

    @Test
    void theMigrationAndTheIndexBuildRunUnderWritersWithoutAFailedInsertOrARewrite() {
        db.query("insert into messages (id, step, attempt, flow, body_hash) select 'old-' || g, 0, 1, 'f', '\\x00'::bytea from generate_series(1, "
                + ROWS + ") g").execute().await();
        long file = one("select pg_relation_filenode('messages')::bigint");
        long size = one("select pg_relation_size('messages')");
        startWriters();
        long before = written.get();
        while (written.get() < before + 1_000) Thread.onSpinWait();   // the writers are under way

        Migrations.migrate(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
        long migratedAt = written.get();
        FakeClock clock = FakeClock.at(Instant.now());
        Feed feed = new Feed(db, db, new FakeFeedTarget(), clock, new FakeTimer(clock), "node-a", List.of(Feed.HISTORY), FeedOptions.DEFAULTS);
        feed.round("history");   // the holder builds the index concurrently while the writers go on
        while (written.get() < migratedAt + 1_000) Thread.onSpinWait();   // and the writers went on after both
        writing.set(false);
        for (Thread t : writers) {
            try {
                t.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }

        assertNull(failed.get(), "no insert failed: " + failed.get());
        assertEquals(file, one("select pg_relation_filenode('messages')::bigint"), "the table was not rewritten");
        long rows = ROWS + written.get();
        assertEquals(rows, one("select count(*) from messages"));
        assertEquals(ROWS, one("select count(*) from messages where id like 'old-%' and tx is null"),
                "the rows from before the migration have no transaction: the backfill ships them, not one huge range");
        long grown = one("select pg_relation_size('messages')") - size;
        assertTrue(grown <= 2 * size * written.get() / ROWS + (1 << 20),
                "the table grew by about the writers' rows, " + grown + " bytes for " + written.get() + " rows on " + size + " bytes for " + ROWS);
        // a writer's transaction in flight as the migration returned may have begun before it: one per writer is allowed for
        assertTrue(one("select count(*) from messages where id like 'w%' and tx is not null") >= written.get() - migratedAt - WRITERS * 10L,
                "the writers' rows after the migration carry their transaction");
        assertEquals(1, one("select count(*) from pg_index i join pg_class c on c.oid = i.indexrelid where c.relname = 'messages_tx' and i.indisvalid"),
                "the index is built and valid");
    }
}
