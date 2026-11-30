package dev.rail8.runtime.db;

import dev.rail8.api.Timer;
import dev.rail8.testkit.FakeClock;
import dev.rail8.testkit.FakeTimer;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A call bounded with {@link Deadlines#within} fails at the bound on the fake clock, and its connection is closed before anyone
 * hears of the failure: whoever reacts to the timeout already finds the connection closed. An answer in time is the call's own,
 * and nothing is closed.
 */
class DeadlinesTest {

    static final Duration BOUND = Duration.ofSeconds(10);

    @Test
    void aCallNotAnsweredWithinTheBoundIsClosedBeforeItsFailureIsHeard() {
        FakeClock clock = FakeClock.at(Instant.parse("2030-01-01T00:00:00Z"));
        AtomicBoolean closed = new AtomicBoolean();
        AtomicBoolean closedWhenHeard = new AtomicBoolean();
        Future<String> call = Deadlines.within(new FakeTimer(clock), BOUND, Promise.<String>promise().future(), "the call", () -> closed.set(true));
        call.onFailure(failure -> closedWhenHeard.set(closed.get()));

        clock.advance(BOUND.minusMillis(1));
        assertFalse(call.isComplete(), "the call waits while the bound has not passed");
        clock.advance(Duration.ofMillis(1));
        assertTrue(call.failed(), "the call fails at the bound");
        assertInstanceOf(TimeoutException.class, call.cause());
        assertTrue(closedWhenHeard.get(), "the connection was closed before the failure was heard");
    }

    @Test
    void aCallAnsweredInTimeKeepsItsAnswerAndClosesNothing() {
        FakeClock clock = FakeClock.at(Instant.parse("2030-01-01T00:00:00Z"));
        FakeTimer timer = new FakeTimer(clock);
        AtomicInteger closes = new AtomicInteger();
        Promise<String> answer = Promise.promise();
        Future<String> call = Deadlines.within(timer, BOUND, answer.future(), "the call", closes::incrementAndGet);

        answer.complete("rows");
        assertEquals(0, timer.pending(), "the answer cancelled the deadline");
        clock.advance(BOUND);
        assertEquals("rows", call.result());
        assertEquals(0, closes.get(), "nothing is closed");
    }

    @Test
    void aDeadlineThatFiresAfterTheAnswerClosesNothing() {
        FakeClock clock = FakeClock.at(Instant.parse("2030-01-01T00:00:00Z"));
        FakeTimer timer = new FakeTimer(clock);
        Timer lateToCancel = (delay, task) -> {   // the deadline had begun to fire when the answer came: the cancel finds nothing
            timer.schedule(delay, task);
            return () -> false;
        };
        AtomicInteger closes = new AtomicInteger();
        Promise<String> answer = Promise.promise();
        Future<String> call = Deadlines.within(lateToCancel, BOUND, answer.future(), "the call", closes::incrementAndGet);

        answer.complete("rows");
        clock.advance(BOUND);
        assertEquals("rows", call.result());
        assertEquals(0, closes.get(), "the connection of a call that answered is not closed");
    }

    @Test
    void anAnswerAfterTheBoundIsDropped() {
        FakeClock clock = FakeClock.at(Instant.parse("2030-01-01T00:00:00Z"));
        Promise<String> answer = Promise.promise();
        Future<String> call = Deadlines.within(new FakeTimer(clock), BOUND, answer.future(), "the call", () -> { });

        clock.advance(BOUND);
        answer.complete("rows");
        assertInstanceOf(TimeoutException.class, call.cause(), "the call stays failed at the bound");
    }
}
