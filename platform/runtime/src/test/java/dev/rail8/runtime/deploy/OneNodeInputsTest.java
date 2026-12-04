package dev.rail8.runtime.deploy;

import dev.rail8.api.adapter.Mode;
import dev.rail8.core.node.Inputs;
import dev.rail8.core.node.Schedule;
import dev.rail8.testkit.FakeClock;
import dev.rail8.testkit.FakeRuntime;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The inputs of a node that runs alone: a place in rounds is granted by the schedule its claim carries, from the first claim's
 * time, and its release answers when the next round is due: the next slot, at once after a cut, a backoff after a failure.
 */
class OneNodeInputsTest {

    static final String P = "conn /inbox";
    static final Schedule EVERY = Schedule.parse(Map.of("every", "30s"));

    final FakeClock clock = FakeClock.at(FakeRuntime.T0);
    final OneNodeInputs inputs = new OneNodeInputs(clock);
    long attempt;

    Inputs.Tick tick(Set<Long> adopted) {
        return inputs.tick("a", 1, ++attempt, Duration.ofSeconds(15), List.of(new Inputs.Claim(P, "r1", Mode.ROUNDS, EVERY)), adopted).await();
    }

    Optional<Inputs.Due> release(Inputs.Grant g, Inputs.Outcome outcome) {
        return inputs.release("a", 1, g.holding(), g.round(), new Inputs.Result(1, 1, outcome, null)).await();
    }

    @Test
    void aPlaceInRoundsIsGrantedAtOnceThenAtEachSlotByTheScheduleItsClaimCarries() {
        Inputs.Grant first = tick(Set.of()).granted().getFirst();
        assertTrue(first.round().regular(), "the first slot is the first claim's time");
        assertTrue(tick(Set.of(first.holding().token())).granted().isEmpty(), "held: not granted twice");
        assertEquals(Optional.of(new Inputs.Due(P, Duration.ofSeconds(30), false, false)), release(first, Inputs.Outcome.DONE));
        clock.advance(Duration.ofSeconds(10));
        Inputs.Tick early = tick(Set.of());
        assertTrue(early.granted().isEmpty());
        assertEquals(List.of(new Inputs.Due(P, Duration.ofSeconds(20), false, false)), early.due());
        clock.advance(Duration.ofSeconds(20));
        Inputs.Grant second = tick(Set.of()).granted().getFirst();
        assertTrue(second.round().regular());
        assertTrue(second.holding().token() > first.holding().token(), "a new token");
    }

    @Test
    void aCutRoundContinuesAtOnceAndAFailedOneAfterItsBackoff() {
        Inputs.Grant first = tick(Set.of()).granted().getFirst();
        assertEquals(Duration.ZERO, release(first, Inputs.Outcome.CUT).orElseThrow().in());
        Inputs.Grant continued = tick(Set.of()).granted().getFirst();
        assertTrue(!continued.round().regular(), "a continuation consumes no slot");
        assertEquals(Duration.ofSeconds(1), release(continued, Inputs.Outcome.FAILED).orElseThrow().in());
        clock.advance(Duration.ofSeconds(1));
        Inputs.Grant retried = tick(Set.of()).granted().getFirst();
        assertEquals(Duration.ofSeconds(2), release(retried, Inputs.Outcome.FAILED).orElseThrow().in(), "the second failure in a row waits 2 s");
    }

    @Test
    void aHoldingReleasedWithNoRoundIsDueAgainAtOnceAndOneNotAdoptedIsReleasedByTheNextTick() {
        Inputs.Grant first = tick(Set.of()).granted().getFirst();
        assertTrue(inputs.release("a", 1, first.holding()).await());
        Inputs.Grant again = tick(Set.of()).granted().getFirst();
        Inputs.Tick next = tick(Set.of());
        assertEquals(List.of(again.holding()), next.released(), "the orphan of an answer never taken");
        assertEquals(1, next.granted().size(), "and granted again in the same tick");
    }
}
