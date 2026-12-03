package dev.rail8.sim;

import dev.rail8.api.Timer;
import dev.rail8.testkit.FakeClock;
import dev.rail8.testkit.FakeTimer;
import dev.rail8.testkit.TimerContract;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;

/** The simulator's timer keeps the timer contract for every schedule that is no run's retry backoff. */
class SimTimerContractTest extends TimerContract {

    final FakeClock clock = FakeClock.at(Instant.parse("2026-01-01T00:00:00Z"));

    @Override protected Timer timer() { return new SimTimer(new FakeTimer(clock), new Runs(), new ArrayList<>()); }

    @Override protected void advance(Duration by) { clock.advance(by); }
    /** Nothing runs on the fake timer below it until its clock moves. */
    @Override protected Runnable hold() { return () -> {}; }
}
