package dev.rail8.core.flow;

import dev.rail8.api.Runtime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static dev.rail8.core.flow.FlowWorkerHandoffTest.World;
import static dev.rail8.core.flow.FlowWorkerHandoffTest.until;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The node's registry of started workers when two workers of one flow run side by side, as they do between the opening of a
 * redeployed flow and the retire of the one it replaces: the place (a reserve for a hand-off) belongs to the latest started
 * worker whose fence is open, never to an earlier one because the latest is full; a stop gives the place back to the earlier
 * one still running; and a wake reaches every started worker of the flow.
 */
@Timeout(30)
class WorkersTest {

    final World w = new World();

    @AfterEach
    void tearDown() {
        w.close();
    }

    /** A worker of the world's flow with room for {@code max} items, fenced by {@code fence}, built on {@code runtime}. */
    FlowWorker worker(Runtime runtime, int max, AtomicBoolean fence) {
        FlowBuilder b = new FlowBuilder(runtime, List.of(w.gate), List.of(BuiltInStepsTest.HEADERS), Map.of())
                .recording(w.store, dev.rail8.core.record.Meter.system()).queue(w.queue).dlq(w.dlq).fence(fence::get).workers(w.workers);
        return w.worker(b, World.def(max, List.of(RunGate.STEP)));
    }

    FlowWorker worker(int max, AtomicBoolean fence) {
        return worker(w.rt.runtime(), max, fence);
    }

    FlowWorker.Slot reserved() {
        Optional<FlowWorker.Slot> slot = w.workers.reserve(FlowWorkerHandoffTest.FLOW);
        assertTrue(slot.isPresent(), "a slot");
        w.slots.add(slot.get());
        return slot.get();
    }

    @Test
    void theLatestOpenWorkerHoldsThePlaceEvenWhenFullAndAStopGivesItBack() {
        FlowWorker earlier = w.started(worker(2, new AtomicBoolean(true)));
        FlowWorker later = w.started(worker(1, new AtomicBoolean(true)));

        reserved();   // the later worker's one slot
        assertEquals(Optional.empty(), w.workers.reserve(FlowWorkerHandoffTest.FLOW), "the later worker is full: no slot of the earlier one");

        later.stop();
        reserved();   // the earlier worker holds the place again
        earlier.stop();
        assertEquals(Optional.empty(), w.workers.reserve(FlowWorkerHandoffTest.FLOW), "no worker left");
    }

    @Test
    void aWorkerWhoseFenceIsClosedIsSkippedUntilItOpens() {
        AtomicBoolean shut = new AtomicBoolean(false);
        w.started(worker(1, new AtomicBoolean(true)));
        FlowWorker later = worker(1, shut);
        later.start();   // its fence is closed: its start claims nothing

        reserved();   // the earlier worker's slot: the later one is shut
        assertEquals(Optional.empty(), w.workers.reserve(FlowWorkerHandoffTest.FLOW), "the earlier worker is full");

        shut.set(true);   // the opening: the fence opens, then the worker is woken and claims what waits
        int before = w.queue.claims().size();
        w.workers.wake(FlowWorkerHandoffTest.FLOW);
        until(() -> w.queue.claims().size() == before + 1 && w.queue.claimsInFlight() == w.queue.heldClaims(),
                () -> "the later worker's claim at its opening; claims " + w.queue.claims());
        reserved();   // the later worker, open now, holds the place
    }

    /** A worker whose timer throws when its tick is cancelled leaves the registry all the same: the place goes back to the earlier one. */
    @Test
    void aStopWhoseTickCancelThrowsStillGivesThePlaceBack() {
        dev.rail8.api.Timer timer = w.rt.timer();
        AtomicBoolean throwOnce = new AtomicBoolean(true);
        dev.rail8.api.Timer throwing = (delay, task) -> {
            dev.rail8.api.Timer.Cancellable armed = timer.schedule(delay, task);
            return () -> {
                boolean cancelled = armed.cancel();
                if (throwOnce.getAndSet(false)) throw new IllegalStateException("the timer cannot cancel");
                return cancelled;
            };
        };
        Runtime base = w.rt.runtime();
        Runtime runtime = new Runtime(base.clock(), throwing, base.ids(), base.blobs(), base.hasher(), base.components());
        w.started(worker(2, new AtomicBoolean(true)));
        FlowWorker later = w.started(worker(runtime, 1, new AtomicBoolean(true)));
        reserved();   // the later worker's one slot

        assertThrows(IllegalStateException.class, later::stop, "fixture: the cancel of its tick throws");
        reserved();   // the earlier worker holds the place again
    }

    /**
     * A worker that holds nothing and whose timer throws when its tick is cancelled lets go all the same: it is no longer one of
     * its flow's holders, and its other wakes are cancelled too.
     */
    @Test
    void aStopWhoseTickCancelThrowsStillLetsTheWorkerGo() {
        dev.rail8.api.Timer timer = w.rt.timer();
        AtomicBoolean throwOnce = new AtomicBoolean(true);
        dev.rail8.api.Timer throwing = (delay, task) -> {
            dev.rail8.api.Timer.Cancellable armed = timer.schedule(delay, task);
            return () -> {
                boolean cancelled = armed.cancel();
                if (throwOnce.getAndSet(false)) throw new IllegalStateException("the timer cannot cancel");
                return cancelled;
            };
        };
        Runtime base = w.rt.runtime();
        Runtime runtime = new Runtime(base.clock(), throwing, base.ids(), base.blobs(), base.hasher(), base.components());
        FlowWorker worker = w.started(worker(runtime, 1, new AtomicBoolean(true)));
        until(() -> w.queue.claimsInFlight() == 0, () -> "fixture: no claim in flight; claims " + w.queue.claims());
        assertTrue(w.workers.holders(FlowWorkerHandoffTest.FLOW).contains(worker), "fixture: the started worker is a holder");

        assertThrows(IllegalStateException.class, worker::stop, "fixture: the cancel of its tick throws");
        assertFalse(w.workers.holders(FlowWorkerHandoffTest.FLOW).contains(worker), "a stopped worker that holds nothing lets go");
    }

    @Test
    void aWakeReachesEveryStartedWorkerOfTheFlow() {
        w.started(worker(2, new AtomicBoolean(true)));
        w.started(worker(2, new AtomicBoolean(true)));
        int before = w.queue.claims().size();

        w.workers.wake(FlowWorkerHandoffTest.FLOW);
        until(() -> w.queue.claims().size() == before + 2, () -> "a claim of each worker; claims " + w.queue.claims());

        w.workers.wakeAll();
        until(() -> w.queue.claims().size() == before + 4, () -> "a claim of each worker again; claims " + w.queue.claims());
    }
}
