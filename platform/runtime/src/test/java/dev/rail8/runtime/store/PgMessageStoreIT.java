package dev.rail8.runtime.store;

import dev.rail8.api.BlobKey;
import dev.rail8.api.Envelope;
import dev.rail8.api.Hash;
import dev.rail8.api.Headers;
import dev.rail8.api.Key;
import dev.rail8.api.Keys;
import dev.rail8.api.Props;
import dev.rail8.core.batch.BatchingWriter;
import dev.rail8.core.batch.OverloadedException;
import dev.rail8.core.record.MessageStore;
import dev.rail8.core.record.Page;
import dev.rail8.core.record.Snapshot;
import dev.rail8.core.record.StepLog;
import dev.rail8.runtime.batch.PgBatchSink;
import dev.rail8.runtime.db.Migrations;
import dev.rail8.runtime.time.VertxTimer;
import dev.rail8.testkit.FakeClock;
import dev.rail8.testkit.FakeTimer;
import dev.rail8.testkit.SharedPostgres;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Transaction;
import io.vertx.sqlclient.Tuple;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The Postgres MessageStore (ARCHITECTURE §5, §7, §8): snapshots through the P0-06 batcher into `messages` and
 * `message_keys` (V1 + V2; V11 dropped `payloads`, the hash algorithm is a messages column, D-097), the timeline back by message
 * id, messages by business key — every field round-trips. A "plug" is an uncommitted messages row another session holds with
 * a snapshot's (id, step) of attempt 1 (V19's default): the snapshot's batch waits on it in ON CONFLICT (id, step, attempt) until that
 * session rolls back. FIX-175: a row is keyed by (id, step, attempt) — each attempt of a same-id rerun keeps its own rows.
 */
class PgMessageStoreIT {

    static final SharedPostgres pg = SharedPostgres.database();
    static Vertx vertx;
    static Pool pool;
    PgMessageStore store;

