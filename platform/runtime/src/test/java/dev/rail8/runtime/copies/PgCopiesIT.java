package dev.rail8.runtime.copies;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.rail8.runtime.db.Migrations;
import dev.rail8.testkit.SharedPostgres;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Transaction;
import io.vertx.sqlclient.Tuple;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * {@link CopiesContract} for the copies' rows in Postgres: one database, emptied before every case, and the two nodes on a pool of
 * the copies' own, as a node builds it; and what only Postgres shows: a lock or a connection that does not come in time is 503.
 */
@Timeout(120)
class PgCopiesIT extends CopiesContract {

    static final SharedPostgres pg = SharedPostgres.database();
    static Vertx vertx;
    static Pool pool;
    static Pool other;

    static PgConnectOptions connect() {
        return new PgConnectOptions().setHost(pg.getHost()).setPort(pg.getMappedPort(5432)).setDatabase(pg.getDatabaseName())
                .setUser(pg.getUsername()).setPassword(pg.getPassword());
    }

    @BeforeAll
    static void start() {
        pg.start();
        vertx = Vertx.vertx();
        Migrations.migrate(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
        pool = PgBuilder.pool().connectingTo(PgCopies.session(connect())).with(PgCopies.bounds(Duration.ofMillis(500))).using(vertx).build();
        other = PgBuilder.pool().connectingTo(connect()).using(vertx).build();
    }

    @AfterAll
    static void stop() {
        pool.close().await();
        other.close().await();
        vertx.close().await();
        pg.stop();
    }

    @org.junit.jupiter.api.Test
    void theCopiesSessionsStopAStatementAfterFiveSecondsAndALockWaitAfterTwo() {
        assertEquals("5s", pool.query("show statement_timeout").execute().await().iterator().next().getString(0));
        assertEquals("2s", pool.query("show lock_timeout").execute().await().iterator().next().getString(0));
    }

    private PgCopyRows rows;

    @Override
    void empty() {
        other.query("truncate audit, copy_files, copies, copy_rates, copy_pool, sessions, tokens, devices, role_assignments, login_limits, users restart identity cascade")
                .execute().await();
        rows = new PgCopyRows(pool, clock);
    }

    @Override
    CopyRows rows() {
        return rows;
    }

    @Override
    long person(String name) {
        return other.preparedQuery("insert into users (name, kind, source, created_at, created_by) values ($1, 'person', 'rail8', now(), 'test') returning id")
                .execute(Tuple.of(name)).await().iterator().next().getLong(0);
    }

    @Override
    List<JsonObject> audit() {
        List<JsonObject> rows = new ArrayList<>();
        for (Row r : other.query("select at, actor, action, subject, detail, user_id, via, credential from audit order by id").execute().await()) {
            rows.add(new JsonObject().put("at", r.getOffsetDateTime(0).toInstant().toString()).put("actor", r.getString(1)).put("action", r.getString(2))
                    .put("subject", r.getString(3)).put("detail", r.getJsonObject(4)).put("user", r.getLong(5)).put("via", r.getString(6))
                    .put("credential", r.getString(7)));
        }
        return rows;
    }

    @Test
    void aSaveThatWaitsForTheCopysRowPastTheLockTimeoutIsBusy() throws Exception {
        RowCopies a = node("a");
        long copy = open(a, alice, "orders");
        SqlConnection holder = other.getConnection().await();
        try {
            Transaction tx = holder.begin().await();
            holder.preparedQuery("select id from copies where id = $1 for update").execute(Tuple.of(copy)).await();

            refused(503, "busy", () -> write(a, alice, copy, "x.yaml", Optional.empty(), "x\n"));
            tx.rollback().await();
        } finally {
            holder.close().await();
        }
        write(a, alice, copy, "x.yaml", Optional.empty(), "x\n");
    }

    @Test
    void aRequestThatGetsNoConnectionOfTheCopiesPoolInTimeIsBusy() throws Exception {
        RowCopies a = node("a");
        long copy = open(a, alice, "orders");
        List<SqlConnection> held = new ArrayList<>();
        try {
            for (int i = 0; i < PgCopies.POOL_SIZE; i++) held.add(pool.getConnection().await());

            refused(503, "busy", () -> a.read(alice, new Query.State(copy)));
        } finally {
            for (SqlConnection connection : held) connection.close().await();
        }
        assertEquals(copy, a.read(alice, new Query.State(copy)).id());
    }
}
