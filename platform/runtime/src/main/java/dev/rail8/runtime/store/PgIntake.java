package dev.rail8.runtime.store;

import dev.rail8.api.Body;
import dev.rail8.api.Envelope;
import dev.rail8.api.Timer;
import dev.rail8.core.batch.BatchingWriter;
import dev.rail8.core.batch.OverloadedException;
import dev.rail8.core.flow.FlowWorker;
import dev.rail8.core.flow.Intake;
import dev.rail8.core.flow.WorkSignals;
import dev.rail8.core.flow.Workers;
import dev.rail8.core.queue.WorkQueue;
import dev.rail8.core.record.Snapshot;
import dev.rail8.runtime.blob.TieredBlobStore;
import dev.rail8.runtime.db.PgConnect;
import dev.rail8.runtime.journal.JournalRef;
import dev.rail8.runtime.node.NodeConfig;
import dev.rail8.runtime.pg.PgTx;
import dev.rail8.runtime.queue.PgWorkQueue;
import io.vertx.core.AsyncResult;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.pgclient.PgException;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * The node's {@link Intake}: no row naming a body commits before its record is forced.
 * The ingress body is made durable in the node's journal first ({@link TieredBlobStore#forced}: appended, or its spill
 * persisted, and forced) — on the caller's thread, before the save joins a group, so no statement of it is sent while the record
 * is not forced and a force that fails saves nothing. A body durable already (no local copy) adds no record: its item copies
 * the key's kept ref ({@link PgWorkQueue#enqueue(SqlClient, String, String, int, String, dev.rail8.api.BlobKey)}); a ref of
 * another node's journal makes a plain row that node claims, announced to it once the commit is acknowledged
 * ({@link WorkSignals}). A body of another store is persisted there first, its item naming no ref.
 *
 * <p><b>A body keyed by another message</b> — a call between flows hands the callee the caller's body, its key naming the
 * caller — is kept ({@code body_refs}) in the save's transaction whatever {@code keepInput} says, so the callee reads it by that
 * key after the caller's rows are gone: a local copy is forced and kept as a kept input is; a body durable already gets the
 * key's ref from its source row, no byte copied ({@link TieredBlobStore.Durable#keepIn}). Its item then copies the key's kept
 * ref, so the item and the kept ref name the same place in the journal, and retention keeps the ref while a work row points
 * there. Saves of one local body in flight together each force a record: the item of each names the one kept first, and the
 * segment sweeper frees the others.
 *
 * <p><b>Groups</b>. The save then joins a group through a {@link BatchingWriter}: saves waiting while groups are in
 * flight go together, at most {@link NodeConfig.IntakeGroup#max} of them and {@link NodeConfig.IntakeGroup#bytes} bytes (a
 * member weighs the UTF-8 bytes it binds: ids, flow, keys, its record's headers, props and keys as JSON), a partial group waiting
 * at most the window, at most {@link NodeConfig.IntakeGroup#concurrency} groups in flight; a backlog of {@code max × concurrency
 * × 16} saves full fails the save at once with {@link OverloadedException} (retryable; its body stays local, it is not open). A
 * single save is a group of one ({@link NodeConfig.IntakeGroup#SINGLE}). One Postgres transaction on one connection holds a
 * group: each member's ingress record ({@link PgMessageStore}, outside its batching writer), its body's kept ref ({@code
 * body_refs}) when its flow keeps its input ({@code keepInput}) or the body is keyed by another message, and its work item
 * naming the record's ref ({@link PgWorkQueue}) — or, for a body keyed by another message, copying the kept ref.
 * Its statements go in turns, a turn's statements sent together and the next turn sent only once every reply of this one
 * came: BEGIN alone; the rows — the records as one insert into messages and one
 * into message_keys, then each member's item and kept ref in call order (so one partition's items keep the call order) — the
 * kept ref of a body keyed by another message before its item, which copies it; then,
 * after the last check, COMMIT alone. A failed statement of a turn fails the turn with its own cause (the first failed in the
 * turn's order, never a later statement's aborted transaction) and the transaction rolls back.
 *
 * <p>{@code abandoned} — the delivery's answer — drops a member whose answer is decided when its group is taken and
 * again once the group's connection came: it fails as abandoned, nothing sent for it. Its completion also ends the wait of the
 * body's record for room under {@code RAIL8_JOURNAL_PENDING_BYTES} ({@link TieredBlobStore#forced(dev.rail8.api.BlobKey, Future)}:
 * retryable, nothing reserved).
 *
 * <p><b>The last check</b>. After the rows, just before the commit, every member is asked once, in call order: {@code abandoned}
 * first, then — for a message of an exclusive input, unless its answer is decided — {@code holds}. The check does not stop at the
 * first that fails. A decided member fails as abandoned; one whose input no longer holds its place fails with {@link
 * Intake#notHeld()}, never asked or run again.
 *
 * <p>Commit connections. Each group runs on a connection the intake owns ({@link #connecting}), never one of a pool. A connection
 * counts from its connect until its session is known over, and at most {@link NodeConfig.IntakeGroup#concurrency} count at once: a
 * group finding none free waits for one handed back or freed. A connection serves the next round or group only after its
 * transaction's COMMIT or ROLLBACK answered success; any other end (a failed BEGIN, statement or ROLLBACK, a failed COMMIT, a throw, its socket
 * closed by the server or by its silence bound) drops it: its socket closed at once, never waiting for a ROLLBACK, never used
 * again, so a session that may still hold its transaction never serves another group. Such a session is over once its backend —
 * asked when it connected — is terminated from the pool and has exited; a clean one, once its socket closed. A connection the server closed while it waited is never
 * handed to a group. A failed connect fails the group's saves, retryable; the next connect waits a backoff from {@link
 * #BACKOFF_FIRST}, doubled per failure in a row, at most {@link #BACKOFF_MAX}, and a group meanwhile fails at once with that failure.
 *
 * <p><b>Rounds</b>. One transaction of a group's members is a round; the group's first transaction is its first round, and every
 * round of a group keeps the group's writer slot. A round that rolls back before its commit answers nothing from its transaction,
 * gives every hand-off slot it reserved back, and its members still open run again ({@link GroupStats#reruns}), in call order:
 * <ul>
 * <li>members that failed the last check are answered there; every other member runs again together as the next round;</li>
 * <li>a failed BEGIN, or a statement whose failure names no member's data — no error reply of the server (the connection lost,
 * its socket closed by its silence bound, a throw, a failure of the intake's own checks such as a kept ref's or the admission's),
 * or an error reply of SQLSTATE class 08, 40, 53 or 57 — runs the members again together once; a group of one too;</li>
 * <li>any other error reply to a statement (a member's data, a trigger, a constraint), or a second failure naming no member in a row
 * — counted from the last round rolled back at its check — runs each member again alone, one after the other, so a poison member
 * never fails its neighbours; a run alone, and a round of one that fails here, fails with its own cause.</li>
 * </ul>
 * The next round runs on the round's connection when its ROLLBACK answered success and the connection is still usable, else on
 * the next commit connection, asked at the front of the waiting line: its members are the oldest. A round waiting for one whose
 * every member was decided meanwhile gives up its place, each member failing as abandoned. A member is in one transaction at a
 * time and is never run again once its commit was sent. Each round of a check answers at least one member, and a member runs in
 * at most 2·64 + 1 transactions; the bound that matters is its own deadline: a member decided meanwhile fails at the next
 * round's start, or at its check, and is never committed.
 *
 * <p>Outcomes. Once the commit is acknowledged each member has its ref indexed and its local copy gone, then its save
 * succeeds with its own id; a throw in one member's bookkeeping is logged and changes no answer, for the commit landed. An error reply to the commit whose SQLSTATE is of a
 * class a commit is refused with ({@link PgTx#commitRefused}), whatever language the server writes its messages in, is
 * checked, as some of those classes also come after a commit landed: a member's ingress record inserted by the transaction
 * whose id their items' inserts answered, there, the group is saved as an acknowledged commit is, except that no slot runs its
 * item from that late knowledge: each item's hand-out is taken back uncounted and handed out again by the normal claim; else
 * {@code pg_xact_status} of that id answering aborted, the commit was refused, and every member fails with its refusal, each out
 * of the open saves. The status alone never proves a commit: an id can be handed out again after a crash. The check runs on the
 * pool, not on the commit's connection. Any other outcome of a commit sent may have
 * landed: that check finding neither, its reply never came (the connection lost), came as another error
 * (FATAL or PANIC among them: the session ended), or the call sending it threw. It fails every member but leaves them open, by
 * that transaction id, until {@code pg_xact_status} of it is known — asked at each {@link #openSaves} — or the node restarts.
 * A group none of whose items answered a transaction id (each body another store's) has no id to ask by: a failed commit
 * fails every member with its own failure, as one that may have landed. A save is an open save ({@link #openSaves}) from its record's reservation until its group's commit or rollback is
 * acknowledged, or its force failed. Any failure — of the force, a statement, the commit or the body's own store — fails the
 * save; nothing here throws.
 *
 * @since 0.1
 */
public final class PgIntake implements Intake {

    /** Each transaction id's status: committed, aborted, in progress, or null for one too old to be known. */
    static final String XACT_STATUS = "select x, pg_xact_status(x::xid8) from unnest($1::text[]) x";
    /**
     * One row: whether one of the ingress records ({@code $2} ids, {@code $3} steps, {@code $4} attempts) is visible with an
     * {@code xmin} equal to the low 32 bits of transaction id {@code $1} and a {@code created_at} equal to that transaction's
     * start time {@code $5}; and that transaction's status. A record is never updated, so its {@code xmin} stays the transaction
     * that inserted it, but 32 bits match an id of an earlier epoch too; its {@code created_at}, the inserting transaction's
     * {@code now()}, tells such a record apart.
     */
    static final String WRITTEN = "select exists (select 1 from messages m join unnest($2::text[], $3::int[], $4::int[]) k(id, step, attempt) "
            + "on m.id = k.id and m.step = k.step and m.attempt = k.attempt where m.xmin = $1::xid8::xid and m.created_at = $5::text::timestamptz), "
            + "pg_xact_status($1::xid8)";

    private static final System.Logger LOG = System.getLogger(PgIntake.class.getName());

    /** The wait after a failed connect before the next one, doubled per failure in a row up to {@link #BACKOFF_MAX}. */
    static final Duration BACKOFF_FIRST = Duration.ofMillis(100);
    static final Duration BACKOFF_MAX = Duration.ofSeconds(5);

    /** A commit connection's backend: its pid and its start, so a later backend that took the same pid is never the one ended. */
    static final String BACKEND = "select pg_backend_pid(), backend_start::text from pg_stat_activity where pid = pg_backend_pid()";
    /** Terminates the backend $1 started at $2, waiting at most $3 ms for it to exit: true once it did; no row when it is gone already. */
    static final String TERMINATE = "select pg_terminate_backend(pid, $3) from pg_stat_activity where pid = $1 and backend_start::text = $2";
    /** The longest the intake waits for a dropped commit connection's backend to exit. */
    static final Duration TERMINATE_WAIT = Duration.ofSeconds(5);

    /** A group of one never waits for a window: its writer never schedules one. */
    private static final Timer NO_WINDOW = (delay, task) -> { throw new IllegalStateException("a group of one has no window"); };

    /**
     * The intake's groups since it was built, for the tests and the bench: groups taken by the writer (a group of one counts), their
     * members and the bytes they weighed — never the later rounds — and {@code reruns}, every member of every later round of a group,
     * together or alone (two rounds that each refuse one member of a group of four count 3 + 2).
     *
     * @since 0.1
     */
    public record GroupStats(long groups, long members, long bytes, long reruns) {}

    /**
     * A save in a group: what it writes, its body made durable (null: another store's), its weight and its answer; {@code holds},
     * for a message of an exclusive input, whether that input still holds its place (null for any other input).
     */
    private record Member(Envelope arrived, Snapshot ingress, String flow, String partitionKey, boolean keepInput,
                          Future<?> abandoned, @Nullable BooleanSupplier holds, TieredBlobStore.Durable durable, long weight,
                          Promise<String> answer, AtomicBoolean taken) {

        /** Its answer decided: dropped, nothing sent for it. */
        boolean dropped() {
            return abandoned.isComplete();
        }

        /** Its exclusive input no longer holds its place: refused, nothing saved. */
        boolean notHeld() {
            return holds != null && !holds.getAsBoolean();
        }

        /** A member is itself: two saves are two members whatever they carry (and nothing deep is hashed). */
        @Override public boolean equals(Object o) {
            return this == o;
        }

        @Override public int hashCode() {
            return System.identityHashCode(this);
        }
    }

    /** A group waiting for a commit connection: its promise, and whether it still wants one (a save of it not refused). */
    private record Waiter(Promise<SqlConnection> promise, BooleanSupplier wanted) {}

    /** The answer to a group no longer wanting the connection it waited for: every save of it was refused meanwhile. */
    private static final IllegalStateException UNWANTED = new IllegalStateException("every save of the group was refused while it waited");

    /** A failed connect's backoff: one per failure, so only its own timer ends it. */
    private record Cooling(Throwable cause) {}

    /** An owned connection's session, guarded by {@link #owning}: its backend once asked, whether it may hold no transaction, whether its end began. */
    private static final class Session {
        Integer pid;
        String start;
        boolean clean = true;
        boolean ending;
    }

    /** One group's transaction: its members in call order, the transaction id and start time their items answered. */
    private static final class Group {
        final List<Member> members;
        final Map<Member, FlowWorker.Slot> slots = new HashMap<>();   // a member with a hand-off slot reserved
        final Map<Member, WorkQueue.Item> leased = new ConcurrentHashMap<>();   // a member whose item was written leased
        final Map<Member, String> elsewhere = new ConcurrentHashMap<>();       // a member whose copied ref lies in another node's journal
        final AtomicReference<String> xid = new AtomicReference<>();
        final AtomicReference<String> started = new AtomicReference<>();
        /** Set: the commit failed, yet a record of the group carries its transaction id — learnt late, so no slot runs its item. */
        volatile boolean committedByStatus;
        /** Set: the transaction ended with its COMMIT or its ROLLBACK answered success, so its connection may serve the next group. */
        volatile boolean clean;

        Group(List<Member> members) { this.members = members; }
    }

    /**
     * A round that rolled back before its commit, carrying the cause out: nothing is answered from its transaction. {@code refused}:
     * the members that failed the last check, each with its own failure (empty when a statement or BEGIN failed); {@code noMember}:
     * the failure names no member's data (a failed BEGIN, a failure that is no error reply of the server, or an error reply of a
     * class in {@link #NO_MEMBER_CLASSES}).
     */
    private static final class RolledBack extends RuntimeException {
        private final transient Map<Member, Throwable> refused;
        private final boolean noMember;

        private RolledBack(Throwable cause, Map<Member, Throwable> refused, boolean noMember) {
            super("rolled back before the commit", cause, false, false);
            this.refused = refused;
            this.noMember = noMember;
        }
    }

    /** The members that failed a round's last check, each with its own failure, in call order. */
    private static final class Checked extends RuntimeException {
        private final transient Map<Member, Throwable> refused;

        private Checked(Map<Member, Throwable> refused) {
            super("a member failed the last check before the commit", refused.values().iterator().next(), false, false);
            this.refused = refused;
        }
    }

    /**
     * How a round that failed before its commit for no refused member runs its members again: once together after a failure
     * that names no member, then each alone; a run alone fails with its own cause.
     */
    private enum Rerun {
        /** A failure that names no member runs the members again together, once. */
        TOGETHER,
        /** That together run was taken: the next failure runs each member alone. */
        TAKEN,
        /** A member run alone: any failure is its own. */
        ALONE
    }

    /**
     * The SQLSTATE classes of an error reply that names no member's data: connection (08), transaction rollback such as a deadlock
     * or a serialization failure (40), insufficient resources (53), operator intervention such as a cancel or a shutdown (57).
     */
    static final Set<String> NO_MEMBER_CLASSES = Set.of("08", "40", "53", "57");

    /** A commit the server refused, confirmed aborted by its transaction's status, carrying the refusal out. */
    private static final class Refused extends RuntimeException {
        private Refused(Throwable refusal) {
            super("the commit was refused and its transaction aborted", refusal, false, false);
        }
    }

    /** A commit sent with no outcome known (its reply lost), carried out of the transaction: the members stay open by {@link #xid}. */
    private static final class InDoubt extends RuntimeException {
        private final String xid;

        private InDoubt(String xid, Throwable lost) {
            super("the commit of transaction " + xid + " was sent and its reply lost: its outcome is asked by pg_xact_status", lost, false, false);
            this.xid = xid;
        }
    }

    private final Pool pool;
    private final Supplier<Future<SqlConnection>> connect;
    private final int committers;
    private final Timer timer;
    /** Owned connections whose last transaction ended cleanly, for the next group. */
    private final ConcurrentLinkedDeque<SqlConnection> idle = new ConcurrentLinkedDeque<>();
    /** Owned connections open, each until its session is known over; by identity, for a connection may be a proxy that is not equal to itself. */
    private final Map<SqlConnection, Session> live = new IdentityHashMap<>();
    /** Guards {@link #live}, {@link #held}, {@link #waiting} and the moves into and out of {@link #idle}. */
    private final ReentrantLock owning = new ReentrantLock();
    /** Owned connections connecting or open, each until its session is known over: at most {@link #committers}. */
    private int held;
    /** Groups waiting for a commit connection while {@link #committers} are held, the longest waiting first. */
    private final ArrayDeque<Waiter> waiting = new ArrayDeque<>();
    private final AtomicInteger connectFailures = new AtomicInteger();
    /** Set: a connect failed and its backoff has not passed; a group meanwhile fails with it, connecting nothing. */
    private final AtomicReference<Cooling> cooling = new AtomicReference<>();
    private volatile boolean closed;
    private final Duration wait;   // the longest a save waits for a commit connection past its window; null: no bound of the intake's own
    private final Duration window;
    private final TieredBlobStore blobs;
    private final PgMessageStore messages;
    private Optional<PgVisits> visits = Optional.empty();

    /** Publishes capture receipts only for the original generation forced by an acknowledged intake. */
    public void visits(PgVisits history) {
        visits = Optional.of(history);
    }
    private final PgWorkQueue queue;
    private final Workers workers;   // null: no hand-off
    private final WorkSignals signals;
    private final BatchingWriter<Member> writer;
    /** The members whose group's commit is in doubt, by transaction id. */
    private final Map<String, List<TieredBlobStore.Durable>> inDoubt = new ConcurrentHashMap<>();
    /** The items of those groups written leased to this node, by the same transaction id: given back uncounted once it is known committed. */
    private final Map<String, List<WorkQueue.Item>> leasedInDoubt = new ConcurrentHashMap<>();
    /** The in-doubt ids whose own lookup failed and was logged, until they settle: guarded by {@link #asking}. */
    private final Set<String> warned = new HashSet<>();
    private final ReentrantLock asking = new ReentrantLock();
    private final LongAdder groups = new LongAdder();
    private final LongAdder members = new LongAdder();
    private final LongAdder bytes = new LongAdder();
    private final LongAdder reruns = new LongAdder();

    /** An intake whose every save is a group of one ({@link NodeConfig.IntakeGroup#SINGLE}), handing nothing off. */
    public PgIntake(Pool pool, Supplier<Future<SqlConnection>> connect, TieredBlobStore blobs, PgMessageStore messages, PgWorkQueue queue) {
        this(pool, connect, blobs, messages, queue, null, NO_WINDOW, NodeConfig.IntakeGroup.SINGLE);
    }

    /** An intake whose every save is a group of one, handing its items off to the started workers of {@code workers}. */
    public PgIntake(Pool pool, Supplier<Future<SqlConnection>> connect, TieredBlobStore blobs, PgMessageStore messages, PgWorkQueue queue, Workers workers) {
        this(pool, connect, blobs, messages, queue, workers, WorkSignals.NONE);
    }

    /**
     * {@link #PgIntake(Pool, Supplier, TieredBlobStore, PgMessageStore, PgWorkQueue, Workers)} announcing through {@code signals} each item
     * that copied a ref of another node's journal, once its commit is acknowledged.
     */
    public PgIntake(Pool pool, Supplier<Future<SqlConnection>> connect, TieredBlobStore blobs, PgMessageStore messages, PgWorkQueue queue, Workers workers, WorkSignals signals) {
        this(pool, connect, blobs, messages, queue, Objects.requireNonNull(workers, "workers"), NO_WINDOW, NodeConfig.IntakeGroup.SINGLE, signals);
    }

    /** An intake grouping its saves as {@code group} says, its window on {@code timer}, handing nothing off. */
    public PgIntake(Pool pool, Supplier<Future<SqlConnection>> connect, TieredBlobStore blobs, PgMessageStore messages, PgWorkQueue queue, Timer timer, NodeConfig.IntakeGroup group) {
        this(pool, connect, blobs, messages, queue, null, timer, group);
    }

    /**
     * An intake grouping its saves as {@code group} says, its window on {@code timer}, handing its items off to the started workers
     * of {@code workers} (null: none), leased to the node of {@code queue} — a queue of no node hands nothing off.
     */
    public PgIntake(Pool pool, Supplier<Future<SqlConnection>> connect, TieredBlobStore blobs, PgMessageStore messages, PgWorkQueue queue, Workers workers, Timer timer, NodeConfig.IntakeGroup group) {
        this(pool, connect, blobs, messages, queue, workers, timer, group, WorkSignals.NONE);
    }

    /**
     * {@link #PgIntake(Pool, Supplier, TieredBlobStore, PgMessageStore, PgWorkQueue, Workers, Timer, NodeConfig.IntakeGroup)} announcing through
     * {@code signals} each item written plain that copied a ref of another node's journal — to that node, for its flow — once its
     * group's commit is acknowledged.
     */
    public PgIntake(Pool pool, Supplier<Future<SqlConnection>> connect, TieredBlobStore blobs, PgMessageStore messages, PgWorkQueue queue, Workers workers, Timer timer, NodeConfig.IntakeGroup group,
                    WorkSignals signals) {
        this(pool, connect, blobs, messages, queue, workers, timer, group, signals, null);
    }

    /**
     * As the constructor above, a save refused that has no commit connection {@code wait} past its group's window — every one
     * busy with a group in flight or still closing — it fails at once, nothing sent for it. A null {@code wait} refuses none: the
     * save waits its caller's deadline.
     */
    public PgIntake(Pool pool, Supplier<Future<SqlConnection>> connect, TieredBlobStore blobs, PgMessageStore messages, PgWorkQueue queue, Workers workers, Timer timer, NodeConfig.IntakeGroup group,
                    WorkSignals signals, Duration wait) {
        this.wait = wait;
        this.window = group.window();
        this.signals = Objects.requireNonNull(signals, "signals");
        this.pool = Objects.requireNonNull(pool, "pool");
        this.connect = Objects.requireNonNull(connect, "connect");
        this.committers = group.concurrency();
        this.timer = timer;
        this.blobs = Objects.requireNonNull(blobs, "blobs");
        this.messages = Objects.requireNonNull(messages, "messages");
        this.queue = Objects.requireNonNull(queue, "queue");
        this.workers = queue.node().isPresent() ? workers : null;
        this.writer = new BatchingWriter<>(this::run, timer, new BatchingWriter.Options(group.max(), group.window(), group.concurrency(),
                group.max() * group.concurrency() * 16), Member::weight, group.bytes());
    }

    /**
     * The intake's commit connections: each opened to {@code options} through {@link PgConnect#open}, its attempt bound by
     * {@code bound} on {@code timer}, never a connection of a pool shared with anything else; none closed for its silence.
     */
    public static Supplier<Future<SqlConnection>> connecting(Vertx vertx, PgConnectOptions options, Timer timer, Duration bound) {
        return connecting(vertx, options, timer, bound, null);
    }

    /**
     * As {@link #connecting(Vertx, PgConnectOptions, Timer, Duration)}, each connection closed by the client once its socket reads
     * and writes no byte for {@code silence}, as a pooled connection of the node is: a statement or ROLLBACK the server never
     * answers fails then, and the connection with it.
     */
    public static Supplier<Future<SqlConnection>> connecting(Vertx vertx, PgConnectOptions options, Timer timer, Duration bound, Duration silence) {
        Objects.requireNonNull(vertx, "vertx");
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(timer, "timer");
        Objects.requireNonNull(bound, "bound");
        return () -> PgConnect.open(vertx, options, timer, bound, silence).map(c -> c);
    }

    /** Closes the commit connections waiting for a group, and every one a group hands back from now on; not awaited. */
    public void close() {
        closed = true;
        for (SqlConnection conn = idle.pollFirst(); conn != null; conn = idle.pollFirst()) dropped(conn);
    }

    /** The groups' totals since this intake was built. */
    public GroupStats groupStats() {
        return new GroupStats(groups.sum(), members.sum(), bytes.sum(), reruns.sum());
    }

    /**
     * The refs of the saves open now: the journal's segment sweeper keeps their segments. A group whose commit is in doubt is
     * asked first ({@code pg_xact_status}, blocking — on a virtual thread): committed, each of its members is done as a committed
     * save is (its ref indexed, its local copy gone); aborted or too old to be known, as a rolled-back one (rows it may have pin by
     * themselves); in progress, they stay open. Every in-doubt id is asked in one statement; when it fails, each id is asked on its
     * own and an id whose own lookup fails stays in doubt — never taken as an abort or a commit — with one WARNING the
     * first time (its id and the failure), none again until it settled. A lookup failing never fails this call: the saves still
     * open are answered, every in-doubt one among them when no lookup could run.
     */
    public Collection<JournalRef> openSaves() {
        if (!inDoubt.isEmpty()) settle();
        return blobs.openSaves();
    }

    private void settle() {
        asking.lock();
        try {
            String[] xids = inDoubt.keySet().toArray(String[]::new);
            AsyncResult<RowSet<Row>> batched = status(xids);
            if (batched.succeeded()) {
                settle(batched.result());
                return;
            }
            for (String xid : xids) {   // the batched lookup failed: one id it cannot answer pins only its own saves
                AsyncResult<RowSet<Row>> own = status(xid);
                if (own.succeeded()) settle(own.result());
                else if (warned.add(xid)) {
                    LOG.log(System.Logger.Level.WARNING, "the commit outcome of transaction " + xid + " cannot be asked (pg_xact_status failed: "
                            + own.cause() + "): its saves stay open and their journal segments kept until a lookup answers", own.cause());
                }
            }
        } finally {
            asking.unlock();
        }
    }

    /** The statuses of {@code xids} — the failure as an outcome, never thrown (a throw while sending included). */
    private AsyncResult<RowSet<Row>> status(String... xids) {
        return Future.<Void>succeededFuture().compose(start -> pool.preparedQuery(XACT_STATUS).execute(Tuple.tuple().addArrayOfString(xids)))
                .transform((AsyncResult<RowSet<Row>> asked) -> Future.succeededFuture(asked)).await();
    }

    /**
     * Each id {@code statuses} answers done, its saves committed or rolled back, unless in progress; its warned mark dropped. A
     * save that throws while it takes its outcome is logged at WARNING, and the others still take theirs.
     */
    private void settle(RowSet<Row> statuses) {
        for (Row r : statuses) {
            String status = r.getString(1);
            if ("in progress".equals(status)) continue;
            String xid = r.getString(0);
            warned.remove(xid);
            List<WorkQueue.Item> leased = leasedInDoubt.remove(xid);
            if ("committed".equals(status) && leased != null) leased.forEach(this::givenBack);
            for (TieredBlobStore.Durable save : inDoubt.remove(xid)) {
                try {
                    if ("committed".equals(status)) save.committed();
                    else save.rolledBack();
                } catch (RuntimeException | Error thrown) {
                    LOG.log(System.Logger.Level.WARNING, "a body saved in transaction " + xid + " (" + status + ") failed to take its outcome: "
                            + thrown, thrown);
                }
            }
        }
    }

    /**
     * {@code item}, written leased to this node by a commit known committed only from its status, taken back uncounted ({@link
     * PgWorkQueue#uncount}) and its flow's worker woken, so the normal claim hands it out as its first attempt; a row handed out
     * again since is left to that hand-out. Not awaited: a slow statement holds up no other settlement. A failed statement is
     * logged at WARNING: the row is claimed at its lease end.
     */
    private void givenBack(WorkQueue.Item item) {
        Future.<Boolean>succeededFuture().compose(start -> queue.uncount(item.seq(), item.attempts())).onComplete(back -> givenBack(item, back));
    }

    private void givenBack(WorkQueue.Item item, AsyncResult<Boolean> back) {
        if (back.failed()) {
            LOG.log(System.Logger.Level.WARNING, "the item of message " + item.messageId() + " of flow " + item.flow() + ", committed in doubt, "
                    + "could not be given back uncounted; it is claimed at its lease end: " + back.cause(), back.cause());
        } else if (back.result() && workers != null) {
            try {
                workers.wake(item.flow());
            } catch (RuntimeException | Error thrown) {
                LOG.log(System.Logger.Level.WARNING, "waking the worker of flow " + item.flow() + " failed; its poll finds the row: " + thrown, thrown);
            }
        }
    }

    /**
     * {@code saves} in doubt under {@code xid}, as a commit whose reply was lost leaves its group's members ({@link #notCommitted});
     * for the tests, which cannot make Postgres assign an id it refuses to answer for.
     */
    void inDoubt(String xid, List<TieredBlobStore.Durable> saves) {
        inDoubt.put(xid, saves);
    }

    @Override
    public Future<String> save(Envelope arrived, Snapshot ingress, String flow, String partitionKey, boolean keepInput, Future<?> abandoned,
                               @Nullable BooleanSupplier holds) {
        Body body = arrived.body();
        boolean ours = body.store() == blobs;
        // from a completed future on, so a store that throws fails the save instead of escaping it
        return Future.<Void>succeededFuture()
                .compose(start -> ours ? blobs.forced(body.key(), abandoned) : body.store().persist(body.key()).map((TieredBlobStore.Durable) null))
                .compose(durable -> joined(arrived, ingress, flow, partitionKey, keepInput, abandoned, holds, durable));
    }

    /**
     * The save, its body made durable as {@code durable} says, handed to the writer; a throw before the writer has it fails the
     * save and takes it out of the open saves, so its forced record is never kept open by a save that never ran.
     */
    private Future<String> joined(Envelope arrived, Snapshot ingress, String flow, String partitionKey, boolean keepInput, Future<?> abandoned,
                                  @Nullable BooleanSupplier holds, TieredBlobStore.Durable durable) {
        Member m = null;
        try {
            long weight = PgMessageStore.weight(ingress) + PgMessageStore.utf8(arrived.id()) + PgMessageStore.utf8(flow) + PgMessageStore.utf8(partitionKey);
            Member member = new Member(arrived, ingress, flow, partitionKey, keepInput, abandoned, holds, durable, weight, Promise.promise(), new AtomicBoolean());
            m = member;
            if (wait != null) {   // past the window, which a free connection never waits beyond
                Timer.Cancellable deadline = timer.schedule(window.plus(wait), () -> refused(member));
                member.answer().future().onComplete(answered -> deadline.cancel());
            }
            // fails for a full backlog (never handed to a group) or a failed run, i.e. a throw out of run or its chain, which
            // the writer makes the batch's failure; a closed writer would fail it too, but this intake never closes its writer
            writer.save(member).onFailure(refused -> fail(member, refused));
            return member.answer().future();
        } catch (RuntimeException | Error thrown) {
            if (m == null) {
                if (durable != null) durable.rolledBack();
                return Future.failedFuture(thrown);
            }
            if (m.taken().compareAndSet(false, true)) fail(m, thrown);   // one a group took already is the group's to answer
            return m.answer().future();
        }
    }

    /**
     * The writer's sink: {@code batch} as a group, answering each member — never failing, never blocking (the window fires on an
     * event loop). A member whose answer is decided is dropped first, nothing asked for it. The future completes once every round
     * of the group ended, so the group keeps its writer slot until then.
     */
    private Future<Void> run(List<Member> batch) {
        List<Member> open = new ArrayList<>(batch.size());
        for (Member m : batch) {
            if (m.taken().get()) continue;   // one refused already is its refusal's to answer
            if (!m.dropped()) open.add(m);
            else if (m.taken().compareAndSet(false, true)) fail(m, abandoned(m));
        }
        groups.increment();
        members.add(open.size());
        for (Member m : open) bytes.add(m.weight());
        if (open.isEmpty()) return Future.succeededFuture();
        return committer(() -> open.stream().anyMatch(m -> !m.taken().get()), false).transform(got -> {   // each member taken once a connection came; one refused while it waited is left out
            List<Member> took = new ArrayList<>(open.size());
            for (Member m : open) if (m.taken().compareAndSet(false, true)) took.add(m);
            if (took.isEmpty()) {
                if (got.succeeded()) handedBack(got.result(), true);
                return Future.succeededFuture();
            }
            return round(got, took, Rerun.TOGETHER, List.of());
        });
    }

    /**
     * One round of a group: {@code members} as one transaction on the connection {@code got}, its decided members dropped first;
     * then {@code rest}, each alone, one after the other. A failed connect fails every member and every one of {@code rest} with its
     * failure, retryable as any failed save. A round whose every member was decided while it waited for its connection gave up its
     * place: each fails as abandoned. A round that rolled back before its commit goes on as {@link #rolledBack} says; one whose
     * commit failed is {@linkplain #notCommitted not committed}, never run again.
     */
    private Future<Void> round(AsyncResult<SqlConnection> got, List<Member> members, Rerun rerun, List<Member> rest) {
        if (got.failed()) {
            if (got.cause() == UNWANTED) {   // every member was decided while the round waited for its connection
                for (Member m : members) fail(m, abandoned(m));
                return alone(null, rest);
            }
            for (Member m : members) fail(m, got.cause());
            for (Member m : rest) fail(m, got.cause());
            return Future.succeededFuture();
        }
        SqlConnection conn = got.result();
        Group g = new Group(undropped(members));
        if (g.members.isEmpty()) return alone(kept(conn, true, !rest.isEmpty()), rest);
        return Future.<Void>succeededFuture().compose(start -> transaction(conn, g))   // a throw too ends here, unclean
                .transform(outcome -> {   // the connection kept, handed back or dropped first; then the members answered, out of the open saves first
                    if (outcome.succeeded()) {
                        SqlConnection next = kept(conn, true, !rest.isEmpty());
                        answered(g);
                        return alone(next, rest);
                    }
                    if (outcome.cause() instanceof RolledBack rolledBack) return rolledBack(conn, g, rolledBack, rerun, rest);
                    SqlConnection next = kept(conn, g.clean, !rest.isEmpty());
                    if (outcome.cause() instanceof Refused refused) notCommitted(g, refused.getCause(), false);
                    else notCommitted(g, outcome.cause(), true);
                    return alone(next, rest);
                });
    }

    /**
     * {@code g}, rolled back on {@code conn} before its commit, answers nothing from its transaction; every slot of it is given
     * back before any member runs again, and the next round, if any, runs on {@code conn} when its ROLLBACK answered success:
     * <ul>
     * <li>a member run alone fails with its own cause, and the chain goes on with {@code rest};</li>
     * <li>members that failed the last check fail with their own failure, for good, and every other member runs again together,
     * a failure naming no member allowed its together run again;</li>
     * <li>a failure that names no member runs every member again together, once in a row;</li>
     * <li>any other failure, or a second one naming no member in a row, runs each member again alone, in call order — a group of
     * one fails with its cause.</li>
     * </ul>
     */
    private Future<Void> rolledBack(SqlConnection conn, Group g, RolledBack rolledBack, Rerun rerun, List<Member> rest) {
        if (rerun == Rerun.ALONE) {
            SqlConnection next = kept(conn, g.clean, !rest.isEmpty());
            for (Member m : g.members) fail(m, rolledBack.refused.getOrDefault(m, rolledBack.getCause()));
            cancelSlots(g, false);
            return alone(next, rest);
        }
        if (!rolledBack.refused.isEmpty()) {
            List<Member> others = new ArrayList<>(g.members.size());
            for (Member m : g.members) if (!rolledBack.refused.containsKey(m) && !m.answer().future().isComplete()) others.add(m);
            SqlConnection next = kept(conn, g.clean, !others.isEmpty());
            rolledBack.refused.forEach(PgIntake::fail);
            cancelSlots(g, false);
            return others.isEmpty() ? Future.succeededFuture() : again(next, others, Rerun.TOGETHER, List.of());
        }
        if (rerun == Rerun.TOGETHER && rolledBack.noMember) {
            SqlConnection next = kept(conn, g.clean, true);
            cancelSlots(g, false);
            return again(next, g.members, Rerun.TAKEN, List.of());
        }
        if (g.members.size() == 1) {
            handedBack(conn, g.clean);
            fail(g.members.getFirst(), rolledBack.getCause());
            cancelSlots(g, false);
            return Future.succeededFuture();
        }
        SqlConnection next = kept(conn, g.clean, true);
        cancelSlots(g, false);
        return again(next, List.of(g.members.getFirst()), Rerun.ALONE, g.members.subList(1, g.members.size()));
    }

    /** The first of {@code rest} run alone on {@code conn} (null: the next commit connection), then the others; none: done. */
    private Future<Void> alone(@Nullable SqlConnection conn, List<Member> rest) {
        if (rest.isEmpty()) return Future.succeededFuture();
        return again(conn, List.of(rest.getFirst()), Rerun.ALONE, rest.subList(1, rest.size()));
    }

    /**
     * {@code members} run again as the next round of their group ({@link GroupStats#reruns}), on {@code conn} when the chain kept
     * it, else on the next commit connection, asked at the front of the waiting line while a member is undropped.
     */
    private Future<Void> again(@Nullable SqlConnection conn, List<Member> members, Rerun rerun, List<Member> rest) {
        reruns.add(members.size());
        Future<SqlConnection> got = conn != null ? Future.succeededFuture(conn) : committer(() -> members.stream().anyMatch(m -> !m.dropped()), true);
        return got.transform(next -> round(next, members, rerun, rest));
    }

    /**
     * {@code conn}, after a round, kept for the group's next round when {@code more} follow, its transaction ended {@code clean} and
     * it is still usable (the intake open, its session neither ending nor gone); else handed back — dropped when not clean — and null.
     */
    private @Nullable SqlConnection kept(SqlConnection conn, boolean clean, boolean more) {
        if (more && clean) {
            owning.lock();
            try {
                Session session = live.get(conn);
                if (!closed && session != null && !session.ending) return conn;
            } finally {
                owning.unlock();
            }
        }
        handedBack(conn, clean);
        return null;
    }

    /**
     * A commit connection: one a group handed back clean, else a new one while fewer than {@link #committers} are held, else
     * the first one handed back or freed while the group is still {@code wanted} (a save of it not refused), waiting at the end
     * of the line — at its {@code front} for a group's later round, whose members are the oldest. While a failed connect's backoff
     * runs, the failure of that connect, connecting nothing.
     */
    private Future<SqlConnection> committer(BooleanSupplier wanted, boolean front) {
        owning.lock();
        try {
            SqlConnection ready = idle.pollFirst();
            if (ready != null) {
                live.get(ready).clean = false;
                return Future.succeededFuture(ready);
            }
            Cooling last = cooling.get();
            if (last != null) return Future.failedFuture(last.cause());
            if (held >= committers) {
                Promise<SqlConnection> queued = Promise.promise();
                if (front) waiting.addFirst(new Waiter(queued, wanted));
                else waiting.addLast(new Waiter(queued, wanted));
                return queued.future();
            }
            held++;
        } finally {
            owning.unlock();
        }
        return opened();
    }

    /**
     * A new commit connection for a group, in a place the caller holds, its backend asked first ({@link #BACKEND}); counted until
     * its session is known over ({@link #gone}). A connect that fails, or a backend not answered, gives
     * the place back and starts the backoff (none for an intake without a timer), which only its own timer ends.
     */
    private Future<SqlConnection> opened() {
        return Future.<SqlConnection>succeededFuture().compose(start -> connect.get()).transform(got -> {
            if (got.failed()) {
                Future<SqlConnection> failed = cooled(got.cause());
                freed();
                return failed;
            }
            SqlConnection conn = got.result();
            Session session = new Session();
            owning.lock();
            try {
                live.put(conn, session);
            } finally {
                owning.unlock();
            }
            conn.closeHandler(gone -> socketClosed(conn));   // by the server or its silence too
            return Future.<RowSet<Row>>succeededFuture().compose(start -> conn.query(BACKEND).execute()).transform(asked -> {
                if (asked.failed()) {
                    Future<SqlConnection> failed = cooled(asked.cause());
                    dropped(conn);   // clean: no transaction began on it
                    return failed;
                }
                Row backend = asked.result().iterator().next();
                owning.lock();
                try {
                    session.pid = backend.getInteger(0);
                    session.start = backend.getString(1);
                    session.clean = false;   // a group's from now on
                } finally {
                    owning.unlock();
                }
                connectFailures.set(0);
                return Future.succeededFuture(conn);
            });
        });
    }

    /** {@code cause}, a connect's failure, starting its backoff. */
    private Future<SqlConnection> cooled(Throwable cause) {
        Cooling now = new Cooling(cause);
        cooling.set(now);
        int failures = connectFailures.incrementAndGet();
        Duration delay = BACKOFF_FIRST.multipliedBy(1L << Math.min(failures - 1, 6));
        try {
            timer.schedule(delay.compareTo(BACKOFF_MAX) > 0 ? BACKOFF_MAX : delay, () -> cooling.compareAndSet(now, null));
        } catch (RuntimeException noTimer) {   // a group of one's intake has no timer: no backoff
            cooling.compareAndSet(now, null);
        }
        return Future.failedFuture(cause);
    }

    /** {@code conn}'s socket closed: a clean one's session is over; one that may hold a transaction has its backend ended first. */
    private void socketClosed(SqlConnection conn) {
        boolean clean;
        owning.lock();
        try {
            Session session = live.get(conn);
            if (session == null) return;
            clean = session.clean;
        } finally {
            owning.unlock();
        }
        if (clean) gone(conn);
        else ending(conn);
    }

    /**
     * {@code conn}, which may hold a transaction, ended for good: its backend terminated from the intake's pool ({@link #TERMINATE},
     * waiting at most {@link #TERMINATE_WAIT} for it to exit), and only then its place freed, so no replacement opens while the old
     * session may still hold its transaction and its locks — a backend waiting for a lock or inside a statement does not notice its
     * socket closed. Postgres lets a role terminate its own backends. A termination that fails or times out frees the place all
     * the same, logged at WARNING: the session ends when its backend next reads its closed socket.
     */
    private void ending(SqlConnection conn) {
        Session session;
        owning.lock();
        try {
            session = live.get(conn);
            if (session == null || session.ending) return;
            session.ending = true;
            idle.removeIf(c -> c == conn);
        } finally {
            owning.unlock();
        }
        if (session.pid == null) {   // its backend never answered: no transaction began on it
            gone(conn);
            return;
        }
        Future<RowSet<Row>> terminated;
        try {
            terminated = pool.preparedQuery(TERMINATE).execute(Tuple.of(session.pid, session.start, TERMINATE_WAIT.toMillis()));
        } catch (RuntimeException thrown) {
            terminated = Future.failedFuture(thrown);
        }
        terminated.onComplete(done -> {
            if (done.failed() || (done.result().iterator().hasNext() && !Boolean.TRUE.equals(done.result().iterator().next().getBoolean(0)))) {
                LOG.log(System.Logger.Level.WARNING, "the backend " + session.pid + " of a dropped commit connection was not known to end ("
                        + (done.failed() ? done.cause() : "not exited within " + TERMINATE_WAIT) + "); its place is freed all the same",
                        done.failed() ? done.cause() : null);
            }
            gone(conn);
        });
    }

    /** {@code conn}'s session known over: out of the live and idle ones, its place freed — once, whichever end came first. */
    private void gone(SqlConnection conn) {
        owning.lock();
        try {
            if (live.remove(conn) == null) return;
            idle.removeIf(c -> c == conn);
        } finally {
            owning.unlock();
        }
        freed();
    }

    /**
     * One held place given back: to the group still wanted that waited longest, which connects in it (or fails with a backoff
     * running), else free.
     */
    private void freed() {
        Promise<SqlConnection> next;
        List<Waiter> unwanted = new ArrayList<>();
        owning.lock();
        try {
            next = nextWanted(unwanted);
            if (next == null) held--;
        } finally {
            owning.unlock();
        }
        unwanted.forEach(w -> w.promise().fail(UNWANTED));
        if (next == null) return;
        Cooling last = cooling.get();
        if (last == null) {
            opened().onComplete(next);
        } else {
            next.fail(last.cause());
            freed();
        }
    }

    /**
     * {@code conn} after a group's transaction: {@code clean} (its COMMIT or ROLLBACK answered success), to the group still wanted
     * that waited longest or kept for the next one; else dropped, so a session that may still hold its transaction never serves another group.
     */
    private void handedBack(SqlConnection conn, boolean clean) {
        Promise<SqlConnection> next = null;
        boolean kept = false;
        List<Waiter> unwanted = new ArrayList<>();
        owning.lock();
        try {
            Session session = live.get(conn);
            if (clean && !closed && session != null && !session.ending) {   // one whose socket closed meanwhile is ending or gone
                kept = true;
                next = nextWanted(unwanted);
                if (next == null) {
                    session.clean = true;
                    idle.addFirst(conn);
                }
            }
        } finally {
            owning.unlock();
        }
        unwanted.forEach(w -> w.promise().fail(UNWANTED));
        if (!kept) dropped(conn);
        else if (next != null) next.complete(conn);
        else if (closed && idle.removeIf(c -> c == conn)) dropped(conn);
    }

    /** The group still wanted that waited longest, taken out; each unwanted one before it into {@code unwanted}. Under {@link #owning}. */
    private Promise<SqlConnection> nextWanted(List<Waiter> unwanted) {
        for (Waiter w = waiting.pollFirst(); w != null; w = waiting.pollFirst()) {
            if (w.wanted().getAsBoolean()) return w.promise();
            unwanted.add(w);
        }
        return null;
    }

    /**
     * {@code conn} closed, its socket at once — no ROLLBACK waited for, a peer that never answers holds up nothing. A clean one's
     * session is over once the close completed or its close handler ran; one that may hold a transaction, or whose close failed,
     * is {@linkplain #ending ended} by its backend.
     */
    private void dropped(SqlConnection conn) {
        boolean clean;
        owning.lock();
        try {
            Session session = live.get(conn);
            clean = session != null && session.clean;
        } finally {
            owning.unlock();
        }
        Future<Void> close;
        try {
            close = conn.close();
        } catch (RuntimeException thrown) {
            close = Future.failedFuture(thrown);
        }
        close.onComplete(done -> {
            if (done.failed()) LOG.log(System.Logger.Level.WARNING, "a dropped commit connection failed to close: " + done.cause(), done.cause());
            if (clean && done.succeeded()) gone(conn);
            else ending(conn);
        });
        if (!clean) ending(conn);   // at once, not after the close
    }

    /** The members not {@link Member#dropped}; each dropped one fails as abandoned, out of the open saves. */
    private List<Member> undropped(List<Member> members) {
        List<Member> kept = new ArrayList<>(members.size());
        for (Member m : members) {
            if (m.dropped()) fail(m, abandoned(m));
            else kept.add(m);
        }
        return kept;
    }

    /**
     * {@code g} in one transaction on {@code conn}: committed when every member passes the last check; else rolled back and failed
     * {@link RolledBack}: with the members that failed the check, or with the cause of a failed BEGIN or statement, which names no
     * member when it is a failed BEGIN or {@link #namesNoMember}. A failed commit is read by {@link #failedCommit}; the call that
     * sends it throwing is no reply of the server and may have handed it on first: it fails with {@link InDoubt} once the
     * transaction id is known (a member naming a record), else with its own failure.
     */
    private Future<Void> transaction(SqlConnection conn, Group g) {
        return conn.begin().transform(began -> {
            if (began.failed()) return Future.<Void>failedFuture(new RolledBack(began.cause(), Map.of(), true));
            return Future.<Void>succeededFuture().compose(start -> writes(conn, g))
                    .transform(done -> {
                        if (done.failed()) return began.result().rollback().transform(rolled -> {
                            g.clean = rolled.succeeded();
                            return Future.<Void>failedFuture(done.cause() instanceof Checked checked
                                    ? new RolledBack(checked.getCause(), checked.refused, false)
                                    : new RolledBack(done.cause(), Map.of(), namesNoMember(done.cause())));
                        });
                        Future<Void> commit;
                        try {
                            commit = began.result().commit();
                        } catch (RuntimeException | Error thrown) {   // no reply, and it may have been handed on before the throw
                            String xid = g.xid.get();
                            return Future.<Void>failedFuture(xid == null ? thrown : new InDoubt(xid, thrown));
                        }
                        return commit.transform(done2 -> {
                            if (done2.failed()) return failedCommit(g, done2.cause());
                            g.clean = true;
                            return Future.<Void>succeededFuture();
                        });
                    });
        });
    }

    /**
     * The outcome of {@code g}'s commit, which failed with {@code failed} (its connection is dropped after): with no transaction
     * id known, that failure itself. An error reply of a class a commit is refused with ({@link PgTx#commitRefused}) is checked
     * on another connection of the pool, in one statement ({@link #WRITTEN}): a member's ingress record inserted by the
     * transaction (its {@code xmin} and its {@code created_at}), and {@code pg_xact_status} of the id saying committed, succeeds
     * — the commit landed after all — and marks {@code g} {@link Group#committedByStatus}; else that status saying aborted fails
     * {@link Refused}. Anything else —
     * committed with no such record, a record with any other status, in progress, the check failing, any other failure of the
     * commit — fails {@link InDoubt}.
     *
     * <p>The status alone never proves the commit: after a crash, Postgres can hand an id out again whose transaction never
     * reached the disk, and "committed" then belongs to another transaction. Aborted is the transaction's own: a committed
     * transaction is on the disk, so its id is never handed out again. The record's {@code xmin} alone never proves it either: it
     * carries only the low 32 bits of the id, which a record written an epoch earlier (about four billion transactions) can
     * share; that record's {@code created_at} is its own transaction's start, earlier than this one's.
     *
     * <p>Accepted: when every member's record was there before the transaction (a message saved again under its id, so its
     * insert wrote nothing), a commit that landed reads in doubt — each member fails as for a lost reply, its message saved, and
     * the sender's retry saves it once more.
     */
    private Future<Void> failedCommit(Group g, Throwable failed) {
        String xid = g.xid.get();
        if (xid == null) return Future.failedFuture(failed);
        if (!PgTx.commitRefused(failed)) return Future.failedFuture(new InDoubt(xid, failed));
        int n = g.members.size();
        String[] ids = new String[n];
        Integer[] steps = new Integer[n];
        Integer[] attempts = new Integer[n];
        for (int i = 0; i < n; i++) {
            Snapshot record = g.members.get(i).ingress();
            ids[i] = record.messageId();
            steps[i] = record.step();
            attempts[i] = record.attempt();
        }
        String started = g.started.get();
        return Future.<Void>succeededFuture().compose(start -> pool.preparedQuery(WRITTEN).execute(Tuple.of(xid, ids, steps, attempts, started)))
                .transform(asked -> {
                    Row row = asked.succeeded() && asked.result().iterator().hasNext() ? asked.result().iterator().next() : null;
                    if (row != null && Boolean.TRUE.equals(row.getBoolean(0)) && "committed".equals(row.getString(1))) {
                        g.committedByStatus = true;
                        return Future.<Void>succeededFuture();
                    }
                    if (row != null && "aborted".equals(row.getString(1))) return Future.<Void>failedFuture(new Refused(failed));
                    return Future.<Void>failedFuture(new InDoubt(xid, failed));
                });
    }

    /**
     * The rows turn over the members, once their flows are admitted ({@link PgWorkQueue#admit}): their records' inserts, then each
     * one's item and kept ref — a {@link #shared} body's kept ref
     * before its item, which copies it; a record forced for a flow keeping its input kept after its item — each sent before any
     * reply; then the last check, asking each member once, in call order, whether its answer is decided and else whether its input
     * still holds its place. Fails with the first failed statement's cause in that order, or with {@link Checked} naming every
     * member that failed the check.
     */
    private Future<Void> writes(SqlClient tx, Group g) {
        List<Future<?>> replies = new ArrayList<>(2 + 2 * g.members.size());
        List<Map.Entry<String, String>> keys = new ArrayList<>();
        for (Member m : g.members) {
            if (m.partitionKey() != null) keys.add(Map.entry(m.flow(), m.partitionKey()));
            if (workers != null) workers.reserve(m.flow()).ifPresent(slot -> g.slots.put(m, slot));   // just before its insert
        }
        replies.add(queue.admit(tx, g.members.stream().map(Member::flow).distinct().toList()));   // before the keys' locks, in one order
        replies.add(queue.lockKeys(tx, keys));   // the keys' locks before any keyed insert reads its key; none without a key
        replies.add(messages.insert(tx, g.members.stream().map(Member::ingress).toList()));
        for (Member m : g.members) {
            boolean shared = shared(m);
            if (shared) replies.add(m.durable().keepIn(tx));
            replies.add(enqueue(tx, m, g));
            if (!shared && m.keepInput() && m.durable() != null && m.durable().ref() != null) replies.add(m.durable().keepIn(tx));
        }
        return Future.join(replies).compose(written -> {
            Map<Member, Throwable> refused = new LinkedHashMap<>();
            for (Member m : g.members) {   // each asked once: a decided member is not asked whether its input holds
                if (m.abandoned().isComplete()) refused.put(m, abandoned(m));
                else if (m.notHeld()) refused.put(m, Intake.notHeld());
            }
            return refused.isEmpty() ? Future.<Void>succeededFuture() : Future.<Void>failedFuture(new Checked(refused));
        });
    }

    /**
     * Whether {@code failure}, a statement's, names no member's data: it is no error reply of the server (the connection lost, the
     * socket closed by its silence bound, a throw, a failure of the intake's own checks), or an error reply of a class in {@link
     * #NO_MEMBER_CLASSES}.
     */
    static boolean namesNoMember(Throwable failure) {
        if (!(failure instanceof PgException reply)) return true;
        String state = reply.getSqlState();
        return state != null && state.length() == 5 && NO_MEMBER_CLASSES.contains(state.substring(0, 2));
    }

    /**
     * The item: naming the record forced for it; taking the kept ref of a body durable already or {@link #shared}; naming nothing for
     * another store's body. An insert of an item naming a record or a kept ref answers the transaction's id, into {@code g.xid}. With a slot reserved for
     * {@code m}, written leased to the queue's node for the slot's lease when it heads its key, into {@code g.leased}.
     */
    private Future<Void> enqueue(SqlClient tx, Member m, Group g) {
        String id = m.arrived().id();
        TieredBlobStore.Durable durable = m.durable();
        FlowWorker.Slot slot = g.slots.get(m);
        String holder = slot == null ? null : queue.node().orElseThrow();
        java.time.Duration lease = slot == null ? null : slot.lease();
        if (durable == null) return queue.enqueue(tx, id, m.flow(), 1, m.partitionKey(), holder, lease).map(item -> leased(g, m, item));
        if (durable.ref() == null || shared(m)) {
            return queue.enqueue(tx, id, m.flow(), 1, m.partitionKey(), m.arrived().body().key(), holder, lease).map(copied -> {
                g.xid.set(copied.xid());   // a failed commit is asked by this id; an in-doubt one keeps a record forced open by it
                g.started.set(copied.started());
                copied.elsewhere().ifPresent(node -> g.elsewhere.put(m, node));   // announced once committed
                return leased(g, m, copied.leased());
            });
        }
        return queue.enqueue(tx, id, m.flow(), 1, m.partitionKey(), durable.node(), durable.ref(), holder, lease).map(written -> {
            g.xid.set(written.xid());
            g.started.set(written.started());
            return leased(g, m, written.leased());
        });
    }

    /** Whether {@code m}'s body is this store's and keyed by another message than {@code m}'s own: the caller's body in a call between flows. */
    private static boolean shared(Member m) {
        return m.durable() != null && !m.arrived().body().key().messageId().equals(m.arrived().id());
    }

    /** {@code m}'s item, if written leased, kept for its slot. */
    private static Void leased(Group g, Member m, java.util.Optional<WorkQueue.Item> item) {
        item.ifPresent(i -> g.leased.put(m, i));
        return null;
    }

    /**
     * Once {@code g} committed and its members answered: each member's reserved slot runs its item written leased, or is
     * given back (its key busy: the key's holder hands it on) — each call {@link #isolated}; a commit learnt late, after an error
     * reply ({@link Group#committedByStatus}) takes a slot's item back uncounted and gives the slot back ({@link #uncounted}), the
     * flow's worker woken to claim it; each flow with a member saved without
     * a slot has its worker woken, once; each member whose item copied a ref of another node's journal is announced to that node, each call {@link
     * #announce}.
     */
    private void handOff(Group g) {
        Set<String> spilled = new java.util.LinkedHashSet<>();
        for (Member m : g.members) {
            FlowWorker.Slot slot = g.slots.get(m);
            WorkQueue.Item item = g.leased.get(m);
            if (slot == null) spilled.add(m.flow());
            else if (item == null) isolated(m, "give back", () -> slot.cancel(false));
            else if (!g.committedByStatus) isolated(m, "run", () -> slot.run(item));
            else uncounted(m, slot, item);
        }
        if (workers != null) spilled.forEach(workers::wake);
        g.elsewhere.forEach(this::announce);
    }

    /**
     * {@code node} told {@code m}'s flow has work, after the commit: a throw is logged at WARNING and changes no answer nor skips
     * another member — the row stays for that node's reconciliation claim.
     */
    private void announce(Member m, String node) {
        try {
            signals.announce(node, m.flow());
        } catch (RuntimeException | Error thrown) {
            LOG.log(System.Logger.Level.WARNING, "announcing message " + m.arrived().id() + " of flow " + m.flow() + " to node " + node
                    + " failed; its reconciliation claim finds the row: " + thrown, thrown);
        }
    }

    /**
     * Every slot of {@code g} given back, each call {@link #isolated}: its group did not commit; {@code mayHaveLanded}, its commit
     * is in doubt.
     */
    private static void cancelSlots(Group g, boolean mayHaveLanded) {
        g.slots.forEach((m, slot) -> isolated(m, "give back", () -> slot.cancel(mayHaveLanded)));
    }

    /**
     * The hand-off of {@code item}, written leased for {@code slot} by a commit learnt after an error reply: never run from that late
     * knowledge. Its hand-out is taken back uncounted ({@link PgWorkQueue#uncount}) and the slot given back; the flow's worker
     * woken, the normal claim hands the row out as its first attempt; taken by another hand-out since, that one runs it, and the
     * worker is woken all the same, for the room the slot gives back may be what a waiting row needs. Accepted:
     * when that statement fails — or the lookup took longer than the whole lease, so the row was handed out again first — the
     * row is claimed at its lease end as a counted attempt, and a flow allowing no retry can park it before any step ran.
     */
    private void uncounted(Member m, FlowWorker.Slot slot, WorkQueue.Item item) {
        Future.<Boolean>succeededFuture().compose(start -> queue.uncount(item.seq(), item.attempts())).onComplete(back -> {
            isolated(m, "give back", () -> slot.cancel(back.failed()));   // failed: claimed at its lease end
            if (back.succeeded() && workers != null) isolated(m, "wake its worker", () -> workers.wake(m.flow()));
        });
    }

    /**
     * {@code call} on {@code m}'s slot, after the bookkeeping it sits beside: a throw is logged at WARNING and changes no answer nor
     * skips another slot; an item written leased stays to its lease, claimed at its end.
     */
    private static void isolated(Member m, String what, Runnable call) {
        try {
            call.run();
        } catch (RuntimeException | Error thrown) {
            LOG.log(System.Logger.Level.WARNING, "the hand-off slot of message " + m.arrived().id() + " of flow " + m.flow() + " failed to "
                    + what + "; an item written leased is claimed at its lease end: " + thrown, thrown);
        }
    }

    /**
     * {@code g} committed: each member committed and answering its own id; then the {@linkplain #handOff hand-off}.
     */
    private Future<Void> answered(Group g) {
        for (Member m : g.members) if (m.durable() != null) committed(m);   // the ref indexed, the local copy gone: then the runs read it
        for (Member m : g.members) {
            if (m.keepInput() && m.durable() != null && !shared(m)) {
                m.ingress().visitId().ifPresent(token -> visits.ifPresent(history ->
                        m.durable().generation(m.arrived().body()).ifPresent(body -> history.receipt(token, body))));
            }
            m.answer().tryComplete(m.arrived().id());
        }
        handOff(g);   // after the answers: a slot call never decides one
        return Future.succeededFuture();
    }

    /**
     * {@code m}'s body told its commit landed: a throw is logged at WARNING and changes no answer nor skips another member — the
     * committed rows name its record.
     */
    private static void committed(Member m) {
        try {
            m.durable().committed();
        } catch (RuntimeException | Error thrown) {
            LOG.log(System.Logger.Level.WARNING, "the body of message " + m.arrived().id() + " of flow " + m.flow() + " failed to take its "
                    + "commit; the message is saved and answered: " + thrown, thrown);
        }
    }

    /**
     * {@code g}'s commit failed with {@code cause}: every member fails with it; with the reply lost ({@link InDoubt}) the members
     * stay open by its transaction id; every member of a commit refused or lost before an id was known goes out of the open saves.
     * Then every slot is given back ({@link #cancelSlots}) and, when the commit {@code mayHaveLanded}, each flow of a member has its
     * worker woken, once: a plain row may have landed, and the room a slot gave back may be what a row given back uncounted
     * by an earlier settlement ({@link #givenBack}) needs — of the two wakes, the later one finds both the row and the room.
     */
    private void notCommitted(Group g, Throwable cause, boolean mayHaveLanded) {
        List<Member> open = List.of();
        if (cause instanceof InDoubt lost) {
            open = g.members;
            List<TieredBlobStore.Durable> durables = new ArrayList<>();
            for (Member m : open) if (m.durable() != null && m.durable().ref() != null) durables.add(m.durable());
            if (!durables.isEmpty()) {   // a body durable already has no record to keep open
                if (!g.leased.isEmpty()) leasedInDoubt.put(lost.xid, List.copyOf(g.leased.values()));
                inDoubt(lost.xid, durables);
            }
        }
        for (Member m : g.members) {
            if (!open.contains(m)) rolledBack(m);
            m.answer().tryFail(cause);
        }
        cancelSlots(g, mayHaveLanded);   // the doubt registered and every member answered first; in doubt, each slot's worker claims the row at its lease end, if it landed
        if (mayHaveLanded && workers != null) {
            Set<String> flows = new java.util.LinkedHashSet<>();
            for (Member m : g.members) flows.add(m.flow());
            flows.forEach(workers::wake);
        }
    }

    /**
     * {@code m} refused, unless a group took it first: no commit connection came for the intake's whole wait past the window, so it
     * fails as a refused wait for a connection does, nothing sent for it; a group that takes it later leaves it out.
     */
    private void refused(Member m) {
        if (m.taken().compareAndSet(false, true)) {
            fail(m, new IllegalStateException("the save of " + m.arrived().id() + " was refused: no commit connection of the intake was free within "
                    + wait + "; nothing saved"));
        }
    }

    /** {@code m} out of the open saves, then failed with {@code cause}. */
    private static void fail(Member m, Throwable cause) {
        rolledBack(m);
        m.answer().tryFail(cause);
    }

    private static void rolledBack(Member m) {
        if (m.durable() != null) m.durable().rolledBack();
    }

    private static IllegalStateException abandoned(Member m) {
        return new IllegalStateException("the save of " + m.arrived().id() + " was abandoned before its commit: its answer was decided; rolled back");
    }
}
