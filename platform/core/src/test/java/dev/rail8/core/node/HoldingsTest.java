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
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The node's queue in front of the {@link Inputs}, over the in-memory store on a fake clock and timer: one call at a time, each
 * bounded by half a lease; a holding adopted from its grant's answer until its release is sent; a tick at start and every period,
 * which leaves out the places held and releases the holdings never adopted.
 */
class HoldingsTest {

    static final Instant T0 = Instant.parse("2026-12-04T08:00:00Z");
    static final Duration L = Duration.ofSeconds(30);
    static final Duration PERIOD = Duration.ofSeconds(5);
    static final Duration BOUND = L.dividedBy(2);
    static final String P = "partner|in";

    final FakeClock clock = FakeClock.at(T0);
    final FakeTimer timer = new FakeTimer(clock);
    final InMemoryMembership members = new InMemoryMembership(clock);
    final Gate gate = new Gate(members.inputs());
    final List<Holdings> queues = new ArrayList<>();

    /** The store, whose calls are answered at once or, while {@link #hold} is set, kept until the test answers them. */
    static final class Gate implements Inputs {
        final Inputs store;
        final List<Runnable> held = new CopyOnWriteArrayList<>();
        final List<Set<Long>> adopted = new CopyOnWriteArrayList<>();
        final List<List<Claim>> claims = new CopyOnWriteArrayList<>();
        final List<Tick> landed = new CopyOnWriteArrayList<>();
        volatile boolean hold;

        Gate(Inputs store) { this.store = store; }

        @Override public Future<Tick> tick(String node, long epoch, List<Claim> claims, Set<Long> adopted) {
            this.adopted.add(Set.copyOf(adopted));
            this.claims.add(List.copyOf(claims));
            return answer(store.tick(node, epoch, claims, adopted).onSuccess(landed::add));   // the step lands now; only its answer waits
        }

        @Override public Future<Boolean> release(String node, long epoch, Holding holding) {
            return answer(store.release(node, epoch, holding));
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
    }

    /** A claimant that runs {@link #places} and keeps what it is granted. */
    static final class Runs implements Holdings.Claimant {
        final List<Claim> places = new CopyOnWriteArrayList<>();
        final List<Holding> granted = new CopyOnWriteArrayList<>();
        volatile boolean refuse;

        @Override public List<Claim> claims() { return List.copyOf(places); }

        @Override public void granted(Holding holding) {
            if (refuse) throw new IllegalStateException("the generation is gone");
            granted.add(holding);
        }
    }

    @AfterEach
    void closeQueues() {
        queues.forEach(Holdings::close);
    }

    Holdings queue(String node, long epoch, Inputs store, Runs runs) {
        Holdings q = new Holdings(node, epoch, store, PERIOD, BOUND, timer, runs);
        queues.add(q);
        return q;
    }

    long join(String node) {
        return members.join(node, L).result();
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
        assertEquals(List.of(), members.inputs().tick("n-b", b, List.of(new Claim(P, "r1")), Set.of()).result().granted(), "still held");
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
        Holding late = gate.landed.get(0).granted().get(0);
        assertFalse(runs.granted.contains(late), "a late answer is ignored: the claimant never sees its holding");
        assertEquals(List.of(late), gate.landed.get(1).released(), "the next tick released it by its token");
        assertEquals(gate.landed.get(1).granted(), runs.granted, "and granted the place again, under a new token the claimant has");
        long b = join("n-b");
        assertEquals(List.of(), members.inputs().tick("n-b", b, List.of(new Claim(P, "r1")), Set.of()).result().granted(), "held by n-a");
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
            @Override public Future<Tick> tick(String node, long epoch, List<Claim> claims, Set<Long> adopted) { return gate.tick(node, epoch, claims, adopted); }
            @Override public Future<Boolean> release(String node, long epoch, Holding holding) { return Promise.<Boolean>promise().future(); }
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
        assertEquals(1, members.inputs().tick("n-b", b, List.of(new Claim(P, "r1")), Set.of()).result().granted().size(),
                "a tick after the abandoned release released the holding: the place is free");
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
        assertEquals(1, members.inputs().tick("n-b", b, List.of(new Claim(P, "r1")), Set.of()).result().granted().size(),
                "the queue released the holding the claimant threw on");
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
        assertEquals(1, again.granted.size(), "a tick after it grants the place to the new incarnation");
        assertEquals(1, runs.granted.size(), "the old incarnation's queue is granted nothing");
    }
}
