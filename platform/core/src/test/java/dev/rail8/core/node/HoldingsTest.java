package dev.rail8.core.node;

import dev.rail8.api.adapter.Mode;
import dev.rail8.core.node.Inputs.Claim;
import dev.rail8.core.node.Inputs.Holding;
import dev.rail8.testkit.FakeClock;
import dev.rail8.testkit.FakeTimer;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The node's queue in front of the {@link Inputs}, over the in-memory store on a fake clock and timer: one call at a time, each
 * bounded by half a lease on the monotonic clock; a holding adopted from its grant's answer until its release is sent, and handed
 * to the claimant once its handoff wait has passed; a tick at start and every period, which leaves out the places held and
 * releases the holdings never adopted.
 */
class HoldingsTest {

    static final Instant T0 = Instant.parse("2026-12-04T08:00:00Z");
    static final Duration L = Duration.ofSeconds(30);
    static final Duration PERIOD = Duration.ofSeconds(5);
    static final Duration BOUND = L.dividedBy(2);
    static final String P = "partner|in";

    final FakeClock clock = FakeClock.at(T0);
    final FakeTimer timer = new FakeTimer(clock);
    /** How far the monotonic clock is ahead of the timer: a timer whose callbacks run late. */
    final AtomicLong behind = new AtomicLong();
    final LongSupplier nanos = () -> Duration.between(T0, clock.instant()).toNanos() + behind.get();
    long outside;   // the calls made to the store by the test itself, as one queue
    final InMemoryMembership members = new InMemoryMembership(clock);
    final Gate gate = new Gate(members.inputs());
    final List<Holdings> queues = new ArrayList<>();

    /**
     * The store, whose calls are answered at once or, while {@link #hold} is set, kept until the test answers them; while
     * {@link #stall} is set a tick does not even reach the store until the test lets it.
     */
    static final class Gate implements Inputs {
        final Inputs store;
        final List<Runnable> held = new CopyOnWriteArrayList<>();
        final List<Runnable> stalled = new CopyOnWriteArrayList<>();
        final List<Set<Long>> adopted = new CopyOnWriteArrayList<>();
        final List<List<Claim>> claims = new CopyOnWriteArrayList<>();
        final List<Tick> landed = new CopyOnWriteArrayList<>();
        volatile boolean hold;
        volatile boolean stall;

        Gate(Inputs store) { this.store = store; }

        @Override public Future<Tick> tick(String node, long epoch, long attempt, Duration fence, List<Claim> claims, Set<Long> adopted) {
            this.adopted.add(Set.copyOf(adopted));
            this.claims.add(List.copyOf(claims));
            if (stall) {
                Promise<Tick> later = Promise.promise();
                stalled.add(() -> store.tick(node, epoch, attempt, fence, claims, adopted).onSuccess(landed::add).onComplete(later));
                return later.future();
            }
            return answer(store.tick(node, epoch, attempt, fence, claims, adopted).onSuccess(landed::add));   // the step lands now; only its answer waits
        }

        @Override public Future<Boolean> release(String node, long epoch, Holding holding) {
            return answer(store.release(node, epoch, holding));
        }

        @Override public Future<java.util.Optional<Due>> release(String node, long epoch, Holding holding, Round round, Result result) {
            return answer(store.release(node, epoch, holding, round, result));
        }

        @Override public Future<java.util.Optional<Duration>> barrier(String flow, String revision, String place) {
            return store.barrier(flow, revision, place);
        }

        <T> Future<T> answer(Future<T> landed) {
            if (!hold) return landed;
            Promise<T> later = Promise.promise();
            held.add(() -> landed.onComplete(later));
            return later.future();
        }

        void answerHeld() {
            List<Runnable> now = List.copyOf(held);
            held.clear();
            now.forEach(Runnable::run);
        }

        void reachTheStore() {
            List<Runnable> now = List.copyOf(stalled);
            stalled.clear();
            now.forEach(Runnable::run);
        }
    }

    /** A claimant that runs {@link #places} and keeps what it is granted, a holding and a round with their rounds. */
    static final class Runs implements Holdings.Claimant {
        final List<Claim> places = new CopyOnWriteArrayList<>();
        final List<Holding> granted = new CopyOnWriteArrayList<>();
        final List<Inputs.Round> rounds = new CopyOnWriteArrayList<>();
        volatile boolean refuse;

        @Override public List<Claim> claims() { return List.copyOf(places); }

