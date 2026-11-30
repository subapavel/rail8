package dev.rail8.runtime.admin;

import dev.rail8.runtime.db.Migrations;
import dev.rail8.runtime.store.PgMessageList;
import dev.rail8.testkit.FakeRuntime;
import dev.rail8.testkit.SharedPostgres;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClientAgent;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.json.JsonObject;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnection;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The counts by status at their address {@code GET /admin/message-status-counts?from=&to=} over Postgres, through
 * {@link AdminPgFixture}: after a random history through the node's writers (deliveries, parks, an operator's cancels and
 * retries, sync runs whose step failed, messages left in the queue), each count equals the list filtered to its status over all
 * its pages, for the range, the flow, the key and the step, and {@code since} is null; the address refuses what the list refuses,
 * and the counts' older address {@code /admin/message-counts} is gone; a count Postgres ended is 503 {@code counts-ended}
 * with the count's statement timeout in seconds, and the pool's refusal 503 {@code pool-busy}.
 */
class MessageStatusCountsIT {

    static final Instant T0 = FakeRuntime.T0;
    static final String SYNC = MessageListIT.SYNC;
    static final String HOUR = "?from=" + T0 + "&to=" + T0.plus(Duration.ofHours(1));

    static Vertx vertx;
    static HttpClientAgent client;

    @TempDir Path tmp;
    SharedPostgres pg;   // a database for each case: the fixture's journal belongs to one
    Pool pool;
    AdminPgFixture node;

    @BeforeAll
    static void up() {
        vertx = Vertx.vertx();
        client = vertx.createHttpClient();
    }

    @AfterAll
    static void down() {
        client.close().await();
        vertx.close().await();
    }

