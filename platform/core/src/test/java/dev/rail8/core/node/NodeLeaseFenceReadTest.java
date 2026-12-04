package dev.rail8.core.node;

import dev.rail8.api.Timer;
import dev.rail8.testkit.FakeClock;
import dev.rail8.testkit.FakeTimer;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The fence is read on the message path (each claim, send and settle of an at-least-once worker), so a read takes no monitor: it
 * answers while another thread holds the lease's lock. Here a renew period's tick holds that lock inside its call to the timer,
 * which blocks there until the test lets it go.
 */
class NodeLeaseFenceReadTest {

    static final Instant T0 = Instant.parse("2026-12-04T08:00:00Z");
    static final Duration L = Duration.ofSeconds(30);
    static final Duration R = Duration.ofSeconds(5);

    @Test
    void theFenceReadsWhileAnotherThreadHoldsTheLeasesLock() throws Exception {
        FakeClock clock = FakeClock.at(T0);
        FakeTimer fake = new FakeTimer(clock);
        LongSupplier nanos = () -> Duration.between(T0, clock.instant()).toNanos();
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch letGo = new CountDownLatch(1);
        // the renew's deadline (half a lease) is scheduled under the lease's lock: that call blocks until the test lets it go
        Timer timer = (delay, task) -> {
            if (delay.equals(L.dividedBy(2)) && Thread.currentThread().getName().equals("ticker")) {
                inside.countDown();
                try {
                    letGo.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return fake.schedule(delay, task);
        };
        Runnable[] tick = new Runnable[1];
        Timer capturing = (delay, task) -> {
            if (delay.equals(R)) tick[0] = task;
            return timer.schedule(delay, task);
        };
        NodeLease lease = new NodeLease("n1", new InMemoryMembership(clock), L, R, nanos, capturing, () -> { });
        try {
            lease.start().await();
            Thread ticker = new Thread(tick[0], "ticker");
            ticker.start();
            assertTrue(inside.await(10, TimeUnit.SECONDS), "the tick holds the lease's lock inside the timer");

            long left = CompletableFuture.supplyAsync(lease::openNanos).get(10, TimeUnit.SECONDS);
            assertEquals(L.dividedBy(2).toNanos(), left, "the fence answers while the lock is held: half a lease from the join's send");
            assertTrue(CompletableFuture.supplyAsync(lease::getAsBoolean).get(10, TimeUnit.SECONDS), "and it is open");

            letGo.countDown();
            ticker.join(TimeUnit.SECONDS.toMillis(10));
        } finally {
            letGo.countDown();
            lease.close();
        }
    }
}