        @Override public void granted(Holding holding) {
            if (refuse) throw new IllegalStateException("the generation is gone");
            granted.add(holding);
        }

        @Override public void granted(Holding holding, Inputs.Round round) {
            if (refuse) throw new IllegalStateException("the generation is gone");
            granted.add(holding);
            rounds.add(round);
        }
    }

    /** A claimant that runs no rounds: the default of {@link Holdings.Claimant#granted(Holding, Inputs.Round)}. */
    static final class Connections implements Holdings.Claimant {
        final List<Claim> places = new CopyOnWriteArrayList<>();
        final List<Holding> granted = new CopyOnWriteArrayList<>();

        @Override public List<Claim> claims() { return List.copyOf(places); }

        @Override public void granted(Holding holding) { granted.add(holding); }
    }

    static final Inputs.Result DONE = new Inputs.Result(0, 0, Inputs.Outcome.DONE, null);
    static final Inputs.Result CUT = new Inputs.Result(5, 5, Inputs.Outcome.CUT, null);

    /** P in rounds every {@code every}, its first round due at once. */
    void rounds(String every) {
        members.inputs().put(new Inputs.Placed(P, "shop/orders", "r1", Mode.ROUNDS, Schedule.parse(Map.of("every", every))));
    }

    @AfterEach
    void closeQueues() {
        queues.forEach(Holdings::close);
    }

    Holdings queue(String node, long epoch, Inputs store, Holdings.Claimant runs) {
        Holdings q = new Holdings(node, epoch, store, PERIOD, BOUND, nanos, timer, runs);
        queues.add(q);
        return q;
    }

    long join(String node) {
        return members.join(node, L).result();
    }

    /** What a claim of P by another node's queue is granted now, straight from the store. */
    List<Holding> claimBy(String node, long epoch) {
        return members.inputs().tick(node, epoch, ++outside, BOUND, List.of(new Claim(P, "r1")), Set.of()).result()
                .granted().stream().map(Inputs.Grant::holding).toList();
    }

    @Test
    void aTickAtStartGrantsWhatTheNodeRunsAndLaterTicksLeaveItOut() {
        members.inputs().put(P, "shop/orders", "r1", Mode.CONNECTION);
        long a = join("n-a");
        Runs runs = new Runs();
        runs.places.add(new Claim(P, "r1"));
        queue("n-a", a, gate, runs).start();
        assertEquals(1, runs.granted.size(), "the first tick runs at start and grants the place");
        Holding h = runs.granted.get(0);

        clock.advance(PERIOD);
        assertEquals(2, gate.claims.size(), "a tick every period");
        assertEquals(List.of(), gate.claims.get(1), "the place held is left out of the claims");
        assertEquals(Set.of(h.token()), gate.adopted.get(1), "and its holding is adopted: the tick does not release it");
        assertEquals(1, runs.granted.size());
        long b = join("n-b");
        assertEquals(List.of(), claimBy("n-b", b), "still held");
    }

    @Test
    void aTickAskedForIsSentAtOnceAndGrantsAPlaceClaimedSinceTheLastTick() {
        members.inputs().put(P, "shop/orders", "r1", Mode.CONNECTION);
        long a = join("n-a");
        Runs runs = new Runs();
        Holdings q = queue("n-a", a, gate, runs);
        q.start();
        assertEquals(List.of(List.of()), gate.claims, "the tick at start claims nothing");
        runs.places.add(new Claim(P, "r1"));
        q.tickNow();
        assertEquals(2, gate.claims.size(), "a tick at once, the clock not moved");
        assertEquals(1, runs.granted.size(), "it grants the place claimed since");
        clock.advance(PERIOD);
        assertEquals(3, gate.claims.size(), "the ticks of the period go on");
    }

    @Test
    void aGrantAnsweredAfterItsBoundIsIgnoredAndReleasedByTheNextTick() {
        members.inputs().put(P, "shop/orders", "r1", Mode.CONNECTION);
        long a = join("n-a");
        Runs runs = new Runs();
        runs.places.add(new Claim(P, "r1"));
        gate.hold = true;
        queue("n-a", a, gate, runs).start();   // the grant lands in the store; its answer does not come
        clock.advance(BOUND);                  // abandoned at its bound; the tick queued meanwhile is sent, its answer held too
        gate.hold = false;
        gate.answerHeld();                     // the late answer, then the next tick's
        Holding late = gate.landed.get(0).granted().get(0).holding();
        assertFalse(runs.granted.contains(late), "a late answer is ignored: the claimant never sees its holding");
        assertEquals(List.of(late), gate.landed.get(1).released(), "the next tick released it by its token");
        assertEquals(gate.landed.get(1).granted().stream().map(Inputs.Grant::holding).toList(), runs.granted,
                "and granted the place again, under a new token the claimant has");
        long b = join("n-b");
        assertEquals(List.of(), claimBy("n-b", b), "held by n-a");
        assertTrue(members.inputs().release("n-a", a, runs.granted.get(0)).result(), "under that token");
    }

