package dev.rail8.runtime.journal;

import dev.rail8.api.BlobKey;
import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.Refused;
import dev.rail8.core.batch.OverloadedException;
import dev.rail8.runtime.node.Node;
import dev.rail8.runtime.node.NodeConfig;
import dev.rail8.runtime.node.OnVirtualThread;
import dev.rail8.runtime.store.PgIntake;
import dev.rail8.testkit.FakeClock;
import dev.rail8.testkit.FakeTimer;
import dev.rail8.testkit.SharedPostgres;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.pgclient.PgException;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Transaction;
import io.vertx.sqlclient.Tuple;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import static dev.rail8.runtime.journal.JournalWorld.bytes;
import static dev.rail8.runtime.journal.JournalWorld.causes;
import static dev.rail8.runtime.journal.JournalWorld.count;
import static dev.rail8.runtime.journal.JournalWorld.settled;
import static dev.rail8.runtime.journal.JournalWorld.undecided;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The intake's group commit — saves waiting while a group is in flight share one transaction on one connection, in the save's
 * turns (BEGIN awaited, the rows, the last check, COMMIT alone). A failed group answers nothing from its transaction; one rolled
 * back at the last check for members decided or no longer held runs the others again together; one whose BEGIN failed or whose
 * statement failed for no member's data (a lost connection, a deadlock) runs them again together once; any other failed statement,
 * or a second such failure in a row, runs each member again alone; a refused COMMIT fails every member; a lost COMMIT keeps every member open until its xid's
 * {@code pg_xact_status} is known; a decided member is dropped at take and after the connection (nothing sent for it), a
 * member decided before the check rolls the group back; a full backlog fails Overloaded.
 *
 * <p>Staging, without sleeps: a group forms behind a <b>plug</b> — a save alone in the one commit slot whose COMMIT {@link PgWire}
 * holds; members called meanwhile queue (the window never fires: the timer is a {@link FakeTimer} the case advances itself) and go
 * together, as one group, once the plug's COMMIT is released. A save is called on a virtual thread of its own and the call is
 * awaited: the ingress body's record is forced inline on that thread ({@code TieredBlobStore.forced}) and the member is queued
 * before the call returns — the members' call order is the order of the calls. Every wait is bounded.
 *
 * <p>The API assumed (CORE-6b packet, test-author): {@code record NodeConfig.IntakeGroup(int max, long bytes, Duration window, int
 * concurrency)}; {@code new PgIntake(Pool, TieredBlobStore, PgMessageStore, PgWorkQueue, dev.rail8.api.Timer, IntakeGroup)};
 * {@code PgIntake.groupStats()} answering a record with {@code groups()}, {@code members()}, {@code bytes()}, {@code reruns()} —
 * totals since the intake was built, a group of one counted as a group, {@code reruns} the members run again after their
 * group failed. A full backlog's {@link OverloadedException} names the capacity {@code max × concurrency × 16}.
 */
@Timeout(180)
class PgIntakeGroupIT {

    static final SharedPostgres pg = SharedPostgres.database();
    static Vertx vertx;

    static final String FLOW = JournalWorld.FLOW;
    /** A window the fake clock never reaches unless a case advances it: members go when a slot frees. */
    static final Duration WINDOW = Duration.ofMillis(50);
    static final long MIB = 1L << 20;

    @TempDir Path tmp;
    CaseDatabase db;
    PgWire wire;
    Pool counted;
    JournalWorld a;
    FakeClock clock;
    FakeTimer timer;
    PgIntake intake;
    final List<AutoCloseable> closing = new ArrayList<>();

    @BeforeAll
    static void start() {
        pg.start();
        vertx = Vertx.vertx();
    }

    @AfterAll
    static void stop() {
        vertx.close().await();
        pg.stop();
    }

    @BeforeEach
    void database() throws Exception {
        db = CaseDatabase.create(pg, vertx, "intake_group_").migrated();
        wire = new PgWire(pg.getHost(), pg.getMappedPort(5432));
        closing.add(wire);
        wire.countTurns();
    }

    /** The relay first: every hold a failed case left is released and every relayed connection closed, so nothing waits on a reply. */
    @AfterEach
    void closeAll() throws Exception {
        wire.close();
        for (AutoCloseable c : closing.reversed()) c.close();
        if (db != null) db.close();
    }

    // --- the world

    static NodeConfig.IntakeGroup group(int max, int concurrency) {
        return new NodeConfig.IntakeGroup(max, MIB, WINDOW, concurrency);
    }

    /**
     * Node-a over the relay: a pool of {@code poolSize} connections on the node's connect options (one open before any case
     * statement), the journal's rows on the case pool, and the intake grouping as {@code group} on the fake timer.
     */
    void open(NodeConfig.IntakeGroup group, int poolSize) throws Exception {
        open(group, poolSize, true);
    }

    /**
     * As {@link #open(NodeConfig.IntakeGroup, int)}, the one connection opened first only when {@code warm}. Implementer (CORE-6b,
     * fixture fix): a Vert.x 5.1 pool hands a caller an idle connection only on the caller's event loop while it may still open one
     * (javap {@code SimpleConnectionPool$Acquire}: same-loop selector, then a new connection below max, then any idle one), so a
     * case that needs "the plug is the pool's only connection" must not open one first.
     */
    void open(NodeConfig.IntakeGroup group, int poolSize, boolean warm) throws Exception {
        counted = PgBuilder.pool()
                .connectingTo(Node.connectOptions(new NodeConfig.Pg("127.0.0.1", wire.port(), db.name(), pg.getUsername(), pg.getPassword(), poolSize)))
                .with(new PoolOptions().setMaxSize(poolSize)).using(vertx).build();
        closing.add(() -> counted.close().await());
        a = JournalWorld.open(vertx, counted, db.pool(), Files.createDirectories(tmp.resolve("journal")), "node-a").connecting(Node.connectOptions(new NodeConfig.Pg("127.0.0.1", wire.port(), db.name(), pg.getUsername(), pg.getPassword(), 1)));
        closing.add(a);
        clock = FakeClock.at(Instant.parse("2026-11-04T10:00:00Z"));
        timer = new FakeTimer(clock);
        intake = new PgIntake(counted, committing(), a.blobs, a.messages, a.queue, timer, group);
        if (warm) counted.query("select 1").execute().await();
    }

    void sql(String statement) {
        db.pool().query(statement).execute().await();
    }

    Envelope arrive(String id) {
        return a.arrive(id, bytes(1_000, id.hashCode()));
    }

    /** {@code e}'s save — flow {@link #FLOW}, its input kept — called on a virtual thread of its own; returns once the call returned. */
    Future<String> call(Envelope e, String partition, Future<?> abandoned) throws Exception {
        return OnVirtualThread.join(OnVirtualThread.start(() -> intake.save(e, JournalWorld.ingress(e), FLOW, partition, true, abandoned)));
    }

    Future<String> call(String id, Future<?> abandoned) throws Exception {
        return call(arrive(id), "K-1", abandoned);
    }

    /** A save alone in a commit slot, held at its COMMIT: members called now queue behind it. */
    record Plug(String id, PgWire.Held commit, Future<String> saved) {}

    /** The writer idle: the save goes at once, alone; returns once its COMMIT is held at the relay. */
    Plug plug(String id) throws Exception {
        return plug(id, "K-1");
    }

    /**
     * {@link #plug(String)} under partition key {@code partition}. P2-16a (D-121 A3): a held COMMIT holds the partition key's lock
     * too, so a later group of another key's saves is not held behind it by the lock.
     */
    Plug plug(String id, String partition) throws Exception {
        PgWire.Held commit = wire.holdNext(PgWire.query("COMMIT"));
        Future<String> saved = call(arrive(id), partition, undecided());
        commit.awaitReached();
        return new Plug(id, commit, saved);
    }

    /**
     * A second slot's plug (concurrency 2, one group in flight) under partition key {@code partition}: queued, it goes when the case
     * advances the clock by the window. P2-16a: under another key than the first plug's, whose held COMMIT holds that key's lock.
     */
    Plug plugByWindow(String id, String partition) throws Exception {
        PgWire.Held commit = wire.holdNext(PgWire.query("COMMIT"));
        Future<String> saved = call(arrive(id), partition, undecided());
        clock.advance(WINDOW);
        commit.awaitReached();
        return new Plug(id, commit, saved);
    }

    /** Releases the plug's COMMIT and waits for its save: the members queued behind it go. */
    void unplug(Plug p) {
        p.commit().release();
        saved(p.saved(), p.id());
    }

    static void saved(Future<String> save, String id) {
        assertTrue(settled(save).succeeded(), id + " saved: " + save.cause());
        assertEquals(id, save.result(), "the save answers " + id);
    }

    static void failedWith(Future<String> save, String id, String text) {
        assertTrue(settled(save).failed(), id + " fails: " + save);
        assertTrue(causes(save.cause()).stream().anyMatch(c -> c.contains(text)), id + " fails with '" + text + "': " + causes(save.cause()));
    }

    // --- reading Postgres and the store

    /** Every insert into messages, work and body_refs from now on is logged with its message id and its transaction, in insert order. */
    void logTransactions() {
        sql("create table txlog(n bigserial primary key, tbl text not null, id text not null, txid bigint not null)");
        sql("create function log_tx() returns trigger language plpgsql as $$ begin insert into txlog(tbl, id, txid) values (tg_table_name, "
                + "coalesce(to_jsonb(new)->>'message_id', to_jsonb(new)->>'id'), txid_current()); return null; end $$");
        for (String t : List.of("messages", "work", "body_refs")) sql("create trigger log_tx after insert on " + t + " for each row execute function log_tx()");
    }

    /** The one transaction every logged row of {@code id} was inserted in; fails when there are none or several. */
    long txOf(String id) {
        TreeSet<Long> txids = new TreeSet<>();
        int rows = 0;
        for (Row r : db.pool().preparedQuery("select txid from txlog where id = $1").execute(Tuple.of(id)).await()) {
            txids.add(r.getLong(0));
            rows++;
        }
        assertEquals(3, rows, id + ": its record, its item and its kept ref were inserted: " + txids);
        assertEquals(1, txids.size(), id + ": all in one transaction: " + txids);
        return txids.first();
    }

    long rows(String table, String id) {
        String column = table.equals("body_refs") || table.equals("message_keys") ? "message_id" : "id";
        return count(db.pool(), "select count(*) from " + table + " where " + column + " = $1", id);
    }

    void savedWhole(String id) {
        assertEquals(1, rows("messages", id), id + ": its ingress row");
        assertEquals(1, rows("work", id), id + ": its item");
        assertEquals(1, rows("body_refs", id), id + ": its kept ref");
        assertEquals(Optional.empty(), a.blobs.location(BlobKey.body(id, 0)), id + ": committed, its local copy gone");
    }

    void nothingOf(String id) {
        assertEquals(0, rows("messages", id), id + ": no ingress row");
        assertEquals(0, rows("message_keys", id), id + ": no key row");
        assertEquals(0, rows("work", id), id + ": no item");
        assertEquals(0, rows("body_refs", id), id + ": no kept ref");
    }

    /** {@code id}'s body is local and reads as it arrived: nothing released it. */
    void stillLocal(String id) {
        BlobKey key = BlobKey.body(id, 0);
        assertTrue(a.blobs.location(key).isPresent(), id + ": its body is still local");
        Future<Buffer> read = JournalWorld.opened(a.blobs, key);
        assertTrue(read.succeeded(), id + ": and readable: " + read.cause());
        assertEquals(bytes(1_000, id.hashCode()), read.result(), id + ": as it arrived");
    }

    /** The work rows' ids of partition {@code partition}, in seq order. */
    List<String> workIn(String partition) {
        List<String> ids = new ArrayList<>();
        db.pool().preparedQuery("select id from work where partition_key = $1 order by seq").execute(Tuple.of(partition)).await().forEach(r -> ids.add(r.getString(0)));
        return ids;
    }

    /** Advances the fake clock by one window: a window armed fires, taking what a free slot permits. */
    boolean windowPassed() {
        clock.advance(WINDOW);
        return true;
    }

    long lockWaiters() {
        return count(db.pool(), "select count(*) from pg_stat_activity where datname = $1 and wait_event_type = 'Lock'", db.name());
    }

    /** The statements sent after {@code mark} whose {@link PgIntakeRoundTripIT#head} is {@code head}. */
    long sent(int mark, String head) {
        return PgIntakeRoundTripIT.heads(wire.statementsSince(mark)).stream().filter(head::equals).count();
    }

    // --- cases

