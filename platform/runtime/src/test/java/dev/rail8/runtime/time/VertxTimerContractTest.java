package dev.rail8.runtime.time;

import dev.rail8.api.Timer;
import dev.rail8.testkit.TimerContract;
import io.vertx.core.Future;
import io.vertx.core.VerticleBase;
import io.vertx.core.Vertx;
import io.vertx.core.internal.VertxInternal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The runtime's timer keeps the timer contract on real time, and once its Vert.x closed it accepts tasks it never runs. */
class VertxTimerContractTest extends TimerContract {

    final Vertx vertx = Vertx.vertx();

    @AfterEach void close() { vertx.close().await(); }

    @Override protected Timer timer() { return new VertxTimer(vertx); }

    /** Real time passes on its own: a case's marker task, due last, is what it waits for. */
    @Override protected void advance(Duration by) {}

    /** Blocks every event loop of the Vert.x on a task of its own until the release. */
    @Override protected Runnable hold() {
        CountDownLatch release = new CountDownLatch(1);
        List<io.netty.util.concurrent.EventExecutor> loops = new ArrayList<>();
        ((VertxInternal) vertx).nettyEventLoopGroup().forEach(loops::add);
        CountDownLatch held = new CountDownLatch(loops.size());
        for (var loop : loops) loop.execute(() -> {
            held.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            assertTrue(held.await(10, TimeUnit.SECONDS), "every event loop is held");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
        return release::countDown;
    }

    /** A task scheduled from a verticle runs although that verticle was undeployed: the timer is the node's, not the verticle's. */
    @Test
    void aTaskScheduledFromAVerticleOutlivesItsUndeploy() throws InterruptedException {
        Timer timer = timer();
        CountDownLatch ran = new CountDownLatch(1);
        String id = vertx.deployVerticle(new VerticleBase() {
            @Override public Future<?> start() {
                timer.schedule(Duration.ofMillis(50), ran::countDown);
                return Future.succeededFuture();
            }
        }).await();
        vertx.undeploy(id).await();
        assertTrue(ran.await(10, TimeUnit.SECONDS), "the task ran after its verticle was undeployed");
    }

    /** A delay below a millisecond's multiple is rounded up: the task never runs before it. */
    @Test
    void aTaskNeverRunsBeforeItsDelay() throws InterruptedException {
        Timer timer = timer();
        Duration delay = Duration.ofNanos(1_999_999);
        for (int i = 0; i < 20; i++) {
            CountDownLatch ran = new CountDownLatch(1);
            AtomicLong after = new AtomicLong();
            long from = System.nanoTime();
            timer.schedule(delay, () -> {
                after.set(System.nanoTime() - from);
                ran.countDown();
            });
            assertTrue(ran.await(10, TimeUnit.SECONDS), "it ran");
            assertTrue(after.get() >= delay.toNanos(), "it ran after " + after.get() + " ns, before its " + delay.toNanos() + " ns");
        }
    }

    /** Once the timer is closed, while its Vert.x still runs, a task is accepted and never runs, and its cancel answers false. */
    @Test
    void afterTheTimerClosedATaskIsAcceptedAndNeverRuns() throws InterruptedException {
        VertxTimer timer = new VertxTimer(vertx);
        CountDownLatch before = new CountDownLatch(1);
        timer.schedule(Duration.ofMillis(30), before::countDown);
        timer.close();
        AtomicInteger runs = new AtomicInteger();
        Timer.Cancellable handle = assertDoesNotThrow(() -> timer.schedule(Duration.ofMillis(1), runs::incrementAndGet));
        assertTrue(before.await(10, TimeUnit.SECONDS), "a task scheduled before the close still ran");
        CountDownLatch marker = new CountDownLatch(1);
        new VertxTimer(vertx).schedule(Duration.ofMillis(60), marker::countDown);
        assertTrue(marker.await(10, TimeUnit.SECONDS), "a later marker ran");
        assertEquals(0, runs.get(), "the task scheduled after the close never ran");
        assertFalse(handle.cancel(), "its cancel answers false");
    }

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