    @Test
    void oneCallAtATimeAndAReleaseWaitsForTheTickBeforeIt() {
        members.inputs().put(P, "shop/orders", "r1", Mode.CONNECTION);
        long a = join("n-a");
        Runs runs = new Runs();
        runs.places.add(new Claim(P, "r1"));
        Holdings q = queue("n-a", a, gate, runs);
        q.start();
        Holding h = runs.granted.get(0);
        gate.hold = true;
        clock.advance(PERIOD);   // a tick, its answer held
        assertEquals(2, gate.adopted.size());
        Future<Boolean> released = q.release(h);
        assertFalse(released.isComplete(), "the release waits for the tick in flight");
        assertEquals(2, gate.adopted.size(), "and sends nothing meanwhile");
        gate.hold = false;
        gate.answerHeld();
        assertTrue(released.result(), "sent once the tick answered: the holding is free");
        runs.places.clear();
        clock.advance(PERIOD);
        assertEquals(Set.of(), gate.adopted.getLast(), "a released holding is no longer adopted");
    }

    @Test
    void aReleaseUnansweredAtItsBoundFailsAndTheNextTickReleasesTheHolding() {
        members.inputs().put(P, "shop/orders", "r1", Mode.CONNECTION);
        long a = join("n-a");
        Inputs lost = new Inputs() {   // its releases never answer and never reach the store
            @Override public Future<Tick> tick(String node, long epoch, long attempt, Duration fence, List<Claim> claims, Set<Long> adopted) {
                return gate.tick(node, epoch, attempt, fence, claims, adopted);
            }
            @Override public Future<Boolean> release(String node, long epoch, Holding holding) { return Promise.<Boolean>promise().future(); }
            @Override public Future<java.util.Optional<Due>> release(String node, long epoch, Holding holding, Round round, Result result) {
                return Promise.<java.util.Optional<Due>>promise().future();
            }
            @Override public Future<java.util.Optional<Duration>> barrier(String flow, String revision, String place) {
                return gate.barrier(flow, revision, place);
            }
        };
        Runs runs = new Runs();
        runs.places.add(new Claim(P, "r1"));
        Holdings q = queue("n-a", a, lost, runs);
        q.start();
        Holding h = runs.granted.get(0);
        runs.places.clear();   // the generation stopped
        Future<Boolean> released = q.release(h);
        clock.advance(BOUND);
        assertInstanceOf(TimeoutException.class, released.cause(), "abandoned at its bound");
        clock.advance(PERIOD);
        assertFalse(gate.adopted.getLast().contains(h.token()), "a holding whose release was sent is no longer adopted");
        long b = join("n-b");
        assertEquals(1, claimBy("n-b", b).size(), "a tick after the abandoned release released the holding: the place is free");
    }

    @Test
    void aClaimantThatCannotTakeAHoldingHasItReleased() {
        members.inputs().put(P, "shop/orders", "r1", Mode.CONNECTION);
        long a = join("n-a");
        Runs runs = new Runs();
        runs.places.add(new Claim(P, "r1"));
        runs.refuse = true;
        queue("n-a", a, gate, runs).start();
        long b = join("n-b");
        assertEquals(1, claimBy("n-b", b).size(), "the queue released the holding the claimant threw on");
    }

    @Test
    void aJoinOfTheSameIdStampsTheOldIncarnationsHoldingAndItsQueueHoldsNothingMore() {
        members.inputs().put(P, "shop/orders", "r1", Mode.CONNECTION);
        long old = join("n-a");
        Runs runs = new Runs();
        runs.places.add(new Claim(P, "r1"));
        Holdings q = queue("n-a", old, gate, runs);
        q.start();
        Holding h = runs.granted.get(0);
        clock.advance(Duration.ofSeconds(1));
        long current = join("n-a");
        assertFalse(q.release(h).result(), "stamped by the join: the old incarnation's release matches nothing");
        Runs again = new Runs();
        again.places.add(new Claim(P, "r1"));
        queue("n-a", current, gate, again).start();
        assertEquals(List.of(), again.granted, "no grant before the old incarnation's lease end");
        clock.advance(L);
        assertEquals(List.of(), again.granted, "a tick after it grants the place, which waits for the old holder's fence: a forced handoff");
        clock.advance(BOUND);
        assertEquals(1, again.granted.size(), "handed to the new incarnation once that wait has passed");
        assertEquals(1, runs.granted.size(), "the old incarnation's queue is granted nothing");
    }

