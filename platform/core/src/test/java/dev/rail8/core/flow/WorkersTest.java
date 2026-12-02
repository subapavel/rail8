package dev.rail8.core.flow;

import dev.rail8.api.Runtime;
import dev.rail8.api.Timer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static dev.rail8.core.flow.FlowWorkerHandoffTest.World;
import static dev.rail8.core.flow.FlowWorkerHandoffTest.until;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The node's registry of started workers when two workers of one flow run side by side, as they do between the opening of a
 * redeployed flow and the retire of the one it replaces: the place (a reserve for a hand-off) belongs to the latest started
 * worker whose fence is open, never to an earlier one because the latest is full; a stop gives the place back to the earlier
 * one still running; a wake reaches every started worker of the flow; and a worker leaves the registry at its stop even when
 * the timer throws as its tick is cancelled.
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

    @Test
    void aWorkerLeavesTheRegistryAtItsStopWhenItsTickCancelThrows() {
        Timer throwing = (delay, task) -> {
            w.rt.timer().schedule(delay, task);
            return () -> {
                throw new IllegalStateException("the timer is closed");
            };
        };
        Runtime runtime = new Runtime(w.rt.clock(), throwing, w.rt.ids(), w.rt.blobs(), w.rt.hasher(), Map.of());
        w.started(worker(1, new AtomicBoolean(true)));
        FlowWorker only = w.started(worker(runtime, 1, new AtomicBoolean(true)));

        assertThrows(IllegalStateException.class, only::stop);
        reserved();   // the stopped worker left the registry: the earlier one holds the place again
        w.built.remove(only);   // its stop would throw again at the teardown
    }
}
