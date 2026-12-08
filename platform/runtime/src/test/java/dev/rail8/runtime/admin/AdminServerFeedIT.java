package dev.rail8.runtime.admin;

import dev.rail8.runtime.db.Migrations;
import dev.rail8.runtime.feed.Feed;
import dev.rail8.runtime.feed.FeedOptions;
import dev.rail8.runtime.feed.FeedTarget;
import dev.rail8.testkit.SharedPostgres;
import io.vertx.core.Future;
import io.vertx.core.buffer.Buffer;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.Row;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code POST /admin/feed/{stream}/rebuild}, {@code /renumber} and {@code /skip} with an operator's token, over a feed of a real
 * Postgres: 404 {@code no-feed-stream} without ClickHouse and for a stream the feed does not have, 409 {@code feed-state} where
 * the call does not apply, and 200 with one {@code feed.repair} audit row where it does.
 */
class AdminServerFeedIT extends AdminAccessFixture {

    SharedPostgres pg;
    final List<Pool> pools = new ArrayList<>();

    @AfterEach
    void closeTheDatabase() {
        for (Pool p : pools) p.close().await();
        if (pg != null) pg.stop();
    }

    Pool pool(int size) {
        Pool p = PgBuilder.pool().connectingTo(new PgConnectOptions().setHost(pg.getHost()).setPort(pg.getMappedPort(5432))
                .setDatabase(pg.getDatabaseName()).setUser(pg.getUsername()).setPassword(pg.getPassword()))
                .with(new PoolOptions().setMaxSize(size)).using(vertx).build();
        pools.add(p);
        return p;
    }

    /** A ClickHouse that takes every insert and holds nothing. */
    static final FeedTarget NOWHERE = new FeedTarget() {
        @Override public Future<Void> insert(String table, String token, Buffer rows) { return Future.succeededFuture(); }
        @Override public Future<Void> apply(List<String> statements) { return Future.succeededFuture(); }
        @Override public Future<Integer> schemaVersion() { return Future.succeededFuture(1); }
        @Override public Future<Long> maxTx(String table) { return Future.succeededFuture(0L); }
    };

    @Test
    void anOperatorRepairsAStreamWhereTheCallAppliesAndTheRepairIsAudited() {
        String ops = technical(root(), "ops", "operator");
        Answer off = send(key, "POST", "/admin/feed/history/rebuild", Optional.of(ops), null);
        assertEquals(List.of(404, "no-feed-stream"), List.of(off.status(), off.code()), off.body());

        pg = SharedPostgres.database();
        pg.start();
        Migrations.migrate(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
        Pool db = pool(2);
        Feed feed = new Feed(pool(3), pool(1), NOWHERE, rt.clock(), rt.timer(), "node-1", List.of(Feed.HISTORY), FeedOptions.DEFAULTS);
        keyServer.feed(feed);
        Answer early = send(key, "POST", "/admin/feed/history/rebuild", Optional.of(ops), null);
        assertEquals(List.of(409, "feed-state"), List.of(early.status(), early.code()), "not started yet: " + early.body());
        db.query("insert into messages (id, step, attempt, flow, body_hash) values ('m1', 0, 1, 'f', '\\x00'::bytea)").execute().await();
        feed.start();                              // its first round runs at once; the next waits on the fixture's timer, which stands
        long deadline = System.nanoTime() + 60_000_000_000L;
        while (shippedOf(db) == 0) {
            assertTrue(System.nanoTime() < deadline, "the first round ships m1");
            Thread.onSpinWait();
        }

        Answer unknown = send(key, "POST", "/admin/feed/nothing/skip", Optional.of(ops), null);
        assertEquals(List.of(404, "no-feed-stream"), List.of(unknown.status(), unknown.code()), unknown.body());
        Answer skip = send(key, "POST", "/admin/feed/history/skip", Optional.of(ops), null);
        assertEquals(List.of(409, "feed-state"), List.of(skip.status(), skip.code()), skip.body());
        assertTrue(skip.json().getString("error").contains("does not stand at"), skip.body());
        Answer rebuilt = send(key, "POST", "/admin/feed/history/rebuild", Optional.of(ops), null);
        assertEquals(200, rebuilt.status(), rebuilt.body());
        assertEquals("{\"stream\":\"history\",\"call\":\"rebuild\"}", rebuilt.body());

        Row audit = db.query("select actor, action, subject, detail->>'call' as call, via from audit").execute().await().iterator().next();
        assertEquals(List.of("ops", "feed.repair", "feed/history", "rebuild", "token"),
                List.of(audit.getString("actor"), audit.getString("action"), audit.getString("subject"), audit.getString("call"), audit.getString("via")));
        assertEquals(1L, db.query("select count(*) from audit").execute().await().iterator().next().getLong(0), "one row: the refused calls wrote none");
        assertEquals(0L, shippedOf(db));
        feed.stop().await();
    }

    static long shippedOf(Pool db) {
        var rows = db.query("select shipped from feed_streams").execute().await();
        return rows.size() == 0 ? 0 : rows.iterator().next().getLong(0);
    }
}
