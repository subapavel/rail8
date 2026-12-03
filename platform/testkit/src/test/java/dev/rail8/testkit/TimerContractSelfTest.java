package dev.rail8.testkit;

import dev.rail8.api.Timer;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The timer contract tells a total timer from one that is not: a timer whose cancel runs the task on its caller and answers
 * {@code true} fails every case about what a cancel answers and runs.
 */
class TimerContractSelfTest {

    static class RunsInsideCancel extends TimerContract {
        final FakeClock clock = FakeClock.at(Instant.parse("2026-01-01T00:00:00Z"));
        final FakeTimer fake = new FakeTimer(clock);

        @Override protected Timer timer() {
            return (delay, task) -> {
                Timer.Cancellable scheduled = fake.schedule(delay, task);
                return () -> {
                    scheduled.cancel();
                    task.run();
                    return true;
                };
            };
        }

        @Override protected void advance(Duration by) { clock.advance(by); }
        @Override protected Runnable hold() { return () -> {}; }
    }

    @Test
    void aTimerWhoseCancelRunsTheTaskFailsTheCasesAboutCancels() {
        Map<String, Throwable> failures = ContractRun.failures(RunsInsideCancel.class);
        assertEquals(Set.of(
                "aCancelBeforeTheDueTimeAnswersTrueAndTheTaskNeverRuns",
                "aCancelAfterTheTaskRanAnswersFalse",
                "aSecondCancelAnswersFalse",
                "aCancelNeverThrowsNorRunsATaskAndItsTrueHolds"), failures.keySet());
    }
}
