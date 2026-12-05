package dev.rail8.core.queue;

import dev.rail8.api.Envelope;
import dev.rail8.core.audit.Actor;
import dev.rail8.core.dlq.FailedMessages;
import dev.rail8.core.dlq.InMemoryDlq;
import dev.rail8.core.dlq.Parked;
import dev.rail8.core.node.InMemoryMembership;
import dev.rail8.core.record.Page;
import io.vertx.core.Future;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;

/**
 * In-memory {@link WorkQueue} with the same eligibility rule as the Postgres claim (not held, due, oldest row of its
 * key, no live lease on the key; another node's row only once its holder has no live row in the
 * {@link InMemoryMembership}, a restarted node's own rows only after its old lease's end), the same attempts, doubts and
 * fencing, and leases timed by an injected {@link Clock}. Its parked rows live in an {@link InMemoryDlq}, so a
 * {@linkplain #stop stop} writes the parked row and holds the work row in one step, as the Postgres queue does in one
 * statement; {@link InMemoryFailedMessages} retries and cancels over the two. A row the same-key fast path hands out records the
 * completion that made it (the completed row's seq and token), as the Postgres queue's {@code taken_after_*} columns do: only that
 * fast path writes the record, only a claim clears it, and the claim skips such a row while its completion's seq is held. Single
 * process only and meant for tests:
 * state whose loss loses messages belongs in Postgres.
 *
 * @since 0.1
 */
public final class InMemoryWorkQueue implements WorkQueue {

    private static final class Row {
        Item item;            // as last handed out: its attempts are the current holder's
        String lockedBy;      // null: never handed out, or released by an operator
        long lockedEpoch;     // the holder's epoch in the membership at the hand-out
        Instant lockedUntil;
        Instant heldAt;       // null: not held
        Instant stoppedAt;    // null: not stopped; else held too
        Instant availableAt;  // null: due; else not claimed before this instant (a deferred row)
        FailedMessages.Event cancelled;   // null: not marked; else the operator's cancel it is marked with
        long takenAfterSeq;   // the completed row whose fast path last handed this one out; meaningful only while takenAfterAttempts > 0
        int takenAfterAttempts;   // that completion's token; 0: handed out by a claim or an insert, or never
        Row(Item item) { this.item = item; }
    }

    private final Clock clock;
    private final InMemoryMembership members;
    private final InMemoryDlq dlq;
    private final TreeMap<Long, Row> rows = new TreeMap<>();
    private long nextSeq = 1;
    private long nextAudit = 1;

    /** A queue whose holders are members of none (every holder counts as gone once its row's lease ran out), parking in a DLQ of its own. */
    public InMemoryWorkQueue(Clock clock) {
        this(clock, new InMemoryDlq());
    }

    /** A queue whose holders are members of none, parking in {@code dlq}: the DLQ its flows' unkeyed parks write too. */
    public InMemoryWorkQueue(Clock clock, InMemoryDlq dlq) {
        this(clock, new InMemoryMembership(clock), dlq);
    }

    /** A queue whose holders' liveness is their row in {@code members} (a worker id is its node id), parking in a DLQ of its own. */
    public InMemoryWorkQueue(Clock clock, InMemoryMembership members) {
        this(clock, members, new InMemoryDlq());
    }

