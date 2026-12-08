package dev.rail8.runtime.copies;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.rail8.testkit.FakeClock;
import dev.rail8.testkit.FakeTimer;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The computing threads' and the git calls' gate: a few holders at once, the next waits in turn, past its wait 503 {@code busy}. */
@Timeout(30)
class GateTest {

    private final FakeClock clock = FakeClock.at(Instant.parse("2026-12-08T08:00:00Z"));
    private final FakeTimer timer = new FakeTimer(clock);
    private final Gate gate = new Gate(2, 2, Duration.ofSeconds(2), timer, "computing for working copies");

    /** Enters on a thread of its own; answers once the caller waits on the timer. */
    private CompletableFuture<Gate.Permit> waiting() {
        int before = timer.pending();
        CompletableFuture<Gate.Permit> entered = new CompletableFuture<>();
        Thread.ofVirtual().start(() -> {
            try {
                entered.complete(gate.enter());
            } catch (Throwable failed) {
                entered.completeExceptionally(failed);
            }
        });
        while (timer.pending() == before && !entered.isDone()) Thread.onSpinWait();
        return entered;
    }

    @Test
    void aCallerPastThePermitsWaitsItsTurnAndIsBusyAfterTheWait() throws Exception {
        Gate.Permit one = gate.enter();
        gate.enter();
        assertEquals(2, gate.held());

        CompletableFuture<Gate.Permit> late = waiting();
        clock.advance(Duration.ofMillis(1999));
        CompletableFuture<Gate.Permit> next = waiting();
        clock.advance(Duration.ofMillis(1));

        ExecutionException refused = assertThrows(ExecutionException.class, late::get);
        CopyRefused busy = (CopyRefused) refused.getCause();
        assertEquals(503, busy.status());
        assertEquals("busy", busy.code().code());
        one.close();
        Gate.Permit handed = next.get();
        assertEquals(2, gate.held());
        handed.close();
        handed.close();
        assertEquals(1, gate.held());
        assertSame(Gate.Permit.class, gate.enter().getClass());
    }

    @Test
    void aCallerPastTheQueueIsBusyAtOnce() throws Exception {
        gate.enter();
        gate.enter();
        CompletableFuture<Gate.Permit> first = waiting();
        CompletableFuture<Gate.Permit> second = waiting();
        int pending = timer.pending();

        CopyRefused busy = assertThrows(CopyRefused.class, gate::enter);

        assertEquals("busy", busy.code().code());
        assertEquals(pending, timer.pending());
        assertEquals(false, first.isDone() || second.isDone());
    }

    @Test
    void theBudgetRefusesAtOnceWhatWouldPassItAndTakesBackWhatIsClosed() throws Exception {
        Budget budget = new Budget(10);
        Budget.Taken six = budget.take(6);
        budget.take(4);

        assertEquals("busy", assertThrows(CopyRefused.class, () -> budget.take(1)).code().code());
        assertEquals(10, budget.held());
        six.close();
        six.close();
        assertEquals(4, budget.held());
        budget.take(6);
    }
}