    /**
     * Eight saves queued while a group is in flight (concurrency 1) go as one group: one BEGIN and one COMMIT for the eight, their
     * rows in one transaction — BEGIN awaited, then the key's lock once for the eight (P2-16a, D-121 A3: all under K-1), the
     * messages and message_keys unnests and each member's item and kept ref in one turn, then COMMIT: 5 + 2·8 statements in
     * three waits; each member answers its own id and is committed.
     */
    @Test
    void concurrentSavesShareOneTransaction() throws Exception {
        open(group(64, 1), 1);
        logTransactions();
        Plug plug = plug("m-plug");   // a group of one; on the one connection it also prepares every statement of a group
        Map<String, Future<String>> members = new LinkedHashMap<>();
        for (int i = 1; i <= 8; i++) members.put("m-" + i, call("m-" + i, undecided()));
        assertTrue(members.values().stream().noneMatch(Future::isComplete), "fixture: the eight wait behind the plug");

        int mark = wire.mark();
        unplug(plug);
        members.forEach((id, save) -> saved(save, id));

        List<List<String>> turns = wire.turnsSince(mark).stream().map(PgIntakeRoundTripIT::heads).toList();
        assertEquals(21, PgIntakeRoundTripIT.heads(wire.statementsSince(mark)).size(), "5 + 2*8 statements for the group of eight: " + wire.since(mark));
        assertEquals(3, turns.size(), "three waits — BEGIN, the rows, COMMIT: " + turns);
        assertEquals(List.of("BEGIN"), turns.get(0), "BEGIN awaited alone: " + turns);
        assertEquals(List.of(PgIntakeRoundTripIT.KEY_LOCK, "insert into messages", "insert into message_keys"), turns.get(1).subList(0, 3),
                "the key's lock first in the rows turn, then the records as one unnest each: " + turns);
        assertEquals(1, turns.get(1).stream().filter(PgIntakeRoundTripIT.KEY_LOCK::equals).count(), "one lock statement for the group's one key: " + turns);
        assertEquals(8, turns.get(1).stream().filter("insert into work"::equals).count(), "an item per member in the rows turn: " + turns);
        assertEquals(8, turns.get(1).stream().filter("insert into body_refs"::equals).count(), "a kept ref per member in the rows turn: " + turns);
        assertEquals(19, turns.get(1).size(), "nothing else in the rows turn: " + turns);
        assertEquals(List.of("COMMIT"), turns.get(2), "COMMIT alone: " + turns);

        long tx = txOf("m-1");
        for (String id : members.keySet()) {
            assertEquals(tx, txOf(id), id + " shares the group's transaction");
            savedWhole(id);
        }
        assertNotEquals(txOf("m-plug"), tx, "the plug committed in its own");
        var stats = intake.groupStats();
        assertEquals(2, stats.groups(), "two groups: the plug's and the eight's");
        assertEquals(9, stats.members(), "nine members");
        assertEquals(0, stats.reruns(), "no member re-run");
        long bound = 0;
        for (String id : concat(List.of("m-plug"), members.keySet())) bound += (id + FLOW).getBytes(StandardCharsets.UTF_8).length;
        assertTrue(stats.bytes() >= bound, "a member weighs at least its id and flow bytes: " + stats.bytes() + " < " + bound);
    }

    /**
     * A poison member — its item refused — fails alone: the group rolls back, answers nothing from its transaction, and every
     * member re-runs alone in its own; the poison fails with its own refusal, the others save, each in a transaction of its own.
     */
    @Test
    void aPoisonMemberFailsAloneAndTheOthersSaveInTheirOwnTransactions() throws Exception {
        open(group(64, 1), 2);
        logTransactions();
        sql("create function refuse_poison() returns trigger language plpgsql as $$ begin "
                + "if new.id = 'm-poison' then raise exception 'poison refused by the test'; end if; return new; end $$");
        sql("create trigger refuse_poison before insert on work for each row execute function refuse_poison()");
        Plug plug = plug("m-plug");
        Future<String> before = call("m-1", undecided());
        Future<String> poison = call("m-poison", undecided());
        Future<String> after = call("m-3", undecided());

        int mark = wire.mark();
        unplug(plug);
        saved(before, "m-1");
        failedWith(poison, "m-poison", "poison refused by the test");
        saved(after, "m-3");

        savedWhole("m-1");
        savedWhole("m-3");
        nothingOf("m-poison");
        stillLocal("m-poison");
        assertNotEquals(txOf("m-1"), txOf("m-3"), "each neighbour committed in a transaction of its own");
        assertEquals(3, intake.groupStats().reruns(), "every member of the failed group re-ran alone");
        assertEquals(4, sent(mark, "BEGIN"), "the group, then three transactions of one: " + wire.since(mark));
        assertEquals(2, sent(mark, "COMMIT"), "only the neighbours' own transactions commit: " + wire.since(mark));
        assertEquals(List.of(), List.copyOf(intake.openSaves()), "no save left open");
    }

    /**
     * A member whose exclusive input lost its place is refused at the group's last check, just before COMMIT: the group rolls
     * back, that member fails with BUSY and never runs again, nothing of it saved and its body still local; the others save
     * together, in one transaction of their own.
     */
    @Test
    void aMemberWhoseInputLostItsPlaceIsRefusedAtTheLastCheckAndTheOthersSaveTogether() throws Exception {
        open(group(64, 1), 2);
        logTransactions();
        Plug plug = plug("m-plug");
        AtomicBoolean held = new AtomicBoolean(true);
        AtomicInteger asked = new AtomicInteger();
        BooleanSupplier holds = () -> {
            asked.incrementAndGet();
            return held.get();
        };
        Future<String> before = call("m-1", undecided());
        Future<String> fenced = OnVirtualThread.join(OnVirtualThread.start(() -> {
            Envelope e = arrive("m-fenced");
            return intake.save(e, JournalWorld.ingress(e), FLOW, "K-1", true, undecided(), holds);
        }));
        Future<String> after = call("m-3", undecided());
        held.set(false);   // its node lost the input's place while the save waited
        assertEquals(0, asked.get(), "fixture: not asked before the group's last check");

        int mark = wire.mark();
        unplug(plug);
        saved(before, "m-1");
        assertTrue(settled(fenced).failed(), "the fenced member fails");
        Refused busy = assertInstanceOf(Refused.class, fenced.cause(), "refused, as a message its input did not take: " + fenced.cause());
        assertEquals(Refused.Reason.BUSY, busy.reason());
        saved(after, "m-3");

        nothingOf("m-fenced");
        stillLocal("m-fenced");
        savedWhole("m-1");
        savedWhole("m-3");
        assertEquals(1, asked.get(), "asked once, at the group's last check: its refusal there is final");
        assertEquals(txOf("m-1"), txOf("m-3"), "the two others committed together");
        assertEquals(2, intake.groupStats().reruns(), "the two others ran again");
        assertEquals(2, sent(mark, "BEGIN"), "the group, then the two others as one: " + wire.since(mark));
        assertEquals(1, sent(mark, "COMMIT"), "only the others' one transaction commits: " + wire.since(mark));
        assertEquals(List.of(), List.copyOf(intake.openSaves()), "no save left open");
    }

    /**
     * The others of a group rolled back at its last check run again as one group, and when that group too finds a member whose
     * input lost its place, the rest run again once more, together: each round refuses at least one member, and only the last
     * one commits.
     */
    @Test
    void theOthersRunAgainTogetherUntilARoundFindsEveryMemberHeld() throws Exception {
        open(group(64, 1), 2);
        logTransactions();
        Plug plug = plug("m-plug");
        AtomicInteger askedB = new AtomicInteger();
        BooleanSupplier lostFirst = () -> false;
        BooleanSupplier lostSecond = () -> askedB.incrementAndGet() == 1;   // held at the first check, lost by the second
        Future<String> first = call("m-1", undecided());
        Future<String> fencedA = OnVirtualThread.join(OnVirtualThread.start(() -> {
            Envelope e = arrive("m-fenced-a");
            return intake.save(e, JournalWorld.ingress(e), FLOW, "K-1", true, undecided(), lostFirst);
        }));
        Future<String> fencedB = OnVirtualThread.join(OnVirtualThread.start(() -> {
            Envelope e = arrive("m-fenced-b");
            return intake.save(e, JournalWorld.ingress(e), FLOW, "K-1", true, undecided(), lostSecond);
        }));
        Future<String> last = call("m-4", undecided());

        int mark = wire.mark();
        unplug(plug);
        saved(first, "m-1");
        saved(last, "m-4");
        for (Future<String> fenced : List.of(fencedA, fencedB)) {
            assertTrue(settled(fenced).failed(), "a fenced member fails");
            assertEquals(Refused.Reason.BUSY, assertInstanceOf(Refused.class, fenced.cause(), fenced.cause().toString()).reason());
        }
        nothingOf("m-fenced-a");
        nothingOf("m-fenced-b");
        assertEquals(txOf("m-1"), txOf("m-4"), "the two held members committed together");
        assertEquals(2, askedB.get(), "the second fenced member asked at each of the two checks it reached");
        assertEquals(3 + 2, intake.groupStats().reruns(), "three ran again after the first round, two after the second");
        assertEquals(3, sent(mark, "BEGIN"), "the group and two rounds of the rest: " + wire.since(mark));
        assertEquals(1, sent(mark, "COMMIT"), "only the last round commits: " + wire.since(mark));
        assertEquals(List.of(), List.copyOf(intake.openSaves()), "no save left open");
    }

    /** {@code id}'s save under partition {@code partition} whose exclusive input answers {@code holds}, called on a virtual thread. */
    Future<String> callHeld(String id, String partition, BooleanSupplier holds) throws Exception {
        return callHeld(id, partition, undecided(), holds);
    }

    /** {@link #callHeld(String, String, BooleanSupplier)} with its answer decided once {@code abandoned} completes. */
    Future<String> callHeld(String id, String partition, Future<?> abandoned, BooleanSupplier holds) throws Exception {
        return OnVirtualThread.join(OnVirtualThread.start(() -> {
            Envelope e = arrive(id);
            return intake.save(e, JournalWorld.ingress(e), FLOW, partition, true, abandoned, holds);
        }));
    }

    static void busy(Future<String> save) {
        assertTrue(settled(save).failed(), "a member whose input lost its place fails: " + save);
        assertEquals(Refused.Reason.BUSY, assertInstanceOf(Refused.class, save.cause(), save.cause().toString()).reason());
    }

    /** The relayed connections the statements sent after {@code mark} whose head is {@code head} came on, in send order. */
    List<Integer> connsOf(int mark, String head) {
        List<Integer> conns = new ArrayList<>();
        for (PgWire.Sent s : wire.since(mark)) {
            if (s.type() == 'Q' && s.sql() != null && s.sql().trim().equalsIgnoreCase(head)) conns.add(s.conn());
        }
        return conns;
    }

    /**
     * The round after a group rolled back at its last check keeps the group's connection: a newer group waiting for a commit place
     * meanwhile gets that connection only once the round committed. One place is held by a dropped session whose end the case
     * gates, so the group and the newer one share the other, which a plug held first.
     */
    @Test
    void theNextRoundKeepsItsConnectionBeforeANewerGroupWaitingForOne() throws Exception {
        open(group(64, 2), 2);
        logTransactions();
        Promise<Void> terminating = Promise.promise();
        List<String> events = new java.util.concurrent.CopyOnWriteArrayList<>();
        intake = new PgIntake(terminationsWaiting(counted, terminating.future()), logging(committing(), events), a.blobs, a.messages,
                a.queue, timer, group(64, 2));
        sql("create function stage() returns trigger language plpgsql as $$ begin "
                + "if new.id = 'm-0' then raise exception 'refused by the test'; end if; "
                + "if new.id = 'm-3' then perform pg_advisory_xact_lock_shared(4343); end if; return new; end $$");
        sql("create trigger stage before insert on work for each row execute function stage()");
        SqlConnection gate = db.pool().getConnection().await();
        closing.add(() -> gate.close().await());
        gate.query("select pg_advisory_lock(4343)").execute().await();
        try {
            PgWire.ErrorReply drop = wire.errorReplyTo(PgWire.query("ROLLBACK"), "08006", "a ROLLBACK reply lost, by the test");
            failedWith(call(arrive("m-0"), "K-0", undecided()), "m-0", "refused by the test");   // its session dropped: one place held
            drop.awaitDone();
            Plug plug = plug("m-plug", "K-9");   // the other place
            Future<String> first = call("m-1", undecided());
            Future<String> fenced = callHeld("m-fenced", "K-1", () -> false);
            Future<String> last = call("m-3", undecided());
            clock.advance(WINDOW);   // the group takes the second slot and waits for a place
            unplug(plug);   // the plug's connection goes to the group, which waits at m-3's item
            SegmentSweepIT.until(() -> lockWaiters() == 1, () -> "the group waits at m-3's item");
            Future<String> newer = call(arrive("m-newer"), "K-2", undecided());
            clock.advance(WINDOW);   // the newer group takes the first slot and waits for a place
            SegmentSweepIT.until(() -> waiting() == 1, () -> "the newer group waits for a place");
            int mark = wire.mark();
            gate.query("select pg_advisory_unlock(4343)").execute().await();

            saved(first, "m-1");
            saved(last, "m-3");
            busy(fenced);
            saved(newer, "m-newer");
            assertEquals(txOf("m-1"), txOf("m-3"), "the others committed together");
            long roundsLast = count(db.pool(), "select max(n) from txlog where id in ('m-1', 'm-3')");
            long newerFirst = count(db.pool(), "select min(n) from txlog where id = 'm-newer'");
            assertTrue(roundsLast < newerFirst, "the next round's rows before the newer group's: " + roundsLast + " < " + newerFirst);
            assertEquals(1, new java.util.HashSet<>(connsOf(mark, "BEGIN")).size(), "the round, then the newer group, on one connection: "
                    + wire.since(mark));
            assertEquals(2, events.stream().filter(e -> e.startsWith("connect")).count(), "no connect after the group's: " + events);
        } finally {
            terminating.tryComplete();
        }
    }