    @Test
    void aTickThatReachesTheStoreAfterItWasAbandonedNeverReleasesTheHoldingALaterTickGranted() {
        members.inputs().put(P, "shop/orders", "r1", Mode.CONNECTION);
        long a = join("n-a");
        Runs runs = new Runs();
        runs.places.add(new Claim(P, "r1"));
        gate.stall = true;
        queue("n-a", a, gate, runs).start();   // the first tick has not reached the store yet
        gate.stall = false;
        clock.advance(BOUND);                  // abandoned at its bound; the next tick grants the place
        Holding used = runs.granted.get(0);
        gate.reachTheStore();                  // the abandoned tick lands now, with what the node had adopted when it was sent: nothing
        long b = join("n-b");
        assertEquals(List.of(), claimBy("n-b", b), "the place stays held");
        assertTrue(members.inputs().release("n-a", a, used).result(), "under the token the node uses");
    }

    @Test
    void aGrantAfterAForcedHandoffIsAdoptedAtOnceAndHandedToTheClaimantOnlyOnceItsWaitHasPassed() {
        FakeClock storesClock = FakeClock.at(T0);   // the store's clock steps on its own; the node's timer does not see it
        InMemoryMembership store = new InMemoryMembership(storesClock);
        store.inputs().put(P, "shop/orders", "r1", Mode.CONNECTION);
        long old = store.join("n-a", L).result();
        store.inputs().tick("n-a", old, 1, BOUND, List.of(new Claim(P, "r1")), Set.of());   // the old incarnation reads P
        storesClock.advance(Duration.ofSeconds(1));
        long current = store.join("n-a", L).result();   // the node restarted: the join stamps the old holding
        storesClock.advance(Duration.ofMinutes(1));     // and the store's clock steps forward past the old lease end
        Gate seen = new Gate(store.inputs());
        Runs runs = new Runs();
        runs.places.add(new Claim(P, "r1"));
        queue("n-a", current, seen, runs).start();
        Inputs.Grant g = seen.landed.get(0).granted().get(0);
        assertEquals(BOUND, g.handoff(), "a forced handoff: the old holder's fence may still be open");
        assertEquals(List.of(), runs.granted, "not handed to the claimant yet");

        clock.advance(BOUND.minusMillis(1));
        assertTrue(seen.adopted.getLast().contains(g.holding().token()), "adopted meanwhile: a tick never releases it");
        assertEquals(List.of(), seen.claims.getLast(), "and the place is left out of the claims");
        assertEquals(List.of(), runs.granted, "a millisecond before the wait has passed, still not handed");
        clock.advance(Duration.ofMillis(1));
        assertEquals(List.of(g.holding()), runs.granted, "handed once the wait has passed on the node's own clock");
    }

    @Test
    void aGrantAnsweredAtItsBoundIsIgnoredAlsoBeforeTheTimerOfItsBoundRan() {
        members.inputs().put(P, "shop/orders", "r1", Mode.CONNECTION);
        long a = join("n-a");
        Runs runs = new Runs();
        runs.places.add(new Claim(P, "r1"));
        gate.hold = true;
        queue("n-a", a, gate, runs).start();   // the grant lands in the store; its answer does not come
        behind.set(BOUND.toNanos());           // the bound has passed on the monotonic clock; its timer has not run yet
        gate.hold = false;
        gate.answerHeld();
        Holding late = gate.landed.get(0).granted().get(0).holding();
        assertEquals(List.of(), runs.granted, "an answer at its bound is ignored, whatever its timer has done");
        clock.advance(PERIOD);                 // the next tick goes out at once
        assertEquals(List.of(late), gate.landed.get(1).released(), "and its holding is an orphan the next tick releases");
        assertEquals(1, runs.granted.size(), "and grants again, to the claimant");
    }