    @BeforeEach
    void database() {
        pg = SharedPostgres.database();
        pg.start();
        Migrations.migrate(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
        pool = PgBuilder.pool().connectingTo(options()).with(new PoolOptions().setMaxSize(8)).using(vertx).build();
    }

    @AfterEach
    void stop() throws Exception {
        try {
            if (node != null) node.close();
        } finally {
            pool.close().await();
            pg.stop();
        }
    }

    @Test
    void afterARandomHistoryThroughTheWritersEachCountIsTheListFilteredToItsStatus() throws Exception {
        node = new AdminPgFixture(vertx, pool, client, tmp);
        Random random = new Random(529);
        for (int i = 0; i < 24; i++) {
            node.rt.clock().set(T0.plus(Duration.ofMinutes(1 + 2L * i)));
            switch (random.nextInt(5)) {
                case 0 -> node.delivered();
                case 1 -> node.parked();
                case 2 -> assertEquals(200, node.send(HttpMethod.POST, "/admin/dlq/" + node.parked() + "/cancel").status(), "fixture: the operator cancels it");
                case 3 -> {
                    assertEquals(202, node.retry(node.parked()).status(), "fixture: the operator retries it");
                    assertEquals(1, node.worker.poll().await(AdminPgFixture.BOUND.toMillis(), TimeUnit.MILLISECONDS), "fixture: its attempt 2 runs");
                }
                default -> MessageListIT.syncFailed(node, T0.plus(Duration.ofMinutes(1 + 2L * i)).plusSeconds(30));
            }
        }
        node.rt.clock().set(T0.plus(Duration.ofMinutes(55)));
        node.accepted();   // the last ones queued: nothing claims them
        node.accepted();
        MessageListIT.syncFailed(node, T0.plus(Duration.ofHours(2)));   // after the hour counted
        node.messages.flush().await();

        for (String narrowed : List.of("", "&flow=" + AdminPgFixture.FLOW, "&flow=" + SYNC, "&key=invoiceId:4711", "&step=send", "&step=probe",
                "&flow=" + AdminPgFixture.FLOW + "&step=probe", "&flow=shop/none", "&status=failed")) {
            JsonObject counts = send("/admin/message-status-counts" + HOUR + narrowed);
            assertEquals(Set.of("completed", "failed", "running", "cancelled", "since"), counts.fieldNames(), narrowed + ": " + counts);
            assertTrue(counts.containsKey("since") && counts.getValue("since") == null, "every number exact: " + counts);
            for (String status : List.of("completed", "failed", "running", "cancelled")) {
                assertEquals(listed(HOUR + narrowed.replaceFirst("&status=[a-z]+", "") + "&status=" + status), counts.getLong(status),
                        narrowed + ": as many " + status + " as the list shows over all its pages: " + counts);
            }
        }
        JsonObject all = send("/admin/message-status-counts" + HOUR);
        assertEquals(26L, all.getLong("completed") + all.getLong("failed") + all.getLong("running") + all.getLong("cancelled"),
                "every message of the hour, the one after it not");
        assertEquals(2L, all.getLong("running"), "the two queued");
    }

    @Test
    void theAddressRefusesWhatTheListRefusesAndCountsNothingForATextWithANul() throws Exception {
        node = new AdminPgFixture(vertx, pool, client, tmp);
        String counts = "/admin/message-status-counts";
        assertRefused(counts + "?from=" + T0, "to is required");
        assertRefused(counts, "from is required");
        assertRefused(counts + "?from=" + T0 + "&to=" + T0, "from must be before to");
        assertRefused(counts + "?from=" + T0 + "&to=" + T0.plus(Duration.ofDays(32)), "longer than 31 days");
        assertRefused(counts + "?from=" + T0 + "&to=tomorrow", "to must be an ISO-8601 instant");
        assertRefused(counts + HOUR + "&status=lost", "status must be");
        assertRefused(counts + HOUR + "&key=nocolon", "key must be name:value");
        JsonObject zeros = new JsonObject().put("completed", 0L).put("failed", 0L).put("running", 0L).put("cancelled", 0L).putNull("since");
        assertEquals(zeros, send(counts + HOUR + "&key=" + URLEncoder.encode("order:7:2", StandardCharsets.UTF_8)), "a key with a second colon: its value is 7:2");
        assertEquals(zeros, send(counts + HOUR + "&flow=shop%00orders"), "a text with a NUL: all zeros, as the list's empty page");
    }

    @Test
    void theOlderAddressOfTheCountsIsTheRoutersOwn404() throws Exception {
        node = new AdminPgFixture(vertx, pool, client, tmp);
        AdminPgFixture.Answer gone = node.send(HttpMethod.GET, "/admin/message-counts" + HOUR);
        assertEquals(404, gone.status(), gone.body().toString());
        assertEquals(new JsonObject().put("error", "no such route").put("code", "no-route").put("values", new JsonObject()), gone.json());
    }

    @Test
    void aCountPostgresEndedIs503CountsEndedWithTheTimeoutsSecondsAndThePoolsRefusal503PoolBusy() throws Exception {
        Pool counts = PgBuilder.pool().connectingTo(options()).with(new PoolOptions().setMaxSize(1)).using(vertx).build();
        node = new AdminPgFixture(vertx, pool, client, tmp, new PgMessageList(pool, counts, PgMessageList.COUNT_LIMIT, Duration.ofSeconds(1)));
        PgConnection locker = PgConnection.connect(vertx, options()).await();
        try {
            locker.query("begin").execute().await();
            locker.query("lock table messages in access exclusive mode").execute().await();
            AdminPgFixture.Answer ended = node.send(HttpMethod.GET, "/admin/message-status-counts" + HOUR);
            assertEquals(503, ended.status(), ended.body().toString());
            assertEquals(new JsonObject().put("error", "the database ended the count; the count's statement timeout is 1 s").put("code", "counts-ended")
                    .put("values", new JsonObject().put("seconds", 1)), ended.json());
            locker.query("rollback").execute().await();
            assertEquals(200, node.send(HttpMethod.GET, "/admin/message-status-counts" + HOUR).status(), "the next count answers");
        } finally {
            locker.close().await();
        }
        counts.close().await();
        AdminPgFixture.Answer busy = node.send(HttpMethod.GET, "/admin/message-status-counts" + HOUR);
        assertEquals(503, busy.status(), busy.body().toString());
        assertEquals("pool-busy", busy.json().getString("code"));
    }

    /** How many messages the list shows for {@code query} over all its pages. */
    long listed(String query) throws Exception {
        long n = 0;
        String after = null;
        do {
            JsonObject page = send("/admin/messages" + query + "&limit=7" + (after == null ? "" : "&after=" + URLEncoder.encode(after, StandardCharsets.UTF_8)));
            n += page.getJsonArray("items").size();
            after = page.getString("next");
        } while (after != null);
        return n;
    }

    void assertRefused(String path, String says) throws Exception {
        AdminPgFixture.Answer a = node.send(HttpMethod.GET, path);
        assertEquals(400, a.status(), path + ": " + a.body());
        assertTrue(a.json().getString("error").contains(says), path + ": " + a.body());
    }

    JsonObject send(String path) throws Exception {
        AdminPgFixture.Answer a = node.send(HttpMethod.GET, path);
        assertEquals(200, a.status(), path + ": " + a.body());
        return a.json();
    }

    PgConnectOptions options() {
        return new PgConnectOptions().setHost(pg.getHost()).setPort(pg.getMappedPort(5432)).setDatabase(pg.getDatabaseName())
                .setUser(pg.getUsername()).setPassword(pg.getPassword());
    }
}
