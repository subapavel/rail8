package dev.rail8.runtime.node;

import dev.rail8.api.adapter.Mode;
import dev.rail8.core.node.Inputs;
import dev.rail8.core.node.Inputs.Claim;
import dev.rail8.core.node.Inputs.Grant;
import dev.rail8.core.node.Inputs.Holding;
import dev.rail8.core.node.Membership;
import io.vertx.core.Future;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What every {@link Inputs} does, beside its {@link Membership}: the in-memory one in core on a fake clock and the Postgres one on
 * V42's {@code inputs} pass the same cases. A holding goes to one incarnation of one node at a time; it has no lifetime of its own;
 * a release names its exact holder and token; a join of the same node id stamps the old incarnation's holdings free after its
 * lease end; a tick releases the holdings its node has not adopted; tokens are never given twice.
 */
abstract class InputsContract {

    static final Duration L = Duration.ofSeconds(30);
    static final String P = "partner-sftp|in";
    static final String REV = "rev-1";
    /** A claimant's fence at its longest: half its lease. */
    static final Duration F = L.dividedBy(2);

    /** The calls of every node's queue so far, counted together: each tick is a later call than every one before it. */
    long attempts;

    abstract Inputs inputs();

    /** The membership the inputs are kept beside. */
    abstract Membership membership();

    /** What a deploy writes for an exclusive place: the row made, or its flow, revision and mode replaced, gone cleared. */
    abstract void put(String place, String flow, String revision, Mode mode);

    /** What an undeploy writes: the place is gone. */
    abstract void gone(String place);

    /** Deletes the row of {@code place} when it is gone, free and past its free_after; answers whether it did. */
    abstract boolean delete(String place);

    /** The store's clock moves by {@code by}, forward or back: every lease and every free_after is that much nearer, or farther. */
    abstract void time(Duration by);

    static <T> T await(Future<T> f) {
        try {
            return f.await(10, SECONDS);
        } catch (Exception e) {
            throw new AssertionError("the call failed", e);
        }
    }

    long join(String node) {
        return await(membership().join(node, L));
    }

    /** A tick as the next call of a node's queue, with the fence {@link #F}. */
    Inputs.Tick tick(String node, long epoch, Set<Long> adopted, String... places) {
        return tick(node, epoch, ++attempts, F, adopted, places);
    }

    Inputs.Tick tick(String node, long epoch, long attempt, Duration fence, Set<Long> adopted, String... places) {
        return await(inputs().tick(node, epoch, attempt, fence, java.util.Arrays.stream(places).map(p -> new Claim(p, REV)).toList(), adopted));
    }

    List<Holding> claim(String node, long epoch, String... places) {
        return tick(node, epoch, Set.of(), places).granted().stream().map(Grant::holding).toList();
    }

    /** The one grant of {@code place} to a claimant whose fence is {@code fence}. */
    Grant grant(String node, long epoch, Duration fence, String place) {
        List<Grant> granted = tick(node, epoch, ++attempts, fence, Set.of(), place).granted();
        assertEquals(1, granted.size(), "granted: " + place);
        return granted.get(0);
    }

    boolean release(String node, long epoch, Holding h) {
        return await(inputs().release(node, epoch, h));
    }

    @Test
    void aClaimOfAFreeRowIsGrantedAndHeldUntilItsExactRelease() {
        put(P, "shop/orders", REV, Mode.CONNECTION);
        long a = join("n-a");
        long b = join("n-b");
        List<Holding> granted = claim("n-a", a, P);
        assertEquals(1, granted.size(), "a free row is granted");
        Holding h = granted.get(0);
        assertEquals(P, h.place());
        assertEquals(List.of(), claim("n-b", b, P), "held by a live incarnation: another claimant gets nothing");

        time(L.multipliedBy(4));
        assertEquals(List.of(), claim("n-b", b, P), "a holder whose lease merely ran out keeps it: the holding has no lifetime of its own");

        assertFalse(release("n-a", a, new Holding(P, h.token() + 1000)), "another token releases nothing");
        assertFalse(release("n-a", a + 1, h), "another epoch releases nothing");
        assertFalse(release("n-b", b, h), "another node releases nothing");
        assertTrue(release("n-a", a, h), "the exact holder and token release it");
        assertFalse(release("n-a", a, h), "once");
        List<Holding> next = claim("n-b", b, P);
        assertEquals(1, next.size(), "free again: the next claimant gets it");
        assertNotEquals(h.token(), next.get(0).token(), "under a new token");
    }

