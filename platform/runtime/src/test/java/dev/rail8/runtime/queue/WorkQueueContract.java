package dev.rail8.runtime.queue;

import dev.rail8.core.dlq.Dlq;
import dev.rail8.core.dlq.Parked;
import dev.rail8.core.queue.WorkQueue;
import dev.rail8.core.record.Page;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P2-16a (D-121 A2): what every {@link WorkQueue} that hands off guarantees for {@code enqueueLeased(id, flow, step, key, workerId,
 * lease)} — the row is written leased to {@code workerId} under {@code lease}, attempts 1, doubts 0, and answered as that hand-out,
 * only when it heads its key: no other row of (flow, key), held or not, leased or not. Otherwise it is a plain row (attempts 0, no
 * holder) and the answer is empty. A row without a key always heads it. Run by {@code InMemoryWorkQueueContractTest} (core's
 * in-memory queue) and {@code PgWorkQueueContractIT} (runtime's Postgres queue, its plain {@code ENQUEUE} with {@code $node, $lease}).
 *
 * <p>The API assumed: {@code Future<Optional<WorkQueue.Item>> WorkQueue.enqueueLeased(String messageId, String flow, int step,
 * String partitionKey, String workerId, Duration lease)}.
 *
 * <p>CORE-14a P3 (D-135 draft): {@code Future<Boolean> WorkQueue.defer(long seq, int attempts, Duration delay)} — under the token
 * (the CURRENT condition of complete, renew and hold), the row is claimable again only {@code delay} after the call on the queue's
 * clock (Postgres: the database's {@code now()}), its holder cleared, its seq, id, attempts, doubts and body kept; {@code false} when
 * the caller no longer holds it, nothing changed. A deferred row still heads its key; its next hand-out counts one more attempt and
 * no doubt.
 *
 * <p>{@code Future<Boolean> WorkQueue.stop(long seq, int attempts, Parked failure)}: the row's current holder parks a keyed message
 * and holds its row, both or neither; {@code stopped(after, limit)} lists such rows. What an operator does with them is
 * {@code FailedMessagesContract}'s.
 */
@Timeout(60)
public abstract class WorkQueueContract {

    protected static final Duration LEASE = Duration.ofSeconds(30);
    protected static final String NODE = "n1";
    protected static final dev.rail8.core.audit.Actor BY = new dev.rail8.core.audit.Actor("ops", java.util.OptionalLong.empty(), "local",
            Optional.empty(), "127.0.0.1");

    /** An empty queue for this case. */
    protected abstract WorkQueue emptyQueue();

    /** Every live lease of the queue runs out now (the in-memory clock moves past it; Postgres' locked_until goes into the past). */
    protected abstract void expireLeases();

    /**
     * {@code d} passes for every row of the queue (CORE-14a): the in-memory clock moves by {@code d}; Postgres' {@code available_at}
     * and {@code locked_until} move {@code d} into the past, so the database clock's {@code now()} meets them as if {@code d} had passed.
     */
    protected abstract void passTime(Duration d);

    /**
     * {@code messageId}'s ingress body is kept on {@link #NODE} — Postgres: its {@code body_refs} row ({@link ParkedRows#keepRef}),
     * without which a park is refused; the in-memory queue keeps no bodies: nothing.
     */
    protected abstract void kept(String messageId);

    /** The DLQ the queue's stop parks in. */
    protected abstract Dlq dlq();

    /**
     * Marks {@code seq} lost, as an accepted loss of its body does (Postgres: {@code lost_at}); false when the queue holds no bodies
     * and so never loses a row (the in-memory one).
     */
    protected abstract boolean lose(long seq);

    /**
     * Hands {@code seq} out to {@code workerId} as a node of the version before the fast path's tag does: attempts and doubts counted,
     * leased, the tag left as it is; false when the queue has no earlier version (the in-memory one).
     */
    protected abstract boolean handOutAsAnEarlierVersion(long seq, String workerId);

    protected WorkQueue queue;

    @BeforeEach
    void open() {
        queue = emptyQueue();
    }

    protected static <T> T await(io.vertx.core.Future<T> f) {
        try {
            return f.await(20, TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            throw new AssertionError("still pending after 20 s: " + f, e);
        }
    }

    Optional<WorkQueue.Item> leased(String id, String flow, String key) {
        return await(queue.enqueueLeased(id, flow, 1, key, NODE, LEASE));
    }

    @Test
    void enqueueLeasedLeasesOnlyTheHeadOfItsKey() {
        WorkQueue.Item a1 = leased("a1", "t", "K").orElseThrow(() -> new AssertionError("the first row of K heads it: leased"));
        assertEquals("a1", a1.messageId());
        assertEquals(1, a1.attempts(), "written with attempts 1: the hand-out");
        assertEquals(0, a1.doubts(), "a first hand-out is in no doubt");
        assertEquals(new WorkQueue.Item(a1.seq(), "a1", "t", 1, "K", 1), a1, "answered as the row's hand-out");
        assertEquals(List.of(), await(queue.claim("n2", "t", 10, LEASE)), "leased: another worker's claim gets nothing of it");
        assertEquals(List.of(), await(queue.claim(NODE, "t", 10, LEASE)), "nor its holder's own claim while the lease runs");

        assertEquals(Optional.empty(), leased("a2", "t", "K"), "K is busy: a plain row, nothing leased");
        WorkQueue.Completion done = await(queue.completeAndTakeNext(a1.seq(), a1.flow(), a1.partitionKey(), 1, NODE, LEASE));
        assertTrue(done.completed(), "the hand-out's attempts are its holder's token: " + done);
        WorkQueue.Item a2 = done.next().orElseThrow(() -> new AssertionError("a2 queued behind a1"));
        assertEquals("a2", a2.messageId());
        assertEquals(1, a2.attempts(), "a2 was never handed out before the fast path took it");

        assertTrue(await(queue.hold(a2.seq(), a2.attempts())), "fixture: a2 held");
        assertEquals(Optional.empty(), leased("a3", "t", "K"), "a held row is a row of its key: a3 does not head K");
        assertTrue(leased("g1", "g", "K").isPresent(), "the key is scoped by its flow: K of flow g is free");

        await(queue.enqueue("b1", "t", 1, "B"));
        assertEquals(Optional.empty(), leased("b2", "t", "B"), "a plain unleased row of B heads it: b2 is plain");
        await(queue.enqueue("n0", "t", 1, null));
        WorkQueue.Item n1 = leased("n1", "t", null).orElseThrow(() -> new AssertionError("a row without a key always heads it"));
        assertEquals(1, n1.attempts());

        List<String> claimable = await(queue.claim("n2", "t", 10, LEASE)).stream().map(WorkQueue.Item::messageId).toList();
        assertEquals(List.of("b1", "n0"), claimable, "only the plain rows that head their key are claimable; a3 waits behind held a2, b2 behind b1");
    }

    @Test
    void aHandedOffRowLeftToItsLeaseIsTakenAgainInDoubt() {
        WorkQueue.Item h = leased("h1", "t", "K").orElseThrow();
        WorkQueue.Item plain = leased("u1", "t", null).orElseThrow();
        expireLeases();
        List<WorkQueue.Item> again = await(queue.claim(NODE, "t", 10, LEASE));
        assertEquals(List.of(new WorkQueue.Item(h.seq(), "h1", "t", 1, "K", 2), new WorkQueue.Item(plain.seq(), "u1", "t", 1, null, 2)), again,
                "its lease ran out: claimed again, attempts 2");
        assertEquals(List.of(1, 1), again.stream().map(WorkQueue.Item::doubts).toList(),
                "the hand-out wrote its holder: a re-take counts a doubt, as after a claim (A5)");
    }

    /**
     * CORE-7 C1/C2 (D-122): {@code completeUnkeyed(seq, attempts)} of a row without a partition key completes it only while it is the
     * current holder's — handed out with these attempts (at least 1) and not held — answering done with nothing next and no node;
     * any other call (a stale token, a held row, a row never handed out, a row already gone) answers STALE and changes nothing.
     */
    @Test
    void completeUnkeyedCompletesOnlyTheCurrentHoldersUnheldRow() {
        await(queue.enqueue("u1", "t", 1, null));
        await(queue.enqueue("u2", "t", 1, null));
        await(queue.enqueue("u3", "t", 1, null));
        List<WorkQueue.Item> taken = await(queue.claim(NODE, "t", 3, LEASE));
        assertEquals(List.of("u1", "u2", "u3"), taken.stream().map(WorkQueue.Item::messageId).toList(), "fixture: claimed in seq order");
        await(queue.enqueue("u4", "t", 1, null));   // never handed out: attempts 0
        WorkQueue.Item u1 = taken.get(0);
        WorkQueue.Item u2 = taken.get(1);
        WorkQueue.Item u3 = taken.get(2);
        assertTrue(await(queue.hold(u3.seq(), 1)), "fixture: u3 held");

        assertEquals(new WorkQueue.Completion(true, Optional.empty(), Optional.empty()), await(queue.completeUnkeyed(u1.seq(), 1)),
                "the current holder's row: done, nothing next, no node");
        assertEquals(WorkQueue.Completion.STALE, await(queue.completeUnkeyed(u1.seq(), 1)), "a row already gone is stale");
        assertEquals(WorkQueue.Completion.STALE, await(queue.completeUnkeyed(u2.seq(), 2)), "another token than its hand-out's is stale");
        assertEquals(WorkQueue.Completion.STALE, await(queue.completeUnkeyed(u3.seq(), 1)), "a held row is stale: never deleted");
        long u4 = u3.seq() + 1;
        assertEquals(WorkQueue.Completion.STALE, await(queue.completeUnkeyed(u4, 0)), "a row never handed out matches no token, 0 included");
        assertEquals(new WorkQueue.Completion(true, Optional.empty(), Optional.empty()), await(queue.completeUnkeyed(u2.seq(), 1)),
                "the stale call changed nothing: u2 completes by its own token");

        expireLeases();
        assertEquals(List.of(new WorkQueue.Item(u4, "u4", "t", 1, null, 1)), await(queue.claim(NODE, "t", 10, LEASE)),
                "u1 and u2 are gone, u3 is held; only u4 is claimable, at its first hand-out");
    }

    // --- CORE-14a P3: defer

    static final Duration DELAY = Duration.ofMinutes(10);
    /** Short of {@link #DELAY} by more than a Postgres case's own run time, so its database clock cannot reach the due meanwhile. */
    static final Duration SHORT_OF_DELAY = Duration.ofMinutes(9);

    WorkQueue.Item claimedOne(String workerId, String flow) {
        List<WorkQueue.Item> taken = await(queue.claim(workerId, flow, 1, LEASE));
        assertEquals(1, taken.size(), "fixture: one row claimed: " + taken);
        return taken.get(0);
    }

    @Test
    void deferredNotClaimedBeforeItsTime() {
        await(queue.enqueue("u1", "t", 1, null));
        WorkQueue.Item first = claimedOne(NODE, "t");
        assertTrue(await(queue.defer(first.seq(), first.attempts(), DELAY)), "the current holder defers its row");

        assertEquals(List.of(), await(queue.claim(NODE, "t", 10, LEASE)), "not due: its holder's claim gets nothing");
        assertEquals(List.of(), await(queue.claim("n2", "t", 10, LEASE)), "nor another worker's");
        assertTrue(await(queue.hasItems("t")), "the deferred row is still there");
        passTime(SHORT_OF_DELAY);
        assertEquals(List.of(), await(queue.claim("n2", "t", 10, LEASE)), "still not due " + SHORT_OF_DELAY + " later");
        passTime(DELAY.minus(SHORT_OF_DELAY));
        assertEquals(List.of(new WorkQueue.Item(first.seq(), "u1", "t", 1, null, 2)), await(queue.claim("n2", "t", 10, LEASE)),
                "due: the same row, same seq and id, its next hand-out attempt 2");
    }

    /** Short of {@link #LEASE}: a lease taken at the defer would outlast the due. */
    static final Duration SHORT_DELAY = Duration.ofSeconds(10);

    @Test
    void aRenewalAfterADeferOrAReleaseLeasesNothing() {
        await(queue.enqueue("u1", "t", 1, null));
        WorkQueue.Item deferred = claimedOne(NODE, "t");
        assertTrue(await(queue.defer(deferred.seq(), deferred.attempts(), SHORT_DELAY)));
        assertFalse(await(queue.renew(deferred.seq(), deferred.attempts(), LEASE)), "the deferred row has no holder to renew");
        assertEquals(WorkQueue.Renewal.LOST, await(queue.renewRow(deferred.seq(), deferred.attempts(), LEASE)),
                "nor through the renewal that reads the mark");
        passTime(SHORT_DELAY);
        assertEquals(List.of(new WorkQueue.Item(deferred.seq(), "u1", "t", 1, null, 2)), await(queue.claim("n2", "t", 10, LEASE)),
                "claimable at its due: the renewals leased nothing");

        await(queue.enqueue("u2", "r", 1, null));
        WorkQueue.Item released = claimedOne(NODE, "r");
        assertTrue(await(queue.hold(released.seq(), released.attempts())));
        assertTrue(await(queue.release(released.seq())));
        assertFalse(await(queue.renew(released.seq(), released.attempts(), LEASE)), "the released row has no holder to renew");
        assertEquals(List.of(new WorkQueue.Item(released.seq(), "u2", "r", 1, null, 2)), await(queue.claim("n2", "r", 10, LEASE)),
                "claimable at once: the renewal leased nothing");
    }

    @Test
    void deferredHeadsItsKey() {
        await(queue.enqueue("k1", "t", 1, "K"));
        await(queue.enqueue("k2", "t", 1, "K"));
        WorkQueue.Item k1 = claimedOne(NODE, "t");
        assertEquals("k1", k1.messageId(), "fixture: the head of K");
        assertTrue(await(queue.defer(k1.seq(), k1.attempts(), DELAY)));
        await(queue.enqueue("u1", "t", 1, null));

        List<WorkQueue.Item> unkeyed = await(queue.claim("n2", "t", 10, LEASE));
        assertEquals(List.of("u1"), unkeyed.stream().map(WorkQueue.Item::messageId).toList(),
                "the claim runs (u1), but k2 does not overtake its deferred head");
        assertTrue(await(queue.complete(unkeyed.get(0).seq(), unkeyed.get(0).attempts())), "fixture: u1 done, so its lease cannot run out in the delay");
        passTime(DELAY);
        assertEquals(List.of("k1"), await(queue.claim("n2", "t", 10, LEASE)).stream().map(WorkQueue.Item::messageId).toList(),
                "due: the head of K again, and only it");
    }

    @Test
    void staleDeferMatchesNothing() {
        await(queue.enqueue("u1", "t", 1, null));
        await(queue.enqueue("h1", "t", 1, null));
        await(queue.enqueue("n0", "t", 1, null));
        List<WorkQueue.Item> taken = await(queue.claim(NODE, "t", 2, LEASE));
        WorkQueue.Item u1 = taken.get(0);
        WorkQueue.Item h1 = taken.get(1);
        assertTrue(await(queue.hold(h1.seq(), h1.attempts())), "fixture: h1 held");
        expireLeases();
        WorkQueue.Item again = claimedOne("n2", "t");
        assertEquals(new WorkQueue.Item(u1.seq(), "u1", "t", 1, null, 2), again, "fixture: u1 handed out again to n2");
        long n0 = h1.seq() + 1;

        assertFalse(await(queue.defer(u1.seq(), 1, DELAY)), "the first holder's token is superseded: stale");
        assertFalse(await(queue.defer(u1.seq(), 3, DELAY)), "a token never handed out: stale");
        assertFalse(await(queue.defer(h1.seq(), h1.attempts(), DELAY)), "a held row is never deferred");
        assertFalse(await(queue.defer(n0, 0, DELAY)), "a row never handed out matches no token, 0 included");
        assertFalse(await(queue.defer(n0 + 1_000, 1, DELAY)), "an unknown row");

        assertEquals(List.of(), await(queue.claim(NODE, "t", 10, LEASE)).stream().filter(i -> i.seq() == u1.seq()).toList(),
                "the stale defers changed nothing: u1 stays n2's");
        assertEquals(1, await(queue.held(Optional.empty(), 10)).items().size(), "h1 stays held");
        assertTrue(await(queue.complete(u1.seq(), 2)), "n2 completes u1 by its own token");
    }

    @Test
    void deferredHandOutCountsNoDoubt() {
        await(queue.enqueue("d1", "t", 1, null));
        await(queue.enqueue("l1", "t", 1, null));
        List<WorkQueue.Item> taken = await(queue.claim(NODE, "t", 2, LEASE));
        WorkQueue.Item d1 = taken.get(0);
        assertTrue(await(queue.defer(d1.seq(), d1.attempts(), DELAY)), "d1 deferred; l1 left to its lease");

        passTime(DELAY);
        List<WorkQueue.Item> again = await(queue.claim("n2", "t", 10, LEASE));
        assertEquals(List.of("d1", "l1"), again.stream().map(WorkQueue.Item::messageId).toList(), "both due for n2");
        assertEquals(List.of(2, 2), again.stream().map(WorkQueue.Item::attempts).toList(), "each hand-out counts an attempt");
        assertEquals(List.of(0, 1), again.stream().map(WorkQueue.Item::doubts).toList(),
                "the defer cleared d1's holder: no doubt; l1, left unsettled, counts one (the witness)");

        WorkQueue.Item l1 = again.get(1);
        assertTrue(await(queue.complete(again.get(0).seq(), 2)), "fixture: d1 done by n2");
        assertTrue(await(queue.defer(l1.seq(), l1.attempts(), DELAY)), "l1, in doubt, deferred by n2");
        passTime(DELAY);
        WorkQueue.Item l1Again = claimedOne("n3", "t");
        assertEquals(new WorkQueue.Item(l1.seq(), "l1", "t", 1, null, 3), l1Again, "its next hand-out: attempt 3");
        assertEquals(1, l1Again.doubts(), "its doubt kept, none added");
    }

    // --- a fast path sent again after its answer was lost

    /** The same fast path again: the call a worker sends after the answer to {@code done}'s first one was lost. */
    WorkQueue.Completion again(WorkQueue.Item done, String workerId) {
        return await(queue.completeAndTakeNext(done.seq(), done.flow(), done.partitionKey(), done.attempts(), workerId, LEASE));
    }

    /** {@code k1} and {@code k2} of key K in {@code flow}; k1 claimed by {@link #NODE} and completed by a fast path that took k2. */
    record Landed(WorkQueue.Item k1, WorkQueue.Item k2) {}

    Landed landed(String flow) {
        await(queue.enqueue(flow + "-k1", flow, 1, "K"));
        await(queue.enqueue(flow + "-k2", flow, 1, "K"));
        WorkQueue.Item k1 = claimedOne(NODE, flow);
        WorkQueue.Completion first = again(k1, NODE);
        WorkQueue.Item k2 = first.next().orElseThrow(() -> new AssertionError("fixture: the fast path took k2: " + first));
        assertEquals(List.of(1, 0), List.of(k2.attempts(), k2.doubts()), "fixture: k2's first hand-out");
        return new Landed(k1, k2);
    }

    /**
     * A fast path whose first try landed, sent again, answers the same hand-out of the key's next row, with a later row of the key
     * waiting behind it: nothing counted, at most one.
     */
    @Test
    void aLandedFastPathSentAgainAnswersTheSameHandOut() {
        Landed l = landed("t");
        await(queue.enqueue("t-k3", "t", 1, "K"));

        WorkQueue.Completion resent = again(l.k1(), NODE);
        assertEquals(WorkQueue.Completion.done(Optional.of(l.k2())), resent, "the same hand-out: k2 at the same attempts");
        assertEquals(0, resent.next().orElseThrow().doubts(), "its doubts unchanged");
        assertEquals(WorkQueue.Completion.done(Optional.of(l.k2())), again(l.k1(), NODE), "any number of calls answer that one hand-out");
        assertTrue(await(queue.renew(l.k2().seq(), l.k2().attempts(), LEASE)), "its token renews");
        assertTrue(await(queue.complete(l.k2().seq(), l.k2().attempts())), "and completes");
        assertEquals(WorkQueue.Completion.STALE, again(l.k1(), NODE), "k2 gone: nothing to answer again");
    }

    /**
     * Once the taken row's lease ran out, a claim of the node that still holds the completed row's settle skips it; the fast path sent
     * again revives its lease, and no claim takes it while that lease runs.
     */
    @Test
    void aFastPathSentAgainRevivesTheRowItTookOnceItsLeaseRanOut() {
        Landed l = landed("t");
        expireLeases();

        assertEquals(List.of(), await(queue.claim(NODE, "t", 10, LEASE, () -> Set.of(l.k1().seq()))),
                "a claim of the node holding k1's settle skips the row that settle's fast path took");
        assertEquals(WorkQueue.Completion.done(Optional.of(l.k2())), again(l.k1(), NODE), "the fast path sent again: the same hand-out");
        assertEquals(List.of(), await(queue.claim(NODE, "t", 10, LEASE)), "its lease revived: no claim takes it");
        assertEquals(List.of(), await(queue.claim("n2", "t", 10, LEASE)), "nor another node's");
    }

    /** A claim that does not hold the completed row takes the row the fast path took, in doubt; the fast path sent again is then stale. */
    @Test
    void aFastPathSentAgainAfterAClaimTookItsRowIsStale() {
        Landed l = landed("t");
        expireLeases();

        List<WorkQueue.Item> claimed = await(queue.claim(NODE, "t", 10, LEASE));
        assertEquals(List.of(new WorkQueue.Item(l.k2().seq(), "t-k2", "t", 1, "K", 2)), claimed, "k2 claimed again: attempt 2");
        assertEquals(1, claimed.get(0).doubts(), "in doubt: its fast path's holder left it unsettled");
        assertEquals(WorkQueue.Completion.STALE, again(l.k1(), NODE), "the claim's hand-out is not the fast path's");
        assertTrue(await(queue.complete(l.k2().seq(), 2)), "the claim's holder completes it");
    }

    /**
     * The fast path sent again is stale under another worker or another token, and once the row it took was deferred, held, stopped
     * or lost; the row is left as it was.
     */
    @Test
    void aFastPathSentAgainIsStaleUnlessItsWorkerAndTokenMatchAndTheRowStayedLeased() {
        Landed worker = landed("worker");
        assertEquals(WorkQueue.Completion.STALE, again(worker.k1(), "n2"), "another worker");
        assertTrue(await(queue.renew(worker.k2().seq(), 1, LEASE)), "k2 still leased at attempt 1");

        Landed token = landed("token");
        WorkQueue.Item k1 = token.k1();
        WorkQueue.Item other = new WorkQueue.Item(k1.seq(), k1.messageId(), k1.flow(), k1.step(), k1.partitionKey(), k1.attempts() + 1);
        assertEquals(WorkQueue.Completion.STALE, again(other, NODE), "another token");
        assertTrue(await(queue.renew(token.k2().seq(), 1, LEASE)), "k2 still leased at attempt 1");

        Landed deferred = landed("defer");
        assertTrue(await(queue.defer(deferred.k2().seq(), 1, DELAY)), "fixture: k2 deferred");
        assertEquals(WorkQueue.Completion.STALE, again(deferred.k1(), NODE), "a deferred row");

        Landed held = landed("hold");
        assertTrue(await(queue.hold(held.k2().seq(), 1)), "fixture: k2 held");
        assertEquals(WorkQueue.Completion.STALE, again(held.k1(), NODE), "a held row");

        Landed stopped = landed("stop");
        kept("stop-k2");
        assertTrue(await(queue.stop(stopped.k2().seq(), 1, failure("stop-k2", "stop", 1, "K"))), "fixture: k2 stopped");
        assertEquals(WorkQueue.Completion.STALE, again(stopped.k1(), NODE), "a stopped row");

        Landed lost = landed("lost");
        if (lose(lost.k2().seq())) assertEquals(WorkQueue.Completion.STALE, again(lost.k1(), NODE), "a lost row");
    }

    /** A fast path that landed and took nothing answers stale when sent again, and leaves a row the key gained since as it is. */
    @Test
    void aLandedFastPathThatTookNothingIsStaleWhenSentAgain() {
        await(queue.enqueue("k1", "t", 1, "K"));
        WorkQueue.Item k1 = claimedOne(NODE, "t");
        assertEquals(WorkQueue.Completion.done(Optional.empty()), again(k1, NODE), "fixture: K had nothing more");
        await(queue.enqueue("k2", "t", 1, "K"));

        assertEquals(WorkQueue.Completion.STALE, again(k1, NODE), "nothing was taken: nothing to answer again");
        assertEquals(List.of(new WorkQueue.Item(k1.seq() + 1, "k2", "t", 1, "K", 1)), await(queue.claim("n2", "t", 10, LEASE)),
                "k2 untouched: its first hand-out");
    }

    /** Two calls sent again while the taken row runs between them answer the same attempts and count nothing. */
    @Test
    void twoFastPathsSentAgainWhileTheRowRunsCountNothing() {
        Landed l = landed("t");
        assertTrue(await(queue.renew(l.k2().seq(), 1, LEASE)), "k2 runs: renewed");
        assertEquals(WorkQueue.Completion.done(Optional.of(l.k2())), again(l.k1(), NODE), "the first call sent again");
        assertTrue(await(queue.renew(l.k2().seq(), 1, LEASE)), "k2 runs on: renewed");
        WorkQueue.Completion second = again(l.k1(), NODE);
        assertEquals(WorkQueue.Completion.done(Optional.of(l.k2())), second, "the second: still attempt 1");
        assertEquals(0, second.next().orElseThrow().doubts(), "no doubt counted");
        expireLeases();
        assertEquals(List.of(2), await(queue.claim("n2", "t", 10, LEASE)).stream().map(WorkQueue.Item::attempts).toList(),
                "its next hand-out is its second: the calls counted nothing");
    }

    /** The row a fast path took and its worker then deferred is claimable once due while another of the node's settles is pending. */
    @Test
    void aDeferredRowAFastPathTookIsClaimableWhileAnotherSettleIsPending() {
        Landed l = landed("t");
        assertEquals(WorkQueue.Completion.done(Optional.of(l.k2())), again(l.k1(), NODE), "fixture: sent again, the same hand-out");
        assertTrue(await(queue.defer(l.k2().seq(), 1, DELAY)), "fixture: k2 deferred");
        await(queue.enqueue("u1", "t", 1, null));
        WorkQueue.Item pending = claimedOne(NODE, "t");
        passTime(DELAY);

        assertEquals(List.of(new WorkQueue.Item(l.k2().seq(), "t-k2", "t", 1, "K", 2)),
                await(queue.claim(NODE, "t", 10, LEASE, () -> Set.of(pending.seq()))), "k2 due: claimed, its next attempt");
    }

    /** A row the fast path took, handed out again by a node of the earlier version (which leaves the tag), is stale to the resend. */
    @Test
    void aFastPathSentAgainAfterAnEarlierVersionTookItsRowIsStale() {
        Landed l = landed("t");
        expireLeases();
        Assumptions.assumeTrue(handOutAsAnEarlierVersion(l.k2().seq(), "n2"), "the queue has no earlier version");

        assertEquals(WorkQueue.Completion.STALE, again(l.k1(), NODE), "leased to another node: not this fast path's hand-out");
        assertTrue(await(queue.complete(l.k2().seq(), 2)), "the earlier version's holder completes it");
    }

    // --- a row handed back to the claim takes no settle of its last holder

    /**
     * A row handed back to the claim — deferred, released, released by an operator — keeps its attempts but has no holder: every
     * settle its last holder sends under that token answers false or stale and changes nothing, so the row's next hand-out is the
     * next attempt and its new holder settles it. A row written leased by a hand-off has its holder: the first settle lands.
     */
    @Test
    void aRowHandedBackToTheClaimTakesNoSettleOfItsLastHolder() {
        for (String how : List.of("defer", "release", "releaseRow")) {
            for (String key : java.util.Arrays.asList("K", null)) {
                String id = how + (key == null ? "-u" : "-k");
                await(queue.enqueue(id, id, 1, key));
                WorkQueue.Item it = claimedOne(NODE, id);
                kept(id);
                switch (how) {
                    case "defer" -> assertTrue(await(queue.defer(it.seq(), it.attempts(), Duration.ofSeconds(1))), "fixture: " + id + " deferred");
                    case "release" -> {
                        assertTrue(await(queue.hold(it.seq(), it.attempts())), "fixture: " + id + " held");
                        assertTrue(await(queue.release(it.seq())), "fixture: " + id + " released");
                    }
                    default -> {
                        assertTrue(await(queue.hold(it.seq(), it.attempts())), "fixture: " + id + " held");
                        assertTrue(await(queue.releaseRow(it.seq(), BY)).isPresent(), "fixture: " + id + " released by an operator");
                    }
                }
                noSettleLands(queue, dlq(), it, id);
                passTime(Duration.ofSeconds(1));
                WorkQueue.Item again = claimedOne("n2", id);
                assertEquals(List.of(it.seq(), it.attempts() + 1), List.of(again.seq(), again.attempts()),
                        id + ": the row as it was, handed out as its next attempt");
                assertTrue(await(queue.complete(again.seq(), again.attempts())), id + ": its new holder's settle lands");
            }
        }
        WorkQueue.Item h = leased("h1", "hand", "K").orElseThrow(() -> new AssertionError("fixture: h1 heads K"));
        assertTrue(await(queue.complete(h.seq(), h.attempts())), "a row written leased by a hand-off has its holder: its first settle lands");
    }

    /** Every settle under {@code it}'s token answers false or stale: nothing completed, deferred, held, stopped or parked. */
    static void noSettleLands(WorkQueue queue, Dlq dlq, WorkQueue.Item it, String what) {
        long seq = it.seq();
        int token = it.attempts();
        assertFalse(await(queue.complete(seq, token)), what + ": complete");
        assertEquals(WorkQueue.Completion.STALE, await(queue.completeRow(seq, token)), what + ": completeRow");
        assertEquals(WorkQueue.Completion.STALE, await(queue.completeUnkeyed(seq, token)), what + ": completeUnkeyed");
        assertEquals(WorkQueue.Completion.STALE, await(queue.completeAndTakeNext(seq, it.flow(), it.partitionKey(), token, NODE, LEASE)), what + ": completeAndTakeNext");
        assertFalse(await(queue.defer(seq, token, LEASE.multipliedBy(10))), what + ": defer");
        assertFalse(await(queue.hold(seq, token)), what + ": hold");
        assertFalse(await(queue.stop(seq, token, failure(it.messageId(), it.flow(), token, it.partitionKey()))), what + ": stop");
        assertEquals(Optional.empty(), await(dlq.get(it.messageId())), what + ": nothing parked");
        assertTrue(await(queue.stopped(Optional.empty(), 100)).items().stream().noneMatch(x -> x.item().seq() == seq), what + ": nothing stopped");
    }

    // --- a stop: the park of a keyed message holds its key

    /** {@code id}'s failure as its worker parks it after {@code attempt} hand-outs, under {@code key}. */
    static Parked failure(String id, String flow, int attempt, String key) {
        return ParkedRows.byTheWorker(id, flow, attempt, Optional.ofNullable(key));
    }

    static List<String> ids(List<WorkQueue.Item> items) {
        return items.stream().map(WorkQueue.Item::messageId).toList();
    }

    /**
     * {@code stop(seq, attempts, failure)} by the row's holder parks the message and holds its row: the row stays the oldest of its
     * key, so the key's later rows wait while other keys run; it is not claimed, renewed, deferred, completed, released or stopped
     * again, is not among the held rows and is listed as stopped with the rows it blocks and the parked failure; its flow has items.
     */
    @Test
    void aStopParksTheMessageAndHoldsItsKey() {
        await(queue.enqueue("k1", "t", 1, "K"));
        WorkQueue.Item k1 = claimedOne(NODE, "t");
        await(queue.enqueue("k2", "t", 1, "K"));
        await(queue.enqueue("k3", "t", 1, "K"));
        await(queue.enqueue("o1", "t", 1, "O"));
        kept("k1");

        assertTrue(await(queue.stop(k1.seq(), k1.attempts(), failure("k1", "t", k1.attempts(), "K"))), "its holder stops k1");
        Parked parked = await(dlq().get("k1")).orElseThrow(() -> new AssertionError("k1 is parked"));
        assertEquals(List.of("t", 1, Optional.of("K")), List.of(parked.flow(), parked.step(), parked.partitionKey()), "as its worker parked it");

        expireLeases();
        assertEquals(List.of("o1"), ids(await(queue.claim("n2", "t", 10, LEASE))), "K waits behind k1, never claimed; key O runs");
        assertFalse(await(queue.renew(k1.seq(), k1.attempts(), LEASE)), "a stopped row is not renewed");
        assertFalse(await(queue.defer(k1.seq(), k1.attempts(), Duration.ofSeconds(1))), "nor deferred");
        assertFalse(await(queue.complete(k1.seq(), k1.attempts())), "nor completed");
        assertFalse(await(queue.stop(k1.seq(), k1.attempts(), failure("k1", "t", k1.attempts(), "K"))), "nor stopped again");
        assertFalse(await(queue.release(k1.seq())), "nor released: only an operator's retry or cancel ends a stop");
        assertEquals(List.of(), await(queue.held(Optional.empty(), 10)).items(), "not among the held rows");
        assertTrue(await(queue.hasItems("t")), "its flow has items");

        Page<WorkQueue.Stopped> page = await(queue.stopped(Optional.empty(), 10));
        assertEquals(1, page.items().size(), "one stopped row: " + page.items());
        WorkQueue.Stopped stopped = page.items().get(0);
        assertEquals(k1, stopped.item(), "k1 as handed out");
        assertEquals(2, stopped.blocks(), "k2 and k3 wait behind it; o1 is another key's");
        assertEquals(Optional.of(parked.error()), stopped.error(), "the parked failure");
        assertEquals(Optional.empty(), page.next(), "the last page");
    }

    /**
     * A stop writes nothing — no park, no hold — and answers false unless the row's current holder stops a keyed row with a failure
     * of that row's message and flow: another token, an unkeyed row, another message's or another flow's failure.
     */
    @Test
    void aStopWritesNothingUnlessItsHolderStopsAKeyedRowWithItsOwnFailure() {
        await(queue.enqueue("k1", "t", 1, "K"));
        WorkQueue.Item k1 = claimedOne(NODE, "t");
        await(queue.enqueue("u1", "t", 1, null));
        WorkQueue.Item u1 = claimedOne(NODE, "t");
        kept("k1");
        kept("u1");
        kept("other");

        assertFalse(await(queue.stop(k1.seq(), k1.attempts() + 1, failure("k1", "t", k1.attempts(), "K"))), "another token: stale");
        assertFalse(await(queue.stop(u1.seq(), u1.attempts(), failure("u1", "t", u1.attempts(), null))), "an unkeyed row stops no key");
        assertFalse(await(queue.stop(k1.seq(), k1.attempts(), failure("other", "t", k1.attempts(), "K"))), "another message's failure");
        assertFalse(await(queue.stop(k1.seq(), k1.attempts(), failure("k1", "g", k1.attempts(), "K"))), "another flow's failure");

        for (String id : List.of("k1", "u1", "other")) assertEquals(Optional.empty(), await(dlq().get(id)), "nothing parked: " + id);
        assertEquals(List.of(), await(queue.stopped(Optional.empty(), 10)).items(), "nothing stopped");
        assertTrue(await(queue.complete(k1.seq(), k1.attempts())), "k1 is still its holder's");
        assertTrue(await(queue.complete(u1.seq(), u1.attempts())), "u1 too");
    }

    /** The first park wins: a stop beside a DLQ row of its message keeps that row and still holds the key. */
    @Test
    void aStopKeepsAnEarlierParkOfItsMessage() {
        await(queue.enqueue("k1", "t", 1, "K"));
        WorkQueue.Item k1 = claimedOne(NODE, "t");
        kept("k1");
        Parked earlier = ParkedRows.row("k1", "t", 2, dev.rail8.api.Props.empty(), Optional.of("K"));
        await(dlq().park(earlier));

        assertTrue(await(queue.stop(k1.seq(), k1.attempts(), failure("k1", "t", k1.attempts(), "K"))), "stopped");
        assertEquals(Optional.of(2), await(dlq().get("k1")).map(Parked::step), "the earlier park is kept");
        assertEquals(List.of(k1.seq()), await(queue.stopped(Optional.empty(), 10)).items().stream().map(x -> x.item().seq()).toList(),
                "and the key is stopped");
    }

    /** The stopped rows in seq order over every flow, a page at a time; each counts the rows of its own key behind it. */
    @Test
    void stoppedPagesInSeqOrder() {
        List<Long> seqs = new java.util.ArrayList<>();
        for (String[] row : new String[][] {{"a1", "t", "A"}, {"b1", "g", "B"}, {"c1", "t", "C"}}) {
            await(queue.enqueue(row[0], row[1], 1, row[2]));
            WorkQueue.Item item = claimedOne(NODE, row[1]);
            kept(row[0]);
            assertTrue(await(queue.stop(item.seq(), item.attempts(), failure(row[0], row[1], item.attempts(), row[2]))), "fixture: " + row[0] + " stopped");
            seqs.add(item.seq());
        }
        await(queue.enqueue("a2", "t", 1, "A"));
        await(queue.enqueue("a2", "g", 1, "A"));

        Page<WorkQueue.Stopped> first = await(queue.stopped(Optional.empty(), 2));
        assertEquals(seqs.subList(0, 2), first.items().stream().map(x -> x.item().seq()).toList(), "a1 and b1 first");
        assertEquals(List.of(1L, 0L), first.items().stream().map(WorkQueue.Stopped::blocks).toList(), "a1 blocks a2 of flow t, not flow g's");
        Page<WorkQueue.Stopped> second = await(queue.stopped(first.next(), 2));
        assertEquals(seqs.subList(2, 3), second.items().stream().map(x -> x.item().seq()).toList(), "then c1");
        assertEquals(Optional.empty(), second.next(), "the last page");
    }

    /**
     * The held rows but the stopped ones, the stopped rows and the lost rows of every flow, each counted up to the bound: a count
     * over it answers the bound and says that there are more. A held row that is also lost counts as both.
     */
    @Test
    void countsHeldStoppedAndLostUpToTheBound() {
        assertEquals(new WorkQueue.Counts(new WorkQueue.Count(0, false), new WorkQueue.Count(0, false), new WorkQueue.Count(0, false)),
                await(queue.counts(10)), "an empty queue");
        List<Long> held = new java.util.ArrayList<>();
        for (String id : List.of("h1", "h2")) {
            await(queue.enqueue(id, "t", 1, null));
            WorkQueue.Item item = claimedOne(NODE, "t");
            assertTrue(await(queue.hold(item.seq(), item.attempts())), "fixture: " + id + " held");
            held.add(item.seq());
        }
        await(queue.enqueue("s1", "g", 1, "S"));
        WorkQueue.Item s1 = claimedOne(NODE, "g");
        kept("s1");
        assertTrue(await(queue.stop(s1.seq(), s1.attempts(), failure("s1", "g", s1.attempts(), "S"))), "fixture: s1 stopped");
        await(queue.enqueue("q1", "t", 1, null));
        boolean losesBodies = lose(held.getFirst());

        WorkQueue.Count lost = losesBodies ? new WorkQueue.Count(1, false) : new WorkQueue.Count(0, false);
        assertEquals(new WorkQueue.Counts(new WorkQueue.Count(2, false), new WorkQueue.Count(1, false), lost), await(queue.counts(10)),
                "two held, one stopped, the queued row in none");
        assertEquals(new WorkQueue.Counts(new WorkQueue.Count(1, true), new WorkQueue.Count(1, false), lost), await(queue.counts(1)),
                "two held over a bound of one");
    }
}
