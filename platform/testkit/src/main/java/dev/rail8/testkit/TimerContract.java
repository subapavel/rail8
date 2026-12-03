package dev.rail8.testkit;

import dev.rail8.api.Timer;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The contract every {@link Timer} must honour: it is total. A schedule accepts every task and returns its handle; a task
 * runs once, after its delay; a cancel never throws and never runs a task, answers {@code true} only for a task that then
 * never runs, and {@code false} for one that ran or was cancelled already. A delay too large for the timer is accepted. A
 * subclass supplies a fresh timer per test, lets that timer's time pass and holds its dispatch where a case must know a task
 * is still pending. A case waits for a task by a marker task due later, never for a while of its own.
 *
 * @since 0.1
 */
public abstract class TimerContract {

    /** How long a case waits for a task that must run: a failure, never a pause. */
    private static final long PATIENCE_SECONDS = 10;

    /** A fresh timer whose time {@link #advance} moves. */
    protected abstract Timer timer();

    /** Lets at least {@code by} of the timer's time pass, so a task due by then is handed to run. */
    protected abstract void advance(Duration by);

    /** Holds the dispatch of the timer {@link #timer()} returned: no task runs until the returned release is run. */
    protected abstract Runnable hold();

    /** Schedules a marker {@code delay} from now, lets that time pass and waits until the marker ran. */
    private void runUpTo(Timer timer, Duration delay) throws InterruptedException {
        CountDownLatch marker = new CountDownLatch(1);
        timer.schedule(delay, marker::countDown);
        advance(delay);
        assertTrue(marker.await(PATIENCE_SECONDS, TimeUnit.SECONDS), "a task due " + delay + " from now ran");
    }

    @Test
    public void aTaskRunsOnceAfterItsDelay() throws InterruptedException {
        Timer timer = timer();
        AtomicInteger runs = new AtomicInteger();
        assertDoesNotThrow(() -> timer.schedule(Duration.ofMillis(20), runs::incrementAndGet));
        runUpTo(timer, Duration.ofMillis(60));
        assertEquals(1, runs.get(), "the task ran once, by a marker due after it");
        runUpTo(timer, Duration.ofMillis(60));
        assertEquals(1, runs.get(), "and never again");
    }

    @Test
    public void aCancelBeforeTheDueTimeAnswersTrueAndTheTaskNeverRuns() throws InterruptedException {
        Timer timer = timer();
        AtomicInteger runs = new AtomicInteger();
        Runnable release = hold();
        try {
            Timer.Cancellable handle = timer.schedule(Duration.ofMillis(40), runs::incrementAndGet);
            assertTrue(handle.cancel(), "the task was pending");
        } finally {
            release.run();
        }
        runUpTo(timer, Duration.ofMillis(80));
        assertEquals(0, runs.get(), "a task cancelled with true never runs");
    }

    @Test
    public void aCancelAfterTheTaskRanAnswersFalse() throws InterruptedException {
        Timer timer = timer();
        AtomicInteger runs = new AtomicInteger();
        Timer.Cancellable handle = timer.schedule(Duration.ofMillis(1), runs::incrementAndGet);
        runUpTo(timer, Duration.ofMillis(20));
        assertFalse(handle.cancel(), "the task ran");
        assertEquals(1, runs.get(), "the cancel ran nothing");
    }

    @Test
    public void aSecondCancelAnswersFalse() {
        Timer.Cancellable handle = timer().schedule(Duration.ofHours(1), () -> {});
        assertTrue(handle.cancel());
        assertFalse(handle.cancel(), "it was cancelled already");
    }

    /**
     * Tasks due at once, each cancelled right after its schedule: no cancel throws or runs a task on its caller, and every task
     * whose cancel answered {@code true} never runs, while the others may.
     */
    @Test
    public void aCancelNeverThrowsNorRunsATaskAndItsTrueHolds() throws InterruptedException {
        Timer timer = timer();
        Thread caller = Thread.currentThread();
        AtomicReference<Thread> ranOnCaller = new AtomicReference<>();
        List<AtomicInteger> runs = new ArrayList<>();
        List<Boolean> answers = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            AtomicInteger ran = new AtomicInteger();
            runs.add(ran);
            Timer.Cancellable handle = timer.schedule(Duration.ZERO, () -> {
                if (Thread.currentThread() == caller) ranOnCaller.set(caller);
                ran.incrementAndGet();
            });
            answers.add(assertDoesNotThrow(handle::cancel));
        }
        runUpTo(timer, Duration.ofMillis(40));
        assertEquals(null, ranOnCaller.get(), "no task ran on the thread that cancelled it");
        for (int i = 0; i < runs.size(); i++) {
            if (answers.get(i)) assertEquals(0, runs.get(i).get(), "task " + i + " was cancelled with true and ran");
            else assertTrue(runs.get(i).get() <= 1, "task " + i + " ran at most once");
        }
    }

    @Test
    public void aDelayTooLargeForTheTimerIsAcceptedAndDoesNotFire() throws InterruptedException {
        Timer timer = timer();
        AtomicInteger runs = new AtomicInteger();
        Timer.Cancellable handle = assertDoesNotThrow(() -> timer.schedule(Duration.ofSeconds(Long.MAX_VALUE), runs::incrementAndGet));
        runUpTo(timer, Duration.ofMillis(20));
        assertEquals(0, runs.get(), "it is not due");
        assertTrue(handle.cancel(), "it was pending");
    }
}