    @Test
    void twoNodesRacingForOneInputExactlyOneHoldsIt() {
        put(P, "shop/orders", REV, Mode.CONNECTION);
        long a = join("n-a");
        long b = join("n-b");
        Future<Inputs.Tick> first = inputs().tick("n-a", a, 1, F, List.of(new Claim(P, REV)), Set.of());
        Future<Inputs.Tick> second = inputs().tick("n-b", b, 1, F, List.of(new Claim(P, REV)), Set.of());
        int held = await(first).granted().size() + await(second).granted().size();
        assertEquals(1, held, "exactly one of two claimants holds the place");
    }

    @Test
    void aHolderReleasedByAPeerLosesTheInput() {
        put(P, "shop/orders", REV, Mode.CONNECTION);
        long a = join("n-a");
        long b = join("n-b");
        Holding h = claim("n-a", a, P).get(0);
        time(L.multipliedBy(2));
        assertTrue(await(membership().renew("n-b", b, L)).renewed(), "fixture: b is live");
        assertEquals(List.of(), claim("n-b", b, P), "a's lease ran out and nobody released it: a keeps the place");
        assertEquals(List.of("n-a"), await(membership().release(List.of("n-a"))), "a peer releases a's row");
        List<Holding> taken = claim("n-b", b, P);
        assertEquals(1, taken.size(), "a holder whose row is released loses the place to the next claimant");
        assertFalse(release("n-a", a, h), "and the released holder's release changes nothing");
        assertEquals(List.of(), claim("n-a", a, P), "a released incarnation is granted nothing");
    }

    @Test
    void aSameIdRestartWaitsForTheOldIncarnationsLeaseEnd() {
        put(P, "shop/orders", REV, Mode.CONNECTION);
        long old = join("n-a");
        Holding h = claim("n-a", old, P).get(0);
        time(Duration.ofSeconds(10));
        long current = join("n-a");   // the node restarted, 20 s before its old lease ends
        long b = join("n-b");
        assertFalse(release("n-a", old, h), "the join stamped the old holding free: its release matches nothing");
        assertEquals(List.of(), claim("n-a", current, P), "no grant before the old incarnation's lease end, to the restarted node");
        assertEquals(List.of(), claim("n-b", b, P), "nor to another node");
        time(Duration.ofSeconds(19));
        assertEquals(List.of(), claim("n-b", b, P), "one second before the old lease end, still nothing");
        time(Duration.ofSeconds(2));
        assertEquals(1, claim("n-a", current, P).size(), "past the old lease end the place is granted again");
    }

    @Test
    void aGrantBeforeAJoinIsStampedAndAGrantAfterItGivesNothing() {
        put(P, "shop/orders", REV, Mode.CONNECTION);
        put("other|in", "shop/other", REV, Mode.CONNECTION);
        long old = join("n-a");
        Holding granted = claim("n-a", old, P).get(0);   // the grant committed first
        long current = join("n-a");                         // then the join of the same id
        assertFalse(release("n-a", old, granted), "the join stamped the grant that committed before it");
        assertEquals(List.of(), claim("n-a", old, "other|in"), "a grant to the old incarnation after the join gives nothing");
        long b = join("n-b");
        assertEquals(List.of(), claim("n-b", b, P, "other|in").stream().filter(x -> x.place().equals(P)).toList(),
                "the stamped place waits for the old incarnation's lease end");
        time(L.plusSeconds(1));
        assertEquals(1, claim("n-a", current, P).size(), "and is granted after it");
    }

