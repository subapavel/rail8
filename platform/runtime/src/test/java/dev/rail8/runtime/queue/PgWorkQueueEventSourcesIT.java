package dev.rail8.runtime.queue;

import dev.rail8.api.BlobKey;
import dev.rail8.core.audit.Actor;
import dev.rail8.core.queue.WorkQueue;
import dev.rail8.testkit.SharedPostgres;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P2-16b (D-121 (b) B4): what {@link PgWorkQueue} answers for the live sources of work events, read through its public methods.
 * (i) The fast path that takes nothing names the node of the key's next row — only when that row is neither held nor lost and
 * its body lies in another node's journal; a queue of any node takes it instead. (ii) {@link PgWorkQueue#releaseRow} answers the
 * released row's flow and body node. (iii) An enqueue copying a ref names the ref's node only when it is not the queue's own.
 * Rows are written by SQL (their body columns as an intake writes them), the queue being the node {@code node-a}'s.
 */
@Timeout(120)
class PgWorkQueueEventSourcesIT {

    static final SharedPostgres pg = SharedPostgres.database();
    static final Duration LEASE = Duration.ofSeconds(30);
    static final Actor BY = new Actor("ops", OptionalLong.empty(), "local", Optional.empty(), "10.0.0.7");
    static Vertx vertx;
    static Pool pool;
    static PgWorkQueue onA;

