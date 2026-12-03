package dev.rail8.core.flow;

import dev.rail8.api.Runtime;
import dev.rail8.api.Timer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static dev.rail8.core.flow.FlowWorkerHandoffTest.World;
import static dev.rail8.core.flow.FlowWorkerHandoffTest.until;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A worker's place in the node's {@link Workers}: it registers under its own lock in {@link FlowWorker#start()}, so a stop
 * that overlaps the start waits for the registration and then removes it, and it leaves at its stop even when the timer
 * throws as its tick is cancelled.
 */
@Timeout(30)
class WorkersRegisterTest {

    final World w = new World();

    @AfterEach
    void tearDown() {
        w.close();
    }

    FlowWorker worker(Runtime runtime) {
        FlowBuilder b = new FlowBuilder(runtime, List.of(w.gate), List.of(BuiltInStepsTest.HEADERS), Map.of())
                .recording(w.store, dev.rail8.core.record.Meter.system()).queue(w.queue).dlq(w.dlq).fence(new AtomicBoolean(true)::get)
                .workers(w.workers);
        return w.worker(b, World.def(1, List.of(RunGate.STEP)));
    }

    /** The registry's map of started workers by flow, read to see what a stop left in it. */
    @SuppressWarnings("unchecked")
    Map<String, FlowWorker> registry() throws ReflectiveOperationException {
        var field = Workers.class.getDeclaredField("started");
        field.setAccessible(true);
        return (Map<String, FlowWorker>) field.get(w.workers);
    }

    static void blocked(Thread t, String what) {
        until(() -> t.getState() == Thread.State.BLOCKED, () -> what + "; it is " + t.getState());
    }

    @Test
    void aWorkerLeavesTheRegistryAtItsStopWhenItsTickCancelThrows() throws ReflectiveOperationException {
        Timer throwing = (delay, task) -> {
            w.rt.timer().schedule(delay, task);
            return () -> {
                throw new IllegalStateException("the timer is closed");
            };
        };
        Runtime runtime = new Runtime(w.rt.clock(), throwing, w.rt.ids(), w.rt.blobs(), w.rt.hasher(), Map.of());
        FlowWorker only = w.started(worker(runtime));
        assertEquals(only, registry().get(FlowWorkerHandoffTest.FLOW), "fixture: registered");

        assertThrows(IllegalStateException.class, only::stop);
        assertNull(registry().get(FlowWorkerHandoffTest.FLOW), "the stopped worker left the registry");
        w.built.remove(only);   // its stop would throw again at the teardown
    }

    /**
     * The registry's entry for the flow is held while the worker starts: the start, blocked on its registration, still holds
     * the worker's lock, so a stop that comes meanwhile cancels nothing until the registration is in, and then removes it.
     */
    @Test
    void aStopOverlappingTheStartWaitsForTheRegistrationAndRemovesIt() throws Exception {
        Map<String, FlowWorker> registry = registry();
        FlowWorker worker = worker(w.rt.runtime());
        int before = w.rt.timer().pending();
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = Thread.ofPlatform().name("holder").start(() -> registry.compute(FlowWorkerHandoffTest.FLOW, (k, v) -> {
            held.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return v;
        }));
        Thread starter;
        Thread stopper;
        try {
            assertTrue(held.await(5, TimeUnit.SECONDS), "fixture: the flow's entry is held");
            starter = Thread.ofPlatform().name("starter").start(worker::start);
            blocked(starter, "the start waits for its registration");
            stopper = Thread.ofPlatform().name("stopper").start(worker::stop);
            blocked(stopper, "the stop waits");
            assertEquals(before + 1, w.rt.timer().pending(), "the stop waits for the start: the tick is not cancelled yet");
        } finally {
            release.countDown();
        }
        for (Thread t : List.of(holder, starter, stopper)) assertTrue(t.join(Duration.ofSeconds(5)), t.getName() + " ended");
        assertNull(registry.get(FlowWorkerHandoffTest.FLOW), "the stopped worker is not left registered");
        assertEquals(before, w.rt.timer().pending(), "the stop cancelled the tick");
    }

    /** A stop's cancels that throw one and the same exception: that exception is thrown, and every other task is cancelled. */
    @Test
    void cancelsThatThrowTheSameExceptionStillCancelEveryTask() {
        IllegalStateException closed = new IllegalStateException("the timer is closed");
        Timer.Cancellable throwing = () -> {
            throw closed;
        };
        java.util.concurrent.atomic.AtomicInteger cancelled = new java.util.concurrent.atomic.AtomicInteger();
        Timer.Cancellable last = () -> cancelled.incrementAndGet() == 1;

        IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> FlowWorker.cancelAll(throwing, throwing, last));
        assertEquals(closed, thrown, "the cancel's own exception");
        assertEquals(1, cancelled.get(), "the last task is cancelled too");
    }
}