    /** A queue whose holders' liveness is their row in {@code members}, parking in {@code dlq}. */
    public InMemoryWorkQueue(Clock clock, InMemoryMembership members, InMemoryDlq dlq) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.members = Objects.requireNonNull(members, "members");
        this.dlq = Objects.requireNonNull(dlq, "dlq");
    }

    @Override public synchronized Future<Void> enqueue(String messageId, String flow, int step, String partitionKey) {
        Objects.requireNonNull(messageId, "messageId");
        Objects.requireNonNull(flow, "flow");
        long seq = nextSeq++;
        rows.put(seq, new Row(new Item(seq, messageId, flow, step, partitionKey, 0)));
        return Future.succeededFuture();
    }

    /** The row, leased to {@code workerId} under the membership's epoch as a claim leases it, when it heads its key. */
    @Override public synchronized Future<Optional<Item>> enqueueLeased(String messageId, String flow, int step, String partitionKey, String workerId,
                                                                      Duration lease) {
        Objects.requireNonNull(messageId, "messageId");
        Objects.requireNonNull(flow, "flow");
        Objects.requireNonNull(workerId, "workerId");
        Objects.requireNonNull(lease, "lease");
        long seq = nextSeq++;
        Row row = new Row(new Item(seq, messageId, flow, step, partitionKey, 0));
        boolean heads = eligible(row);   // no row of its key is older: none exists, as it is the newest
        rows.put(seq, row);
        return Future.succeededFuture(heads ? Optional.of(take(row, workerId, clock.instant(), lease)) : Optional.empty());
    }

    /** {@code holding} is asked under this queue's monitor, right before the rows are read. */
    @Override public synchronized Future<List<Item>> claim(String workerId, String flow, int max, Duration lease, Supplier<Set<Long>> holding) {
        Set<Long> skip;
        try {
            skip = Objects.requireNonNull(holding.get(), "the rows the claim skips");
        } catch (RuntimeException failed) {
            return Future.failedFuture(failed);
        }
        Instant now = clock.instant();
        List<Item> taken = new ArrayList<>();
        for (Row r : rows.values()) {
            if (taken.size() >= max) break;
            if (!r.item.flow().equals(flow) || skip.contains(r.item.seq()) || (r.takenAfterAttempts > 0 && skip.contains(r.takenAfterSeq)) || r.heldAt != null || notDue(r, now) || live(r, now) || !eligible(r) || !released(r, workerId, now)) continue;
            taken.add(take(r, workerId, now, lease));
            r.takenAfterAttempts = 0;   // a claim's hand-out: no fast path made it
        }
        return Future.succeededFuture(taken);
    }

    @Override public synchronized Future<Boolean> complete(long seq, int attempts) {
        if (!settles(rows.get(seq), attempts)) return Future.succeededFuture(false);
        rows.remove(seq);
        return Future.succeededFuture(true);
    }

    /**
     * Completes and takes the key's oldest row, recording the completion on it; a call whose row is not the caller's answers that row
     * again when this completion handed it out to {@code workerId} and nothing moved it since (see {@link #retaken}).
     */
    @Override public synchronized Future<Completion> completeAndTakeNext(long seq, String flow, String partitionKey, int attempts, String workerId,
                                                                        Duration lease) {
        Row done = rows.get(seq);
        Instant now = clock.instant();
        if (!settles(done, attempts)) return Future.succeededFuture(retaken(seq, flow, partitionKey, attempts, workerId, now, lease));
        rows.remove(seq);
        if (done.item.partitionKey() == null) return Future.succeededFuture(Completion.done(Optional.empty()));
        Row next = oldest(done.item.flow(), done.item.partitionKey());
        if (next == null) return Future.succeededFuture(Completion.done(Optional.empty()));
        Item taken = take(next, workerId, now, lease);   // not yet handed out: only a key's oldest row ever is
        next.takenAfterSeq = seq;
        next.takenAfterAttempts = attempts;
        return Future.succeededFuture(Completion.done(Optional.of(taken)));
    }

    /**
     * The answer to a fast path whose row is not the caller's: the key's oldest row again, its lease set to {@code lease} from
     * {@code now} and nothing counted, when the completion of ({@code seq}, {@code attempts}) handed it out to {@code workerId} and it
     * is still leased to that worker and not held (a stop holds it too); else {@link Completion#STALE}. A claim, a defer, a release
     * or an operator's retry in place would have cleared the record or the holder.
     */
    private Completion retaken(long seq, String flow, String partitionKey, int attempts, String workerId, Instant now, Duration lease) {
        if (partitionKey == null) return Completion.STALE;
        Row r = oldest(flow, partitionKey);
        if (r == null || r.takenAfterAttempts == 0 || r.takenAfterSeq != seq || r.takenAfterAttempts != attempts || !workerId.equals(r.lockedBy)
                || r.heldAt != null) {
            return Completion.STALE;
        }
        r.lockedUntil = now.plus(lease);
        Item i = r.item;
        return Completion.done(Optional.of(new Item(i.seq(), i.messageId(), i.flow(), i.step(), i.partitionKey(), i.attempts(), i.doubts(), i.maxAttempts(),
                mark(r))));   // with the mark it carries now, as a renewal tells it
    }

    /** The oldest row of ({@code flow}, {@code partitionKey}), null when it has none. */
    private Row oldest(String flow, String partitionKey) {
        for (Row r : rows.values()) {   // seq order: the first row of the key is its oldest
            if (r.item.flow().equals(flow) && partitionKey.equals(r.item.partitionKey())) return r;
        }
        return null;
    }

    @Override public synchronized Future<Boolean> renew(long seq, int attempts, Duration lease) {
        return renewRow(seq, attempts, lease).map(Renewal::renewed);
    }

    @Override public synchronized Future<Renewal> renewRow(long seq, int attempts, Duration lease) {
        Row r = rows.get(seq);
        if (!settles(r, attempts)) return Future.succeededFuture(Renewal.LOST);   // a row handed back to the claim has no holder to renew
        r.lockedUntil = clock.instant().plus(lease);
        return Future.succeededFuture(new Renewal(true, mark(r)));
    }

    /** Not before {@code delay} from now on the injected clock, a marked row at once; the holder and the lease cleared, the item as it was. */
    @Override public synchronized Future<Boolean> defer(long seq, int attempts, Duration delay) {
        Objects.requireNonNull(delay, "delay");
        Row r = rows.get(seq);
        if (!settles(r, attempts)) return Future.succeededFuture(false);
        r.availableAt = r.cancelled == null ? clock.instant().plus(delay) : null;
        r.lockedBy = null;      // no one's: the next hand-out is in no doubt
        r.lockedUntil = null;
        return Future.succeededFuture(true);
    }

    @Override public synchronized Future<Boolean> hold(long seq, int attempts) {
        Row r = rows.get(seq);
        if (!settles(r, attempts) || r.cancelled != null) return Future.succeededFuture(false);
        r.heldAt = clock.instant();
        return Future.succeededFuture(true);
    }

    /** The parked row into the DLQ (the first park wins) and the work row held and stopped, under this queue's monitor. */
    @Override public synchronized Future<Boolean> stop(long seq, int attempts, Parked failure) {
        Objects.requireNonNull(failure, "failure");
        Row r = rows.get(seq);
        if (!settles(r, attempts) || r.cancelled != null || r.item.partitionKey() == null || !r.item.messageId().equals(failure.messageId())
                || !r.item.flow().equals(failure.flow())) {
            return Future.succeededFuture(false);
        }
        dlq.park(failure);
        r.heldAt = clock.instant();
        r.stoppedAt = r.heldAt;
        return Future.succeededFuture(true);
    }

    /** Seq order over every flow; the cursor is the last seq handed out, as in the Postgres queue. A stopped row is not listed. */
    @Override public synchronized Future<Page<Held>> held(Optional<String> after, int limit) {
        Page.requireLimit(limit);
        long from = after.map(InMemoryWorkQueue::seqOf).orElse(Long.MIN_VALUE);
        List<Held> page = new ArrayList<>();
        for (Row r : rows.tailMap(from, false).values()) {
            if (r.heldAt == null || r.stoppedAt != null) continue;
            if (page.size() == limit) return Future.succeededFuture(new Page<>(page, Optional.of(cursorOf(page.getLast().item()))));
            page.add(new Held(r.item, r.heldAt));
        }
        return Future.succeededFuture(new Page<>(page, Optional.empty()));
    }

    /** Seq order over every flow, the cursor a seq as for {@link #held}; each with the rows of its key behind it and its DLQ row's error. */
    @Override public synchronized Future<Page<Stopped>> stopped(Optional<String> after, int limit) {
        Page.requireLimit(limit);
        long from = after.map(InMemoryWorkQueue::seqOf).orElse(Long.MIN_VALUE);
        List<Stopped> page = new ArrayList<>();
        for (Row r : rows.tailMap(from, false).values()) {
            if (r.stoppedAt == null) continue;
            if (page.size() == limit) return Future.succeededFuture(new Page<>(page, Optional.of(cursorOf(page.getLast().item()))));
            long blocks = rows.tailMap(r.item.seq(), false).values().stream()
                    .filter(o -> o.item.flow().equals(r.item.flow()) && r.item.partitionKey().equals(o.item.partitionKey())).count();
            page.add(new Stopped(r.item, r.stoppedAt, blocks, parked(r.item.messageId()).map(Parked::error)));
        }
        return Future.succeededFuture(new Page<>(page, Optional.empty()));
    }

    @Override public synchronized Future<Boolean> release(long seq) {
        return Future.succeededFuture(releaseHeld(seq).isPresent());
    }

    /** The released row's flow; no body node: this queue holds no bodies, and no audit row: it has no audit. */
    @Override public synchronized Future<Optional<Released>> releaseRow(long seq, Actor by) {
        Objects.requireNonNull(by, "by");
        return Future.succeededFuture(releaseHeld(seq));
    }

    private Optional<Released> releaseHeld(long seq) {
        Row r = rows.get(seq);
        if (r == null || r.heldAt == null || r.stoppedAt != null) return Optional.empty();
        r.heldAt = null;
        r.lockedBy = null;      // the holder cleared with the lease: the next hand-out is in no doubt
        r.lockedUntil = null;
        return Optional.of(new Released(Optional.of(r.item.flow()), Optional.empty()));
    }

    @Override public synchronized Future<Boolean> hasItems(String flow) {
        Objects.requireNonNull(flow, "flow");
        return Future.succeededFuture(rows.values().stream().anyMatch(r -> r.item.flow().equals(flow)));
    }

    /** Rows currently queued (leased, held or neither). */
    public synchronized int size() { return rows.size(); }

    /**
     * The rows that can still run without an operator: every row but a held one (a stopped one among them) and the rows of its
     * key behind it.
     */
    public synchronized int moving() {
        int moving = 0;
        for (Row r : rows.values()) if (!waits(r)) moving++;
        return moving;
    }

    /**
     * {@link FailedMessages#retry} under this queue's monitor: the parked row in the DLQ, the stopped row resumed in place or a
     * new row at the tail of its key (no body is checked: this queue holds none), one event.
     */
    synchronized FailedMessages.Act retry(String messageId, String flow, String partitionKey, int attempt, Actor by) {
        Objects.requireNonNull(messageId, "messageId");
        Objects.requireNonNull(flow, "flow");
        Objects.requireNonNull(by, "by");
        Optional<Parked> parked = parked(messageId).filter(p -> p.flow().equals(flow) && p.step() == 1
                && Integer.valueOf(attempt).equals(p.props().asMap().get(Envelope.ATTEMPT.name())));
        if (parked.isEmpty()) return FailedMessages.NotParked.INSTANCE;
        Row mine = null;
        for (Row r : rows.values()) {   // seq order: the first match is the oldest
            if (!r.item.messageId().equals(messageId) || !r.item.flow().equals(flow)) continue;
            if (r.stoppedAt == null || mine != null) return new FailedMessages.Unsettled(mine != null ? mine.item.seq() : r.item.seq());
            mine = r;
        }
        if (mine != null) {   // in place: the same seq, still the oldest of its key, handed out next in no doubt
            Item i = mine.item;
            mine.item = new Item(i.seq(), i.messageId(), i.flow(), i.step(), i.partitionKey(), i.attempts(), i.doubts(), i.attempts() + 1);
            mine.heldAt = null;
            mine.stoppedAt = null;
            mine.lockedBy = null;
            mine.lockedUntil = null;
            mine.availableAt = null;
        } else {
            long seq = nextSeq++;
            rows.put(seq, new Row(new Item(seq, messageId, flow, 1, partitionKey, attempt, 0, attempt + 1)));
        }
        dlq.remove(messageId);
        FailedMessages.Event event = new FailedMessages.Event(nextAudit++, clock.instant(), messageId, flow, by.name(), FailedMessages.Kind.RETRY,
                OptionalInt.of(attempt + 1), Optional.empty(), Optional.empty());
        return new FailedMessages.Done(event, Optional.empty());
    }

    /** {@link FailedMessages#cancel} under this queue's monitor: the parked row out of the DLQ with the stopped row, if any, one event. */
    synchronized FailedMessages.Act cancel(String messageId, Actor by, Optional<String> reason) {
        Objects.requireNonNull(messageId, "messageId");
        Objects.requireNonNull(by, "by");
        Optional<String> given = FailedMessages.reason(reason);
        Optional<Parked> parked = parked(messageId);
        if (parked.isEmpty()) return FailedMessages.NotParked.INSTANCE;
        String flow = parked.get().flow();
        List<Row> stopped = new ArrayList<>();
        for (Row r : rows.values()) {
            if (!r.item.messageId().equals(messageId) || !r.item.flow().equals(flow)) continue;
            if (r.stoppedAt == null) return new FailedMessages.Unsettled(r.item.seq());
            stopped.add(r);
        }
        stopped.forEach(r -> rows.remove(r.item.seq()));
        dlq.remove(messageId);
        FailedMessages.Event event = new FailedMessages.Event(nextAudit++, clock.instant(), messageId, flow, by.name(), FailedMessages.Kind.CANCEL,
                OptionalInt.empty(), given, Optional.of(FailedMessages.cut(parked.get().error())));
        return new FailedMessages.Done(event, Optional.empty());
    }

    /**
     * {@link FailedMessages#end} under this queue's monitor: a parked message cancelled as {@link #cancel} does; else the
     * message's oldest work row, when it is not held, marked with one event and due now, answering its holder.
     */
    synchronized FailedMessages.Act end(String messageId, Actor by, Optional<String> reason) {
        Objects.requireNonNull(messageId, "messageId");
        Objects.requireNonNull(by, "by");
        Optional<String> given = FailedMessages.reason(reason);
        if (parked(messageId).isPresent()) return cancel(messageId, by, given);
        Row row = rows.values().stream().filter(r -> r.item.messageId().equals(messageId)).findFirst().orElse(null);   // seq order: the oldest
        if (row == null) return FailedMessages.NotParked.INSTANCE;
        if (row.heldAt != null) return new FailedMessages.Unsettled(row.item.seq());
        Instant now = clock.instant();
        if (row.cancelled == null) {
            row.cancelled = new FailedMessages.Event(nextAudit++, now, messageId, row.item.flow(), by.name(), FailedMessages.Kind.CANCEL,
                    OptionalInt.empty(), given, Optional.empty());
            if (notDue(row, now)) row.availableAt = null;   // a waiting row is due now: its next claim ends it
        }
        return new FailedMessages.Stopping(row.cancelled, live(row, now) ? Optional.of(row.lockedBy) : Optional.empty());
    }

    /** The worker holding a live lease on {@code seq}, if any. */
    public synchronized Optional<String> leaseHolder(long seq) {
        Row r = rows.get(seq);
        return r != null && live(r, clock.instant()) ? Optional.of(r.lockedBy) : Optional.empty();
    }

    /** All rows in seq order (tests). */
    public synchronized List<Item> snapshot() {
        return rows.values().stream().map(r -> r.item).toList();
    }

    /** The DLQ row of {@code messageId}: the in-memory DLQ answers at once. */
    private Optional<Parked> parked(String messageId) {
        return dlq.get(messageId).result();
    }

    /** {@code r} is held, or a held row of its key in its flow is older: it cannot run until an operator acts. */
    private boolean waits(Row r) {
        if (r.heldAt != null) return true;
        String key = r.item.partitionKey();
        if (key == null) return false;
        for (Row other : rows.headMap(r.item.seq(), false).values()) {
            if (other.heldAt != null && other.item.flow().equals(r.item.flow()) && key.equals(other.item.partitionKey())) return true;
        }
        return false;
    }

    /** Deferred past {@code now}. */
    private static boolean notDue(Row r, Instant now) {
        return r.availableAt != null && r.availableAt.isAfter(now);
    }

    private static boolean live(Row r, Instant now) {
        return r.lockedUntil != null && r.lockedUntil.isAfter(now);
    }

    /**
     * Oldest row of its key (null key: always). Only the oldest row of a key is ever leased, so a key
     * with a live lease has its oldest row live and {@link #claim} already skips it: the SQL's second
     * condition ("no live lease on the key") is implied here.
     */
    private boolean eligible(Row candidate) {
        String key = candidate.item.partitionKey();
        if (key == null) return true;
        for (Row other : rows.values()) {
            if (other == candidate || !other.item.flow().equals(candidate.item.flow()) || !key.equals(other.item.partitionKey())) continue;
            if (other.item.seq() < candidate.item.seq()) return false;
        }
        return true;
    }

    /**
     * Whether the caller's claim is the row's current one: the row exists, is not held and was last handed out with
     * {@code attempts}, at least 1, so a row never handed out matches no token.
     */
    private static boolean current(Row r, int attempts) {
        return r != null && r.heldAt == null && attempts > 0 && r.item.attempts() == attempts;
    }

    /**
     * Whether a settle under {@code attempts} acts on {@code r}: the caller's claim is its current one and the row has a holder. A row
     * handed back to the claim (deferred, released, retried in place) keeps its attempts but has none, so a settle sent again under its
     * old token changes nothing.
     */
    private static boolean settles(Row r, int attempts) {
        return current(r, attempts) && r.lockedBy != null;
    }

    /** The cursor after {@code last}: its seq. */
    private static String cursorOf(Item last) {
        return Page.cursor(Long.toString(last.seq()));
    }

    /** The seq inside a cursor; {@link IllegalArgumentException} (a {@link NumberFormatException} included) when it holds none. */
    private static long seqOf(String cursor) {
        return Long.parseLong(Page.position(cursor));
    }

    /**
     * The holder of a row whose lease ran out lets it go to {@code workerId}: no holder, the claimer itself, or a node
     * with no live membership row; and a restarted holder's row only once its previous incarnation's lease ended.
     */
    private boolean released(Row r, String workerId, Instant now) {
        if (r.lockedBy == null) return true;
        if (!r.lockedBy.equals(workerId) && members.live(r.lockedBy)) return false;
        return !members.waits(r.lockedBy, r.lockedEpoch, now);
    }

    /** Leases {@code r} to {@code workerId} and counts the attempt, and a doubt when an earlier holder left it unsettled; the item as handed out. */
    private Item take(Row r, String workerId, Instant now, Duration lease) {
        Item i = r.item;
        int doubt = r.lockedBy == null ? 0 : 1;
        r.lockedBy = Objects.requireNonNull(workerId, "workerId");
        r.lockedEpoch = members.epoch(workerId);
        r.lockedUntil = now.plus(lease);
        r.item = new Item(i.seq(), i.messageId(), i.flow(), i.step(), i.partitionKey(), i.attempts() + 1, i.doubts() + doubt, i.maxAttempts(), mark(r));
        return r.item;
    }

    /** The cancel {@code r} is marked with, if any. */
    private static Optional<Cancel> mark(Row r) {
        FailedMessages.Event e = r.cancelled;
        return e == null ? Optional.empty() : Optional.of(new Cancel(e.id(), e.actor(), e.reason()));
    }
}
