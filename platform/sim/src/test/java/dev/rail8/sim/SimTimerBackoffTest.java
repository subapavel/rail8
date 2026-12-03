package dev.rail8.sim;

import dev.rail8.api.Step;
import dev.rail8.core.flow.RetryPolicy;
import dev.rail8.core.pattern.Retry;
import dev.rail8.testkit.FakeClock;
import dev.rail8.testkit.FakeTimer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A retry's backoff from a thread that is no run of the simulator is scheduled on the fake timer as it is. */
class SimTimerBackoffTest {

    @Test
    void aBackoffOnAThreadThatIsNoRunIsScheduledAsItIs() throws InterruptedException {
        FakeClock clock = FakeClock.at(Instant.parse("2026-01-01T00:00:00Z"));
        FakeTimer fake = new FakeTimer(clock);
        SimTimer timer = new SimTimer(fake, new Runs(), new ArrayList<>());
        Step refused = e -> {
            throw new UncheckedIOException(new IOException("refused"));
        };
        Step retried = Retry.step(refused, new RetryPolicy(1, Duration.ofMillis(1), Duration.ofMillis(1), 1.0), timer);
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        Thread caller = Thread.ofVirtual().start(() -> {
            try {
                retried.apply(null);
            } catch (Throwable t) {
                thrown.set(t);
            }
        });
        while (fake.pending() == 0 && caller.isAlive()) Thread.onSpinWait();
        clock.advance(Duration.ofMillis(1));
        assertTrue(caller.join(Duration.ofSeconds(10)), "the retry ended");
        assertInstanceOf(UncheckedIOException.class, thrown.get(), "the step's own failure, after its one retry: " + thrown.get());
    }
}
