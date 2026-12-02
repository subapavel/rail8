package dev.rail8.runtime.time;

import dev.rail8.api.Timer;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A timer on a daemon thread of its own, outside the Vert.x event loops: fires once, cancellable while pending. */
class ThreadTimerTest {

    final Timer timer = new ThreadTimer("rail8-test-timer");

    @Test
    void firesOnceOnADaemonThreadOfItsOwn() throws Exception {
        CompletableFuture<Thread> fired = new CompletableFuture<>();
        timer.schedule(Duration.ZERO, () -> fired.complete(Thread.currentThread()));
        Thread thread = fired.get(5, TimeUnit.SECONDS);
        assertEquals("rail8-test-timer", thread.getName());
        assertTrue(thread.isDaemon(), "it never holds the process open");
        assertFalse(thread.isVirtual(), "a platform thread, no carrier shared with anything else");
    }

    @Test
    void cancelStopsAPendingTaskAndReportsIt() throws Exception {
        List<String> fired = new CopyOnWriteArrayList<>();
        CompletableFuture<Void> later = new CompletableFuture<>();
        Timer.Cancellable first = timer.schedule(Duration.ofMillis(20), () -> fired.add("cancelled"));
        timer.schedule(Duration.ofMillis(60), () -> { fired.add("later"); later.complete(null); });
        assertTrue(first.cancel());
        assertFalse(first.cancel(), "already cancelled");
        later.get(5, TimeUnit.SECONDS);
        assertEquals(List.of("later"), fired, "the cancelled task never ran, the later one did");
    }

    @Test
    void aNegativeDelayIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> timer.schedule(Duration.ofMillis(-1), () -> { }));
    }
}
