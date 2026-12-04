package dev.rail8.runtime.node;

import dev.rail8.api.adapter.Mode;
import dev.rail8.core.node.Inputs;
import dev.rail8.core.node.Inputs.Claim;
import dev.rail8.core.node.Inputs.Grant;
import dev.rail8.core.node.Inputs.Holding;
import dev.rail8.core.node.Inputs.Placed;
import dev.rail8.core.node.Membership;
import dev.rail8.core.node.Schedule;
import io.vertx.core.Future;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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

    /**
     * What a deploy of package {@code pkg} writes: the rows of {@code inputs} made or replaced (a changed schedule raising the plan
     * and setting the next slots from the store's clock), every other row of the package gone, a pause moved with its flow.
     */
    abstract void deploy(String pkg, Placed... inputs);

    /** What an operator's run now writes: a run now is pending. */
    abstract void runNow(String place);

    /** What an operator's pause writes: the input is paused and its plan raised. */
    abstract void pause(String place);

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
        deploy("polled", rounds("rounds|in", "polled/files", HOURLY));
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

    // --- rounds

    static final Schedule HOURLY = Schedule.parse(Map.of("every", "1h"));
    static final String Q = "partner-sftp|archive";
    static final Inputs.Result DONE = new Inputs.Result(2, 2, Inputs.Outcome.DONE, null);
    static final Inputs.Result CUT = new Inputs.Result(5, 5, Inputs.Outcome.CUT, null);
    static final Inputs.Result FAILED = new Inputs.Result(0, 0, Inputs.Outcome.FAILED, "the partner refused the login");

    static Placed rounds(String place, String flow, Schedule schedule) {
        return new Placed(place, flow, REV, Mode.ROUNDS, schedule);
    }

    /** A tick that claims {@code places} as rounds, as the next call of a node's queue. */
    Inputs.Tick roundTick(String node, long epoch, Set<Long> adopted, String... places) {
        return await(inputs().tick(node, epoch, ++attempts, F, java.util.Arrays.stream(places).map(p -> new Claim(p, REV, Mode.ROUNDS)).toList(), adopted));
    }

    /** The one round of {@code place} granted to {@code node}. */
    Grant round(String node, long epoch, String place) {
        List<Grant> granted = roundTick(node, epoch, Set.of(), place).granted();
        assertEquals(1, granted.size(), "a round of " + place + " is granted");
        assertNotNull(granted.get(0).round(), "a grant of a place in rounds starts a round");
        return granted.get(0);
    }

    /** The tick's reading of {@code place}, claimed as rounds and not granted. */
    Inputs.Due due(String node, long epoch, String place) {
        Inputs.Tick t = roundTick(node, epoch, Set.of(), place);
        assertEquals(List.of(), t.granted(), "no round of " + place + " is due");
        assertEquals(1, t.due().size(), "its next round is read: " + t);
        return t.due().get(0);
    }

    Inputs.Due finish(String node, long epoch, Grant g, Inputs.Result result) {
        return await(inputs().release(node, epoch, g.holding(), g.round(), result)).orElseThrow(() -> new AssertionError("the holding was released"));
    }

    /** {@code actual} is {@code expected} less the little real time a store whose clock runs may have taken since. */
    static void near(Duration expected, Duration actual, String why) {
        assertTrue(!actual.isNegative() && actual.compareTo(expected) <= 0 && actual.compareTo(expected.minusSeconds(2)) > 0,
                why + ": expected about " + expected + ", was " + actual);
    }

    @Test
    void aRoundIsGrantedWhenItIsDueAndItsReleaseSetsTheNextOneOnTheGrid() {
        long a = join("n-a");
        long b = join("n-b");
        deploy("polled", rounds(P, "polled/files", HOURLY));
        Grant first = round("n-a", a, P);
        assertTrue(first.round().regular(), "the first slot is the deploy's time: a regular round, at once");
        assertFalse(first.round().runNow());
        assertEquals(Duration.ofHours(1), Duration.between(first.round().lastSlot(), first.round().consumed()), "it consumes that one slot");
        assertEquals(List.of(), roundTick("n-b", b, Set.of(), P).granted(), "held by a live incarnation: another node gets nothing");
        Inputs.Due next = finish("n-a", a, first, DONE);
        near(Duration.ofHours(1), next.in(), "the next slot is an hour after the one consumed");
        assertFalse(next.paused());
        assertFalse(next.runNow());
        assertEquals(Optional.empty(), await(inputs().release("n-a", a, first.holding(), first.round(), DONE)), "released once");
        near(Duration.ofHours(1), due("n-b", b, P).in(), "not due: the tick reads its wait");
        time(Duration.ofHours(1));
        Grant second = round("n-b", b, P);
        assertTrue(second.round().regular());
        assertEquals(Duration.ofHours(1), Duration.between(second.round().lastSlot(), second.round().consumed()), "one slot on, on the grid");
    }

    @Test
    void aClaimOfAnotherModeIsNeverGranted() {
        long a = join("n-a");
        put(P, "shop/orders", REV, Mode.CONNECTION);
        deploy("polled", rounds(Q, "polled/files", HOURLY));
        assertEquals(List.of(), roundTick("n-a", a, Set.of(), P).granted(), "a connection's row is not granted for rounds");
        assertEquals(List.of(), roundTick("n-a", a, Set.of(), P).due(), "nor read as one");
        assertEquals(List.of(), claim("n-a", a, Q), "a row in rounds is not granted for a connection");
    }

    @Test
    void aPausedInputRunsOnlyARunNowWhichConsumesNoRegularSlot() {
        long a = join("n-a");
        deploy("polled", rounds(P, "polled/files", HOURLY));
        finish("n-a", a, round("n-a", a, P), DONE);
        pause(P);
        time(Duration.ofHours(2));
        Inputs.Due paused = due("n-a", a, P);
        assertTrue(paused.paused(), "two slots passed while paused: nothing granted");
        runNow(P);
        Grant now = round("n-a", a, P);
        assertTrue(now.round().runNow(), "a run now runs while paused");
        assertFalse(now.round().regular(), "and is no regular round");
        assertEquals(now.round().lastSlot(), now.round().consumed(), "it consumes no slot");
        Inputs.Due after = finish("n-a", a, now, DONE);
        assertTrue(after.paused(), "the input stays paused");
        assertFalse(after.runNow(), "the run now was consumed");
        assertEquals(List.of(), roundTick("n-a", a, Set.of(), P).granted());
    }

    @Test
    void aRunNowConsumedByAHoldingReleasedWithoutARoundIsPendingAgain() {
        long a = join("n-a");
        long b = join("n-b");
        deploy("polled", rounds(P, "polled/files", HOURLY));
        finish("n-a", a, round("n-a", a, P), DONE);
        runNow(P);
        Grant consumed = round("n-a", a, P);
        assertTrue(consumed.round().runNow());
        assertTrue(release("n-a", a, consumed.holding()), "released with no round: the fence closed before it started");
        Grant retried = round("n-b", b, P);   // its next slot is an hour away: only a pending run now is granted
        assertTrue(retried.round().runNow(), "the run now was pending again, and the next grant consumes it");
    }

    @Test
    void anOrphanedRoundHoldingIsReleasedByATickAndItsRunNowIsPendingAgain() {
        long a = join("n-a");
        deploy("polled", rounds(P, "polled/files", HOURLY));
        finish("n-a", a, round("n-a", a, P), DONE);
        runNow(P);
        Grant lost = round("n-a", a, P);   // its answer was lost: the node never adopted it
        Inputs.Tick t = roundTick("n-a", a, Set.of(), P);
        assertEquals(List.of(lost.holding()), t.released(), "the orphan is released");
        assertEquals(1, t.granted().size(), "and granted again in the same tick");
        assertTrue(t.granted().get(0).round().runNow(), "for the run now its grant had consumed");
    }

    @Test
    void aRunNowConsumedByAGrantTheJoinOfTheSameIdStampedIsPendingAgain() {
        long old = join("n-a");
        deploy("polled", rounds(P, "polled/files", HOURLY));
        finish("n-a", old, round("n-a", old, P), DONE);
        runNow(P);
        Grant stamped = round("n-a", old, P);
        assertTrue(stamped.round().runNow());
        long current = join("n-a");   // the node restarted while the round's grant was held
        assertEquals(Optional.empty(), await(inputs().release("n-a", old, stamped.holding(), stamped.round(), DONE)),
                "the join stamped the old holding free: its release matches nothing");
        time(L.plusSeconds(1));
        Grant retried = round("n-a", current, P);   // its next slot is an hour away: only a pending run now is granted
        assertTrue(retried.round().runNow(), "the run now the stamped grant had consumed is pending again");
    }

    @Test
    void aRunNowRequestedDuringARoundMakesOneMoreRoundAfterIt() {
        long a = join("n-a");
        deploy("polled", rounds(P, "polled/files", HOURLY));
        finish("n-a", a, round("n-a", a, P), DONE);
        runNow(P);
        Grant running = round("n-a", a, P);
        runNow(P);   // requested while it runs
        Inputs.Due after = finish("n-a", a, running, DONE);
        assertTrue(after.runNow(), "the request made during the round is pending");
        assertEquals(Duration.ZERO, after.in(), "and due at once");
        Grant more = round("n-a", a, P);
        assertTrue(more.round().runNow());
        Inputs.Due last = finish("n-a", a, more, DONE);
        assertFalse(last.runNow(), "one more round, not two");
        near(Duration.ofHours(1), last.in(), "then the next slot");
    }

    @Test
    void aScheduleChangeOrAPauseDuringARoundIsNotUndoneByItsRelease() {
        long a = join("n-a");
        deploy("polled", rounds(P, "polled/files", HOURLY));
        Grant running = round("n-a", a, P);
        deploy("polled", rounds(P, "polled/files", Schedule.parse(Map.of("every", "30s"))));   // during the round
        near(Duration.ZERO, finish("n-a", a, running, DONE).in(), "the new schedule's first slot, the deploy's time, stays: not the old one's next");
        Grant changed = round("n-a", a, P);
        assertTrue(changed.round().regular());
        assertEquals(Duration.ofSeconds(30), Duration.between(changed.round().lastSlot(), changed.round().consumed()), "on the new grid");
        deploy("polled", rounds(P, "polled/files", Schedule.parse(Map.of("every", "30s"))));   // the same schedule: no change
        near(Duration.ofSeconds(30), finish("n-a", a, changed, DONE).in(), "a deploy that kept the schedule leaves the release its slots");

        time(Duration.ofSeconds(30));
        Grant paused = round("n-a", a, P);
        pause(P);   // during the round
        Inputs.Due after = finish("n-a", a, paused, DONE);
        assertTrue(after.paused());
        near(Duration.ZERO, after.in(), "the release left the slots as the pause found them");
    }

    @Test
    void noRegularSlotRunsTwiceAfterARunNowOrADatabaseClockSteppedBack() {
        long a = join("n-a");
        deploy("polled", rounds(P, "polled/files", HOURLY));
        finish("n-a", a, round("n-a", a, P), DONE);
        runNow(P);
        Grant manual = round("n-a", a, P);
        assertFalse(manual.round().regular(), "a run now between slots is no regular round");
        near(Duration.ofHours(1), finish("n-a", a, manual, DONE).in(), "and moves no slot");
        time(Duration.ofMinutes(-30));   // the database's clock steps back
        near(Duration.ofMinutes(90), due("n-a", a, P).in(), "the slot consumed is not due again");
        runNow(P);
        Grant behind = round("n-a", a, P);
        assertFalse(behind.round().regular(), "a run now before the last slot consumed is no regular round");
        assertEquals(behind.round().lastSlot(), behind.round().consumed());
        near(Duration.ofMinutes(90), finish("n-a", a, behind, DONE).in(), "the next slot is still the one after the last consumed");
        time(Duration.ofMinutes(90));
        Grant regular = round("n-a", a, P);
        assertTrue(regular.round().regular());
        assertEquals(Duration.ofHours(1), Duration.between(regular.round().lastSlot(), regular.round().consumed()), "exactly the one slot after");
    }

    @Test
    void aRoundCutByItsLimitContinuesAtOnceAndAFailedOneBacksOffUntilOneReturns() {
        long a = join("n-a");
        deploy("polled", rounds(P, "polled/files", HOURLY));
        near(Duration.ZERO, finish("n-a", a, round("n-a", a, P), CUT).in(), "a continuation is due at once");
        Grant continuation = round("n-a", a, P);
        assertFalse(continuation.round().regular(), "it consumes no slot: the cut round did");
        Grant g = continuation;
        long elapsed = 0;
        for (long wait : new long[] {1, 2, 4, 8, 16, 30, 30}) {
            near(Duration.ofSeconds(wait), finish("n-a", a, g, FAILED).in(), "the retry backs off");
            assertEquals(List.of(), roundTick("n-a", a, Set.of(), P).granted(), "not before its wait");
            time(Duration.ofSeconds(wait));
            elapsed += wait;
            g = round("n-a", a, P);
        }
        near(Duration.ofHours(1).minusSeconds(elapsed), finish("n-a", a, g, DONE).in(), "a round that returns: the next slot");
        runNow(P);
        near(Duration.ofSeconds(1), finish("n-a", a, round("n-a", a, P), FAILED).in(), "the failures in a row counted again from one");
    }

    @Test
    void aRetryIsDueNoLaterThanTheNextRegularSlot() {
        long a = join("n-a");
        deploy("polled", rounds(P, "polled/files", Schedule.parse(Map.of("every", "3s"))));
        near(Duration.ofSeconds(1), finish("n-a", a, round("n-a", a, P), FAILED).in(), "first retry");
        time(Duration.ofSeconds(1));
        near(Duration.ofSeconds(2), finish("n-a", a, round("n-a", a, P), FAILED).in(), "second retry, at the next slot");
        time(Duration.ofSeconds(2));
        Grant slot = round("n-a", a, P);
        assertTrue(slot.round().regular(), "the slot runs as a regular round");
        near(Duration.ofSeconds(3), finish("n-a", a, slot, FAILED).in(), "the next slot comes before a retry of 4 s");
    }

    @Test
    void aDeployThatKeepsTheScheduleKeepsTheSlotsAndOneThatChangesItStartsAgain() {
        long a = join("n-a");
        deploy("polled", rounds(P, "polled/files", HOURLY));
        finish("n-a", a, round("n-a", a, P), DONE);
        deploy("polled", rounds(P, "polled/files", HOURLY));
        near(Duration.ofHours(1), due("n-a", a, P).in(), "the same schedule: its slots stay");
        Schedule daily = Schedule.parse(Map.of("at", List.of("00:00"), "zone", "UTC"));
        deploy("polled", rounds(P, "polled/files", daily));
        Duration toMidnight = due("n-a", a, P).in();
        assertTrue(toMidnight.compareTo(Duration.ZERO) > 0 && toMidnight.compareTo(Duration.ofDays(1)) <= 0, "at: the next listed time after the deploy: " + toMidnight);
        deploy("polled", rounds(P, "polled/files", HOURLY));
        assertTrue(round("n-a", a, P).round().regular(), "every: changed back, its first slot is the deploy's time");
    }

    @Test
    void aPauseMovesWithItsFlowToANewPlaceAndEndsWithTheFlowsLastExclusiveInput() {
        long a = join("n-a");
        deploy("polled", rounds(P, "polled/files", HOURLY));
        pause(P);
        deploy("polled", rounds(Q, "polled/files", HOURLY));   // the flow's place changed
        assertTrue(due("n-a", a, Q).paused(), "the pause moved to the new place");
        assertEquals(List.of(), roundTick("n-a", a, Set.of(), P).due(), "the old place is gone");
        deploy("polled", rounds(P, "polled/files", HOURLY));   // and back
        assertTrue(due("n-a", a, P).paused(), "and back again, once");
        deploy("polled");   // the flow listens now, or is gone
        deploy("polled", rounds(P, "polled/files", HOURLY));
        assertFalse(round("n-a", a, P).round().runNow(), "due, and granted with no run now: the pause ended with the flow's last exclusive input");
    }
}
