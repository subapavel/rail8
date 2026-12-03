package dev.rail8.runtime.time;

import dev.rail8.api.Timer;
import dev.rail8.testkit.TimerContract;
import io.vertx.core.Vertx;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** The runtime's timer keeps the timer contract on real time, and once its Vert.x closed it accepts tasks it never runs. */
class VertxTimerContractTest extends TimerContract {

    final Vertx vertx = Vertx.vertx();

    @AfterEach void close() { vertx.close().await(); }

    @Override protected Timer timer() { return new VertxTimer(vertx); }

    /** Real time passes on its own: a case's marker task, due last, is what it waits for. */
    @Override protected void advance(Duration by) {}

    @Test
    void afterItsVertxClosedATaskIsAcceptedAndNeverRuns() throws InterruptedException {
        Timer timer = timer();
        vertx.close().await();
        AtomicInteger runs = new AtomicInteger();
        Timer.Cancellable handle = assertDoesNotThrow(() -> timer.schedule(Duration.ofMillis(1), runs::incrementAndGet));
        assertDoesNotThrow(handle::cancel);
        Vertx other = Vertx.vertx();
        try {   // a timer of another Vert.x, due well after the task was, is the time that passes
            CountDownLatch passed = new CountDownLatch(1);
            other.setTimer(100, ignored -> passed.countDown());
            assertFalse(!passed.await(10, TimeUnit.SECONDS), "the other Vert.x's timer ran");
        } finally {
            other.close().await();
        }
        assertEquals(0, runs.get(), "the task never ran");
    }
}