    /**
     * A statement failing with an error reply of a class that names no member's data (a deadlock, 40P01, raised for m-2's item)
     * runs the group again together once, where it saves; failing so twice in a row, each member runs again alone after it, where
     * each saves.
     */
    @ParameterizedTest
    @CsvSource({"1, 2, 1, 3", "2, 5, 3, 6"})
    void aDeadlockRunsTheGroupAgainTogetherOnceThenEachAlone(int deadlocks, int begins, int commits, int reruns) throws Exception {
        open(group(64, 1), 2);
        logTransactions();
        sql("create sequence deadlocks");
        sql("create function deadlock_m2() returns trigger language plpgsql as $$ begin "
                + "if new.id = 'm-2' and nextval('deadlocks') <= " + deadlocks + " then raise exception 'deadlock by the test' using errcode = '40P01'; end if; "
                + "return new; end $$");
        sql("create trigger deadlock_m2 before insert on work for each row execute function deadlock_m2()");
        Plug plug = plug("m-plug");
        Map<String, Future<String>> members = new LinkedHashMap<>();
        for (String id : List.of("m-1", "m-2", "m-3")) members.put(id, call(id, undecided()));

        int mark = wire.mark();
        unplug(plug);
        members.forEach((id, save) -> saved(save, id));
        for (String id : members.keySet()) savedWhole(id);
        if (deadlocks == 1) assertEquals(txOf("m-1"), txOf("m-3"), "together again: one transaction");
        else assertNotEquals(txOf("m-1"), txOf("m-3"), "each alone after the second failure");
        assertEquals(begins, sent(mark, "BEGIN"), wire.since(mark).toString());
        assertEquals(commits, sent(mark, "COMMIT"), wire.since(mark).toString());
        assertEquals(reruns, intake.groupStats().reruns(), "every member of every later round");
        assertEquals(List.of(), List.copyOf(intake.openSaves()), "no save left open");
    }

    /**
     * A statement whose connection is lost (the relay cuts the client at m-1's item) runs the group again together, once, on
     * another connection, once the lost session's backend ended; lost twice in a row, each member runs again alone after it.
     */
    @ParameterizedTest
    @CsvSource({"1, 2, 1, 3", "2, 5, 3, 6"})
    void aLostConnectionRunsTheGroupAgainTogetherOnceThenEachAlone(int cuts, int begins, int commits, int reruns) throws Exception {
        open(group(64, 1), 2);
        logTransactions();
        Plug plug = plug("m-plug");
        Map<String, Future<String>> members = new LinkedHashMap<>();
        for (String id : List.of("m-1", "m-2", "m-3")) members.put(id, call(id, undecided()));
        AtomicReference<PgWire.Sent> firstCut = new AtomicReference<>();
        PgWire.Held cut1 = wire.holdNext(s -> {
            boolean item = s.type() == 'E' && s.sql() != null && s.sql().startsWith("insert into work");
            if (item) firstCut.set(s);
            return item;
        });
        PgWire.Held cut2 = cuts < 2 ? null : wire.holdNext(s -> s.type() == 'E' && s.sql() != null && s.sql().startsWith("insert into work")
                && firstCut.get() != null && s.conn() != firstCut.get().conn());
        try {
            int mark = wire.mark();
            unplug(plug);
            cut1.awaitReached();
            cut1.cut();
            if (cut2 != null) {
                cut2.awaitReached();
                cut2.cut();
            }
            members.forEach((id, save) -> saved(save, id));
            for (String id : members.keySet()) savedWhole(id);
            if (cuts == 1) assertEquals(txOf("m-1"), txOf("m-3"), "together again: one transaction");
            else assertNotEquals(txOf("m-1"), txOf("m-3"), "each alone after the second loss");
            assertEquals(begins, sent(mark, "BEGIN"), wire.since(mark).toString());
            assertEquals(commits, sent(mark, "COMMIT"), wire.since(mark).toString());
            List<Integer> conns = connsOf(mark, "BEGIN");
            assertNotEquals(conns.get(0), conns.get(1), "the round after a lost connection runs on another: " + conns);
            assertEquals(reruns, intake.groupStats().reruns(), "every member of every later round");
        } finally {
            cut1.releaseQuietly();
            if (cut2 != null) cut2.releaseQuietly();
        }
    }

    /**
     * A failed BEGIN — whatever its class — names no member: the group runs again together once, on another connection, where it
     * saves; failing twice in a row, each member runs again alone; a group of one whose BEGIN fails twice fails with that cause,
     * nothing of it saved.
     */
    @ParameterizedTest
    @CsvSource({"3, 1, 2, 1, 3", "3, 2, 5, 3, 6", "1, 1, 2, 1, 1", "1, 2, 2, 0, 1"})
    void aFailedBeginRunsTheGroupAgainTogetherOnceThenEachAlone(int size, int failures, int begins, int commits, int reruns) throws Exception {
        open(group(64, 1), 2);
        logTransactions();
        Plug plug = plug("m-plug");
        List<String> ids = size == 1 ? List.of("m-1") : List.of("m-1", "m-2", "m-3");
        Map<String, Future<String>> members = new LinkedHashMap<>();
        for (String id : ids) members.put(id, call(id, undecided()));
        for (int i = 0; i < failures; i++) wire.errorInsteadOf(PgWire.query("BEGIN"), "XX000", "a BEGIN refused by the test");

        int mark = wire.mark();
        unplug(plug);
        if (size == 1 && failures == 2) {
            failedWith(members.get("m-1"), "m-1", "a BEGIN refused by the test");
            nothingOf("m-1");
            stillLocal("m-1");
        } else {
            members.forEach((id, save) -> saved(save, id));
            for (String id : ids) savedWhole(id);
        }
        if (size == 3 && failures == 1) assertEquals(txOf("m-1"), txOf("m-3"), "together again: one transaction");
        if (size == 3 && failures == 2) assertNotEquals(txOf("m-1"), txOf("m-3"), "each alone after the second failure");
        assertEquals(begins, sent(mark, "BEGIN"), wire.since(mark).toString());
        assertEquals(commits, sent(mark, "COMMIT"), wire.since(mark).toString());
        List<Integer> conns = connsOf(mark, "BEGIN");
        assertNotEquals(conns.get(0), conns.get(1), "the round after a failed BEGIN runs on another connection: " + conns);
        assertEquals(reruns, intake.groupStats().reruns(), "every member of every later round");
        assertEquals(List.of(), List.copyOf(intake.openSaves()), "no save left open");
    }

    /**
     * A member decided while the next round waits at an advisory lock inside its transaction fails abandoned at that round's check;
     * the round rolls back and the rest commit together, without it. Staged by m-3's second item insert waiting on the lock.
     */
    @Test
    void aMemberDecidedWhileTheNextRoundWaitsIsLeftOut() throws Exception {
        open(group(64, 1), 2);
        logTransactions();
        sql("create sequence m3_tries");
        sql("create function hold_m3() returns trigger language plpgsql as $$ begin "
                + "if new.id = 'm-3' and nextval('m3_tries') = 2 then perform pg_advisory_xact_lock_shared(4343); end if; return new; end $$");
        sql("create trigger hold_m3 before insert on work for each row execute function hold_m3()");
        SqlConnection gate = db.pool().getConnection().await();
        closing.add(() -> gate.close().await());
        gate.query("select pg_advisory_lock(4343)").execute().await();
        Plug plug = plug("m-plug");
        Promise<Void> answer = Promise.promise();
        Future<String> first = call("m-1", undecided());
        Future<String> fenced = callHeld("m-fenced", "K-1", () -> false);
        Future<String> decided = call("m-2", answer.future());
        Future<String> last = call("m-3", undecided());

        int mark = wire.mark();
        unplug(plug);
        SegmentSweepIT.until(() -> lockWaiters() == 1, () -> "the second round waits at m-3's item");
        busy(fenced);
        answer.complete();   // decided while the second round's transaction is open
        gate.query("select pg_advisory_unlock(4343)").execute().await();

        saved(first, "m-1");
        saved(last, "m-3");
        failedWith(decided, "m-2", "abandoned");
        nothingOf("m-2");
        stillLocal("m-2");
        nothingOf("m-fenced");
        assertEquals(txOf("m-1"), txOf("m-3"), "the rest committed together");
        assertEquals(3, sent(mark, "BEGIN"), "the group, the round m-2 was decided in, the last round: " + wire.since(mark));
        assertEquals(1, sent(mark, "COMMIT"), "only the last round commits: " + wire.since(mark));
        assertEquals(3 + 2, intake.groupStats().reruns(), "three ran again after the first round, two after the second");
        assertEquals(List.of(), List.copyOf(intake.openSaves()), "no save left open");
    }

    /**
     * A failed ROLLBACK after the last check refused a member drops the connection: the next round's BEGIN goes on another one,
     * once the old session's backend — still in its transaction, holding the key's lock — ended, and the others save together.
     */
    @Test
    void aFailedRollbackSendsTheNextRoundToAnotherConnection() throws Exception {
        open(group(64, 1), 2);
        logTransactions();
        Plug plug = plug("m-plug");
        Future<String> first = call("m-1", undecided());
        Future<String> fenced = callHeld("m-fenced", "K-1", () -> false);
        Future<String> last = call("m-3", undecided());
        PgWire.ErrorReply rollback = wire.errorInsteadOf(PgWire.query("ROLLBACK"), "08006", "a ROLLBACK lost, by the test");

        int mark = wire.mark();
        unplug(plug);
        rollback.awaitDone();
        saved(first, "m-1");
        saved(last, "m-3");
        busy(fenced);
        nothingOf("m-fenced");
        assertEquals(txOf("m-1"), txOf("m-3"), "the others committed together");
        List<Integer> conns = connsOf(mark, "BEGIN");
        assertEquals(2, conns.size(), "the group and the others' round: " + wire.since(mark));
        assertNotEquals(conns.get(0), conns.get(1), "the next round on another connection: " + conns);
        assertEquals(List.of(), List.copyOf(intake.openSaves()), "no save left open");
    }

    /** Two members of one partition key, on either side of a member refused at the check, commit in call order in the next round. */
    @Test
    void sameKeyMembersAroundARefusedOneKeepCallOrderInTheNextRound() throws Exception {
        open(group(64, 1), 2);
        logTransactions();
        Plug plug = plug("m-plug");
        Future<String> before = call(arrive("m-d"), "P-1", undecided());
        Future<String> fenced = callHeld("m-fenced", "P-1", () -> false);
        Future<String> after = call(arrive("m-a"), "P-1", undecided());

        unplug(plug);
        saved(before, "m-d");
        saved(after, "m-a");
        busy(fenced);
        assertEquals(List.of("m-d", "m-a"), workIn("P-1"), "the partition's items in call order");
        assertEquals(txOf("m-d"), txOf("m-a"), "in one transaction");
    }

    /**
     * A round whose connection was dropped (its ROLLBACK's reply an error) waits for a commit place at the front of the line: a
     * place freed goes to it before a newer group that waited first, and that newer group still saves. Two places: one held by a
     * dropped session whose end the case gates, the other by the group's own dropped session, each gated in turn.
     */
    @Test
    void aRoundWaitingForAConnectionIsServedBeforeANewerGroup() throws Exception {
        open(group(64, 2), 2);
        logTransactions();
        List<Promise<Void>> gates = List.of(Promise.promise(), Promise.promise());
        AtomicInteger terminations = new AtomicInteger();
        intake = new PgIntake(terminationsWaiting(counted, () -> gates.get(terminations.getAndIncrement()).future()), committing(), a.blobs,
                a.messages, a.queue, timer, group(64, 2));
        sql("create function stage() returns trigger language plpgsql as $$ begin "
                + "if new.id = 'm-0' then raise exception 'refused by the test'; end if; "
                + "if new.id = 'm-3' then perform pg_advisory_xact_lock_shared(4343); end if; return new; end $$");
        sql("create trigger stage before insert on work for each row execute function stage()");
        SqlConnection gate = db.pool().getConnection().await();
        closing.add(() -> gate.close().await());
        gate.query("select pg_advisory_lock(4343)").execute().await();
        try {
            PgWire.ErrorReply dropFirst = wire.errorReplyTo(PgWire.query("ROLLBACK"), "08006", "a ROLLBACK reply lost, by the test");
            failedWith(call(arrive("m-0"), "K-0", undecided()), "m-0", "refused by the test");   // its session dropped: one place held
            dropFirst.awaitDone();
            Plug plug = plug("m-plug", "K-9");   // the other place
            Future<String> first = call("m-1", undecided());
            Future<String> fenced = callHeld("m-fenced", "K-1", () -> false);
            Future<String> last = call("m-3", undecided());
            clock.advance(WINDOW);   // the group takes the second slot and waits for a place
            unplug(plug);   // the plug's connection goes to the group, which waits at m-3's item
            SegmentSweepIT.until(() -> lockWaiters() == 1, () -> "the group waits at m-3's item");
            Future<String> newer = call(arrive("m-newer"), "K-2", undecided());
            clock.advance(WINDOW);   // the newer group takes the first slot and waits for a place
            SegmentSweepIT.until(() -> waiting() == 1, () -> "the newer group waits for a place");
            PgWire.ErrorReply dropGroup = wire.errorReplyTo(PgWire.query("ROLLBACK"), "08006", "a ROLLBACK reply lost, by the test");
            gate.query("select pg_advisory_unlock(4343)").execute().await();
            dropGroup.awaitDone();
            busy(fenced);
            SegmentSweepIT.until(() -> waiting() == 2, () -> "the next round waits for a place too");
            gates.get(0).complete();   // the first dropped session ended: one place freed

            saved(first, "m-1");
            saved(last, "m-3");
            saved(newer, "m-newer");
            assertEquals(txOf("m-1"), txOf("m-3"), "the others committed together");
            long roundsLast = count(db.pool(), "select max(n) from txlog where id in ('m-1', 'm-3')");
            long newerFirst = count(db.pool(), "select min(n) from txlog where id = 'm-newer'");
            assertTrue(roundsLast < newerFirst, "the next round's rows before the newer group's: " + roundsLast + " < " + newerFirst);
        } finally {
            gates.forEach(g -> g.tryComplete());
        }
    }

