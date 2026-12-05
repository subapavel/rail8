package dev.rail8.sim;

import dev.rail8.core.dlq.Dlq;
import dev.rail8.core.dlq.Parked;
import dev.rail8.core.queue.WorkQueue;
import dev.rail8.core.record.Page;
import io.vertx.core.Future;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;

/**
 * Broken variant: a claim hands out the due rows in seq order without regard to their key — a row whose key is still leased
 * (its message parked on a Retry backoff after a refused call) is claimed too, so a second message of the key reaches the
 * partner during the first one's retries. Claims stay in seq order, so first receipts keep the order of the sends; everything
 * else is the in-memory queue's (fast path: the oldest due row of the key), but for a stop: it parks the message in the
 * simulation's DLQ and drops its row, so a key never stops and the operator finds nothing to act on. A {@link WorkQueue} of its
 * own, built over the public interface only: the in-memory queue's claim always keeps a key serial.
 */
final class KeyBlindClaim implements World {

    static final String NAME = "key-blind-claim";

    @Override public String name() { return NAME; }

    @Override public WorkQueue queue(WorkQueue sim, Clock clock, Dlq dlq) {
        return new KeyBlindQueue(clock, dlq);
    }

    static final class KeyBlindQueue implements WorkQueue {

        private static final class Row {
            Item item;
            Instant lockedUntil;
            Instant heldAt;
            Row(Item item) { this.item = item; }
        }

        private final Clock clock;
        private final Dlq dlq;
        private final TreeMap<Long, Row> rows = new TreeMap<>();
        private long nextSeq = 1;

        KeyBlindQueue(Clock clock, Dlq dlq) {
            this.clock = Objects.requireNonNull(clock, "clock");
            this.dlq = Objects.requireNonNull(dlq, "dlq");
        }

        @Override public synchronized Future<Void> enqueue(String messageId, String flow, int step, String partitionKey) {
            long seq = nextSeq++;
            rows.put(seq, new Row(new Item(seq, messageId, flow, step, partitionKey, 0)));
            return Future.succeededFuture();
        }

        @Override public synchronized Future<List<Item>> claim(String workerId, String flow, int max, Duration lease, Supplier<Set<Long>> holding) {
            Set<Long> skip = holding.get();
            Instant now = clock.instant();
            List<Item> taken = new ArrayList<>();
            for (Row r : rows.values()) {
                if (taken.size() >= max) break;
                if (r.item.flow().equals(flow) && !skip.contains(r.item.seq()) && r.heldAt == null && !live(r, now)) taken.add(take(r, now, lease));   // THE DEFECT: no key rule
            }
            return Future.succeededFuture(taken);
        }

        @Override public synchronized Future<Boolean> complete(long seq, int attempts) {
            if (!current(rows.get(seq), attempts)) return Future.succeededFuture(false);
            rows.remove(seq);
            return Future.succeededFuture(true);
        }

        @Override public synchronized Future<Completion> completeAndTakeNext(long seq, String flow, String partitionKey, int attempts, String workerId, Duration lease) {
            Row done = rows.get(seq);
            if (!current(done, attempts)) return Future.succeededFuture(Completion.STALE);
            rows.remove(seq);
            if (done.item.partitionKey() == null) return Future.succeededFuture(Completion.done(Optional.empty()));
            Instant now = clock.instant();
            for (Row r : rows.values()) {
                if (!r.item.flow().equals(done.item.flow()) || !done.item.partitionKey().equals(r.item.partitionKey())) continue;
                if (r.heldAt != null || live(r, now)) continue;
                return Future.succeededFuture(Completion.done(Optional.of(take(r, now, lease))));
            }
            return Future.succeededFuture(Completion.done(Optional.empty()));
        }

        @Override public synchronized Future<Boolean> renew(long seq, int attempts, Duration lease) {
            Row r = rows.get(seq);
            if (!current(r, attempts)) return Future.succeededFuture(false);
            r.lockedUntil = clock.instant().plus(lease);
            return Future.succeededFuture(true);
        }

        @Override public synchronized Future<Boolean> defer(long seq, int attempts, Duration delay) {
            return Future.failedFuture(new UnsupportedOperationException("the simulation's flows schedule no retries (D-135): nothing defers"));
        }

        /** Parks the message and drops its row, as an unordered park does: no key stops. */
        @Override public synchronized Future<Boolean> stop(long seq, int attempts, Parked failure) {
            Row r = rows.get(seq);
            if (!current(r, attempts) || r.item.partitionKey() == null || !r.item.messageId().equals(failure.messageId())) {
                return Future.succeededFuture(false);
            }
            rows.remove(seq);
            return dlq.park(failure).map(true);
        }

        /** None: no key stops here. */
        @Override public Future<Page<Stopped>> stopped(Optional<String> after, int limit) {
            Page.requireLimit(limit);
            return Future.succeededFuture(new Page<>(List.of(), Optional.empty()));
        }

        @Override public synchronized Future<Boolean> hold(long seq, int attempts) {
            Row r = rows.get(seq);
            if (!current(r, attempts)) return Future.succeededFuture(false);
            r.heldAt = clock.instant();
            return Future.succeededFuture(true);
        }

        @Override public synchronized Future<Page<Held>> held(Optional<String> after, int limit) {
            Page.requireLimit(limit);
            long from = after.map(c -> Long.parseLong(Page.position(c))).orElse(Long.MIN_VALUE);
            List<Held> page = new ArrayList<>();
            for (Row r : rows.tailMap(from, false).values()) {
                if (r.heldAt == null) continue;
                if (page.size() == limit) {
                    return Future.succeededFuture(new Page<>(page, Optional.of(Page.cursor(Long.toString(page.getLast().item().seq())))));
                }
                page.add(new Held(r.item, r.heldAt));
            }
            return Future.succeededFuture(new Page<>(page, Optional.empty()));
        }

        @Override public synchronized Future<Boolean> release(long seq) {
            Row r = rows.get(seq);
            if (r == null || r.heldAt == null) return Future.succeededFuture(false);
            r.heldAt = null;
            r.lockedUntil = null;
            return Future.succeededFuture(true);
        }

        @Override public synchronized Future<Boolean> hasItems(String flow) {
            return Future.succeededFuture(rows.values().stream().anyMatch(r -> r.item.flow().equals(flow)));
        }

        private static boolean live(Row r, Instant now) {
            return r.lockedUntil != null && r.lockedUntil.isAfter(now);
        }

        private static boolean current(Row r, int attempts) {
            return r != null && r.heldAt == null && attempts > 0 && r.item.attempts() == attempts;
        }

        private static Item take(Row r, Instant now, Duration lease) {
            r.lockedUntil = now.plus(lease);
            Item i = r.item;
            r.item = new Item(i.seq(), i.messageId(), i.flow(), i.step(), i.partitionKey(), i.attempts() + 1);
            return r.item;
        }
    }
}