    @Test
    void aReleaseAnsweredAtItsBoundFailsAlsoBeforeTheTimerOfItsBoundRan() {
        members.inputs().put(P, "shop/orders", "r1", Mode.CONNECTION);
        long a = join("n-a");
        Runs runs = new Runs();
        runs.places.add(new Claim(P, "r1"));
        Holdings q = queue("n-a", a, gate, runs);
        q.start();
        gate.hold = true;
        Future<Boolean> released = q.release(runs.granted.get(0));
        behind.set(BOUND.toNanos());
        gate.hold = false;
        gate.answerHeld();
        assertInstanceOf(TimeoutException.class, released.cause(), "an answer at its bound is not reported as a release");
    }

    @Test
    void answersThatComeAtOnceAreDrainedInALoopNotOnADeeperStack() throws InterruptedException {
        long a = join("n-a");
        Holdings q = queue("n-a", a, gate, new Runs());
        q.start();
        gate.hold = true;
        clock.advance(PERIOD);   // a tick, its answer held
        List<Future<Boolean>> releases = new ArrayList<>();
        for (int i = 0; i < 20_000; i++) releases.add(q.release(new Holding(P, 1_000_000 + i)));   // each answered at once when sent
        gate.hold = false;
        Thread small = new Thread(null, gate::answerHeld, "small-stack", 256 * 1024);
        small.start();
        small.join(Duration.ofSeconds(30));
        assertEquals(0, releases.stream().filter(f -> !f.isComplete()).count(), "every release behind the tick answered");
    }

    @Test
    void aRoundIsHandedWithItsRoundAndItsReleaseArmsTheNextAttemptBeforeThePeriod() {
        rounds("2s");
        long a = join("n-a");
        Runs runs = new Runs();
        runs.places.add(new Claim(P, "r1", Mode.ROUNDS));
        Holdings q = queue("n-a", a, gate, runs);
        q.start();
        assertEquals(1, runs.rounds.size(), "the first round is due at once, and handed with its round");
        Holding h = runs.granted.get(0);

        Optional<Inputs.Due> next = q.release(h, runs.rounds.get(0), DONE).result();
        q.claimsAgain(P);
        assertEquals(Duration.ofSeconds(2), next.orElseThrow().in(), "the next round is due on the grid");
        clock.advance(Duration.ofMillis(1_999));
        assertEquals(1, gate.claims.size(), "nothing is sent before it is due");
        clock.advance(Duration.ofMillis(1));
        assertEquals(2, gate.claims.size(), "an attempt once it is due, well before the next tick of the period");
        assertEquals(2, runs.rounds.size(), "and it grants the next round");
    }

    @Test
    void aContinuationIsTriedAfter100msAndNeverSooner() {
        rounds("1h");
        long a = join("n-a");
        Runs runs = new Runs();
        runs.places.add(new Claim(P, "r1", Mode.ROUNDS));
        Holdings q = queue("n-a", a, gate, runs);
        q.start();
        q.release(runs.granted.get(0), runs.rounds.get(0), CUT).result();
        q.claimsAgain(P);
        clock.advance(Duration.ofMillis(99));
        assertEquals(1, gate.claims.size(), "a round cut by its limit continues, but not within 100 ms");
        clock.advance(Duration.ofMillis(1));
        assertEquals(2, runs.rounds.size(), "the continuation is granted after 100 ms");
    }

    @Test
    void aContinuationWaitsForTheClaimantToClaimAgainAndIsTriedAtOnceWhenItClaimsLate() {
        rounds("1h");
        long a = join("n-a");
        Runs runs = new Runs();
        runs.places.add(new Claim(P, "r1", Mode.ROUNDS));
        Holdings q = queue("n-a", a, gate, runs);
        q.start();
        Holding h = runs.granted.get(0);
        runs.places.clear();   // the claimant still ends its round: it does not claim the place yet
        q.release(h, runs.rounds.get(0), CUT).result();
        clock.advance(Duration.ofMillis(300));
        assertEquals(1, gate.claims.size(), "no attempt goes out while the claimant does not claim the place again");
        runs.places.add(new Claim(P, "r1", Mode.ROUNDS));
        q.claimsAgain(P);
        clock.advance(Duration.ZERO);
        assertEquals(2, runs.rounds.size(), "once it claims again, the continuation is granted at once, not at the next tick");
    }