    @BeforeAll
    static void start() {
        pg.start();
        vertx = Vertx.vertx();
        pool = PgBuilder.pool().connectingTo(new PgConnectOptions().setHost(pg.getHost()).setPort(pg.getMappedPort(5432))
                .setDatabase(pg.getDatabaseName()).setUser(pg.getUsername()).setPassword(pg.getPassword()).setCachePreparedStatements(true))
                .with(new PoolOptions().setMaxSize(4)).using(vertx).build();
        dev.rail8.runtime.db.Migrations.migrate(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
        onA = new PgWorkQueue(pool, "node-a");
    }

    @AfterAll
    static void stop() { pool.close().await(); vertx.close().await(); pg.stop(); }

    @BeforeEach
    void clean() { pool.query("truncate work, body_refs, journal_segments, audit").execute().await(); }

    /** A plain row of flow {@code orders}, key {@code key}, its body on {@code bodyNode} (null: a pre-V12 row); answers its seq. */
    long row(String id, String key, String bodyNode) {
        return pool.preparedQuery("insert into work(id, flow, step, partition_key, body_node, body_segment, body_position, body_length)"
                + " values ($1, 'orders', 1, $2, $3, 1, 0, 10) returning seq").execute(Tuple.of(id, key, bodyNode)).await().iterator().next().getLong(0);
    }

    /** node-a claims the key's first row (its body on node-a) and completes it by the fast path: what the fast path answered. */
    WorkQueue.Completion completeFirst(PgWorkQueue queue) {
        List<WorkQueue.Item> taken = queue.claim("node-a", "orders", 1, LEASE).await();
        assertEquals(1, taken.size(), "fixture: node-a holds the first row");
        return queue.completeAndTakeNext(taken.get(0).seq(), taken.get(0).flow(), taken.get(0).partitionKey(), taken.get(0).attempts(), "node-a", LEASE).await();
    }

    @Test
    void aFastPathThatCannotTakeTheNextRowNamesItsNode() {
        row("m-1", "K", "node-a");
        row("m-2", "K", "node-b");
        WorkQueue.Completion c = completeFirst(onA);
        assertTrue(c.completed());
        assertEquals(Optional.empty(), c.next(), "m-2's body lies on node-b: node-a cannot take it");
        assertEquals(Optional.of("node-b"), c.nextNode(), "and names node-b, whose journal holds it");
    }

    /** A fast path that landed and named the node of the key's next row answers stale when sent again, and leaves that row as it is. */
    @Test
    void aLandedFastPathThatNamedANodeIsStaleWhenSentAgain() {
        row("m-1", "K", "node-a");
        long far = row("m-2", "K", "node-b");
        List<WorkQueue.Item> taken = onA.claim("node-a", "orders", 1, LEASE).await();
        WorkQueue.Item first = taken.get(0);
        assertEquals(Optional.of("node-b"), onA.completeAndTakeNext(first.seq(), "orders", "K", first.attempts(), "node-a", LEASE).await().nextNode(),
                "fixture: m-2 is node-b's");

        assertEquals(WorkQueue.Completion.STALE, onA.completeAndTakeNext(first.seq(), "orders", "K", first.attempts(), "node-a", LEASE).await(),
                "nothing was taken: nothing to answer again, and the node is not named again");
        Row m2 = pool.preparedQuery("select attempts, locked_by from work where seq = $1").execute(Tuple.of(far)).await().iterator().next();
        assertEquals(List.of(0, "none"), List.of(m2.getInteger("attempts"), java.util.Objects.requireNonNullElse(m2.getString("locked_by"), "none")),
                "m-2 untouched");
    }

    @Test
    void aHeldOrLostNextRowIsNamedForNobody() {
        row("m-1", "K", "node-a");
        long held = row("m-2", "K", "node-b");
        pool.preparedQuery("update work set held_at = now() where seq = $1").execute(Tuple.of(held)).await();
        assertEquals(Optional.empty(), completeFirst(onA).nextNode(), "a held next row is claimable nowhere: no node named");

        pool.query("truncate work").execute().await();
        row("m-3", "L", "node-a");
        long lost = row("m-4", "L", "node-b");
        pool.preparedQuery("update work set lost_at = now() where seq = $1").execute(Tuple.of(lost)).await();
        assertEquals(Optional.empty(), completeFirst(onA).nextNode(), "a lost next row is never claimed: no node named");
    }

    @Test
    void aKeyWithNothingLeftNamesNoNode() {
        row("m-1", "K", "node-a");
        row("m-x", "OTHER", "node-b");   // another key's row on node-b is not the key's next
        WorkQueue.Completion c = completeFirst(onA);
        assertEquals(new WorkQueue.Completion(true, Optional.empty()), c, "completed, nothing taken, no node named");
    }

    @Test
    void aNextRowTheQueueTakesNamesNoNode() {
        row("m-1", "K", "node-a");
        row("m-2", "K", null);   // a pre-V12 row: claimable by any node
        WorkQueue.Completion c = completeFirst(onA);
        assertEquals("m-2", c.next().orElseThrow().messageId(), "taken by the fast path");
        assertEquals(Optional.empty(), c.nextNode());

        pool.query("truncate work").execute().await();
        PgWorkQueue anyNode = new PgWorkQueue(pool);
        row("m-3", "L", "node-a");
        row("m-4", "L", "node-b");
        WorkQueue.Completion any = completeFirst(anyNode);
        assertEquals("m-4", any.next().orElseThrow().messageId(), "a queue of any node takes every body");
        assertEquals(Optional.empty(), any.nextNode());
    }

    /** node-a claims the key's first row and completes it plainly ({@code completeRow}): what it answered. */
    WorkQueue.Completion completeFirstPlainly(PgWorkQueue queue) {
        List<WorkQueue.Item> taken = queue.claim("node-a", "orders", 1, LEASE).await();
        assertEquals(1, taken.size(), "fixture: node-a holds the first row");
        return queue.completeRow(taken.get(0).seq(), taken.get(0).attempts()).await();
    }

    @Test
    void aPlainKeyedCompleteNamesTheNextRowsNodeOnlyWhenItLiesClaimableElsewhere() {
        row("m-1", "K", "node-a");
        row("m-2", "K", "node-b");
        assertEquals(new WorkQueue.Completion(true, Optional.empty(), Optional.of("node-b")), completeFirstPlainly(onA), "m-2 lies on node-b");

        pool.query("truncate work").execute().await();
        row("m-3", "L", "node-a");
        long held = row("m-4", "L", "node-b");
        pool.preparedQuery("update work set held_at = now() where seq = $1").execute(Tuple.of(held)).await();
        assertEquals(Optional.empty(), completeFirstPlainly(onA).nextNode(), "a held next row: no node");

        pool.query("truncate work").execute().await();
        row("m-5", "M", "node-a");
        long lost = row("m-6", "M", "node-b");
        pool.preparedQuery("update work set lost_at = now() where seq = $1").execute(Tuple.of(lost)).await();
        assertEquals(Optional.empty(), completeFirstPlainly(onA).nextNode(), "a lost next row: no node");

        pool.query("truncate work").execute().await();
        row("m-7", "N", "node-a");
        row("m-8", "N", "node-a");
        row("m-x", null, "node-b");
        assertEquals(Optional.empty(), completeFirstPlainly(onA).nextNode(), "the next row on node-a's own journal: no node");
    }

    @Test
    void aPlainCompleteOfAnUnkeyedOrStaleRowNamesNoNode() {
        row("m-1", null, "node-a");
        row("m-2", null, "node-b");
        List<WorkQueue.Item> taken = onA.claim("node-a", "orders", 1, LEASE).await();
        assertEquals(new WorkQueue.Completion(true, Optional.empty()), onA.completeRow(taken.get(0).seq(), taken.get(0).attempts()).await(),
                "unkeyed: completed, no node");
        assertEquals(WorkQueue.Completion.STALE, onA.completeRow(taken.get(0).seq(), taken.get(0).attempts()).await(), "completed once: stale");
    }

    /** An unkeyed plain complete stays one statement on the wire: the next-row read is for a keyed row only. */
    @Test
    void anUnkeyedPlainCompleteIsOneStatement() throws Exception {
        try (dev.rail8.runtime.journal.PgWire wire = new dev.rail8.runtime.journal.PgWire(pg.getHost(), pg.getMappedPort(5432))) {
            Pool relayed = PgBuilder.pool().connectingTo(new PgConnectOptions().setHost("127.0.0.1").setPort(wire.port()).setDatabase(pg.getDatabaseName())
                    .setUser(pg.getUsername()).setPassword(pg.getPassword())).with(new PoolOptions().setMaxSize(1)).using(vertx).build();
            try {
                PgWorkQueue q = new PgWorkQueue(relayed, "node-a");
                row("m-1", null, "node-a");
                row("m-2", "K", "node-a");
                row("m-3", "K", "node-b");
                List<WorkQueue.Item> taken = q.claim("node-a", "orders", 2, LEASE).await();
                assertEquals(2, taken.size(), "fixture: m-1 and m-2 held by node-a");
                int mark = wire.mark();
                assertTrue(q.completeRow(taken.get(0).seq(), taken.get(0).attempts()).await().completed());
                long unkeyed = wire.since(mark).stream().filter(s -> s.type() == 'E').count();
                mark = wire.mark();
                assertEquals(Optional.of("node-b"), q.completeRow(taken.get(1).seq(), taken.get(1).attempts()).await().nextNode());
                long keyed = wire.since(mark).stream().filter(s -> s.type() == 'E').count();
                assertEquals(1, unkeyed, "the unkeyed complete: its delete only");
                assertEquals(2, keyed, "the keyed one: its delete, then the next row's read");
            } finally {
                relayed.close().await();
            }
        }
    }

    /**
     * Review r1 V3 and V6: a keyed plain complete whose delete committed (autocommit) and whose next-row read is then refused by the
     * server (an ERROR in place of its answer, at the relay): the completion stands — completed, nothing taken, no node named — the
     * row is gone, and the failed read is logged once at WARNING (the reconciliation covers the event it could not name).
     */
    @Test
    void aPlainKeyedCompleteWhoseNextRowReadFailsAfterTheDeleteStandsAndWarnsOnce() throws Exception {
        java.util.logging.Logger queueLog = java.util.logging.Logger.getLogger(PgWorkQueue.class.getName());   // held: JUL keeps loggers weakly
        List<java.util.logging.LogRecord> warnings = new java.util.concurrent.CopyOnWriteArrayList<>();
        java.util.logging.Handler handler = new java.util.logging.Handler() {
            @Override public void publish(java.util.logging.LogRecord r) {
                if (r.getLevel() == java.util.logging.Level.WARNING) warnings.add(r);
            }
            @Override public void flush() { }
            @Override public void close() { }
        };
        queueLog.addHandler(handler);
        try (dev.rail8.runtime.journal.PgWire wire = new dev.rail8.runtime.journal.PgWire(pg.getHost(), pg.getMappedPort(5432))) {
            Pool relayed = PgBuilder.pool().connectingTo(new PgConnectOptions().setHost("127.0.0.1").setPort(wire.port()).setDatabase(pg.getDatabaseName())
                    .setUser(pg.getUsername()).setPassword(pg.getPassword())).with(new PoolOptions().setMaxSize(1)).using(vertx).build();
            try {
                PgWorkQueue q = new PgWorkQueue(relayed, "node-a");
                long first = row("m-1", "K", "node-a");
                row("m-2", "K", "node-b");   // a next row on node-b: the read would name node-b
                List<WorkQueue.Item> taken = q.claim("node-a", "orders", 1, LEASE).await();
                assertEquals(1, taken.size(), "fixture: node-a holds m-1");
                dev.rail8.runtime.journal.PgWire.ErrorReply refused = wire.errorReplyTo(
                        s -> s.sql() != null && s.sql().startsWith("select (select case when o.held_at"), "57014", "canceling statement due to user request");
                WorkQueue.Completion c = q.completeRow(taken.get(0).seq(), taken.get(0).attempts()).await(20, java.util.concurrent.TimeUnit.SECONDS);
                refused.awaitDone();   // witness: the next-row read was sent and refused
                assertEquals(new WorkQueue.Completion(true, Optional.empty(), Optional.empty()), c, "the committed delete stands; no node named");
                assertEquals(0L, pool.preparedQuery("select count(*) from work where seq = $1").execute(Tuple.of(first)).await().iterator().next().getLong(0),
                        "m-1's row is gone");
                assertEquals(1, warnings.size(), "the failed read logged once at WARNING: " + warnings.stream().map(java.util.logging.LogRecord::getMessage).toList());
            } finally {
                relayed.close().await();
            }
        } finally {
            queueLog.removeHandler(handler);
        }
    }

    @Test
    void aReleaseAnswersTheRowsFlowAndBodyNode() {
        long onB = row("m-1", null, "node-b");
        long preV12 = row("m-2", null, null);
        long queued = row("m-3", null, "node-b");
        pool.preparedQuery("update work set held_at = now(), locked_by = 'node-b', attempts = 2 where seq = any($1)")
                .execute(Tuple.of(new Long[] {onB, preV12})).await();

        assertEquals(Optional.of(new WorkQueue.Released(Optional.of("orders"), Optional.of("node-b"))), onA.releaseRow(onB, BY).await());
        assertEquals(Optional.of(new WorkQueue.Released(Optional.of("orders"), Optional.empty())), onA.releaseRow(preV12, BY).await(),
                "a pre-V12 row names no body node");
        assertEquals(Optional.empty(), onA.releaseRow(queued, BY).await(), "a row not held is not released");
        assertEquals(Optional.empty(), onA.releaseRow(onB, BY).await(), "nor one released already");
        assertFalse(onA.release(queued).await(), "release answers the same as a boolean");
    }

    /**
     * A release writes one audit row: who acted (its name, user id, way in and credential's id), the action {@code work.release},
     * the subject {@code work/<seq>}, and the detail with the flow, the message id, the key and the remote. A release of a row not
     * held writes none.
     */
    @Test
    void aReleaseIsAuditedWithItsCaller() {
        long held = row("m-1", "K", "node-b");
        long queued = row("m-2", null, "node-b");
        pool.preparedQuery("update work set held_at = now(), locked_by = 'node-b', attempts = 2 where seq = $1").execute(Tuple.of(held)).await();
        Actor alice = new Actor("alice", OptionalLong.of(7), "session", Optional.of("0123456789abcdef"), "10.0.0.7");

        assertTrue(onA.releaseRow(held, alice).await().isPresent(), "fixture: the held row is released");
        assertEquals(Optional.empty(), onA.releaseRow(queued, alice).await(), "fixture: a row not held is not released");

        List<List<Object>> audit = new java.util.ArrayList<>();
        for (Row r : pool.query("select actor, action, subject, detail, user_id, via, credential from audit").execute().await()) {
            audit.add(List.of(r.getString(0), r.getString(1), r.getString(2), new JsonObject(r.getValue(3).toString()), r.getLong(4), r.getString(5),
                    r.getString(6)));
        }
        assertEquals(List.of(List.of("alice", "work.release", "work/" + held,
                new JsonObject().put("flow", "orders").put("messageId", "m-1").put("partitionKey", "K").put("remote", "10.0.0.7"),
                7L, "session", "0123456789abcdef")), audit, "one row, of the release of the held row");
    }

    /** A kept ref of {@code id}'s step-0 body in {@code node}'s journal, with its segment row. */
    void keptOn(String id, String node) {
        pool.preparedQuery("insert into journal_segments(node, segment, copies) values ($1, 7, '{}') on conflict do nothing").execute(Tuple.of(node)).await();
        pool.preparedQuery("insert into body_refs(message_id, step, part, node, segment, position, length) values ($1, 0, 'body', $2, 7, 0, 10)")
                .execute(Tuple.of(id, node)).await();
    }

    @Test
    void anEnqueueCopyingARefNamesTheRefsNodeOnlyWhenItIsAnothers() {
        keptOn("src-b", "node-b");
        keptOn("src-a", "node-a");
        PgWorkQueue.Copied far = onA.enqueue(pool, "m-far", "orders", 1, null, BlobKey.body("src-b", 0), "node-a", LEASE).await();
        assertEquals(Optional.empty(), far.leased(), "a ref of node-b: a plain row");
        assertEquals(Optional.of("node-b"), far.elsewhere(), "and node-b named");
        PgWorkQueue.Copied near = onA.enqueue(pool, "m-near", "orders", 1, null, BlobKey.body("src-a", 0), "node-a", LEASE).await();
        assertTrue(near.leased().isPresent(), "a ref of its own node: written leased");
        assertEquals(Optional.empty(), near.elsewhere(), "and no node named");
        PgWorkQueue.Copied plainNear = onA.enqueue(pool, "m-plain", "orders", 1, null, BlobKey.body("src-a", 0), null, null).await();
        assertEquals(Optional.empty(), plainNear.leased(), "no holder: a plain row");
        assertEquals(Optional.empty(), plainNear.elsewhere(), "a plain row of its own node's ref names no node");
        PgWorkQueue.Copied anyNode = new PgWorkQueue(pool).enqueue(pool, "m-any", "orders", 1, null, BlobKey.body("src-a", 0), null, null).await();
        assertEquals(Optional.of("node-a"), anyNode.elsewhere(), "a queue of no node names the ref's node, whichever it is");
    }
}
