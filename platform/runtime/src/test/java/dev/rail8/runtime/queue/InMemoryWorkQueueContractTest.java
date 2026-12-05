package dev.rail8.runtime.queue;

import dev.rail8.core.dlq.Dlq;
import dev.rail8.core.dlq.InMemoryDlq;
import dev.rail8.core.queue.InMemoryWorkQueue;
import dev.rail8.core.queue.WorkQueue;
import dev.rail8.core.record.Page;
import dev.rail8.testkit.FakeClock;

import java.time.Duration;
import java.time.Instant;

/** P2-16a (D-121 A2): core's in-memory queue passes the hand-off contract; its leases run on a fake clock. */
class InMemoryWorkQueueContractTest extends WorkQueueContract {

    private FakeClock clock;
    private InMemoryDlq dlq;

    @Override
    protected WorkQueue emptyQueue() {
        clock = FakeClock.at(Instant.parse("2026-11-10T10:00:00Z"));
        dlq = new InMemoryDlq();
        return new InMemoryWorkQueue(clock, dlq);
    }

    @Override
    protected void expireLeases() {
        clock.advance(LEASE.plus(Duration.ofSeconds(1)));
    }

    @Override
    protected void passTime(Duration d) {
        clock.advance(d);
    }

    @Override
    protected void kept(String messageId) {
        // the in-memory queue keeps no bodies: a park needs no ref
    }

    @Override
    protected boolean lose(long seq) {
        return false;   // the in-memory queue holds no bodies
    }

    @Override
    protected boolean handOutAsAnEarlierVersion(long seq, String workerId) {
        return false;   // the in-memory queue has no earlier version
    }

    @Override
    protected Dlq dlq() {
        return dlq;
    }

    /** The default count reads the held rows a page at a time: 501 of them span two pages, and a bound of 500 stops at the second. */
    @org.junit.jupiter.api.Test
    void theDefaultCountReadsPastTheFirstPage() {
        WorkQueue queue = emptyQueue();
        for (int i = 0; i < Page.MAX_LIMIT + 1; i++) await(queue.enqueue("h" + i, "t", 1, null));
        for (WorkQueue.Item item : await(queue.claim("w1", "t", Page.MAX_LIMIT + 1, LEASE))) {
            org.junit.jupiter.api.Assertions.assertTrue(await(queue.hold(item.seq(), item.attempts())), "fixture: held");
        }
        WorkQueue.Count none = new WorkQueue.Count(0, false);
        org.junit.jupiter.api.Assertions.assertEquals(new WorkQueue.Counts(new WorkQueue.Count(501, false), none, none), await(queue.counts(600)), "two pages");
        org.junit.jupiter.api.Assertions.assertEquals(new WorkQueue.Counts(new WorkQueue.Count(500, true), none, none), await(queue.counts(500)), "over the bound");
    }
}