    @Test
    void aRoundsReleaseAnsweredAfterItWasAbandonedArmsNoAttempt() {
        rounds("1h");
        long a = join("n-a");
        Promise<Optional<Inputs.Due>> late = Promise.promise();
        Inputs slow = new Inputs() {   // a round's release answers only when the test completes it
            @Override public Future<Tick> tick(String node, long epoch, long attempt, Duration fence, List<Claim> claims, Set<Long> adopted) {
                return gate.tick(node, epoch, attempt, fence, claims, adopted);
            }
            @Override public Future<Boolean> release(String node, long epoch, Holding holding) { return gate.release(node, epoch, holding); }
            @Override public Future<Optional<Due>> release(String node, long epoch, Holding holding, Round round, Result result) {
                return late.future();
            }
            @Override public Future<Optional<Duration>> barrier(String flow, String revision, String place) {
                return gate.barrier(flow, revision, place);
            }
        };
        Runs runs = new Runs();
        runs.places.add(new Claim(P, "r1", Mode.ROUNDS));
        Holdings q = queue("n-a", a, slow, runs);
        q.start();
        Future<Optional<Inputs.Due>> released = q.release(runs.granted.get(0), runs.rounds.get(0), CUT);
        clock.advance(BOUND);
        assertInstanceOf(TimeoutException.class, released.cause(), "abandoned at its bound");
        int sent = gate.claims.size();
        late.complete(Optional.of(new Inputs.Due(P, Duration.ZERO, false, false)));
        q.claimsAgain(P);
        clock.advance(Holdings.FLOOR);
        assertEquals(sent, gate.claims.size(), "an answer that came after its release was abandoned arms no attempt");
    }

    /** Advances the clock to 1 ms before the next tick of the period, which ticks at start and every period after. */
    void toJustBeforeTheNextTick() {
        long elapsed = Duration.between(T0, clock.instant()).toMillis();
        clock.advance(Duration.ofMillis(PERIOD.toMillis() - elapsed % PERIOD.toMillis() - 1));
    }

    @Test
    void aTickArmsAnAttemptForARoundNotYetDueAndLeavesOneHeldElsewhereOrPausedToTheNextTick() {
        rounds("7s");
        long b = join("n-b");
        Inputs.Grant elsewhere = members.inputs().tick("n-b", b, ++outside, BOUND, List.of(new Claim(P, "r1", Mode.ROUNDS)), Set.of()).result()
                .granted().get(0);
        long a = join("n-a");
        Runs runs = new Runs();
        runs.places.add(new Claim(P, "r1", Mode.ROUNDS));
        Holdings q = queue("n-a", a, gate, runs);
        q.start();
        assertEquals(List.of(), runs.granted, "n-b runs the round");
        toJustBeforeTheNextTick();
        assertEquals(1, gate.claims.size(), "a round held elsewhere is due already: no attempt before the next tick");

        members.inputs().release("n-b", b, elsewhere.holding(), elsewhere.round(), DONE).result();   // its next round at 7 s, between two ticks
        clock.advance(Duration.ofMillis(1));
        assertEquals(2, gate.claims.size(), "the tick of the period");
        assertEquals(List.of(), runs.granted, "finds the next round not yet due");
        clock.advance(Duration.ofMillis(1_999));
        assertEquals(2, gate.claims.size(), "and arms an attempt for when it is due, not sooner");
        clock.advance(Duration.ofMillis(1));
        assertEquals(3, gate.claims.size(), "an attempt when it is due");
        assertEquals(1, runs.rounds.size(), "grants it");

        members.inputs().pause(P);
        assertEquals(Optional.of(true), q.release(runs.granted.get(0), runs.rounds.get(0), DONE).result().map(Inputs.Due::paused));
        toJustBeforeTheNextTick();
        assertEquals(3, gate.claims.size(), "a paused input with no run now arms no attempt");
        members.inputs().runNow(P);
        clock.advance(Duration.ofMillis(1));
        assertEquals(4, gate.claims.size(), "the tick of the period");
        assertEquals(2, runs.rounds.size(), "runs the run now of a paused input");
    }

    @Test
    void aClaimantThatRunsNoRoundsHasARoundReleasedWithNoRoundAndItsRunNowKept() {
        rounds("1h");
        long a = join("n-a");
        Connections runs = new Connections();
        runs.places.add(new Claim(P, "r1", Mode.ROUNDS));
        queue("n-a", a, gate, runs).start();
        assertEquals(List.of(), runs.granted, "a round is never handed to a claimant that runs none");
        long b = join("n-b");
        assertEquals(1, members.inputs().tick("n-b", b, ++outside, BOUND, List.of(new Claim(P, "r1", Mode.ROUNDS)), Set.of()).result()
                .granted().size(), "it was released, and its round is still due");
    }
}