    @BeforeAll
    static void start() {
        pg.start();
        vertx = Vertx.vertx();
        PgConnectOptions connect = new PgConnectOptions().setHost(pg.getHost()).setPort(pg.getMappedPort(5432))
                .setDatabase(pg.getDatabaseName()).setUser(pg.getUsername()).setPassword(pg.getPassword()).setCachePreparedStatements(true);
        pool = PgBuilder.pool().connectingTo(connect).with(new PoolOptions().setMaxSize(8)).using(vertx).build();
        Migrations.Result r = Migrations.migrate(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
        assertEquals("52", r.schemaVersion(), "V2 adds the snapshot columns, V3 the DLQ columns, V4 the work attempts, V5 the key sequence (P1-09a), V6 bodies (P1-09h), V7 deployments (P1-09c3, D-070), V8 processed_ids (P2-02D, D-084), V9 deployment dependencies (P2-02b, D-087), V10 the retention indexes (P2-07, D-088), V11 payloads dropped (P2-07c, D-097), V12 the body journal (CORE-4c1, D-105), V13 the journal losses (CORE-4c3), V14 the node lease (P2-15a), V15 the work key index (P2-16a), V16 the audit table (FIX-141), V17 work.max_attempts (CORE-14b), V18 nodes.peer_address (CORE-5a), V19 messages.attempt (FIX-175), V20 work.stopped_at, V21 work.cancel_audit, V22 processed_ids dropped, V23 messages.log, V24 the index messages_flow_step, V25 the indexes messages_arrivals and audit_message_cancel, V26 deployments from git, V27 the pool's generation, V28 the marks of retired flows, V29 the users, sessions and login limits, V30 the named tokens and their ceiling, V31 what each node of the pool runs, V32 the devices of the login limit, V33 the secret store, V34 the store as the only source, V35 the configuration store, V36 what each node holds of the configuration, V37 the indexes of the counts by status, V38 the record of what runs per flow, V39 the stored bodies of the configuration are objects, V40 every row of the configuration is one the store reads, V41 the token of a deploy's write + V42 the exclusive right to receive on an input, V43 the rounds of an input, V44 the tag of the row a fast path took, V45 the names of the configuration's objects, V46 the phrases of failures, V47 the party in place of the partner, V48 the feed's transaction column and streams, V49 the end of what the feed shipped before a rebuild, V50 the step paths and their labels, V51 the installation's name");
    }

    @AfterAll
    static void stop() {
        pool.close().await();
        vertx.close().await();
        pg.stop();
    }

    @BeforeEach
    void open() {
        pool.query("truncate message_keys, messages, message_phrases").execute().await();
        store = new PgMessageStore(pool, new VertxTimer(vertx), new BatchingWriter.Options(100, Duration.ofMillis(10), 2, 1000));
    }

    @AfterEach
    void close() { store.close(); }

    static Snapshot snap(String id, int step, String name, Snapshot.Outcome outcome, Optional<String> error, Keys keys, Optional<BlobKey> bodyKey) {
        return new Snapshot(id, "invoice-sync", step, name, outcome, error, Instant.parse("2026-01-01T00:00:00.123456Z").plusSeconds(step), 1_500_000L * step,
                step == 2 ? Snapshot.CPU_UNKNOWN : 20_000L * step, Headers.empty().with("content-type", "application/xml").with("n", String.valueOf(step)),
                Props.empty().with(new Key<String>("PARTNER"), "domestic").with(new Key<Integer>("splitIndex"), step).with(new Key<Boolean>("flag"), true),
                keys, new Hash("sha256-64", -42L + step), 187 + step, bodyKey, Map.of("flow", "invoice-sync@0.1.0"));
    }

    @Test
    void everyFieldRoundTripsAndTheTimelineIsOrderedByStep() {
        Keys keys = Keys.empty().with("invoiceId", "4711");
        store.record(snap("m-1", 2, "route", Snapshot.Outcome.OK, Optional.empty(), keys, Optional.of(BlobKey.body("m-1", 0)))).await();
        store.record(snap("m-1", 0, "ingress", Snapshot.Outcome.OK, Optional.empty(), Keys.empty(), Optional.of(BlobKey.body("m-1", 0)))).await();
        store.record(snap("m-1", 1, "validate", Snapshot.Outcome.FAILED, Optional.of("validation failed: /Invoice/Id"), keys, Optional.empty())).await();
        List<Snapshot> t = store.timeline("m-1").await();
        assertEquals(List.of(0, 1, 2), t.stream().map(Snapshot::step).toList());
        assertEquals(snap("m-1", 0, "ingress", Snapshot.Outcome.OK, Optional.empty(), Keys.empty(), Optional.of(BlobKey.body("m-1", 0))), t.get(0));
        assertEquals(snap("m-1", 1, "validate", Snapshot.Outcome.FAILED, Optional.of("validation failed: /Invoice/Id"), keys, Optional.empty()), t.get(1), "metadata-only: no body key, hash and size kept; cpu unknown stays unknown");
        assertEquals(snap("m-1", 2, "route", Snapshot.Outcome.OK, Optional.empty(), keys, Optional.of(BlobKey.body("m-1", 0))), t.get(2));
        assertEquals(List.of(), store.timeline("nobody").await());
        assertEquals(List.of(new MessageStore.Found("m-1", "invoice-sync")), store.findByKey("invoiceId", "4711", Optional.empty(), Page.MAX_LIMIT).await().items(),
                "once, although two steps carry the key, with its flow");
        Snapshot odd = new Snapshot("m-odd", "f", 0, "ingress", Snapshot.Outcome.OK, Optional.empty(), Instant.EPOCH, 0, 0, Headers.empty(),
                Props.empty().with(new Key<Duration>("deadline"), Duration.ofSeconds(3)), Keys.empty(), new Hash("sha256-64", 1), 1, Optional.empty(), Map.of());
        store.record(odd).await();
        assertEquals("PT3S", store.timeline("m-odd").await().get(0).props().asMap().get("deadline"), "a prop that is not JSON-native is kept by its string form");
    }

    /** A failure's phrase as it is recorded: a stamped component phrase with a quote, a ref and a cause. */
    static final Map<String, Object> PHRASE = Map.of("namespace", "component", "scheme", "http", "code", "refused", "template", "{path} refused: {said}",
            "values", Map.of("path", "path", "said", Map.of("quote", "no"), "n", 3), "refs", Map.of("path", Map.of("kind", "setting", "key", "path")),
            "cause", Map.of("namespace", "component", "code", "auth", "template", "auth failed", "values", Map.of(), "refs", Map.of()));

    static Snapshot phrased(Snapshot s, Map<String, Object> phrase) {
        return new Snapshot(s.messageId(), s.flow(), s.step(), s.attempt(), s.stepPath(), s.outcome(), s.error(), s.startedAt(), s.wallNanos(),
                s.cpuNanos(), s.headers(), s.props(), s.keys(), s.bodyHash(), s.bodySize(), s.bodyKey(), s.versions(), s.log(), phrase);
    }

    @Test
    void aFailedRowsPhraseRoundTripsBesideItAndARowWithoutOneHasNoneAndNoPhraseRow() {
        Snapshot failed = phrased(snap("m-p", 1, "send", Snapshot.Outcome.FAILED, Optional.of("refused"), Keys.empty(), Optional.empty()), PHRASE);
        store.record(snap("m-p", 0, "ingress", Snapshot.Outcome.OK, Optional.empty(), Keys.empty(), Optional.empty()));
        store.record(failed);
        store.record(withAttempt(snap("m-p", 1, "send", Snapshot.Outcome.FAILED, Optional.of("boom"), Keys.empty(), Optional.empty()), 2)).await();
        List<Snapshot> t = store.timeline("m-p").await();
        assertEquals(List.of(Map.of(), PHRASE, Map.of()), t.stream().map(Snapshot::phrase).toList(), "attempt 1's failure has its phrase; ingress and attempt 2 none");
        assertEquals(failed, t.get(1));
        assertEquals(1L, pool.query("select count(*) from message_phrases").execute().await().iterator().next().getLong(0), "one row, for the phrased failure only");
    }

    @Test
    void aTimelineWithoutAFailedRowNeverReadsThePhrasesAndAPhraseBesideARowThatDidNotFailOrNotAnObjectIsLeftOut() {
        store.record(snap("m-ok", 0, "ingress", Snapshot.Outcome.OK, Optional.empty(), Keys.empty(), Optional.empty()));
        store.record(snap("m-f", 0, "ingress", Snapshot.Outcome.OK, Optional.empty(), Keys.empty(), Optional.empty()));
        store.record(phrased(snap("m-f", 1, "send", Snapshot.Outcome.FAILED, Optional.of("refused"), Keys.empty(), Optional.empty()), PHRASE));
        store.record(snap("m-g", 1, "send", Snapshot.Outcome.FAILED, Optional.of("boom"), Keys.empty(), Optional.empty())).await();
        pool.query("insert into message_phrases(id, step, attempt, phrase) values ('m-ok', 0, 1, '{\"namespace\":\"platform\"}'),"
                + " ('m-f', 0, 1, '{\"namespace\":\"platform\"}'), ('m-g', 1, 1, '[1]')")
                .execute().await();
        assertEquals(List.of(Map.of()), store.timeline("m-ok").await().stream().map(Snapshot::phrase).toList(), "a row that did not fail has none");
        assertEquals(List.of(Map.of(), PHRASE), store.timeline("m-f").await().stream().map(Snapshot::phrase).toList());
        assertEquals(List.of(Map.of()), store.timeline("m-g").await().stream().map(Snapshot::phrase).toList(), "a phrase that is not an object");
        pool.query("alter table message_phrases rename to message_phrases_away").execute().await();
        try {
            assertEquals(1, store.timeline("m-ok").await().size(), "no failed row: the phrases are not read");
            assertThrows(Exception.class, () -> store.timeline("m-f").await(), "a failed row: they are");
        } finally {
            pool.query("alter table message_phrases_away rename to message_phrases").execute().await();
        }
    }

    @Test
    void aBatchWithoutAPhraseSendsTodaysStatementsOnlyAndOneWithAPhraseOneMore() {
        Snapshot ok = snap("m-s", 0, "ingress", Snapshot.Outcome.OK, Optional.empty(), Keys.empty(), Optional.empty());
        Snapshot plain = snap("m-s", 1, "send", Snapshot.Outcome.FAILED, Optional.of("boom"), Keys.empty(), Optional.empty());
        PgBatchSink<Snapshot> sink = new PgBatchSink<>(pool, PgMessageStore.STATEMENTS);
        List<String> today = sink.statements(List.of(ok, plain)).stream().map(PgBatchSink.Statement::sql).toList();
        assertEquals(2, today.size());
        assertTrue(today.get(0).contains("insert into messages(") && today.get(1).contains("insert into message_keys("), today.toString());
        List<String> phrased = sink.statements(List.of(ok, phrased(plain, PHRASE))).stream().map(PgBatchSink.Statement::sql).toList();
        assertEquals(today, phrased.subList(0, 2));
        assertTrue(phrased.get(2).startsWith("insert into message_phrases("), phrased.toString());
    }

    @Test
    void theLinesAStepLoggedRoundTripAndAStepThatLoggedNoneHasANullLog() {
        Snapshot s = snap("m-log", 1, "sign", Snapshot.Outcome.OK, Optional.empty(), Keys.empty(), Optional.empty());
        StepLog log = new StepLog(List.of(
                new StepLog.Line(Instant.parse("2026-01-01T00:00:01.123456789Z"), System.Logger.Level.INFO, "partner.client", "signed 18 bytes for Zürich", Optional.empty()),
                new StepLog.Line(Instant.parse("2026-01-01T00:00:01.2Z"), System.Logger.Level.WARNING, "partner.client", "the partner said \"no\"",
                        Optional.of("java.lang.IllegalStateException: 503 from partner"))), 3);
        store.record(new Snapshot(s.messageId(), s.flow(), s.step(), s.attempt(), s.stepPath(), s.outcome(), s.error(), s.startedAt(), s.wallNanos(),
                s.cpuNanos(), s.headers(), s.props(), s.keys(), s.bodyHash(), s.bodySize(), s.bodyKey(), s.versions(), log)).await();
        store.record(snap("m-log", 0, "ingress", Snapshot.Outcome.OK, Optional.empty(), Keys.empty(), Optional.empty())).await();
        List<Snapshot> t = store.timeline("m-log").await();
        assertEquals(StepLog.EMPTY, t.get(0).log());
        assertEquals(log, t.get(1).log());
        assertEquals(1L, pool.query("select count(*) from messages where id = 'm-log' and step = 0 and log is null").execute().await().iterator().next().getLong(0),
                "no line logged: the column is null");
    }

    @Test
    void oneAndSeveralWinningTokensResolveFromTheSameTimeline() {
        String id = "linked-records";
        store.record(snap(id, 0, "arrival", Snapshot.Outcome.OK, Optional.empty(), Keys.empty(), Optional.empty())
                .withVisitId(Optional.of("arrival-winner"))).await();
        store.record(snap(id, 1, "map", Snapshot.Outcome.OK, Optional.empty(), Keys.empty(), Optional.empty())
                .withVisitId(Optional.of("step-winner"))).await();
        pool.preparedQuery("""
                insert into trace_visits(id,execution,flow,message_id,ordinal,step,path,kind,started_at,duration_ns,outcome,discarded)
                values ('arrival-winner',null,'invoice-sync',$1,0,0,'arrival','arrival',now(),0,'ingress',false),
                       ('step-winner','run','invoice-sync',$1,1,1,'map','map',now(),1,'forwarded',false)
                """).execute(Tuple.of(id)).await();
        var catalog = new PgVisits(pool, null, null, Map.of());
        assertEquals(Map.of("step-winner", "run"), catalog.linked(id, List.of("step-winner")));
        assertEquals(Map.of("arrival-winner", "arrival", "step-winner", "run"), catalog.linked(id, List.of("arrival-winner", "step-winner")));
    }

    @Test
    void aWinningLegacyRowKeepsItsOwnIdentityWhenAnotherWriterOffersTheSameStep() {
        pool.query("""
                insert into messages(id,step,flow,step_path,outcome,body_hash,body_size,attempt)
                values ('same-row',1,'invoice-sync','older','ok',decode('0000000000000001','hex'),2,1)
                """).execute().await();
        var newer = snap("same-row", 1, "newer", Snapshot.Outcome.OK, Optional.empty(), Keys.empty(), Optional.empty())
                .withVisitId(Optional.of("new-visit"));
        store.record(newer).await();
        assertEquals("older", store.timeline("same-row").await().getFirst().stepPath());
        assertTrue(store.timeline("same-row").await().getFirst().visitId().isEmpty());
        var next = withAttempt(newer, 2).withVisitId(Optional.of("next-attempt"));
        store.record(next).await();
        assertEquals(List.of(Optional.empty(), Optional.of("next-attempt")), store.timeline("same-row").await().stream().map(Snapshot::visitId).toList());
    }

    @Test
    void aBatchCarriesManyMessagesAndDuplicatesAreIgnored() {
        List<io.vertx.core.Future<Void>> saves = new java.util.ArrayList<>();
        for (int i = 0; i < 50; i++) {
            saves.add(store.record(snap("m-" + i, 0, "ingress", Snapshot.Outcome.OK, Optional.empty(), Keys.empty().with("invoiceId", "4711").with("orderNo", "o-" + i), Optional.of(BlobKey.body("m-" + i, 0)))));
            saves.add(store.record(snap("m-" + i, 1, "to", Snapshot.Outcome.FILTERED, Optional.empty(), Keys.empty(), Optional.empty())));
        }
        store.flush().await();   // batches commit concurrently (D-044): only a committed row is deterministically "first"
        saves.add(store.record(snap("m-7", 1, "to-again", Snapshot.Outcome.OK, Optional.empty(), Keys.empty(), Optional.empty())));
        // FIX-175 (P2) changed this expectation: the row is keyed by (id, step, attempt), so a duplicate is one of the same attempt
        // (still ignored) while the same (id, step) of another attempt — a rerun's — is a row of its own (first-wins per (id, step) before)
        saves.add(store.record(withAttempt(snap("m-7", 1, "to-2", Snapshot.Outcome.OK, Optional.empty(), Keys.empty(), Optional.empty()), 2)));
        store.flush().await();
        assertTrue(saves.stream().allMatch(io.vertx.core.Future::succeeded));
        assertEquals(List.of("1 0 ingress", "1 1 to", "2 1 to-2"), rows(store.timeline("m-7").await()),
                "a duplicate (id, step, attempt) after the committed row is ignored (ON CONFLICT DO NOTHING); attempt 2's step 1 is kept");
        assertEquals(50, store.findByKey("invoiceId", "4711", Optional.empty(), Page.MAX_LIMIT).await().items().size());
        assertEquals(List.of(new MessageStore.Found("m-9", "invoice-sync")), store.findByKey("orderNo", "o-9", Optional.empty(), Page.MAX_LIMIT).await().items());
        long rows = pool.query("select count(*) from messages").execute().await().iterator().next().getLong(0);
        assertEquals(101, rows, "100 first-attempt rows and m-7's attempt-2 row");
        assertEquals(0, store.failed(), "no commit failed");
    }

    /** {@code s} as a rerun's row: its props carry {@link Envelope#ATTEMPT} {@code attempt} and its body key the attempt's suffix (Envelope#nextKey). */
    static Snapshot withAttempt(Snapshot s, int attempt) {
        return new Snapshot(s.messageId(), s.flow(), s.step(), s.stepPath(), s.outcome(), s.error(), s.startedAt(), s.wallNanos(), s.cpuNanos(), s.headers(),
                s.props().with(Envelope.ATTEMPT, attempt), s.keys(), s.bodyHash(), s.bodySize(),
                s.bodyKey().map(k -> new BlobKey(k.messageId(), k.step(), k.part() + "~" + attempt)), s.versions());
    }

    /** Each row as {@code "<attempt> <step> <name>"}. */
    static List<String> rows(List<Snapshot> timeline) {
        return timeline.stream().map(s -> s.attempt() + " " + s.step() + " " + s.stepPath()).toList();
    }

    /**
     * FIX-175 A4 (P2, P3): the same (id, step) of another attempt is a row of its own, every field and its attempt round-trip, and the
     * timeline lists the rows by attempt, then step, whatever order they were recorded in. A row of an attempt recorded twice keeps
     * its first (ON CONFLICT (id, step, attempt) DO NOTHING) — for a rerun's attempt as for the first.
     */
    @Test
    void theSameStepOfAnotherAttemptIsKeptAndADuplicateOfTheSameAttemptIsIgnored() {
        Keys keys = Keys.empty().with("invoiceId", "4711");
        Snapshot ingress = snap("m-1", 0, "ingress", Snapshot.Outcome.OK, Optional.empty(), Keys.empty(), Optional.of(BlobKey.body("m-1", 0)));
        Snapshot failed1 = snap("m-1", 1, "partner", Snapshot.Outcome.FAILED, Optional.of("503 from partner"), keys, Optional.of(BlobKey.body("m-1", 0)));
        Snapshot failed2 = withAttempt(snap("m-1", 1, "partner", Snapshot.Outcome.FAILED, Optional.of("503 again"), keys, Optional.of(BlobKey.body("m-1", 1))), 2);
        Snapshot ok3 = withAttempt(snap("m-1", 1, "partner", Snapshot.Outcome.OK, Optional.empty(), keys, Optional.of(BlobKey.body("m-1", 1))), 3);
        store.record(ok3).await();
        store.record(failed2).await();
        store.record(ingress).await();
        store.record(failed1).await();
        store.flush().await();
        store.record(withAttempt(snap("m-1", 1, "partner-again", Snapshot.Outcome.OK, Optional.empty(), keys, Optional.empty()), 2)).await();
        store.record(snap("m-1", 1, "partner-again", Snapshot.Outcome.OK, Optional.empty(), keys, Optional.empty())).await();
        store.flush().await();

        List<Snapshot> t = store.timeline("m-1").await();
        assertEquals(List.of("1 0 ingress", "1 1 partner", "2 1 partner", "3 1 partner"), rows(t), "by attempt, then step; the duplicates of attempts 1 and 2 ignored");
        assertEquals(List.of(ingress, failed1, failed2, ok3), t, "every field round-trips, each attempt's own outcome, error and body key");
        assertEquals(List.of(1, 1, 2, 3), t.stream().map(Snapshot::attempt).toList());
        assertEquals(List.of(new MessageStore.Found("m-1", "invoice-sync")), store.findByKey("invoiceId", "4711", Optional.empty(), Page.MAX_LIMIT).await().items(),
                "still found once by its key");
        assertEquals(4L, count("messages"));
        assertEquals(0, store.failed(), "no commit failed: a rerun's row is no conflict");
    }

    /**
     * FIX-175 (P3, implementer's case): the timeline is by attempt first — attempt 1's later steps come before attempt 2's earlier
     * ones — whatever order the rows were recorded in; a step order would list "2 1" before "1 2".
     */
    @Test
    void theTimelineListsAnEarlierAttemptsLaterStepsBeforeALaterAttemptsEarlierStep() {
        store.record(withAttempt(snap("m-1", 1, "validate", Snapshot.Outcome.OK, Optional.empty(), Keys.empty(), Optional.of(BlobKey.body("m-1", 1))), 2)).await();
        store.record(snap("m-1", 2, "partner", Snapshot.Outcome.FAILED, Optional.of("503"), Keys.empty(), Optional.empty())).await();
        store.record(withAttempt(snap("m-1", 2, "partner", Snapshot.Outcome.OK, Optional.empty(), Keys.empty(), Optional.empty()), 2)).await();
        store.record(snap("m-1", 1, "validate", Snapshot.Outcome.OK, Optional.empty(), Keys.empty(), Optional.of(BlobKey.body("m-1", 1)))).await();
        store.flush().await();
        assertEquals(List.of("1 1 validate", "1 2 partner", "2 1 validate", "2 2 partner"), rows(store.timeline("m-1").await()));
        assertEquals(List.of(Snapshot.Outcome.FAILED, Snapshot.Outcome.OK), store.timeline("m-1").await().stream().filter(s -> s.step() == 2).map(Snapshot::outcome).toList(),
                "each attempt's own outcome");
    }

    /**
     * FIX-175 r2 (R3): a stored row reads with its column's attempt, never its props': a row whose props {@code attempt} is not an int
     * ("x", written before FIX-47's write-side refusal) still reads — its props as stored — and a row whose props say 5 while the
     * column says 1 reads as attempt 1. The timeline orders them by the column.
     */
    @Test
    void aStoredRowReadsWithItsColumnsAttemptWhateverItsPropsSay() {
        String insert = "insert into messages(id, step, flow, step_path, outcome, props, body_hash, body_size, attempt) values ('m-x', $1, 'invoice-sync', $2, 'ok', $3::jsonb, "
                + "'\\x0000000000000001'::bytea, 1, $4)";
        pool.preparedQuery(insert).execute(Tuple.of(1, "props-x", new io.vertx.core.json.JsonObject().put("attempt", "x"), 2)).await();
        pool.preparedQuery(insert).execute(Tuple.of(2, "props-5", new io.vertx.core.json.JsonObject().put("attempt", 5), 1)).await();

        List<Snapshot> t = store.timeline("m-x").await();

        assertEquals(List.of("1 2 props-5", "2 1 props-x"), rows(t), "each row's attempt is its column's; ordered by it");
        assertEquals("x", t.get(1).props().asMap().get("attempt"), "the props as stored");
        assertEquals(5, t.get(0).props().asMap().get("attempt"));
    }

    @Test
    void closeDrainsWhatIsQueuedAndAFailedCommitIsCounted() {
        io.vertx.core.Future<Void> queued = store.record(snap("m-x", 0, "ingress", Snapshot.Outcome.OK, Optional.empty(), Keys.empty(), Optional.empty()));
        store.close();
        assertTrue(queued.succeeded(), "close flushes");
        assertEquals(1, store.timeline("m-x").await().size());
        store = new PgMessageStore(pool, new VertxTimer(vertx), new BatchingWriter.Options(100, Duration.ofMillis(10), 2, 1000));
        pool.query("alter table messages add constraint no_m_bad check (id <> 'm-bad')").execute().await();
        try {
            io.vertx.core.Future<Void> bad = store.record(snap("m-bad", 0, "ingress", Snapshot.Outcome.OK, Optional.empty(), Keys.empty(), Optional.empty()));
            store.flush().otherwiseEmpty().await();   // the flush reports the failure too; the snapshot's own future is what the test checks
            assertTrue(bad.failed());
            assertTrue(bad.cause().getMessage().contains("no_m_bad"), bad.cause().getMessage());
            assertEquals(1, store.failed(), "the message path does not await the write; the counter is what monitoring sees");
        } finally {
            pool.query("alter table messages drop constraint no_m_bad").execute().await();
        }
    }

    // --- D-057 (a): key search paged by the V5 key sequence

    static Snapshot keyed(String id, int step, String value) {
        return snap(id, step, "s" + step, Snapshot.Outcome.OK, Optional.empty(), Keys.empty().with("invoiceId", value), Optional.empty());
    }

    /** One page of the key search for {@code invoiceId=value}, with the ids of the messages it found. */
    Page<String> page(String value, Optional<String> after, int limit) {
        Page<MessageStore.Found> found = store.findByKey("invoiceId", value, after, limit).await();
        return new Page<>(found.items().stream().map(MessageStore.Found::id).toList(), found.next());
    }

    @Test
    void aMessageRecordedAtManyStepsIsFoundOnce() {
        for (int step = 0; step < 5; step++) store.record(keyed("m-1", step, "4711")).await();   // one transaction per step: a key row each before V5
        store.record(keyed("m-2", 1, "4711")).await();
        store.record(keyed("m-1", 7, "4711")).await();
        assertEquals(List.of("m-1", "m-2"), page("4711", Optional.empty(), Page.MAX_LIMIT).items(), "once each, in the order each first carried the key");
        Page<String> first = page("4711", Optional.empty(), 1);
        assertEquals(List.of("m-1"), first.items());
        Page<String> second = page("4711", first.next(), 1);
        assertEquals(List.of("m-2"), second.items(), "m-1's later steps do not come back on a later page");
        assertEquals(Optional.empty(), second.next());
        long rows = pool.query("select count(*) from message_keys where name = 'invoiceId' and value = '4711'").execute().await().iterator().next().getLong(0);
        assertEquals(2, rows, "one key row per (name, value, message): later steps insert nothing (unique, on conflict do nothing)");
    }

    @Test
    void theLastPageHasNoNextCursor() {
        for (String id : List.of("m-1", "m-2", "m-3")) store.record(keyed(id, 0, "4711")).await();
        Page<String> exact = page("4711", Optional.empty(), 3);
        assertEquals(List.of("m-1", "m-2", "m-3"), exact.items());
        assertEquals(Optional.empty(), exact.next(), "exactly limit items left: limit + 1 fetch, no empty page after");
        assertEquals(Optional.empty(), page("4711", Optional.empty(), 4).next());
        Page<String> first = page("4711", Optional.empty(), 2);
        assertEquals(List.of("m-1", "m-2"), first.items());
        assertTrue(first.next().isPresent(), "a third item exists");
        Page<String> last = page("4711", first.next(), 2);
        assertEquals(List.of("m-3"), last.items());
        assertEquals(Optional.empty(), last.next());
        Page<String> none = page("0", Optional.empty(), 2);
        assertEquals(List.of(), none.items());
        assertEquals(Optional.empty(), none.next());
    }

    @Test
    void aGarbledCursorOrLimitOutsideOneToFiveHundredIsRefused() {
        store.record(keyed("m-1", 0, "4711")).await();
        store.record(keyed("m-2", 0, "4711")).await();
        for (int limit : new int[] {0, -1, Page.MAX_LIMIT + 1, Integer.MIN_VALUE}) refused(() -> page("4711", Optional.empty(), limit), "limit " + limit);
        String notACursor = Base64.getUrlEncoder().withoutPadding().encodeToString("x".getBytes(StandardCharsets.UTF_8));
        for (String cursor : List.of("!!!", notACursor)) refused(() -> page("4711", Optional.of(cursor), 1), "cursor " + cursor);
        assertEquals(List.of("m-1"), page("4711", Optional.empty(), 1).items(), "1 is a limit");
        assertEquals(List.of("m-1", "m-2"), page("4711", Optional.empty(), Page.MAX_LIMIT).items(), "500 is a limit");
    }

    /** Refused with IllegalArgumentException (the admin API's 400), thrown at the call or as the failed future's cause. */
    static void refused(org.junit.jupiter.api.function.Executable call, String what) {
        Throwable t = assertThrows(Throwable.class, call, what + " is refused");
        assertInstanceOf(IllegalArgumentException.class, t, what + ": " + t);
    }

    /**
     * D-044's deadlock rule for V5's unique (name, value, message_id): two batches carrying the same keys in opposite orders.
     * A held transaction stages the interleaving that deadlocks unsorted inserts: it holds the plug batch (so the next batches
     * form whole) and one key row in the middle of both batches; batch A waits there, batch B behind it. The holder rolls back;
     * with every batch's keys inserted in one order, A finishes and B's rows are no-ops — unsorted, A and B wait on each other.
     */
    @Test
    void concurrentBatchesSharingKeysDoNotDeadlock() throws Exception {
        int n = 200;
        store.close();
        store = new PgMessageStore(pool, new VertxTimer(vertx), new BatchingWriter.Options(n, Duration.ofHours(1), 3, 4 * n));
        Buffer plugHash = Buffer.buffer(ByteBuffer.allocate(Long.BYTES).putLong(999L).array());
        SqlConnection holder = pool.getConnection().await();
        Transaction held = holder.begin().await();
        List<Future<Void>> saves = new ArrayList<>();
        try {
            plugRow(holder, "plug", plugHash);
            holder.query("insert into message_keys(name, value, message_id, step) values ('invoiceId', '4711', '" + id(n / 2) + "', 9)").execute().await();
            Snapshot plug = new Snapshot("plug", "invoice-sync", 0, "ingress", Snapshot.Outcome.OK, Optional.empty(), Instant.EPOCH, 0, 0, Headers.empty(), Props.empty(),
                    Keys.empty(), new Hash("sha256-64", 999L), 1, Optional.empty(), Map.of());
            saves.add(store.record(plug));
            until(() -> lockWaiters() == 1, "the plug batch waits on the held plug row");
            for (int i = 1; i <= n; i++) saves.add(store.record(keyed(id(i), 0, "4711")));
            until(() -> lockWaiters() == 2, "batch A (" + n + " snapshots, keys ascending) waits on the held key row " + id(n / 2));
            for (int i = n; i >= 1; i--) saves.add(store.record(keyed(id(i), 1, "4711")));
            until(() -> lockWaiters() == 3, "batch B (" + n + " snapshots, keys descending) waits too");
        } finally {
            held.rollback().await();
            holder.close().await();
        }
        Future.join(new ArrayList<>(saves)).otherwiseEmpty().await(60, TimeUnit.SECONDS);
        for (Future<Void> save : saves) {
            if (save.failed()) fail("a batch failed: " + save.cause());
        }
        assertEquals(0, store.failed(), "no commit failed");
        List<String> expected = new ArrayList<>();
        for (int i = 1; i <= n; i++) expected.add(id(i));
        List<String> found = page("4711", Optional.empty(), Page.MAX_LIMIT).items();
        assertEquals(expected, found, "each message once");
        assertEquals(n, new HashSet<>(found).size());
        long rows = pool.query("select count(*) from message_keys").execute().await().iterator().next().getLong(0);
        assertEquals(n, rows, "B's rows were no-ops");
    }

    /**
     * Within one batch a message carries the same key at several steps: the one key row keeps the lowest step, as if the
     * steps had been written one by one (the first wins). A held plug batch makes the two snapshots form one batch, the
     * later step first; the row's step is what the table shows.
     */
    @Test
    void aBatchCarryingAKeyAtSeveralStepsKeepsTheFirstStepsRow() throws Exception {
        store.close();
        store = new PgMessageStore(pool, new VertxTimer(vertx), new BatchingWriter.Options(2, Duration.ofHours(1), 2, 10));
        Buffer plugHash = Buffer.buffer(ByteBuffer.allocate(Long.BYTES).putLong(998L).array());
        SqlConnection holder = pool.getConnection().await();
        Transaction held = holder.begin().await();
        Future<Void> plugged;
        try {
            plugRow(holder, "plug", plugHash);
            plugged = store.record(new Snapshot("plug", "invoice-sync", 0, "ingress", Snapshot.Outcome.OK, Optional.empty(), Instant.EPOCH, 0, 0, Headers.empty(),
                    Props.empty(), Keys.empty(), new Hash("sha256-64", 998L), 1, Optional.empty(), Map.of()));
            until(() -> lockWaiters() == 1, "the plug batch waits on the held plug row");
            Future<Void> later = store.record(keyed("m-1", 3, "4711"));
            Future<Void> earlier = store.record(keyed("m-1", 1, "4711"));
            Future.all(later, earlier).await(20, TimeUnit.SECONDS);   // one batch of two, committed while the plug still waits
            assertEquals(1, lockWaiters(), "the plug is still held: the two snapshots went in a batch of their own");
        } finally {
            held.rollback().await();
            holder.close().await();
        }
        plugged.await(20, TimeUnit.SECONDS);
        List<Integer> steps = new ArrayList<>();
        for (io.vertx.sqlclient.Row r : pool.query("select step from message_keys where message_id = 'm-1'").execute().await()) steps.add(r.getInteger(0));
        assertEquals(List.of(1), steps, "one key row, at the lowest step of the batch");
        assertEquals(List.of(1, 3), store.timeline("m-1").await().stream().map(Snapshot::step).toList());
        assertEquals(List.of("m-1"), page("4711", Optional.empty(), Page.MAX_LIMIT).items());
    }

    /**
     * FIX-66 (F-13, D-071): a writer of one commit in flight and a backlog of two, its first commit held on a plug row
     * another session keeps uncommitted. 50 concurrent {@code recordWaiting} calls overflow the backlog: none fails while the
     * commit is held, and once it is let go every row lands and nothing is counted failed. {@code record} past the full backlog
     * still fails at once with {@link OverloadedException} and is counted; a waiting row whose commit fails is counted as well.
     */
    @Test
    void recordWaitingPastTheBacklogLandsEveryRow() throws Throwable {
        store.close();
        store = new PgMessageStore(pool, new VertxTimer(vertx), new BatchingWriter.Options(2, Duration.ZERO, 1, 2, Duration.ofMinutes(1)));
        List<Future<Void>> waited = new CopyOnWriteArrayList<>();
        Future<Void> plugged = held(997L, () -> {
            List<Thread> callers = new ArrayList<>();
            for (int i = 1; i <= 50; i++) {
                Snapshot s = snap(String.format("w-%03d", i), 0, "ingress", Snapshot.Outcome.OK, Optional.empty(), Keys.empty(), Optional.empty());
                callers.add(Thread.ofVirtual().start(() -> waited.add(store.recordWaiting(s))));
            }
            for (Thread t : callers) {
                if (!t.join(Duration.ofSeconds(20))) fail("recordWaiting did not return: " + List.of(t.getStackTrace()));
            }
            assertEquals(50, waited.size());
            assertEquals(List.of(), waited.stream().filter(Future::failed).map(f -> String.valueOf(f.cause())).toList(),
                    "48 rows find the backlog full while the commit is held: they wait, none fails");
            assertEquals(0, store.failed(), "nothing counted failed while they wait");
            assertTrue(waited.stream().noneMatch(Future::isComplete), "nothing can commit while the only commit is held");
        });
        plugged.await(20, TimeUnit.SECONDS);
        Future.join(new ArrayList<>(waited)).otherwiseEmpty().await(60, TimeUnit.SECONDS);
        assertEquals(List.of(), waited.stream().filter(f -> !f.succeeded()).map(String::valueOf).toList(), "every waiting row landed");
        assertEquals(51, count("messages"), "the plug and the 50 rows");
        for (int i = 1; i <= 50; i++) assertEquals(1, store.timeline(String.format("w-%03d", i)).await().size(), "w-" + i);
        assertEquals(0, store.failed(), "no row was given up");

        List<Future<Void>> queued = new ArrayList<>();
        java.util.concurrent.atomic.AtomicReference<Future<Void>> overflow = new java.util.concurrent.atomic.AtomicReference<>();
        Future<Void> plugged2 = held(996L, () -> {
            queued.add(store.record(snap("r-1", 0, "ingress", Snapshot.Outcome.OK, Optional.empty(), Keys.empty(), Optional.empty())));
            queued.add(store.record(snap("r-2", 0, "ingress", Snapshot.Outcome.OK, Optional.empty(), Keys.empty(), Optional.empty())));
            assertTrue(queued.stream().noneMatch(Future::isComplete), "fixture: the backlog of two is full");
            overflow.set(store.record(snap("r-3", 0, "ingress", Snapshot.Outcome.OK, Optional.empty(), Keys.empty(), Optional.empty())));
            assertTrue(overflow.get().isComplete(), "record past the full backlog never waits");
            assertInstanceOf(OverloadedException.class, overflow.get().cause(), "it fails Overloaded at once: " + overflow.get().cause());
            assertEquals(1, store.failed(), "and is counted");
        });
        plugged2.await(20, TimeUnit.SECONDS);
        Future.all(queued).await(20, TimeUnit.SECONDS);
        assertEquals(List.of(), store.timeline("r-3").await(), "the refused row was never written");
        assertEquals(1, store.failed());

        pool.query("alter table messages add constraint no_w_bad check (id <> 'w-bad')").execute().await();
        try {
            Future<Void> bad = store.recordWaiting(snap("w-bad", 0, "ingress", Snapshot.Outcome.OK, Optional.empty(), Keys.empty(), Optional.empty()));
            store.flush().otherwiseEmpty().await(20, TimeUnit.SECONDS);
            assertTrue(bad.failed(), "fixture: its commit failed: " + bad);
            assertEquals(2, store.failed(), "a waiting row whose commit failed is counted too");
        } finally {
            pool.query("alter table messages drop constraint no_w_bad").execute().await();
        }
    }

    /** An ingress snapshot of {@code id} whose body hash is {@code hash}. */
    static Snapshot hashed(String id, Hash hash) {
        return new Snapshot(id, "invoice-sync", 0, "ingress", Snapshot.Outcome.OK, Optional.empty(), Instant.parse("2026-01-01T00:00:00.123456Z"), 0, 0,
                Headers.empty(), Props.empty(), Keys.empty(), hash, 187, Optional.of(BlobKey.body(id, 0)), Map.of("flow", "invoice-sync@0.1.0"));
    }

    /**
     * P2-07c (D-097, F-23): two snapshots whose hashes have the same 64-bit value under two algorithms, written in one batch (a
     * held plug holds the other commit slot, so the two form a batch of their own): the timeline answers each row its own
     * algorithm — the algorithm is the row's, not the first writer's of that value.
     */
    @Test
    void theTimelineAnswersEachRowsOwnHashAlgorithm() throws Throwable {
        store.close();
        store = new PgMessageStore(pool, new VertxTimer(vertx), new BatchingWriter.Options(2, Duration.ofHours(1), 2, 10));
        Snapshot sha = hashed("m-sha", new Hash("sha256-64", 4242L));
        Snapshot xxh = hashed("m-xxh", new Hash("xxh3-64", 4242L));
        Future<Void> plugged = held(995L, () -> {
            Future<Void> first = store.record(xxh);
            Future<Void> second = store.record(sha);
            Future.all(first, second).await(20, TimeUnit.SECONDS);
            assertEquals(1, lockWaiters(), "the plug is still held: the two snapshots went in one batch of their own");
        });
        plugged.await(20, TimeUnit.SECONDS);
        assertEquals(new Hash("xxh3-64", 4242L), store.timeline("m-xxh").await().get(0).bodyHash(), "m-xxh's own algorithm");
        assertEquals(new Hash("sha256-64", 4242L), store.timeline("m-sha").await().get(0).bodyHash(), "m-sha's own algorithm");
        assertEquals(List.of(xxh), store.timeline("m-xxh").await());
        assertEquals(List.of(sha), store.timeline("m-sha").await());
        assertEquals(0, store.failed());
    }

    /**
     * P2-07c guard (F-23): a retention batch has deleted an aged message whose body hash a new snapshot carries and holds that
     * delete uncommitted (an AFTER DELETE trigger waits on an advisory lock this test holds); the new snapshot's batch commits
     * meanwhile — it neither waits on the retention transaction nor fails — and the retention run then completes, the aged
     * message gone and the new one whole.
     */
    @Test
    void aBatchCommitsWhileARetentionBatchHoldsAnAgedMessageOfTheSameHash() throws Throwable {
        Hash shared = new Hash("sha256-64", 4243L);
        store.record(hashed("m-aged", shared)).await(20, TimeUnit.SECONDS);
        pool.query("update messages set created_at = now() - interval '30 days' where id = 'm-aged'").execute().await();
        FakeClock clock = FakeClock.at(Instant.now());   // the cutoff is P7D before now: m-aged is older, a row written now is not
        Retention retention = new Retention(pool, clock, new FakeTimer(clock), new Retention.Config(Duration.ofDays(7), Duration.ofHours(1), 100));
        pool.query("create function p207c_hold() returns trigger language plpgsql as $$ begin perform pg_advisory_xact_lock(4243); return null; end $$")
                .execute().await();
        pool.query("create trigger p207c_hold after delete on messages for each row execute function p207c_hold()").execute().await();
        SqlConnection gate = pool.getConnection().await();
        Future<Retention.Run> run = null;
        try {
            gate.query("select pg_advisory_lock(4243)").execute().await();
            run = retention.runOnce();
            until(() -> advisoryWaiters() == 1, "the retention batch deleted m-aged and waits, uncommitted, in the trigger");
            Future<Void> fresh = store.record(hashed("m-fresh", shared));
            fresh.await(20, TimeUnit.SECONDS);
            assertTrue(fresh.succeeded(), "the batch committed: " + fresh.cause());
            assertFalse(run.isComplete(), "fixture: the retention batch still holds m-aged's delete");
            assertEquals(1, lockWaiters(), "only the retention batch waits, on the test's advisory lock");
        } finally {
            gate.query("select pg_advisory_unlock(4243)").execute().await();
            gate.close().await();
            if (run != null) run.otherwiseEmpty().await(20, TimeUnit.SECONDS);   // let go above: the batch commits, the run ends
            retention.close().await(20, TimeUnit.SECONDS);   // after the run: a close during it would end it SKIPPED
            pool.query("drop trigger p207c_hold on messages").execute().await();
            pool.query("drop function p207c_hold()").execute().await();
        }
        Retention.Run done = run.await(20, TimeUnit.SECONDS);
        assertEquals(List.of("DONE", "1"), List.of(done.outcome().name(), Long.toString(done.messages())), "the run deleted m-aged: " + done);
        assertEquals(List.of(), store.timeline("m-aged").await(), "m-aged is gone");
        assertEquals(List.of(hashed("m-fresh", shared)), store.timeline("m-fresh").await(), "m-fresh is whole");
        assertEquals(0, store.failed(), "no commit failed");
    }

    long advisoryWaiters() {
        return pool.query("select count(*) from pg_stat_activity where datname = current_database() and wait_event_type = 'Lock' and wait_event = 'advisory'")
                .execute().await().iterator().next().getLong(0);
    }

    /**
     * Runs {@code staged} while another session holds an uncommitted messages row {@code plug-<plugHash>} at step 0 and the plug
     * snapshot of that (id, step) is this store's only commit, waiting on that row; then rolls the holder back. Returns the plug's save.
     */
    Future<Void> held(long plugHash, org.junit.jupiter.api.function.Executable staged) throws Throwable {
        SqlConnection holder = pool.getConnection().await();
        Transaction tx = holder.begin().await();
        try {
            plugRow(holder, "plug-" + plugHash, Buffer.buffer(ByteBuffer.allocate(Long.BYTES).putLong(plugHash).array()));
            Future<Void> plug = store.record(new Snapshot("plug-" + plugHash, "invoice-sync", 0, "ingress", Snapshot.Outcome.OK, Optional.empty(), Instant.EPOCH, 0, 0,
                    Headers.empty(), Props.empty(), Keys.empty(), new Hash("sha256-64", plugHash), 1, Optional.empty(), Map.of()));
            until(() -> lockWaiters() == 1, "the plug commit waits on the held plug row");
            assertFalse(plug.isComplete(), "fixture: the plug holds the only commit slot");
            staged.execute();
            return plug;
        } finally {
            tx.rollback().await();
            holder.close().await();
        }
    }

    /** The plug: an uncommitted messages row {@code id} at step 0 on {@code holder}'s open transaction (P2-07c: no payloads row any more). */
    static void plugRow(SqlConnection holder, String id, Buffer hash) {
        holder.preparedQuery("insert into messages(id, step, flow, body_hash) values ($1, 0, 'invoice-sync', $2)").execute(Tuple.of(id, hash)).await();
    }

    static long count(String table) {
        return pool.query("select count(*) from " + table).execute().await().iterator().next().getLong(0);
    }

    static String id(int i) { return String.format("m-%03d", i); }

    long lockWaiters() {
        return pool.query("select count(*) from pg_stat_activity where datname = current_database() and wait_event_type = 'Lock'").execute().await()
                .iterator().next().getLong(0);
    }

    /** Polls Postgres (no sleep) until the condition holds; fails after 20 s naming what never happened. */
    static void until(BooleanSupplier condition, String what) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) fail("not within 20 s: " + what);
            Thread.onSpinWait();
        }
    }
}