    @Test
    void aTickReleasesTheHoldingsItsNodeHasNotAdoptedAndNeverAnAdoptedOne() {
        put(P, "shop/orders", REV, Mode.CONNECTION);
        put("other|in", "shop/other", REV, Mode.CONNECTION);
        long a = join("n-a");
        long b = join("n-b");
        Holding lost = claim("n-a", a, P).get(0);           // its answer was lost: the node never adopted it
        Holding used = tick("n-a", a, Set.of(lost.token()), "other|in").granted().get(0).holding();   // adopted from here on
        Inputs.Tick t = tick("n-a", a, Set.of(used.token()));
        assertEquals(List.of(lost), t.released(), "the holding the node never adopted is released by its exact token");
        assertEquals(List.of(), t.granted());
        assertEquals(List.of(), tick("n-a", a, Set.of(used.token())).released(), "an adopted holding is never released by a tick");
        assertEquals(List.of(), claim("n-b", b, "other|in"), "and stays held");
        assertEquals(1, claim("n-b", b, P).size(), "the released orphan goes to the next claimant");
        assertEquals(List.of(), tick("n-b", b, Set.of()).released().stream().filter(x -> x.place().equals("other|in")).toList(),
                "a tick releases only its own incarnation's holdings");
    }

    @Test
    void anOrphanReleasedByATickIsGrantedAgainInTheSameTickUnderANewToken() {
        put(P, "shop/orders", REV, Mode.CONNECTION);
        long a = join("n-a");
        Holding lost = claim("n-a", a, P).get(0);
        Inputs.Tick t = tick("n-a", a, Set.of(), P);
        assertEquals(List.of(lost), t.released());
        assertEquals(1, t.granted().size(), "the place the node runs is granted again in the same tick");
        assertNotEquals(lost.token(), t.granted().get(0).holding().token(), "under a new token");
    }

    @Test
    void aRowDeletedAndMadeAgainNeverMatchesAnOldRelease() {
        put(P, "shop/orders", REV, Mode.CONNECTION);
        long a = join("n-a");
        Holding first = claim("n-a", a, P).get(0);
        gone(P);
        assertFalse(delete(P), "a held row is not deleted");
        assertTrue(release("n-a", a, first));
        assertTrue(delete(P), "gone and free: deleted");
        put(P, "shop/orders", REV, Mode.CONNECTION);
        Holding second = claim("n-a", a, P).get(0);
        assertNotEquals(first.token(), second.token(), "the row made again holds under a token never given before");
        assertFalse(release("n-a", a, first), "the old holding's release changes nothing");
        long b = join("n-b");
        assertEquals(List.of(), claim("n-b", b, P), "the new holding is still held");
        assertTrue(release("n-a", a, second));
    }

    @Test
    void aGoneRowAnotherRevisionAndARoundsRowAreNeverGrantedByATick() {
        put(P, "shop/orders", REV, Mode.CONNECTION);
        put("rounds|in", "shop/polled", REV, Mode.ROUNDS);
        put("moved|in", "shop/moved", "rev-2", Mode.CONNECTION);
        long a = join("n-a");
        gone(P);
        assertEquals(List.of(), claim("n-a", a, P, "rounds|in", "moved|in", "missing|in"),
                "a gone row, a rounds row, a row of another revision and no row at all: nothing granted");
        put(P, "shop/orders", REV, Mode.CONNECTION);   // deployed again
        assertEquals(1, claim("n-a", a, P).size(), "a deployed row is granted again");
    }

    @Test
    void aClockSteppedBackTakesNothingOver() {
        put(P, "shop/orders", REV, Mode.CONNECTION);
        long old = join("n-a");
        Holding h = claim("n-a", old, P).get(0);
        long b = join("n-b");
        time(Duration.ofHours(-1));
        assertEquals(List.of(), claim("n-b", b, P), "the holder keeps the place when the clock steps back");
        long current = join("n-a");   // a restart, its old lease end now an hour and a half away
        time(L.plusSeconds(1));
        assertEquals(List.of(), claim("n-b", b, P), "the old incarnation's lease end is still ahead on the stepped-back clock");
        assertEquals(List.of(), claim("n-a", current, P));
        time(Duration.ofHours(1));
        assertEquals(1, claim("n-b", b, P).size(), "past it, the place is granted");
        assertFalse(release("n-a", old, h));
    }

