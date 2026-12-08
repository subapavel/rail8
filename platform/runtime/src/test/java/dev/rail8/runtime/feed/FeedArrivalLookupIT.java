package dev.rail8.runtime.feed;

import dev.rail8.runtime.db.Migrations;
import dev.rail8.testkit.SharedPostgres;
import io.vertx.core.Vertx;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Transaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * How the stream {@code history} finds a row's arrival row, in the three statements that look it up: a row's JSON, the orphan
 * flag beside it, and the hold-back of the cut. The statistics are the ones a table gets when it is analyzed right after one
 * statement inserted all its rows: every sampled row has the same {@code started_at}. There a skip scan of the partial index
 * {@code messages_arrivals (started_at, id)} costs within a hair of the primary key's lookup and, chosen, reads the whole index
 * once a row. The lookup is the primary key's, and with the primary key gone it is still never that skip scan.
 */
class FeedArrivalLookupIT {

    static final int ROWS = 100_000;

    /** A plan line that reads the lookup's table, {@code messages a} or {@code messages a_1}. */
    static final Pattern LOOKUP = Pattern.compile(".* on messages (a(_\\d+)?)\\b.*");

    Vertx vertx;
    SharedPostgres pg;
    Pool db;

    @BeforeEach
    void start() {
        vertx = Vertx.vertx();
        pg = SharedPostgres.database();
        pg.start();
        Migrations.migrate(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
        db = PgBuilder.pool().connectingTo(new PgConnectOptions().setHost(pg.getHost()).setPort(pg.getMappedPort(5432))
                .setDatabase(pg.getDatabaseName()).setUser(pg.getUsername()).setPassword(pg.getPassword()))
                .with(new PoolOptions().setMaxSize(2)).using(vertx).build();
        db.query("insert into messages (id, step, attempt, flow, body_hash) select 'm-' || g, 0, 1, 'f', '\\x00'::bytea from generate_series(1, "
                + ROWS + ") g").execute().await();
        db.query("vacuum analyze messages").execute().await();
    }

    @AfterEach
    void stop() {
        db.close().await();
        pg.stop();
        vertx.close().await();
    }

    /** The three statements that look up a row's arrival row, by what they are. */
    static Map<String, String> statements() {
        FeedStream s = Feed.HISTORY;
        return Map.of(
                "the row's JSON", "select " + s.json() + " from messages r where r.tx is null order by r.id, r.step, r.attempt limit 20000",
                "the orphan flag", "select (" + s.holdBack() + ") from messages r where r.tx is null order by r.id, r.step, r.attempt limit 20000",
                "the cut's hold-back", "select min(r.tx) from messages r where r.tx > 0 and r.tx <= 1000000 and (" + s.holdBack()
                        + ") and r.created_at > now() - interval '60 seconds'");
    }

    /** The plan lines of {@code sql} that read the lookup's table. */
    static List<String> lookups(SqlConnection c, String sql) {
        List<String> lines = new ArrayList<>();
        for (Row r : c.query("explain " + sql).execute().await()) {
            Matcher m = LOOKUP.matcher(r.getString(0));
            if (m.matches()) lines.add(r.getString(0).strip());
        }
        return lines;
    }

    @Test
    void theStatisticsAreTheStaleOnes() {
        assertEquals(1.0, db.query("select n_distinct from pg_stats where tablename = 'messages' and attname = 'started_at'").execute().await()
                .iterator().next().getFloat(0), 0.0, "every sampled row arrived in the same microsecond");
    }

    @Test
    void theLookupIsThePrimaryKeys() {
        SqlConnection c = db.getConnection().await();
        try {
            statements().forEach((what, sql) -> {
                List<String> lines = lookups(c, sql);
                assertFalse(lines.isEmpty(), what + " looks up the arrival row");
                for (String line : lines) assertTrue(line.contains("using messages_pkey"), what + ": " + line);
            });
        } finally {
            c.close().await();
        }
    }

    @Test
    void withoutThePrimaryKeyTheLookupIsNeverASkipScanOfTheArrivals() {
        SqlConnection c = db.getConnection().await();
        try {
            Transaction tx = c.begin().await();
            try {
                c.query("alter table messages drop constraint messages_pkey").execute().await();
                statements().forEach((what, sql) -> {
                    List<String> lines = lookups(c, sql);
                    assertFalse(lines.isEmpty(), what + " looks up the arrival row");
                    for (String line : lines) assertFalse(line.contains("messages_arrivals"), what + ": " + line);
                });
            } finally {
                tx.rollback().await();
            }
        } finally {
            c.close().await();
        }
    }
}