    /**
     * A round waiting for a commit place whose every member is decided meanwhile gives up its place: each fails as abandoned, and
     * the place freed opens no connection for it.
     */
    @Test
    void aRoundWhoseMembersAllDecidedWhileItWaitsGivesUpItsPlace() throws Exception {
        open(group(64, 1), 2);
        List<String> events = new java.util.concurrent.CopyOnWriteArrayList<>();
        Promise<Void> terminating = Promise.promise();
        intake = new PgIntake(terminationsWaiting(counted, terminating.future()), logging(committing(), events), a.blobs, a.messages, a.queue,
                timer, group(64, 1));
        try {
            Plug plug = plug("m-plug");
            Promise<Void> answer = Promise.promise();
            Future<String> first = call("m-1", answer.future());
            Future<String> fenced = callHeld("m-fenced", "K-1", () -> false);
            PgWire.ErrorReply rollback = wire.errorReplyTo(PgWire.query("ROLLBACK"), "08006", "a ROLLBACK reply lost, by the test");
            unplug(plug);
            rollback.awaitDone();
            busy(fenced);
            SegmentSweepIT.until(() -> waiting() == 1, () -> "the next round waits for the one place");
            answer.complete();
            terminating.complete();

            failedWith(first, "m-1", "abandoned");
            assertTrue(causes(first.cause()).stream().noneMatch(c -> c.contains("every save of the group was refused")), "never as unwanted: " + causes(first.cause()));
            SegmentSweepIT.until(() -> held() == 0, () -> "the place freed: " + events);
            assertFalse(events.contains("connect 2"), "no connection for a round given up: " + events);
            nothingOf("m-1");
            stillLocal("m-1");
        } finally {
            terminating.tryComplete();
        }
    }

    /**
     * A member decided while the next round waits for a commit place is left out of that round when it starts: the round runs the
     * others alone, in one transaction, and the decided member fails as abandoned without being asked or run again.
     */
    @Test
    void aMemberDecidedWhileTheNextRoundWaitsForAPlaceIsNotRun() throws Exception {
        open(group(64, 1), 2);
        logTransactions();
        Promise<Void> terminating = Promise.promise();
        intake = new PgIntake(terminationsWaiting(counted, terminating.future()), committing(), a.blobs, a.messages, a.queue,
                timer, group(64, 1));
        try {
            Plug plug = plug("m-plug");
            Promise<Void> answer = Promise.promise();
            Future<String> decided = call("m-1", answer.future());
            Future<String> fenced = callHeld("m-fenced", "K-1", () -> false);
            Future<String> last = call("m-3", undecided());
            PgWire.ErrorReply rollback = wire.errorReplyTo(PgWire.query("ROLLBACK"), "08006", "a ROLLBACK reply lost, by the test");
            int mark = wire.mark();
            unplug(plug);
            rollback.awaitDone();
            busy(fenced);
            SegmentSweepIT.until(() -> waiting() == 1, () -> "the next round waits for the one place");
            answer.complete();
            terminating.complete();

            saved(last, "m-3");
            failedWith(decided, "m-1", "abandoned");
            nothingOf("m-1");
            stillLocal("m-1");
            assertEquals(2, sent(mark, "BEGIN"), "the group and the round of m-3 alone: " + wire.since(mark));
            assertEquals(1, sent(mark, "COMMIT"), wire.since(mark).toString());
            assertEquals(2, intake.groupStats().reruns(), "m-1 and m-3 were the next round's");
            assertEquals(List.of(), List.copyOf(intake.openSaves()), "no save left open");
        } finally {
            terminating.tryComplete();
        }
    }

    /**
     * A member of an exclusive input decided while its group's transaction is open fails abandoned at the last check without being
     * asked whether its input still holds its place; the others save together. Staged by m-3's item insert waiting on a lock.
     */
    @Test
    void aDecidedMemberIsNotAskedWhetherItsInputHolds() throws Exception {
        open(group(64, 1), 2);
        logTransactions();
        sql("create function hold_m3() returns trigger language plpgsql as $$ begin "
                + "if new.id = 'm-3' then perform pg_advisory_xact_lock_shared(4343); end if; return new; end $$");
        sql("create trigger hold_m3 before insert on work for each row execute function hold_m3()");
        SqlConnection gate = db.pool().getConnection().await();
        closing.add(() -> gate.close().await());
        gate.query("select pg_advisory_lock(4343)").execute().await();
        Plug plug = plug("m-plug");
        Promise<Void> answer = Promise.promise();
        AtomicInteger asked = new AtomicInteger();
        Future<String> before = call("m-1", undecided());
        Future<String> decided = callHeld("m-2", "K-1", answer.future(), () -> {
            asked.incrementAndGet();
            return true;
        });
        Future<String> after = call("m-3", undecided());

        unplug(plug);
        SegmentSweepIT.until(() -> lockWaiters() == 1, () -> "the group waits at m-3's item");
        answer.complete();   // decided while the group's transaction is open
        gate.query("select pg_advisory_unlock(4343)").execute().await();

        saved(before, "m-1");
        saved(after, "m-3");
        failedWith(decided, "m-2", "abandoned");
        nothingOf("m-2");
        assertEquals(0, asked.get(), "a decided member is not asked whether its input holds");
        assertEquals(txOf("m-1"), txOf("m-3"), "the others committed together");
    }