    @Test
    void aTickThatReachesTheStoreLateNeverReleasesWhatALaterCallGranted() {
        put(P, "shop/orders", REV, Mode.CONNECTION);
        long a = join("n-a");
        Holding used = tick("n-a", a, 2, F, Set.of(), P).granted().get(0).holding();   // call 2 granted it, and the node adopted it
        Inputs.Tick late = tick("n-a", a, 1, F, Set.of(), P);   // call 1, abandoned before it reached the store, lands now
        assertEquals(List.of(), late.released(), "an earlier call never releases what a later one granted, though it never adopted it");
        assertEquals(List.of(), late.granted(), "nor takes the place again");
        long b = join("n-b");
        assertEquals(List.of(), claim("n-b", b, P), "the place stays held");
        assertTrue(release("n-a", a, used), "under the token the node uses");
    }

    @Test
    void aGrantAfterAJoinStampedThePlaceWaitsForTheOldFenceAlsoWhenTheStoresClockStepsForward() {
        put(P, "shop/orders", REV, Mode.CONNECTION);
        long old = join("n-a");
        assertEquals(Duration.ZERO, grant("n-a", old, F, P).handoff(), "a free row: no wait");
        time(Duration.ofSeconds(1));
        long current = join("n-a");   // stamps the old holding: no grant before its lease end, 29 s from here
        time(Duration.ofMinutes(1));  // the store's clock steps a minute forward: the old lease end is past
        assertEquals(F, grant("n-a", current, Duration.ofSeconds(20), P).handoff(),
                "a forced handoff: the new holder waits for the old holder's fence on its own monotonic clock");
    }

    @Test
    void aHolderReleasedByAPeerHandsOnWithItsOwnFenceAndAVoluntaryReleaseWithNone() {
        put(P, "shop/orders", REV, Mode.CONNECTION);
        Duration longer = Duration.ofSeconds(40);
        long a = join("n-a");
        grant("n-a", a, longer, P);   // a runs a longer lease: its fence lasts up to 40 s after its last renewed send
        long b = join("n-b");
        time(L.plusSeconds(1));
        assertTrue(await(membership().renew("n-b", b, L)).renewed(), "fixture: b is live");
        assertEquals(List.of("n-a"), await(membership().release(List.of("n-a"))), "a peer releases a's row");
        Grant taken = grant("n-b", b, F, P);
        assertEquals(longer, taken.handoff(), "the old holder's own fence, not the new one's");
        assertTrue(release("n-b", b, taken.holding()), "b releases it, voluntarily");
        long c = join("n-c");
        assertEquals(Duration.ZERO, grant("n-c", c, F, P).handoff(), "after a voluntary release the next holder waits for nothing");
    }

    @Test
    void aWaitNotYetObservedCarriesOverAnOrphanAndAnotherStamp() {
        put(P, "shop/orders", REV, Mode.CONNECTION);
        long old = join("n-a");
        grant("n-a", old, Duration.ofSeconds(40), P);
        long current = join("n-a");
        time(L.plusSeconds(1));
        Grant lost = grant("n-a", current, Duration.ofSeconds(10), P);   // its answer was lost: the node never adopted it
        assertEquals(Duration.ofSeconds(40), lost.handoff());
        Inputs.Tick t = tick("n-a", current, Set.of(), P);
        assertEquals(List.of(lost.holding()), t.released(), "the orphan is released");
        assertEquals(Duration.ofSeconds(40), t.granted().get(0).handoff(), "and its wait, never observed, carries over to the next grant");
        long again = join("n-a");   // a stamp of a holding still in its wait
        time(L.plusSeconds(1));
        assertEquals(Duration.ofSeconds(40), grant("n-a", again, F, P).handoff(), "the longer of the waits left and the stamped holder's fence");
    }
    Optional<Duration> barrier(String flow, String revision, String place) {
        return await(inputs().barrier(flow, revision, place));
    }

