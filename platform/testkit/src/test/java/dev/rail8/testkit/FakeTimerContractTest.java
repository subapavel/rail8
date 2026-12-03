package dev.rail8.testkit;

import dev.rail8.api.Timer;

import java.time.Duration;
import java.time.Instant;

/** The testkit's fake timer keeps the timer contract. */
class FakeTimerContractTest extends TimerContract {

    final FakeClock clock = FakeClock.at(Instant.parse("2026-01-01T00:00:00Z"));

    @Override protected Timer timer() { return new FakeTimer(clock); }

    @Override protected void advance(Duration by) { clock.advance(by); }
    /** Nothing runs on a fake timer until its clock moves. */
    @Override protected Runnable hold() { return () -> {}; }
}