    /** The intake's rounds and groups waiting for a commit place now. */
    int waiting() {
        try {
            return ((java.util.Collection<?>) field(intake, "waiting")).size();
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * A COMMIT answered with an error of a class that, on a statement, names no member is never followed by a run again: the
     * commit was sent, so every member fails, out of the open saves once its transaction's status is known, and nothing re-runs.
     */
    @ParameterizedTest
    @ValueSource(strings = {"40001", "08006", "57014"})
    void aFailedCommitNeverRunsTheGroupAgain(String sqlState) throws Exception {
        open(group(64, 1), 2);
        Plug plug = plug("m-plug");
        Map<String, Future<String>> members = new LinkedHashMap<>();
        for (String id : List.of("m-1", "m-2")) members.put(id, call(id, undecided()));
        PgWire.ErrorReply commit = wire.errorInsteadOf(PgWire.query("COMMIT"), sqlState, "a COMMIT failed, by the test");

        int mark = wire.mark();
        unplug(plug);
        commit.awaitDone();
        members.forEach((id, save) -> failedWith(save, id, "a COMMIT failed, by the test"));
        SegmentSweepIT.until(() -> List.copyOf(intake.openSaves()).isEmpty(), () -> "settled once the session ended: aborted");
        for (String id : members.keySet()) nothingOf(id);
        assertEquals(1, sent(mark, "BEGIN"), "no round after a COMMIT was sent: " + wire.since(mark));
        assertEquals(0, intake.groupStats().reruns(), "nothing ran again");
    }

    /** A refused group COMMIT fails every member — none re-run — with nothing of any committed and every body still local. */
    @Test
    void aRefusedGroupCommitFailsEveryMemberAndLeavesTheirBodiesLocal() throws Exception {
        open(group(64, 1), 2);
        sql("create function refuse_at_commit() returns trigger language plpgsql as $$ begin "
                + "if new.id = 'm-2' then raise exception 'commit refused by the test'; end if; return null; end $$");
        sql("create constraint trigger refuse_at_commit after insert on work deferrable initially deferred for each row execute function refuse_at_commit()");
        Plug plug = plug("m-plug");
        Map<String, Future<String>> members = new LinkedHashMap<>();
        for (String id : List.of("m-1", "m-2", "m-3")) members.put(id, call(id, undecided()));

        int mark = wire.mark();
        unplug(plug);
        members.forEach((id, save) -> failedWith(save, id, "commit refused by the test"));
        for (String id : members.keySet()) {
            nothingOf(id);
            stillLocal(id);
        }
        assertEquals(0, intake.groupStats().reruns(), "a refused COMMIT re-runs nobody");
        assertEquals(1, sent(mark, "BEGIN"), "one transaction: " + wire.since(mark));
        assertEquals(1, sent(mark, "COMMIT"), "its one COMMIT: " + wire.since(mark));
        assertEquals(List.of(), List.copyOf(intake.openSaves()), "every member rolled back: none left open");
    }

    /**
     * Review r1 (d): a COMMIT refused by an error reply is no doubt — the server answered, the transaction aborted: every member
     * fails with that refusal itself (never as a commit in doubt) and is out of the open saves at once, no {@code pg_xact_status}
     * asked ({@code openSaves} of the store, which settles nothing, is empty before the intake's is ever called).
     */
    @Test
    void aRefusedGroupCommitAnswersItsOwnCauseAndLeavesNothingOpen() throws Exception {
        open(group(64, 1), 2);
        sql("create function refuse_at_commit() returns trigger language plpgsql as $$ begin "
                + "if new.id = 'm-2' then raise exception 'commit refused by the test'; end if; return null; end $$");
        sql("create constraint trigger refuse_at_commit after insert on work deferrable initially deferred for each row execute function refuse_at_commit()");
        Plug plug = plug("m-plug");
        Map<String, Future<String>> members = new LinkedHashMap<>();
        for (String id : List.of("m-1", "m-2")) members.put(id, call(id, undecided()));

        unplug(plug);
        members.forEach((id, save) -> {
            failedWith(save, id, "commit refused by the test");
            assertTrue(save.cause().getMessage().contains("commit refused by the test"), id + " fails with the refusal itself: " + causes(save.cause()));
            assertTrue(causes(save.cause()).stream().noneMatch(c -> c.contains("pg_xact_status")), id + ": never as a commit in doubt: " + causes(save.cause()));
        });
        assertEquals(List.of(), List.copyOf(a.blobs.openSaves()), "a known abort: every member rolled back at once, nothing left to settle");
        for (String id : members.keySet()) {
            nothingOf(id);
            stillLocal(id);
        }
    }

    /**
     * Review r2 (1): a FATAL error in place of the COMMIT's reply is no known abort — the server committed (its CommandComplete
     * swallowed by the relay), then answered 57P01 and closed the connection: every member fails, yet stays open — the store's open
     * saves, which settle nothing, still hold them — until {@code pg_xact_status} is asked, which settles each committed.
     */
    @Test
    void aFatalErrorAfterTheGroupCommitKeepsEveryMemberOpenUntilItSettlesCommitted() throws Exception {
        open(group(64, 1), 2);
        Plug plug = plug("m-plug");
        Map<String, Future<String>> members = new LinkedHashMap<>();
        for (String id : List.of("m-1", "m-2")) members.put(id, call(id, undecided()));
        PgWire.FatalReply fatal = wire.fatalReplyTo(PgWire.query("COMMIT"));   // the plug's COMMIT is past: the next is the group's

        unplug(plug);
        fatal.awaitDone();
        members.forEach((id, save) -> failedWith(save, id, "57P01"));
        assertEquals(2, List.copyOf(a.blobs.openSaves()).size(), "a FATAL reply is no known abort: both members stay open, their outcome unknown");
        for (String id : members.keySet()) stillLocal(id);

        assertEquals(List.of(), List.copyOf(intake.openSaves()), "asked by pg_xact_status: committed, none left open");
        for (String id : members.keySet()) savedWhole(id);
    }

    /**
     * The server writes its messages in another language ({@code lc_messages}), so the severity of its error reply reads
     * {@code FEHLER} or {@code ERREUR}: a COMMIT it refuses (a deferred trigger raises, SQLSTATE P0001) is still a known abort. The
     * save fails with that refusal itself, nothing of it is in Postgres, it is out of the open saves at once (the store's, which
     * settle nothing) and its body stays local for the sender's retry.
     */
    @ParameterizedTest
    @CsvSource({"de_DE, FEHLER", "fr_FR, ERREUR"})
    void aCommitRefusedByAServerWritingAnotherLanguageIsAKnownAbort(String language, String severity) throws Exception {
        speak(language);
        open(group(64, 1), 2);
        sql("create function refuse_at_commit() returns trigger language plpgsql as $$ begin raise exception 'commit refused by the test'; end $$");
        sql("create constraint trigger refuse_at_commit after insert on work deferrable initially deferred for each row execute function refuse_at_commit()");

        Future<String> save = call("m-1", undecided());
        failedWith(save, "m-1", "commit refused by the test");
        PgException reply = assertInstanceOf(PgException.class, save.cause(), "the save fails with the server's refusal itself, never as a commit in doubt");
        assertEquals(severity, reply.getSeverity(), "fixture: the server writes its severity in " + language);
        assertEquals("P0001", reply.getSqlState(), "the SQLSTATE, which no language changes");
        assertEquals(List.of(), List.copyOf(a.blobs.openSaves()), "a known abort: out of the open saves at once, nothing to settle");
        nothingOf("m-1");
        stillLocal("m-1");
    }

    /**
     * An error reply to the COMMIT whose SQLSTATE is of no class a COMMIT is refused with (XX000, raised by a deferred trigger)
     * is not read as a refusal, whatever language the server writes: the save fails as a commit in doubt and stays open until
     * {@code pg_xact_status} answers — here aborted, so then it is out of the open saves, nothing of it in Postgres, its body local.
     */
    @ParameterizedTest
    @ValueSource(strings = {"en_US", "de_DE"})
    void anErrorReplyOfAnotherClassLeavesTheSaveInDoubtUntilItsXactStatusIsKnown(String language) throws Exception {
        speak(language);
        open(group(64, 1), 2);
        sql("create function fail_at_commit() returns trigger language plpgsql as $$ begin "
                + "raise exception 'commit failed by the test' using errcode = 'XX000'; end $$");
        sql("create constraint trigger fail_at_commit after insert on work deferrable initially deferred for each row execute function fail_at_commit()");

        Future<String> save = call("m-1", undecided());
        failedWith(save, "m-1", "commit failed by the test");
        assertTrue(causes(save.cause()).stream().anyMatch(c -> c.contains("pg_xact_status")), "as a commit in doubt: " + causes(save.cause()));
        assertEquals(1, List.copyOf(a.blobs.openSaves()).size(), "its outcome unknown: the save stays open");
        stillLocal("m-1");

        assertEquals(List.of(), List.copyOf(intake.openSaves()), "asked by pg_xact_status: aborted, none left open");
        nothingOf("m-1");
        stillLocal("m-1");
    }

    /** On a server writing German, a COMMIT that lands answers the save's own id: its rows are in, its local copy gone. */
    @Test
    void aCommitOnAServerWritingAnotherLanguageSaves() throws Exception {
        speak("de_DE");
        open(group(64, 1), 2);

        saved(call("m-1", undecided()), "m-1");
        savedWhole("m-1");
        assertEquals(List.of(), List.copyOf(a.blobs.openSaves()), "committed: nothing open");
    }

    /**
     * The call that sends the COMMIT hands it on, then throws: the COMMIT may have landed, so the save fails as a commit in doubt and
     * stays open until {@code pg_xact_status} answers — here committed, so then its rows are in and its local copy gone.
     */
    @Test
    void aCommitCallThatThrowsAfterHandingTheCommitOnLeavesTheSaveInDoubt() throws Exception {
        open(group(64, 1), 2);
        AtomicReference<Future<Void>> handedOn = new AtomicReference<>();
        intake = new PgIntake(counted, throwingAfterCommit(committing(), handedOn), a.blobs, a.messages, a.queue, timer, group(64, 1));

        Future<String> save = call("m-1", undecided());
        failedWith(save, "m-1", "thrown by the test");
        assertTrue(causes(save.cause()).stream().anyMatch(c -> c.contains("pg_xact_status")), "as a commit in doubt: " + causes(save.cause()));
        assertEquals(1, List.copyOf(a.blobs.openSaves()).size(), "the COMMIT may have landed: the save stays open");
        settled(handedOn.get());   // its reply may never be read: the session is closed after the throw, the COMMIT sent before that
        SegmentSweepIT.until(() -> List.copyOf(intake.openSaves()).isEmpty(), () -> "asked by pg_xact_status: committed, none left open");
        savedWhole("m-1");
    }

    /**
     * The call that sends the COMMIT hands it on, then throws, and the close of that session never completes (a silent peer): the
     * session is dropped without waiting for its close, so the save fails in doubt at once and then settles committed.
     */
    @Test
    void aSessionDroppedAfterAThrowNeverHoldsTheSaveUp() throws Exception {
        open(group(64, 1), 2);
        AtomicReference<Future<Void>> handedOn = new AtomicReference<>();
        intake = new PgIntake(counted, throwingAfterCommit(closingSilently(committing()), handedOn), a.blobs, a.messages, a.queue, timer,
                group(64, 1));

        Future<String> save = call("m-1", undecided());
        failedWith(save, "m-1", "thrown by the test");
        settled(handedOn.get());
        SegmentSweepIT.until(() -> List.copyOf(intake.openSaves()).isEmpty(), () -> "asked by pg_xact_status: committed, none left open");
        savedWhole("m-1");
    }

    /**
     * A save whose write the server refuses is rolled back, and the ROLLBACK is answered with an error without reaching the server:
     * the session may still hold the failed transaction, so it is dropped, never given to the next save, which commits on its own.
     */
    @Test
    void aSessionWhoseRollbackFailedIsNeverGivenToTheNextSave() throws Exception {
        open(group(64, 1), 2);
        sql("create function refuse_first() returns trigger language plpgsql as $$ begin "
                + "if new.id = 'm-1' then raise exception 'refused by the test'; end if; return new; end $$");
        sql("create trigger refuse_first before insert on work for each row execute function refuse_first()");
        PgWire.ErrorReply rollback = wire.errorInsteadOf(PgWire.query("ROLLBACK"), "08006", "a ROLLBACK lost, by the test");

        failedWith(call("m-1", undecided()), "m-1", "refused by the test");
        rollback.awaitDone();
        saved(call("m-2", undecided()), "m-2");
        savedWhole("m-2");
        nothingOf("m-1");
    }

    /**
     * A commit connection that cannot be opened fails the save, its body kept local; a save while the backoff runs fails with the
     * same cause without trying again, and once the backoff ran out the next save tries one connect more.
     */
    @Test
    void aFailedConnectFailsTheSaveAndBacksOff() throws Exception {
        open(group(64, 1), 2);
        AtomicInteger connects = new AtomicInteger();
        Supplier<Future<SqlConnection>> refused = () -> {
            connects.incrementAndGet();
            return Future.failedFuture(new IllegalStateException("connect refused by the test"));
        };
        intake = new PgIntake(counted, refused, a.blobs, a.messages, a.queue, timer, group(64, 1));

        failedWith(call("m-1", undecided()), "m-1", "connect refused by the test");
        failedWith(call("m-2", undecided()), "m-2", "connect refused by the test");
        assertEquals(1, connects.get(), "within the backoff: no connect more");
        clock.advance(Duration.ofMillis(100));
        failedWith(call("m-3", undecided()), "m-3", "connect refused by the test");
        assertEquals(2, connects.get(), "the backoff over: one connect more");
        assertEquals(List.of(), List.copyOf(a.blobs.openSaves()), "an ordinary failed save: nothing open");
        nothingOf("m-1");
        stillLocal("m-1");
    }

    /**
     * Every commit connection busy (one, held by a plug's COMMIT): a save that has no connection within the intake's wait past its
     * group's window (50 ms + 200 ms) is refused at once, nothing of it sent; once the plug is through, the group that takes it later
     * leaves it out, and the next save commits.
     */
    @Test
    void aSaveNoGroupTookWithinTheWaitIsRefused() throws Exception {
        open(group(64, 1), 2);
        intake = new PgIntake(counted, committing(), a.blobs, a.messages, a.queue, null, timer, group(64, 1),
                dev.rail8.core.flow.WorkSignals.NONE, Duration.ofMillis(200));
        Plug plug = plug("m-plug");

        Future<String> save = call("m-1", undecided());
        clock.advance(WINDOW.plusMillis(199));
        assertFalse(save.isComplete(), "not before the wait past the window ran out");
        clock.advance(Duration.ofMillis(1));
        failedWith(save, "m-1", "no commit connection of the intake was free within PT0.2S");
        unplug(plug);
        saved(call("m-2", undecided()), "m-2");
        nothingOf("m-1");
        stillLocal("m-1");
        assertEquals(List.of(), List.copyOf(a.blobs.openSaves()), "refused: nothing open");
    }

    /** A commit connection whose connect gets no answer: the connect's bound fails the save well before any save timeout. */
    @Test
    void aCommitConnectionThatCannotBeOpenedWithinItsBoundFailsTheSave() throws Exception {
        open(group(64, 1), 2);
        intake = new PgIntake(counted, PgIntake.connecting(vertx, Node.connectOptions(new NodeConfig.Pg("127.0.0.1", wire.port(), db.name(),
                pg.getUsername(), pg.getPassword(), 3)), new dev.rail8.runtime.time.VertxTimer(vertx), Duration.ofMillis(200)),
                a.blobs, a.messages, a.queue, timer, group(64, 1));
        PgWire.Held connect = wire.holdNextConnection();
        try {
            long sent = System.nanoTime();
            Future<String> save = call("m-1", undecided());
            assertTrue(settled(save).failed(), "the connect never answered: fails " + save);
            long took = (System.nanoTime() - sent) / 1_000_000;
            assertTrue(took < 2_500, "failed by the connect's bound (PT0.2S) well before a save timeout, after " + took + " ms");
        } finally {
            connect.release();
        }
        nothingOf("m-1");
        stillLocal("m-1");
    }

    /**
     * A commit call that throws drops its session while the client still holds its transaction, and that session's ROLLBACK goes
     * unanswered: its socket is closed at once all the same, and with one commit connection allowed the next save connects only
     * after that close — never two sessions of the intake at once.
     */
    @Test
    void aDroppedSessionCountsUntilItsSocketClosed() throws Exception {
        open(group(64, 1), 2);
        List<String> events = new java.util.concurrent.CopyOnWriteArrayList<>();
        intake = new PgIntake(counted, throwingAtCommit(logging(committing(), events), null, new IllegalStateException("commit threw, by the test")),
                a.blobs, a.messages, a.queue, timer, group(64, 1));
        PgWire.HeldReply rollback = wire.holdReplyTo(PgWire.query("ROLLBACK"));
        try {
            Future<String> first = call("m-1", undecided());
            Future<String> second = call("m-2", undecided());
            failedWith(first, "m-1", "commit threw, by the test");
            saved(second, "m-2");
            int closed = events.indexOf("closed 1");
            assertTrue(closed >= 0 && closed < events.indexOf("connect 2"), "the first closed before the second connects: " + events);
        } finally {
            rollback.release();
        }
    }

    /**
     * A save whose write the server refuses, its ROLLBACK never answered: the commit connection's silence bound closes it, the save
     * fails, and the next save commits on a connection of its own.
     */
    @Test
    void aRollbackNeverAnsweredEndsAtTheConnectionsSilence() throws Exception {
        open(group(64, 1), 2);
        intake = new PgIntake(counted, PgIntake.connecting(vertx, commitOptions(), new dev.rail8.runtime.time.VertxTimer(vertx), Duration.ofSeconds(5),
                Duration.ofMillis(300)), a.blobs, a.messages, a.queue, timer, group(64, 1));
        sql("create function refuse_first() returns trigger language plpgsql as $$ begin "
                + "if new.id = 'm-1' then raise exception 'refused by the test'; end if; return new; end $$");
        sql("create trigger refuse_first before insert on work for each row execute function refuse_first()");
        PgWire.HeldReply rollback = wire.holdReplyTo(PgWire.query("ROLLBACK"));
        try {
            Future<String> first = call("m-1", undecided());
            Future<String> second = call("m-2", undecided());
            failedWith(first, "m-1", "refused by the test");
            saved(second, "m-2");
        } finally {
            rollback.release();
        }
        savedWhole("m-2");
        nothingOf("m-1");
    }

    /**
     * A save whose statement waits for a lock past the commit connection's silence bound: the client closes the socket, which the
     * backend waiting for the lock would not notice. The intake ends that backend, and with one commit connection allowed the save's
     * one run again (a lost connection names no member), which meets the lock too, and then the next save connect only once no other
     * commit session is alive.
     */
    @Test
    void aDroppedSessionWhoseBackendWaitsForALockIsEndedBeforeTheNextConnects() throws Exception {
        open(group(64, 1), 2);
        List<String> events = new java.util.concurrent.CopyOnWriteArrayList<>();
        intake = new PgIntake(counted, alive(PgIntake.connecting(vertx, commitOptions(), new dev.rail8.runtime.time.VertxTimer(vertx), Duration.ofSeconds(5),
                Duration.ofMillis(300)), events), a.blobs, a.messages, a.queue, timer, group(64, 1));
        SqlConnection locker = db.pool().getConnection().await();
        closing.add(() -> locker.close().await());
        locker.query("begin").execute().await();
        locker.query("lock table messages in access exclusive mode").execute().await();
        Future<String> first = call("m-1", undecided());
        assertTrue(settled(first).failed(), "its statement silent past the bound: fails " + first);
        Future<String> second = call("m-2", undecided());
        SegmentSweepIT.until(() -> events.size() == 3, () -> "the next save connects: " + events);
        locker.query("rollback").execute().await();
        assertEquals(List.of("connect 1 with 0 alive", "connect 2 with 0 alive", "connect 3 with 0 alive"), events,
                "each session ended before the next connected");
        saved(second, "m-2");
    }

    /**
     * A dropped session whose close fails, its socket left open inside its transaction: the session is still ended, and with one
     * commit connection allowed the next save connects only once no other commit session is alive.
     */
    @Test
    void aDroppedSessionWhoseCloseFailsIsEndedBeforeTheNextConnects() throws Exception {
        open(group(64, 1), 2);
        List<String> events = new java.util.concurrent.CopyOnWriteArrayList<>();
        intake = new PgIntake(counted, alive(throwingAtCommit(failingClose(JournalWorld.committing(vertx, commitOptions())), null,
                new IllegalStateException("commit threw, by the test")), events), a.blobs, a.messages, a.queue, timer, group(64, 1));
        failedWith(call("m-1", undecided()), "m-1", "commit threw, by the test");
        saved(call("m-2", undecided()), "m-2");
        assertEquals(List.of("connect 1 with 0 alive", "connect 2 with 0 alive"), events, "the first session ended before the second connected");
    }

    /**
     * A group of two whose connect fails, its backoff not started (the timer refuses it): both members fail with the connect's
     * failure, none run again alone on a later connection — a save already taken is never committed past its refusal.
     */
    @Test
    void aFailedConnectFailsItsWholeGroupNoneRunAgain() throws Exception {
        open(group(64, 2), 2);
        AtomicInteger connects = new AtomicInteger();
        Supplier<Future<SqlConnection>> real = committing();
        Supplier<Future<SqlConnection>> secondFails = () -> connects.incrementAndGet() == 2
                ? Future.failedFuture(new IllegalStateException("connect refused by the test")) : real.get();
        dev.rail8.api.Timer noBackoff = (delay, task) -> {
            if (delay.equals(Duration.ofMillis(100))) throw new IllegalStateException("no backoff, by the test");
            return timer.schedule(delay, task);
        };
        intake = new PgIntake(counted, secondFails, a.blobs, a.messages, a.queue, noBackoff, group(64, 2));
        Plug plug = plug("m-plug");
        Future<String> first = call(arrive("m-1"), "K-2", undecided());
        Future<String> second = call(arrive("m-2"), "K-2", undecided());
        clock.advance(WINDOW);
        failedWith(first, "m-1", "connect refused by the test");
        failedWith(second, "m-2", "connect refused by the test");
        unplug(plug);
        assertEquals(2, connects.get(), "no connect more for the group's members");
        nothingOf("m-1");
        nothingOf("m-2");
    }

    /**
     * A group waiting for the one commit place, still held by a dropped session whose backend is being ended, refused whole
     * at its wait: once the place is freed, no connection is opened for it.
     */
    @Test
    void aGroupRefusedWholeWhileItWaitsOpensNoConnection() throws Exception {
        open(group(64, 1), 2);
        List<String> events = new java.util.concurrent.CopyOnWriteArrayList<>();
        Promise<Void> terminating = Promise.promise();
        intake = new PgIntake(terminationsWaiting(counted, terminating.future()), throwingAtCommit(logging(committing(), events), null,
                new IllegalStateException("commit threw, by the test")), a.blobs, a.messages, a.queue, null, timer, group(64, 1),
                dev.rail8.core.flow.WorkSignals.NONE, Duration.ofMillis(200));
        failedWith(call("m-0", undecided()), "m-0", "commit threw, by the test");
        Future<String> refused = call("m-1", undecided());
        clock.advance(WINDOW.plusMillis(200));
        failedWith(refused, "m-1", "no commit connection of the intake was free within PT0.2S");
        terminating.complete();
        SegmentSweepIT.until(() -> held() == 0 || events.contains("connect 2"), () -> "the place freed: " + events);
        assertFalse(events.contains("connect 2"), "no connection for a group refused whole: " + events);
    }

    /** A commit connection the server closed while it waited for the next group is never handed to one: the next save commits. */
    @Test
    void aCommitConnectionTheServerClosedIsNeverHandedToASave() throws Exception {
        open(group(64, 1), 2);
        intake = new PgIntake(counted, JournalWorld.committing(vertx, commitOptions()), a.blobs, a.messages, a.queue, timer, group(64, 1));
        saved(call("m-1", undecided()), "m-1");
        java.util.Collection<?> idle = (java.util.Collection<?>) field(intake, "idle");
        assertEquals(1, idle.size(), "fixture: its connection kept for the next group");
        String ended = db.pool().query("select string_agg(pg_terminate_backend(pid)::text, ',') from pg_stat_activity where application_name = 'intake-commits'")
                .execute().await().iterator().next().getString(0);
        assertEquals("true", ended, "fixture: the one commit session ended by the server");
        SegmentSweepIT.until(idle::isEmpty, () -> "the closed connection out of the idle ones");
        saved(call("m-2", undecided()), "m-2");
        savedWhole("m-2");
    }

    /**
     * Two connects in flight fail one after the other, each starting its backoff (100 ms, then 200 ms): the first backoff's timer
     * leaves the second running, so a save in between fails with the second failure and connects nothing.
     */
    @Test
    void anOlderBackoffNeverEndsANewerOne() throws Exception {
        open(group(64, 2), 2);
        List<Promise<SqlConnection>> connects = new java.util.concurrent.CopyOnWriteArrayList<>();
        Supplier<Future<SqlConnection>> pending = () -> {
            Promise<SqlConnection> connect = Promise.promise();
            connects.add(connect);
            return connect.future();
        };
        intake = new PgIntake(counted, pending, a.blobs, a.messages, a.queue, timer, group(64, 2));
        Future<String> first = call("m-1", undecided());
        Future<String> second = call(arrive("m-2"), "K-2", undecided());
        clock.advance(WINDOW);
        SegmentSweepIT.until(() -> connects.size() == 2, () -> "fixture: both groups connecting, " + connects.size());
        connects.get(0).fail(new IllegalStateException("the first connect refused, by the test"));
        connects.get(1).fail(new IllegalStateException("the second connect refused, by the test"));
        failedWith(first, "m-1", "the first connect refused");
        failedWith(second, "m-2", "the second connect refused");
        clock.advance(Duration.ofMillis(100));
        failedWith(call("m-3", undecided()), "m-3", "the second connect refused");
        assertEquals(2, connects.size(), "the second backoff still runs: no connect more");
    }

    /**
     * A commit connection free, a group in flight on the other: a save waiting for its group's window longer than the intake's
     * wait is not refused, for no connection was busy for it; the window over, it commits.
     */
    @Test
    void aSaveWaitingForItsWindowIsNotRefused() throws Exception {
        open(group(64, 2), 2);
        intake = new PgIntake(counted, committing(), a.blobs, a.messages, a.queue, null, timer, group(64, 2),
                dev.rail8.core.flow.WorkSignals.NONE, Duration.ofMillis(20));
        Plug plug = plug("m-plug");
        Future<String> save = call(arrive("m-1"), "K-2", undecided());
        clock.advance(Duration.ofMillis(20));
        assertFalse(save.isComplete(), "waiting for its window, not refused: " + save);
        clock.advance(WINDOW.minusMillis(20));
        saved(save, "m-1");
        unplug(plug);
    }

    /** A timer that throws when the refusal is scheduled fails the save and leaves its forced record open by nothing. */
    @Test
    void aThrowBeforeTheWriterHasTheSaveReleasesItsRecord() throws Exception {
        open(group(64, 1), 2);
        dev.rail8.api.Timer throwing = (delay, task) -> { throw new IllegalStateException("no timer, by the test"); };
        intake = new PgIntake(counted, committing(), a.blobs, a.messages, a.queue, null, throwing, NodeConfig.IntakeGroup.SINGLE,
                dev.rail8.core.flow.WorkSignals.NONE, Duration.ofMillis(200));
        failedWith(call("m-1", undecided()), "m-1", "no timer, by the test");
        assertEquals(List.of(), List.copyOf(a.blobs.openSaves()), "nothing open");
        nothingOf("m-1");
    }

    /** The intake commits on connections of its own: with every connection of its pool taken, a save still commits. */
    @Test
    void aSaveCommitsWithItsPoolExhausted() throws Exception {
        open(group(64, 1), 1);
        SqlConnection taken = counted.getConnection().await();
        try {
            saved(call("m-1", undecided()), "m-1");
        } finally {
            taken.close().await();
        }
        savedWhole("m-1");
    }

    /**
     * The server committed, then answered the COMMIT with an error of a class a COMMIT is refused with (22P05 as an error
     * delivering a notification after the commit sends it; 40003), in place of its CommandComplete: the reply alone is no proof of
     * a refusal. The transaction's status, asked on another session, says committed: the save answers its own id, its rows are
     * in, its local copy gone and nothing is open.
     */
    @ParameterizedTest
    @ValueSource(strings = {"22P05", "40003"})
    void aRefusingClassAnsweredAfterTheCommitLandedSaves(String sqlState) throws Exception {
        open(group(64, 1), 2);
        PgWire.ErrorReply after = wire.errorReplyTo(PgWire.query("COMMIT"), sqlState, "an error after the commit, by the test");

        Future<String> save = call("m-1", undecided());
        after.awaitDone();
        saved(save, "m-1");
        savedWhole("m-1");
        assertEquals(List.of(), List.copyOf(a.blobs.openSaves()), "committed: nothing open");
    }

    /**
     * The server committed, then answered the COMMIT with an error of a refusing class (40003); before the check reads, the item is
     * claimed and completed (its work row deleted, as a worker's completion does): the ingress record, which outlives the item,
     * still shows the commit, so the save answers its own id.
     */
    @Test
    void aCommitThatLandedSavesWhenItsItemCompletedBeforeTheCheck() throws Exception {
        open(group(64, 1), 2);
        PgWire.ErrorReply after = wire.errorReplyTo(PgWire.query("COMMIT"), "40003", "an error after the commit, by the test");
        PgWire.Held check = wire.holdNext(PgWire.statementStarting("select exists (select 1 from messages"));
        try {
            Future<String> save = call("m-1", undecided());
            after.awaitDone();
            check.awaitReached();
            assertEquals(1, db.pool().query("delete from work where id = 'm-1'").execute().await().rowCount(), "fixture: the item completed");
            check.release();
            saved(save, "m-1");
        } finally {
            check.releaseQuietly();
        }
        assertEquals(1, rows("messages", "m-1"), "its ingress row");
        assertEquals(List.of(), List.copyOf(a.blobs.openSaves()), "committed: nothing open");
    }

    /**
     * A COMMIT refused by a deferred trigger (the transaction aborted) while the transaction id the item's insert answers is
     * swapped for that of a transaction that committed, as a crash can hand an id out again: its status reads committed, yet no
     * record of the group carries the id, so the save is never answered saved. It fails as a commit in doubt, stays open, and
     * nothing of it is in Postgres.
     */
    @Test
    void aRefusedCommitWhoseTransactionIdReadsCommittedIsNeverSaved() throws Exception {
        open(group(64, 1), 2);
        String committed = db.pool().query("select pg_current_xact_id()::text").execute().await().iterator().next().getString(0);
        sql("create function refuse_at_commit() returns trigger language plpgsql as $$ begin raise exception 'commit refused by the test'; end $$");
        sql("create constraint trigger refuse_at_commit after insert on work deferrable initially deferred for each row execute function refuse_at_commit()");
        intake = new PgIntake(counted, xidInstead(committing(), committed), a.blobs, a.messages, a.queue, timer, group(64, 1));

        Future<String> save = call("m-1", undecided());
        failedWith(save, "m-1", "commit refused by the test");
        assertTrue(causes(save.cause()).stream().anyMatch(c -> c.contains("pg_xact_status")), "as a commit in doubt: " + causes(save.cause()));
        assertEquals(1, List.copyOf(a.blobs.openSaves()).size(), "its outcome unknown: the save stays open");
        nothingOf("m-1");
        stillLocal("m-1");
    }

    /**
     * Accepted: a message saved again under its id, whose COMMIT landed and was answered with an error of a refusing class
     * (40003). Its ingress record was there before, so its insert wrote nothing and no record carries the transaction's id: the
     * save fails as a commit in doubt though it landed, and stays open until {@code pg_xact_status} settles it committed.
     */
    @Test
    void aMessageSavedAgainWhoseCommitLandedAfterAnErrorReplyReadsInDoubt() throws Exception {
        open(group(64, 1), 2);
        saved(call("m-1", undecided()), "m-1");
        PgWire.ErrorReply after = wire.errorReplyTo(PgWire.query("COMMIT"), "40003", "an error after the commit, by the test");

        Future<String> again = call("m-1", undecided());
        after.awaitDone();
        failedWith(again, "m-1", "an error after the commit, by the test");
        assertTrue(causes(again.cause()).stream().anyMatch(c -> c.contains("pg_xact_status")), "as a commit in doubt: " + causes(again.cause()));
        assertEquals(2, rows("work", "m-1"), "fixture: the second save's item landed");
        assertEquals(1, List.copyOf(a.blobs.openSaves()).size(), "in doubt: the second save stays open");
        assertEquals(List.of(), List.copyOf(intake.openSaves()), "asked by pg_xact_status: committed, none left open");
    }

    /**
     * The call that sends the COMMIT throws a server's error of a class a COMMIT is refused with (23505), before or after handing
     * the COMMIT on: a throw is no reply of the server, so the save fails as a commit in doubt and stays open — never read as a
     * refusal while the transaction may still commit. Handed on, the COMMIT lands, and {@code pg_xact_status} then saves it. Not
     * handed on, the transaction is ended before the pool's one connection takes the next save, which commits alone.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aServerErrorThrownByTheCommitCallIsNeverARefusal(boolean handOn) throws Exception {
        open(group(64, 1), 1);
        AtomicReference<Future<Void>> handedOn = handOn ? new AtomicReference<>() : null;
        intake = new PgIntake(counted, throwingAtCommit(committing(), handedOn, new PgException("thrown by the test", "ERROR", "23505", null)), a.blobs,
                a.messages, a.queue, timer, group(64, 1));

        Future<String> save = call("m-1", undecided());
        failedWith(save, "m-1", "thrown by the test");
        assertTrue(causes(save.cause()).stream().anyMatch(c -> c.contains("pg_xact_status")), "as a commit in doubt: " + causes(save.cause()));
        assertEquals(1, List.copyOf(a.blobs.openSaves()).size(), "the transaction may still commit: the save stays open");
        if (!handOn) {
            saved(call("m-2", undecided()), "m-2");
            savedWhole("m-2");
            nothingOf("m-1");
            assertEquals(List.of(), List.copyOf(intake.openSaves()), "asked by pg_xact_status: m-1 aborted, none left open");
            return;
        }

        settled(handedOn.get());   // its reply may never be read: the session is closed after the throw, the COMMIT sent before that
        SegmentSweepIT.until(() -> List.copyOf(intake.openSaves()).isEmpty(), () -> "asked by pg_xact_status: committed, none left open");
        savedWhole("m-1");
    }

    /**
     * The relay answers the COMMIT with an error of a refusing class (40003) and never sends it, and does the same to any
     * ROLLBACK, so the server's transaction stays open: the connection — the pool's only one — is closed, never lent again with
     * that transaction, so the next save commits alone, never the first one's rows with it; the first, whatever its status read
     * while the server ended that session, settles aborted with nothing open.
     */
    @Test
    void aCommitAnsweredButNeverSentIsNeverCommittedByTheNextBorrower() throws Exception {
        open(group(64, 1), 1);
        wire.errorInsteadOf(PgWire.query("COMMIT"), "40003", "answered by the test, never sent");
        wire.errorInsteadOf(PgWire.query("ROLLBACK"), "40003", "answered by the test, never sent");

        Future<String> first = call("m-1", undecided());
        failedWith(first, "m-1", "answered by the test, never sent");
        stillLocal("m-1");

        saved(call("m-2", undecided()), "m-2");
        savedWhole("m-2");
        nothingOf("m-1");
        SegmentSweepIT.until(() -> List.copyOf(intake.openSaves()).isEmpty(), () -> "m-1 settled aborted: nothing open");
        nothingOf("m-1");
    }

    /**
     * The call that sends the COMMIT hands it on, then throws, and the relay answers that COMMIT with an error (40003) without
     * sending it: the session, which the client no longer knows to be in a transaction, is closed — never lent again — so the
     * pool's next borrower commits alone; the first settles aborted with nothing open.
     */
    @Test
    void aCommitCallThatThrowsLeavesNoTransactionToTheNextBorrower() throws Exception {
        open(group(64, 1), 1);
        AtomicReference<Future<Void>> handedOn = new AtomicReference<>();
        intake = new PgIntake(counted, throwingAfterCommit(committing(), handedOn), a.blobs, a.messages, a.queue, timer, group(64, 1));
        wire.errorInsteadOf(PgWire.query("COMMIT"), "40003", "answered by the test, never sent");

        Future<String> first = call("m-1", undecided());
        failedWith(first, "m-1", "thrown by the test after the COMMIT was handed on");

        saved(call("m-2", undecided()), "m-2");
        savedWhole("m-2");
        nothingOf("m-1");
        SegmentSweepIT.until(() -> List.copyOf(intake.openSaves()).isEmpty(), () -> "m-1 settled aborted: nothing open");
        nothingOf("m-1");
    }

    /**
     * The commits land, then the body store throws while it takes each one (its memory budget's count broken, so releasing the
     * local copy throws): the bookkeeping of one member never turns a commit that landed into a failed save — the plug and both
     * members of the next group answer their own ids, their rows in.
     */
    @Test
    void aThrowWhileTheBodyTakesItsCommitChangesNoAnswer() throws Exception {
        open(group(64, 1), 2);
        Plug plug = plug("m-plug");
        Map<String, Future<String>> members = new LinkedHashMap<>();
        for (String id : List.of("m-1", "m-2")) members.put(id, call(id, undecided()));
        Object budget = field(a.blobs, "budget");
        java.lang.reflect.Field inUse = budget.getClass().getDeclaredField("inUse");
        inUse.setAccessible(true);
        synchronized (budget) {
            inUse.setLong(budget, 0);   // every release of a local copy now throws
        }

        unplug(plug);
        members.forEach((id, save) -> saved(save, id));
        for (String id : List.of("m-plug", "m-1", "m-2")) savedWhole(id);
        assertEquals(List.of(), List.copyOf(a.blobs.openSaves()), "committed: nothing open");
    }

    /**
     * A group of two whose commit landed but was answered with an error of another class (XX000), so both stay open in doubt;
     * then the body store throws while each takes its commit, as {@code pg_xact_status} settles them: the throw is logged, the
     * lookup answers, and neither save is left open — the second never stranded by the first's throw.
     */
    @Test
    void aThrowWhileAnInDoubtSaveSettlesLeavesNoOtherOpen() throws Exception {
        open(group(64, 1), 2);
        Plug plug = plug("m-plug");
        Map<String, Future<String>> members = new LinkedHashMap<>();
        for (String id : List.of("m-1", "m-2")) members.put(id, call(id, undecided()));
        PgWire.ErrorReply after = wire.errorReplyTo(PgWire.query("COMMIT"), "XX000", "an error after the commit, by the test");
        unplug(plug);
        after.awaitDone();
        members.forEach((id, save) -> failedWith(save, id, "an error after the commit, by the test"));
        assertEquals(2, List.copyOf(a.blobs.openSaves()).size(), "fixture: both in doubt, open");
        Object budget = field(a.blobs, "budget");
        java.lang.reflect.Field inUse = budget.getClass().getDeclaredField("inUse");
        inUse.setAccessible(true);
        synchronized (budget) {
            inUse.setLong(budget, 0);   // every release of a local copy now throws
        }

        assertEquals(List.of(), List.copyOf(intake.openSaves()), "asked by pg_xact_status: committed, none left open");
        for (String id : List.of("m-1", "m-2")) savedWhole(id);
    }

    /** The intake's commit places held now. */
    int held() {
        try {
            return (int) field(intake, "held");
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    static Object field(Object owner, String name) throws ReflectiveOperationException {
        java.lang.reflect.Field f = owner.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(owner);
    }

    /**
     * Review r1 (a): the survivors of a failed group re-run one after the other — with the first re-run's COMMIT held, the next
     * survivor's BEGIN is not sent; released, each saves in a transaction of its own and the poison fails alone.
     */
    @Test
    void theSurvivorsOfAFailedGroupReRunOneAfterTheOther() throws Exception {
        open(group(64, 1), 4);
        logTransactions();
        sql("create function refuse_poison() returns trigger language plpgsql as $$ begin "
                + "if new.id = 'm-poison' then raise exception 'poison refused by the test'; end if; return new; end $$");
        sql("create trigger refuse_poison before insert on work for each row execute function refuse_poison()");
        Plug plug = plug("m-plug");
        Future<String> first = call("m-1", undecided());
        Future<String> second = call("m-2", undecided());
        Future<String> poison = call("m-poison", undecided());
        PgWire.Held firstRerunCommit = wire.holdNext(PgWire.query("COMMIT"));   // the group never commits: the next COMMIT is m-1's re-run

        int mark = wire.mark();
        unplug(plug);
        firstRerunCommit.awaitReached();
        wire.awaitQuiet();
        assertEquals(2, sent(mark, "BEGIN"), "the group's and the first re-run's only: the next waits for its COMMIT: " + wire.since(mark));
        assertFalse(second.isComplete(), "the second survivor is not run while the first re-run is open");
        firstRerunCommit.release();

        saved(first, "m-1");
        saved(second, "m-2");
        failedWith(poison, "m-poison", "poison refused by the test");
        assertNotEquals(txOf("m-1"), txOf("m-2"), "each in a transaction of its own");
        assertEquals(4, sent(mark, "BEGIN"), "the group, then three re-runs: " + wire.since(mark));
    }

    /**
     * A group COMMIT whose reply is lost fails every member and keeps each open — by the group's one xid — until its
     * {@code pg_xact_status} is known: a COMMIT that landed settles every member committed (local copies gone), one that never
     * reached the server every member rolled back (bodies local).
     */
    @Test
    void aLostGroupCommitKeepsEveryMemberOpenUntilItsXactStatusIsKnown() throws Exception {
        open(group(64, 1), 4);
        // the intake's terminations refused, as for a role that may not end them: the cut sessions' backends stay, so one COMMIT still lands
        intake = new PgIntake(terminationsRefused(counted), committing(), a.blobs, a.messages, a.queue, timer, group(64, 1));
        PgWire.Held landed = lostGroupCommit("m-plug-1", "K-1", List.of("m-x1", "m-x2"));
        // P2-16a: the landed group's transaction stays open, holding K-1's lock, until commitAfterCut — the second group under another key
        PgWire.Held lost = lostGroupCommit("m-plug-2", "K-2", List.of("m-y1", "m-y2"));
        assertEquals(4, List.copyOf(intake.openSaves()).size(), "every member of both groups open, their outcome unknown: " + intake.openSaves());
        for (String id : List.of("m-x1", "m-x2", "m-y1", "m-y2")) stillLocal(id);

        landed.commitAfterCut();
        lost.abort();
        SegmentSweepIT.until(() -> rows("work", "m-x1") == 1
                        && count(db.pool(), "select count(*) from pg_stat_activity where datname = current_database() and state like 'idle in transaction%'") == 0,
                () -> "the landed COMMIT visible and the lost one's session gone");

        assertEquals(List.of(), List.copyOf(intake.openSaves()), "both outcomes known: no member left open");
        for (String id : List.of("m-x1", "m-x2")) savedWhole(id);
        for (String id : List.of("m-y1", "m-y2")) {
            nothingOf(id);
            stillLocal(id);
        }
    }

    /**
     * A group of {@code members} behind plug {@code plugId}, all under partition key {@code partition}, whose COMMIT reply is cut: each
     * member fails, its body local.
     */
    PgWire.Held lostGroupCommit(String plugId, String partition, List<String> members) throws Exception {
        Plug plug = plug(plugId, partition);
        List<Future<String>> saves = new ArrayList<>();
        for (String id : members) saves.add(call(arrive(id), partition, undecided()));
        PgWire.Held groupCommit = wire.holdNext(PgWire.query("COMMIT"));
        unplug(plug);
        groupCommit.awaitReached();
        groupCommit.cut();
        for (int i = 0; i < members.size(); i++) {
            assertTrue(settled(saves.get(i)).failed(), members.get(i) + ": its group's COMMIT reply lost, it fails: " + saves.get(i));
        }
        return groupCommit;
    }

    /**
     * A member whose answer is decided while it waits in the gather is dropped at the take: it fails abandoned, nothing is sent for
     * it, its body stays local; the rest commit as one group, no re-run.
     */
    @Test
    void aMemberAbandonedWhileGatheredWritesNothingAndTheRestCommit() throws Exception {
        open(group(64, 1), 2);
        logTransactions();
        Plug plug = plug("m-plug");
        Promise<Void> answer = Promise.promise();
        Future<String> before = call("m-1", undecided());
        Future<String> decided = call("m-2", answer.future());
        Future<String> after = call("m-3", undecided());
        answer.complete();   // the delivery's answer, while the member waits behind the plug

        int mark = wire.mark();
        unplug(plug);
        saved(before, "m-1");
        failedWith(decided, "m-2", "abandoned");
        saved(after, "m-3");

        nothingOf("m-2");
        stillLocal("m-2");
        assertEquals(txOf("m-1"), txOf("m-3"), "the rest committed as one group");
        assertEquals(2, sent(mark, "insert into work"), "nothing sent for the decided member: " + wire.since(mark));
        assertEquals(1, sent(mark, "BEGIN"), "one transaction: " + wire.since(mark));
        assertEquals(0, intake.groupStats().reruns(), "no member re-run");
        assertEquals(List.of(), List.copyOf(intake.openSaves()), "the dropped member rolled back: none left open");
    }

    /**
     * A group whose every member is decided at the take asks no connection: its members fail abandoned while the only connection is
     * still held by the plug's open transaction (concurrency 2 over a pool of one).
     */
    @Test
    void aGroupWhollyDecidedAtTakeFailsWithoutWaitingForAConnection() throws Exception {
        open(group(64, 2), 1);
        Plug plug = plug("m-plug");
        Promise<Void> answer = Promise.promise();
        Future<String> first = call("m-1", answer.future());
        Future<String> second = call("m-2", answer.future());
        answer.complete();
        int mark = wire.mark();
        clock.advance(WINDOW);   // a slot is free: the window takes the two

        failedWith(first, "m-1", "abandoned");   // with the plug's COMMIT still held: the pool's one connection is taken
        failedWith(second, "m-2", "abandoned");
        assertEquals(List.of(), wire.since(mark), "nothing sent for them");
        unplug(plug);
        nothingOf("m-1");
        nothingOf("m-2");
        stillLocal("m-1");
        stillLocal("m-2");
    }

    /**
     * A member decided while its group waits for a connection is dropped once the connection comes: nothing sent for it, the rest
     * commit as one group, no re-run. Staged by holding the pool's second connection at its startup ({@link PgWire#holdNextConnection}).
     */
    @Test
    void aMemberDecidedWhileItsGroupWaitsForAConnectionWritesNothing() throws Exception {
        open(group(64, 2), 2, false);
        logTransactions();
        Plug plug = plug("m-plug");   // on the pool's one open connection
        Promise<Void> answer = Promise.promise();
        // P2-16a: the plug's held COMMIT holds K-1's lock; the group under another key commits while the plug is held
        Future<String> before = call(arrive("m-1"), "K-2", undecided());
        Future<String> decided = call(arrive("m-2"), "K-2", answer.future());
        Future<String> after = call(arrive("m-3"), "K-2", undecided());
        PgWire.Held connecting = wire.holdNextConnection();
        int mark = wire.mark();
        clock.advance(WINDOW);   // the window takes the three: their group asks the pool, which opens its second connection
        connecting.awaitReached();
        answer.complete();
        connecting.release();

        saved(before, "m-1");
        failedWith(decided, "m-2", "abandoned");
        saved(after, "m-3");
        unplug(plug);
        nothingOf("m-2");
        stillLocal("m-2");
        assertEquals(txOf("m-1"), txOf("m-3"), "the rest committed as one group");
        assertEquals(2, sent(mark, "insert into work"), "nothing sent for the decided member: " + wire.since(mark));
        assertEquals(0, intake.groupStats().reruns(), "no member re-run");
    }

    /**
     * A member decided after its rows were sent and before the abandoned check rolls the group back: it fails abandoned, nothing
     * of it commits though its item was inserted; the other members run again together and save in one transaction of their own.
     * Staged by an advisory lock the third member's item insert waits on.
     */
    @Test
    void aMemberAbandonedAtTheCheckRollsTheGroupBackAndTheRestSaveTogether() throws Exception {
        open(group(64, 1), 2);
        logTransactions();
        sql("create sequence m2_items");
        sql("create function hold_m3() returns trigger language plpgsql as $$ begin "
                + "if new.id = 'm-2' then perform nextval('m2_items'); end if; "
                + "if new.id = 'm-3' then perform pg_advisory_xact_lock_shared(4343); end if; return new; end $$");
        sql("create trigger hold_m3 before insert on work for each row execute function hold_m3()");
        SqlConnection gate = db.pool().getConnection().await();
        closing.add(() -> gate.close().await());
        gate.query("select pg_advisory_lock(4343)").execute().await();
        Plug plug = plug("m-plug");
        Promise<Void> answer = Promise.promise();
        Future<String> before = call("m-1", undecided());
        Future<String> decided = call("m-2", answer.future());
        Future<String> after = call("m-3", undecided());

        int mark = wire.mark();
        unplug(plug);
        SegmentSweepIT.until(() -> lockWaiters() == 1, () -> "the group waits at m-3's item, m-2's inserted");
        answer.complete();   // decided while the group's transaction is open
        gate.query("select pg_advisory_unlock(4343)").execute().await();

        saved(before, "m-1");
        failedWith(decided, "m-2", "abandoned");
        saved(after, "m-3");
        assertTrue(count(db.pool(), "select count(*) from m2_items where is_called") == 1, "fixture: m-2's item was inserted, then rolled back");
        nothingOf("m-2");
        stillLocal("m-2");
        savedWhole("m-1");
        savedWhole("m-3");
        assertEquals(txOf("m-1"), txOf("m-3"), "the rest ran again in one transaction");
        assertEquals(2, intake.groupStats().reruns(), "the two undecided members ran again, the decided one did not");
        assertEquals(1, sent(mark, "COMMIT"), "the group never commits, the rest's one transaction does: " + wire.since(mark));
    }

    /** Members of one partition keep their call order in the group's one transaction: the items' seq follows the calls. */
    @Test
    void sameKeyMembersKeepCallOrderInOneTransaction() throws Exception {
        open(group(64, 1), 2);
        logTransactions();
        Plug plug = plug("m-plug");
        List<String> order = List.of("m-d", "m-a", "m-c", "m-b");   // neither sorted nor reversed
        Map<String, Future<String>> members = new LinkedHashMap<>();
        for (String id : order) members.put(id, call(arrive(id), "P-1", undecided()));

        unplug(plug);
        members.forEach((id, save) -> saved(save, id));
        assertEquals(order, workIn("P-1"), "the partition's items in call order");
        long tx = txOf("m-d");
        for (String id : order) assertEquals(tx, txOf(id), id + " in the group's one transaction");
    }

    /**
     * A full backlog — max × concurrency × 16 members queued, here 2 × 1 × 16 — fails the next save Overloaded (retryable) at once:
     * it writes nothing, its body stays local and its save is not left open; the queued members all save once the slot frees.
     */
    @Test
    void aFullBacklogIsOverloaded() throws Exception {
        open(new NodeConfig.IntakeGroup(2, MIB, Duration.ZERO, 1), 2);
        Plug plug = plug("m-plug");
        Map<String, Future<String>> queued = new LinkedHashMap<>();
        for (int i = 0; i < 32; i++) queued.put("m-%02d".formatted(i), call("m-%02d".formatted(i), undecided()));
        Future<String> over = call("m-over", undecided());

        assertTrue(settled(over).failed(), "the 33rd save fails at once: " + over);
        OverloadedException e = assertInstanceOf(OverloadedException.class, over.cause(), "Overloaded: " + causes(over.cause()));
        assertEquals(32, e.capacity(), "the backlog's capacity: max 2 × concurrency 1 × 16");
        assertEquals(33, List.copyOf(intake.openSaves()).size(), "the plug and the 32 queued are open; the refused save is not");
        unplug(plug);
        queued.forEach((id, save) -> saved(save, id));
        nothingOf("m-over");
        stillLocal("m-over");
        assertEquals(List.of(), List.copyOf(intake.openSaves()));
    }

    /**
     * A group stops at its byte limit: a member weighs the bytes it binds, its headers among them, so members of 40 000 header bytes
     * under a 64 KiB limit go one per group, and small members join the last of them.
     */
    @Test
    void aGroupStopsAtItsByteLimit() throws Exception {
        open(new NodeConfig.IntakeGroup(64, 64 * 1024, WINDOW, 1), 2);
        logTransactions();
        Plug plug = plug("m-plug");
        Map<String, Future<String>> members = new LinkedHashMap<>();
        for (String id : List.of("m-p1", "m-p2", "m-p3")) {
            Envelope padded = Envelope.ingress(id, FLOW, Headers.empty().with(Envelope.H_CONTENT_TYPE, "application/xml").with("X-Pad", "x".repeat(40_000)),
                    arrive(id).body());
            members.put(id, call(padded, "K-1", undecided()));
        }
        for (String id : List.of("m-s1", "m-s2")) members.put(id, call(id, undecided()));

        unplug(plug);
        members.forEach((id, save) -> saved(save, id));
        var stats = intake.groupStats();
        assertEquals(4, stats.groups(), "the plug's, then [p1], [p2], [p3 s1 s2]: " + stats);
        assertEquals(6, stats.members(), "six members: " + stats);
        assertTrue(stats.bytes() >= 3 * 40_000L, "the headers' bytes are weighed: " + stats);
        assertNotEquals(txOf("m-p1"), txOf("m-p2"), "two padded members never share a group");
        assertNotEquals(txOf("m-p2"), txOf("m-p3"), "two padded members never share a group");
        assertEquals(txOf("m-p3"), txOf("m-s1"), "small members join the last padded one within the limit");
        assertEquals(txOf("m-p3"), txOf("m-s2"), "small members join the last padded one within the limit");
    }

    /** The case database's sessions write their messages in {@code language} ({@code lc_messages}), from the next connection on. */
    void speak(String language) {
        if (!language.equals("en_US")) pg.addLocale(language);
        sql("alter database \"" + db.name() + "\" set lc_messages = '" + language + ".UTF-8'");
    }

    /**
     * {@code real}, each of whose transactions' {@code commit()} hands the COMMIT on — its future into {@code handedOn} — then throws.
     */
    static Supplier<Future<SqlConnection>> throwingAfterCommit(Supplier<Future<SqlConnection>> real, AtomicReference<Future<Void>> handedOn) {
        return throwingAtCommit(real, handedOn, new IllegalStateException("thrown by the test after the COMMIT was handed on"));
    }

    /** Connections from {@code real} whose {@code close()} closes the session but never completes, as with a silent peer. */
    static Supplier<Future<SqlConnection>> closingSilently(Supplier<Future<SqlConnection>> real) {
        return () -> real.get().map(conn -> proxy(SqlConnection.class, (method, args) -> {
            Object result = invoke(method, conn, args);
            return method.getName().equals("close") && args == null ? Promise.<Void>promise().future() : result;
        }));
    }

    /** {@code real}, whose terminations of a backend ({@code pg_terminate_backend}) are sent only once {@code gate} completed. */
    static Pool terminationsWaiting(Pool real, Future<Void> gate) {
        return terminationsWaiting(real, () -> gate);
    }

    /** {@code real}, each of whose terminations of a backend ({@code pg_terminate_backend}) is sent only once the next of {@code gates} completed. */
    @SuppressWarnings("unchecked")
    static Pool terminationsWaiting(Pool real, Supplier<Future<Void>> gates) {
        return proxy(Pool.class, (method, args) -> {
            Object result = invoke(method, real, args);
            if (!method.getName().equals("preparedQuery") || !((String) args[0]).startsWith("select pg_terminate_backend")) return result;
            Future<Void> gate = gates.get();
            return proxy(io.vertx.sqlclient.PreparedQuery.class, (queryMethod, queryArgs) -> queryMethod.getName().equals("execute") && queryArgs != null
                    ? gate.compose(open -> {
                        try {
                            return (Future<Object>) invoke(queryMethod, result, queryArgs);
                        } catch (Throwable thrown) {
                            return Future.failedFuture(thrown);
                        }
                    }) : invoke(queryMethod, result, queryArgs));
        });
    }

    /** {@code real}, whose terminations of a backend ({@code pg_terminate_backend}) fail, never sent. */
    static Pool terminationsRefused(Pool real) {
        return proxy(Pool.class, (method, args) -> method.getName().equals("preparedQuery") && ((String) args[0]).startsWith("select pg_terminate_backend")
                ? proxy(io.vertx.sqlclient.PreparedQuery.class, (queryMethod, queryArgs) -> Future.failedFuture(new IllegalStateException("termination refused by the test")))
                : invoke(method, real, args));
    }

    /** Connections from {@code real} whose {@code close()} fails at once and leaves the socket open. */
    static Supplier<Future<SqlConnection>> failingClose(Supplier<Future<SqlConnection>> real) {
        return () -> real.get().map(conn -> proxy(SqlConnection.class, (method, args) -> method.getName().equals("close") && args == null
                ? Future.failedFuture(new IllegalStateException("close failed, by the test")) : invoke(method, conn, args)));
    }

    /**
     * Connections from {@code real}, the k-th logging "connect k with n alive" when asked for: n the sessions named {@code
     * intake-commits} on the server then, before it connects.
     */
    Supplier<Future<SqlConnection>> alive(Supplier<Future<SqlConnection>> real, List<String> events) {
        AtomicInteger made = new AtomicInteger();
        return () -> {
            int k = made.incrementAndGet();
            return db.pool().query("select count(*) from pg_stat_activity where application_name = 'intake-commits'").execute().compose(rows -> {
                events.add("connect " + k + " with " + rows.iterator().next().getLong(0) + " alive");
                return real.get();
            });
        };
    }

    /** The options of the intake's commit connections through the relay, named {@code intake-commits} on the server. */
    PgConnectOptions commitOptions() {
        return Node.connectOptions(new NodeConfig.Pg("127.0.0.1", wire.port(), db.name(), pg.getUsername(), pg.getPassword(), 1))
                .addProperty("application_name", "intake-commits");
    }

    /**
     * Connections from {@code real}, the k-th logging "connect k" when asked for and "closed k" once its close completed or its
     * close handler ran.
     */
    @SuppressWarnings("unchecked")
    static Supplier<Future<SqlConnection>> logging(Supplier<Future<SqlConnection>> real, List<String> events) {
        AtomicInteger made = new AtomicInteger();
        return () -> {
            int k = made.incrementAndGet();
            events.add("connect " + k);
            return real.get().map(conn -> proxy(SqlConnection.class, (method, args) -> {
                if (method.getName().equals("closeHandler") && args != null) {
                    io.vertx.core.Handler<Void> handler = (io.vertx.core.Handler<Void>) args[0];
                    return invoke(method, conn, new Object[]{(io.vertx.core.Handler<Void>) gone -> {
                        events.add("closed " + k);
                        if (handler != null) handler.handle(gone);
                    }});
                }
                Object result = invoke(method, conn, args);
                if (method.getName().equals("close") && args == null) ((Future<Void>) result).onComplete(done -> events.add("closed " + k));
                return result;
            }));
        };
    }

    /** Commit connections of the intake's own, through the relay. */
    Supplier<Future<SqlConnection>> committing() {
        return JournalWorld.committing(vertx, Node.connectOptions(new NodeConfig.Pg("127.0.0.1", wire.port(), db.name(), pg.getUsername(), pg.getPassword(), 1)));
    }

    /**
     * Commit connections from {@code real}, whose first transaction's {@code commit()} throws {@code thrown}: after handing the COMMIT
     * on — its future into {@code handedOn} — when {@code handedOn} is given, else without sending it. Later commits go through.
     */
    @SuppressWarnings("unchecked")
    static Supplier<Future<SqlConnection>> throwingAtCommit(Supplier<Future<SqlConnection>> real, AtomicReference<Future<Void>> handedOn,
                                                           RuntimeException thrown) {
        java.util.concurrent.atomic.AtomicBoolean first = new java.util.concurrent.atomic.AtomicBoolean(true);
        return () -> real.get().map(conn -> proxy(SqlConnection.class, (connMethod, connArgs) -> {
            Object began = invoke(connMethod, conn, connArgs);
            if (!connMethod.getName().equals("begin") || connArgs != null) return began;
            return ((Future<Transaction>) began).map(tx -> proxy(Transaction.class, (txMethod, txArgs) -> {
                if (!txMethod.getName().equals("commit") || !first.getAndSet(false)) return invoke(txMethod, tx, txArgs);
                if (handedOn != null) handedOn.set((Future<Void>) invoke(txMethod, tx, txArgs));
                throw thrown;
            }));
        }));
    }

    /**
     * Commit connections from {@code real} on which every statement answers {@code xid} in place of its transaction's id
     * ({@code pg_current_xact_id()::text}), as the id would read had it been handed out again after a crash.
     */
    static Supplier<Future<SqlConnection>> xidInstead(Supplier<Future<SqlConnection>> real, String xid) {
        return () -> real.get().map(conn -> proxy(SqlConnection.class, (method, args) -> {
            if (method.getName().equals("preparedQuery") && args != null && args.length == 1 && args[0] instanceof String sql) {
                return conn.preparedQuery(sql.replace("pg_current_xact_id()::text", "'" + xid + "'::text"));
            }
            return invoke(method, conn, args);
        }));
    }

    interface Call {
        Object call(Method method, Object[] args) throws Throwable;
    }

    @SuppressWarnings("unchecked")
    static <T> T proxy(Class<T> type, Call call) {
        return (T) Proxy.newProxyInstance(PgIntakeGroupIT.class.getClassLoader(), new Class<?>[]{type}, (self, method, args) -> call.call(method, args));
    }

    static Object invoke(Method method, Object target, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    static <T> List<T> concat(java.util.Collection<T> first, java.util.Collection<T> second) {
        List<T> all = new ArrayList<>(first);
        all.addAll(second);
        return all;
    }
}