    @Test
    void aGenerationWhosePlaceRowIsNotYetOfItsRevisionIsBarred() {
        String q = "partner-sftp|other";
        assertEquals(Optional.empty(), barrier("shop/orders", "rev-2", P), "no row yet: the deploy that names it has not committed");
        put(P, "shop/orders", REV, Mode.CONNECTION);
        assertEquals(Optional.empty(), barrier("shop/orders", "rev-2", P), "the row is of the revision before");
        put(P, "shop/orders", "rev-2", Mode.CONNECTION);
        put(q, "shop/orders", REV, Mode.CONNECTION);
        assertEquals(Optional.empty(), barrier("shop/orders", "rev-2", P), "the flow's old place is still in use: not committed yet either");
        gone(q);
        assertEquals(Optional.of(Duration.ZERO), barrier("shop/orders", "rev-2", P), "its own row in use, the old place gone and free: clear");
        gone(P);
        assertEquals(Optional.empty(), barrier("shop/orders", "rev-2", P), "its own row gone: barred");
        put(P, "shop/returns", "rev-2", Mode.CONNECTION);
        assertEquals(Optional.empty(), barrier("shop/orders", "rev-2", P), "its place moved to another flow: barred");
        assertEquals(Optional.of(Duration.ZERO), barrier("shop/orders", "rev-2", null), "a flow whose input is not exclusive asks only for the old rows");
    }

    @Test
    void aGenerationWaitsWhileAGoneRowOfItsFlowUnderAnotherRevisionIsHeldByALiveHolder() {
        String q = "partner-sftp|other";
        put(q, "shop/orders", REV, Mode.CONNECTION);
        long a = join("n-a");
        long b = join("n-b");
        Holding old = claim("n-a", a, q).get(0);
        put(P, "shop/orders", "rev-2", Mode.CONNECTION);
        gone(q);   // the deploy moved the flow's place
        assertEquals(Optional.empty(), barrier("shop/orders", "rev-2", P), "the old reader still drains: barred");
        assertEquals(Optional.empty(), barrier("shop/orders", "rev-2", null), "in any mode, a listening one too");
        time(L.multipliedBy(4));
        assertTrue(await(membership().renew("n-b", b, L)).renewed(), "fixture: b is live");
        assertEquals(Optional.empty(), barrier("shop/orders", "rev-2", P), "a holder whose lease merely ran out still holds it");
        assertTrue(release("n-a", a, old), "the old reader drained and released");
        assertEquals(Optional.of(Duration.ZERO), barrier("shop/orders", "rev-2", P), "released voluntarily: clear at once");
        assertEquals(Optional.of(Duration.ZERO), barrier("shop/orders", "rev-2", null), "a listening generation of that revision too");
        assertEquals(Optional.empty(), barrier("shop/orders", REV, null), "while a generation of the revision before waits for the new row");
    }

    @Test
    void aGoneRowWhoseHolderWasReleasedByAPeerClearsTheBarrierAfterItsFence() {
        String q = "partner-sftp|other";
        put(q, "shop/orders", REV, Mode.CONNECTION);
        Duration longer = Duration.ofSeconds(40);
        long a = join("n-a");
        grant("n-a", a, longer, q);
        long b = join("n-b");
        put(P, "shop/orders", "rev-2", Mode.CONNECTION);
        gone(q);
        time(L.plusSeconds(1));
        assertTrue(await(membership().renew("n-b", b, L)).renewed(), "fixture: b is live");
        assertEquals(List.of("n-a"), await(membership().release(List.of("n-a"))), "a peer releases a's row");
        assertEquals(Optional.of(longer), barrier("shop/orders", "rev-2", P), "clear once the old holder's own fence has passed");
    }
}
