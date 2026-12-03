package dev.rail8.runtime.deploy;

import dev.rail8.api.Consumer;
import dev.rail8.testkit.FakeClock;
import dev.rail8.testkit.FakeRuntime;
import dev.rail8.testkit.FakeTimer;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static dev.rail8.runtime.deploy.LeaseLog.until;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The node's restart of a consumer that does not start or breaks: one attempt on {@code start()}, every later one after a delay
 * of 1, 2, 4, 8, 16, 30, 30 … seconds on the injected timer, a fresh consumer each time, never two at once, nothing after the
 * stop. Time is the fake clock's: the timer fires on the test thread, each attempt runs on a virtual thread of its own, and a
 * case waits for what that thread does by spinning on a condition, never by sleeping.
 */
@Timeout(60)
class RestartingConsumerTest {

    static final Instant T0 = FakeRuntime.T0;
    static final Duration BOUND = Duration.ofSeconds(10);
    static final String FLOW = "shop/in";

    final FakeClock clock = FakeClock.at(T0);
    final FakeTimer timer = new FakeTimer(clock);
    /** Every inner consumer built, in order: {@code c1} is the one given first. */
    final List<Inner> built = new CopyOnWriteArrayList<>();
    final List<String> log = new CopyOnWriteArrayList<>();
    final AtomicInteger refusals = new AtomicInteger();
    /** What the next builds do instead of building an inner consumer, in order: throw, or answer null. */
    final java.util.concurrent.ConcurrentLinkedQueue<Supplier<Consumer>> builds = new java.util.concurrent.ConcurrentLinkedQueue<>();
    final List<LogRecord> logged = new CopyOnWriteArrayList<>();
    /** Strongly held: JUL keeps loggers weakly, and a collected logger loses its handler. */
    final Logger rail8 = Logger.getLogger("dev.rail8");
    final Handler capture = new Handler() {
        @Override public void publish(LogRecord r) { logged.add(r); }
        @Override public void flush() {}
        @Override public void close() {}
    };
    final Supplier<Consumer> fresh = () -> {
        Supplier<Consumer> instead = builds.poll();
        if (instead != null) return instead.get();
        if (refusals.getAndUpdate(n -> Math.max(0, n - 1)) > 0) throw new IllegalArgumentException("the component refused the consumer");
        return inner();
    };
    RestartingConsumer restarting;
    Level before;

    @BeforeEach
    void build() {
        before = rail8.getLevel();
        rail8.setLevel(Level.ALL);   // the DEBUG lines too
        capture.setLevel(Level.ALL);
        rail8.addHandler(capture);
    }

    @AfterEach
    void unhook() {
        built.forEach(Inner::release);
        if (restarting != null) restarting.stop();
        rail8.removeHandler(capture);
        rail8.setLevel(before);
    }

    // --- fixture

    /**
     * An inner consumer, {@code c<n>}: its start succeeds unless {@link #failStart} or {@link #holdStart} was set, its stop
     * completes unless {@link #holdStop} was set, and {@link #breakNow} fails its {@code broken()}. Its start, failed start,
     * stop and settled stop go to the case's log; {@link #onStop} runs at the top of its stop.
     */
    class Inner implements Consumer {
        final int n;
        final Promise<Void> broken = Promise.promise();
        volatile String startFailure;
        volatile Promise<Void> heldStart;
        volatile Promise<Void> heldStop;
        volatile boolean breakInsideStart;
        volatile Runnable onStop;
        final AtomicInteger starts = new AtomicInteger();
        final AtomicInteger stops = new AtomicInteger();
        /** The thread its start was called on. */
        volatile Thread startedOn;
        /** The thread that asked for its {@code broken()}: the one that ends the attempt of its start. */
        volatile Thread brokenOn;

        Inner(int n) { this.n = n; }

        Inner failStart(String why) { startFailure = why; return this; }

        Inner holdStart() { heldStart = Promise.promise(); return this; }

        Inner holdStop() { heldStop = Promise.promise(); return this; }

        void breakNow(String why) { broken.tryFail(new IllegalStateException(why)); }

        void release() {
            Promise<Void> s = heldStart;
            if (s != null) s.tryComplete();
            Promise<Void> t = heldStop;
            if (t != null) t.tryComplete();
        }

        @Override public Future<Void> start() {
            starts.incrementAndGet();
            startedOn = Thread.currentThread();
            log.add("start c" + n);
            if (breakInsideStart) breakNow("broke before its start completed");
            if (startFailure != null) {
                log.add("start failed c" + n);
                return Future.failedFuture(new IllegalStateException(startFailure));
            }
            Promise<Void> held = heldStart;
            return held == null ? Future.succeededFuture() : held.future();
        }

        @Override public Future<Void> stop() {
            stops.incrementAndGet();
            log.add("stop c" + n);
            Runnable hook = onStop;
            if (hook != null) hook.run();
            Promise<Void> held = heldStop;
            return (held == null ? Future.<Void>succeededFuture() : held.future()).andThen(done -> log.add("stopped c" + n));
        }

        @Override public Future<Void> broken() {
            brokenOn = Thread.currentThread();
            return broken.future();
        }
    }

    /** The next inner consumer: {@code c<n>}, set up by {@link #next} when the case armed it. */
    Inner inner() {
        Inner c = new Inner(built.size() + 1);
        Arm arm = armed.poll();
        if (arm != null) arm.apply(c);
        built.add(c);
        log.add("build c" + c.n);
        return c;
    }

    interface Arm { void apply(Inner c); }

    final java.util.concurrent.ConcurrentLinkedQueue<Arm> armed = new java.util.concurrent.ConcurrentLinkedQueue<>();

    /** Sets up the next inner consumers built, in order. */
    void next(Arm... arms) { armed.addAll(List.of(arms)); }

    RestartingConsumer restarting(Consumer first, boolean polls) {
        restarting = new RestartingConsumer(FLOW, first, fresh, polls, BOUND, timer, clock, UnaryOperator.identity());
        return restarting;
    }

    Inner c(int n) { return built.get(n - 1); }

    /** Waits until the consumer waits for its next attempt, the one task the timer holds, due {@code delay} from now. */
    void waitsFor(Duration delay, int failures) {
        until(() -> restarting.waiting().isPresent() && restarting.waiting().get().failures() == failures && timer.pending() == 1,
                "the consumer waits for attempt " + (failures + 1) + "; log " + log);
        assertEquals(delay, timer.nextDelay(), "the delay after failure " + failures + "; log " + log);
        assertEquals(clock.instant().plus(delay), restarting.waiting().get().next(), "the next attempt is due then");
    }

    /** Waits until {@code c<n>} was built and its start called. */
    void startedAttempt(int n) {
        until(() -> built.size() >= n && c(n).starts.get() == 1, "c" + n + " was built and started; log " + log);
    }

    /** Waits until the attempt with {@code c<n>} succeeded: the consumer runs, nothing is due. */
    void runs(int n) {
        startedAttempt(n);
        until(() -> restarting.waiting().isEmpty() && timer.pending() == 0, "c" + n + " runs; log " + log);
    }

    List<LogRecord> logged(Level level) {
        return logged.stream().filter(r -> r.getLevel() == level && r.getMessage().contains(FLOW)).toList();
    }

    // --- one attempt on start()

    @Test
    void aStartThatSucceedsRunsTheConsumerAndSchedulesNothing() {
        Inner c1 = inner();
        Future<Void> start = restarting(c1, false).start();
        until(start::isComplete, "the start completes");
        assertTrue(start.succeeded(), "as the inner start did: " + start);
        assertEquals(0, timer.pending(), "nothing due: its bound was cancelled");
        assertTrue(restarting.waiting().isEmpty());
        assertEquals(List.of("build c1", "start c1"), log);
    }

    @Test
    void aFailedStartFailsWithItsCauseStopsThatConsumerAndSchedulesNothing() {
        Inner c1 = inner().failStart("address in use");
        Future<Void> start = restarting(c1, false).start();
        until(start::isComplete, "the start completes");
        assertEquals("address in use", start.cause().getMessage());
        until(() -> c1.stops.get() == 1, "the consumer whose start failed is stopped: it may hold a session half open");
        assertEquals(0, timer.pending(), "nothing tried again: the deploy refuses it");
        clock.advance(Duration.ofHours(1));
        assertEquals(1, built.size(), "no fresh consumer: " + log);
        assertTrue(restarting.waiting().isEmpty(), "not waiting for an attempt");
    }

    @Test
    void theStartCallsTheInnerStartOnTheCallersThreadAndDoesNotWaitForIt() {
        Inner c1 = inner().holdStart();
        Future<Void> start = restarting(c1, false).start();
        assertSame(Thread.currentThread(), c1.startedOn, "the inner start was called before start() returned, on its caller's thread");
        assertFalse(start.isComplete(), "the inner start is held");
        c1.heldStart.complete();
        until(start::isComplete, "completes once the inner start did");
        assertTrue(start.succeeded());
    }

    /** An attempt after the first builds its consumer and calls its start on a virtual thread of its own, never the timer's. */
    @Test
    void aLaterAttemptStartsItsConsumerOnAVirtualThreadOfItsOwn() {
        Future<Void> start = restarting(inner().failStart("address in use"), false).start();
        until(start::isComplete, "c1's start failed");
        restarting.retry(start.cause());
        waitsFor(Duration.ofSeconds(1), 1);
        clock.advance(Duration.ofSeconds(1));
        runs(2);
        Thread on = built.get(1).startedOn;
        assertTrue(on.isVirtual() && on != Thread.currentThread(), "on a virtual thread of its own: " + on);
    }

    @Test
    void aStartThatOutlastsTheBoundFailsAndItsConsumerStopsOnceItsStartCompleted() {
        Inner c1 = inner().holdStart();
        Future<Void> start = restarting(c1, false).start();
        until(() -> c1.starts.get() == 1 && timer.pending() == 1, "the start is called and bounded on the timer");
        assertEquals(BOUND, timer.nextDelay());
        clock.advance(BOUND);
        until(start::isComplete, "the bound fails the attempt");
        assertInstanceOf(TimeoutException.class, start.cause(), "" + start.cause());
        assertEquals(0, c1.stops.get(), "no stop meets a consumer still starting");
        c1.heldStart.complete();
        until(() -> c1.stops.get() == 1, "a late success is followed by a stop");
        Future<Void> stop = restarting.stop();
        until(stop::isComplete, "the stop does not wait for anything more");
        assertTrue(stop.succeeded());
    }

    // --- retry after a failed start

    @Test
    void retryTriesAgainWithADelayThatDoublesUpToThirtySeconds() {
        Inner c1 = inner().failStart("partner down");
        next(c -> c.failStart("partner down"), c -> c.failStart("partner down"), c -> c.failStart("partner down"),
                c -> c.failStart("partner down"), c -> c.failStart("partner down"), c -> c.failStart("partner down"));
        Future<Void> start = restarting(c1, false).start();
        until(start::isComplete, "the first attempt failed");
        restarting.retry(start.cause());
        long[] seconds = {1, 2, 4, 8, 16, 30, 30};
        for (int i = 0; i < seconds.length; i++) {
            waitsFor(Duration.ofSeconds(seconds[i]), i + 1);
            clock.advance(Duration.ofSeconds(seconds[i]).minusMillis(1));
            assertEquals(i + 1, built.size(), "nothing built before the delay ran out: " + log);
            clock.advance(Duration.ofMillis(1));
            startedAttempt(i + 2);
        }
        runs(8);
        until(() -> !logged(Level.INFO).isEmpty(), "the INFO, written once it runs");
        assertEquals(1, logged(Level.INFO).size(), "one INFO when it runs again: " + logged);
        assertTrue(logged(Level.INFO).getFirst().getMessage().contains("after 7 failures in a row"), logged(Level.INFO).getFirst().getMessage());
        for (int n = 1; n < 8; n++) assertEquals(1, c(n).stops.get(), "c" + n + ", whose start failed, was stopped once");
        assertEquals(0, c(8).stops.get(), "the one that runs is not stopped");
    }

    @Test
    void theFirstFailureIsAWarningWithItsStackTraceTheOthersAreDebug() {
        Inner c1 = inner().failStart("partner down");
        next(c -> c.failStart("partner down"));
        Future<Void> start = restarting(c1, false).start();
        until(start::isComplete, "the first attempt failed");
        restarting.retry(start.cause());
        waitsFor(Duration.ofSeconds(1), 1);
        clock.advance(Duration.ofSeconds(1));
        waitsFor(Duration.ofSeconds(2), 2);
        assertEquals(1, logged(Level.WARNING).size(), "one WARNING: " + logged);
        LogRecord warning = logged(Level.WARNING).getFirst();
        assertTrue(warning.getMessage().contains("did not start") && warning.getMessage().contains("partner down")
                && warning.getMessage().contains("PT1S") && warning.getMessage().contains("failure 1"), warning.getMessage());
        assertTrue(warning.getThrown() != null, "with the cause's stack trace");
        until(() -> !logged(Level.FINE).isEmpty(), "the DEBUG, written once the second failure is counted");
        assertEquals(1, logged(Level.FINE).size(), "the second failure is DEBUG: " + logged);
    }

    @Test
    void aConsumerTheComponentRefusesToBuildIsAFailedAttempt() {
        Inner c1 = inner().failStart("partner down");
        refusals.set(1);
        Future<Void> start = restarting(c1, false).start();
        until(start::isComplete, "the first attempt failed");
        restarting.retry(start.cause());
        waitsFor(Duration.ofSeconds(1), 1);
        clock.advance(Duration.ofSeconds(1));
        waitsFor(Duration.ofSeconds(2), 2);
        assertEquals("the component refused the consumer", restarting.waiting().get().cause().getMessage());
        clock.advance(Duration.ofSeconds(2));
        runs(2);
    }

    @Test
    void aConsumerBuiltWithAnErrorOrAsNullIsAFailedAttempt() {
        Inner c1 = inner().failStart("partner down");
        builds.add(() -> { throw new NoClassDefFoundError("dev/partner/Client"); });
        builds.add(() -> null);
        Future<Void> start = restarting(c1, false).start();
        until(start::isComplete, "the first attempt failed");
        restarting.retry(start.cause());
        waitsFor(Duration.ofSeconds(1), 1);
        clock.advance(Duration.ofSeconds(1));
        waitsFor(Duration.ofSeconds(2), 2);
        assertInstanceOf(NoClassDefFoundError.class, restarting.waiting().get().cause(), "an Error of the build fails the attempt");
        clock.advance(Duration.ofSeconds(2));
        waitsFor(Duration.ofSeconds(4), 3);
        assertInstanceOf(NullPointerException.class, restarting.waiting().get().cause(), "a build that answers null fails the attempt");
        clock.advance(Duration.ofSeconds(4));
        runs(2);
        Future<Void> stop = restarting.stop();
        until(stop::isComplete, "the stop completes: no attempt is left hanging");
    }

    @Test
    void retryAfterTheStopDoesNothingAndARetryWhileItRunsIsRefused() {
        Inner c1 = inner();
        Future<Void> start = restarting(c1, false).start();
        until(start::isComplete, "it runs");
        assertThrows(IllegalStateException.class, () -> restarting.retry(new IllegalStateException("x")), "it runs: nothing to retry");
        Future<Void> stop = restarting.stop();
        until(stop::isComplete, "stopped");
        restarting.retry(new IllegalStateException("late"));
        assertEquals(0, timer.pending(), "nothing scheduled after the stop");
    }

    // --- a break

    @Test
    void aBreakStopsTheConsumerAndAFreshOneStartsAfterOneSecond() {
        Inner c1 = inner();
        Future<Void> start = restarting(c1, false).start();
        until(start::isComplete, "it runs");
        c1.breakNow("the connection dropped");
        waitsFor(Duration.ofSeconds(1), 1);
        assertEquals(1, c1.stops.get(), "the broken consumer is stopped");
        assertEquals("the connection dropped", restarting.waiting().get().cause().getMessage());
        clock.advance(Duration.ofMillis(999));
        assertEquals(1, built.size(), "not before the delay: " + log);
        clock.advance(Duration.ofMillis(1));
        runs(2);
        assertEquals(List.of("build c1", "start c1", "stop c1", "stopped c1", "build c2", "start c2"), log);
        assertTrue(logged(Level.WARNING).getFirst().getMessage().contains("stopped working"), "" + logged);
    }

    @Test
    void aBreakBeforeTheStartCompletedCountsRightAfterIt() {
        Inner c1 = inner();
        c1.breakInsideStart = true;
        Future<Void> start = restarting(c1, false).start();
        until(start::isComplete, "the start completes");
        assertTrue(start.succeeded(), "the start itself succeeded");
        waitsFor(Duration.ofSeconds(1), 1);
        assertEquals(1, c1.stops.get(), "the break was read once the start succeeded: stopped");
        clock.advance(Duration.ofSeconds(1));
        runs(2);
    }

    @Test
    void aShortRunContinuesTheCountAThirtySecondRunStartsItAgain() {
        Inner c1 = inner().failStart("partner down");
        Future<Void> start = restarting(c1, false).start();
        until(start::isComplete, "the first attempt failed");
        restarting.retry(start.cause());
        waitsFor(Duration.ofSeconds(1), 1);
        clock.advance(Duration.ofSeconds(1));
        runs(2);
        clock.advance(Duration.ofSeconds(29));
        c(2).breakNow("dropped after 29 s");
        waitsFor(Duration.ofSeconds(2), 2);
        clock.advance(Duration.ofSeconds(2));
        runs(3);
        clock.advance(Duration.ofSeconds(30));
        c(3).breakNow("dropped after 30 s");
        waitsFor(Duration.ofSeconds(1), 1);
    }

    @Test
    void aBreakAfterTheStopIsIgnored() {
        Inner c1 = inner();
        Future<Void> start = restarting(c1, false).start();
        until(start::isComplete, "it runs");
        Future<Void> stop = restarting.stop();
        until(stop::isComplete, "stopped");
        c1.breakNow("closed by its own stop");
        clock.advance(Duration.ofHours(1));
        assertEquals(1, built.size(), "nothing built: " + log);
        assertEquals(1, c1.stops.get(), "stopped once");
        assertTrue(restarting.waiting().isEmpty());
    }

    // --- a restart

    /** A restart gives up the consumer that runs and starts a fresh one with no delay, logged as a change of its connection. */
    @Test
    void aRestartGivesUpTheConsumerThatRunsAndStartsAFreshOneAtOnce() {
        Inner c1 = inner();
        Future<Void> start = restarting(c1, false).start();
        until(start::isComplete, "it runs");
        restarting.restart();
        until(() -> c1.stops.get() == 1 && timer.pending() == 1, "c1 is given up and the next attempt is due");
        assertEquals(Duration.ZERO, timer.nextDelay(), "with no delay");
        clock.advance(Duration.ZERO);
        runs(2);
        assertEquals(List.of("build c1", "start c1", "stop c1", "stopped c1", "build c2", "start c2"), log);
        assertTrue(logged(Level.INFO).stream().anyMatch(r -> r.getMessage().contains("the configuration of its connection changed")), "" + logged);
    }

    /** A restart while the consumer waits for its next attempt brings that attempt now. */
    @Test
    void aRestartWhileWaitingBringsTheNextAttemptNow() {
        Future<Void> start = restarting(inner().failStart("connection 'erp/api' cannot serve"), false).start();
        until(start::isComplete, "c1's start failed");
        restarting.retry(start.cause());
        waitsFor(Duration.ofSeconds(1), 1);
        restarting.restart();
        assertEquals(1, timer.pending(), "the attempt due in a second was replaced");
        assertEquals(Duration.ZERO, timer.nextDelay(), "by one due now");
        clock.advance(Duration.ZERO);
        runs(2);
        clock.advance(Duration.ofHours(1));
        assertEquals(2, built.size(), "no other attempt: " + log);
    }

    /**
     * Restarts during an attempt are one restart once it ended: the consumer it started is given up then and one fresh consumer
     * starts, never one for each restart.
     */
    @Test
    void restartsDuringAnAttemptAreOneOnceItEnded() {
        Inner c1 = inner();
        next(Inner::holdStart);
        Future<Void> start = restarting(c1, false).start();
        until(start::isComplete, "it runs");
        c1.breakNow("dropped");
        waitsFor(Duration.ofSeconds(1), 1);
        clock.advance(Duration.ofSeconds(1));
        startedAttempt(2);
        restarting.restart();
        restarting.restart();
        assertEquals(0, c(2).stops.get(), "nothing given up while its start runs");
        c(2).heldStart.complete();
        until(() -> c(2).stops.get() == 1 && timer.pending() == 1, "once the attempt ended, c2 is given up and one attempt is due");
        assertEquals(Duration.ZERO, timer.nextDelay());
        clock.advance(Duration.ZERO);
        runs(3);
        clock.advance(Duration.ofHours(1));
        assertEquals(3, built.size(), "one fresh consumer for the two restarts: " + log);
    }

    /**
     * A restart asked during an attempt is answered by the attempt that follows it: when that attempt already began by the time the
     * first restart's wake-up has run, the consumer it started is not given up again.
     */
    @Test
    void aRestartWaitingForAnAttemptIsNotAppliedToTheNextAttempt() throws InterruptedException {
        Inner c1 = inner();
        next(c -> c.holdStart().holdStop());
        Future<Void> start = restarting(c1, false).start();
        until(start::isComplete, "it runs");
        c1.breakNow("dropped");
        waitsFor(Duration.ofSeconds(1), 1);
        clock.advance(Duration.ofSeconds(1));
        startedAttempt(2);
        restarting.restart();
        restarting.restart();
        // c2's stop is called by the first restart's wake-up; the next attempt is due and begins before the second one's wake-up runs
        c(2).onStop = () -> clock.advance(Duration.ZERO);
        c(2).heldStart.complete();
        until(() -> c(2).stops.get() == 1, "the first restart gave c2 up");
        c(2).brokenOn.join();   // the thread that ended attempt 2 ran both restarts' wake-ups
        c(2).heldStop.complete();
        runs(3);
        until(() -> c(3).brokenOn != null, "c3's attempt is ending");
        c(3).brokenOn.join();   // the thread that ends attempt 3: whatever a restart does to c3 is done when it has ended
        clock.advance(Duration.ofHours(1));
        assertEquals(3, built.size(), "the second restart did not give c3 up: " + log);
        assertEquals(0, c(3).stops.get(), "c3 runs: " + log);
    }

    /** A restart before the start, after a failed start not tried again, and after the stop does nothing. */
    @Test
    void aRestartBeforeTheStartAfterAFailedStartOrAfterTheStopDoesNothing() {
        restarting(inner().failStart("address in use"), false).restart();
        assertEquals(0, timer.pending(), "before the start: nothing");
        Future<Void> start = restarting.start();
        until(start::isComplete, "c1's start failed");
        until(() -> c(1).stops.get() == 1, "c1 is stopped");
        restarting.restart();
        assertEquals(0, timer.pending(), "a failed start not tried again: nothing");
        Future<Void> stop = restarting.stop();
        until(stop::isComplete, "stopped");
        restarting.restart();
        clock.advance(Duration.ofHours(1));
        assertEquals(1, built.size(), "nothing built: " + log);
    }

    /** Without a first consumer the start builds one too; a build that fails is a failed start, tried again once retried. */
    @Test
    void withoutAFirstConsumerTheStartBuildsOneAndAFailedBuildIsAFailedStart() {
        refusals.set(1);
        Future<Void> start = restarting(null, false).start();
        until(start::isComplete, "the build failed");
        assertInstanceOf(IllegalArgumentException.class, start.cause());
        assertEquals(0, timer.pending(), "nothing tried again before retry");
        restarting.retry(start.cause());
        waitsFor(Duration.ofSeconds(1), 1);
        clock.advance(Duration.ofSeconds(1));
        runs(1);
    }

    // --- the stop

    @Test
    void aStopWhileWaitingCancelsTheNextAttempt() {
        Inner c1 = inner();
        Future<Void> start = restarting(c1, false).start();
        until(start::isComplete, "it runs");
        c1.breakNow("dropped");
        waitsFor(Duration.ofSeconds(1), 1);
        Future<Void> stop = restarting.stop();
        until(stop::isComplete, "the stop completes at once: nothing runs");
        assertEquals(0, timer.pending(), "the next attempt was cancelled");
        assertTrue(restarting.waiting().isEmpty(), "no longer waiting once stopped");
        clock.advance(Duration.ofHours(1));
        assertEquals(1, built.size(), "nothing built after the stop: " + log);
    }

    @Test
    void aStopDuringAnAttemptWaitsForItAndStopsWhatItStarted() {
        Inner c1 = inner();
        next(Inner::holdStart);
        Future<Void> start = restarting(c1, false).start();
        until(start::isComplete, "it runs");
        c1.breakNow("dropped");
        waitsFor(Duration.ofSeconds(1), 1);
        clock.advance(Duration.ofSeconds(1));
        startedAttempt(2);
        Future<Void> stop = restarting.stop();
        assertFalse(stop.isComplete(), "the attempt in flight is awaited");
        c(2).heldStart.complete();
        until(stop::isComplete, "the stop completes once the attempt ended");
        assertEquals(1, c(2).stops.get(), "what the attempt started was stopped");
        assertEquals(0, timer.pending());
    }

    @Test
    void theStopWaitsForTheStopOfAConsumerItGaveUp() {
        Inner c1 = inner().holdStop();
        Future<Void> start = restarting(c1, false).start();
        until(start::isComplete, "it runs");
        c1.breakNow("dropped");
        waitsFor(Duration.ofSeconds(1), 1);
        Future<Void> stop = restarting.stop();
        assertFalse(stop.isComplete(), "the broken consumer's stop has not settled");
        c1.heldStop.complete();
        until(stop::isComplete, "completes once it did");
    }

    @Test
    void aStopThatComesAsABrokenConsumerIsGivenUpWaitsForItsStop() {
        Inner c1 = inner().holdStop();
        java.util.concurrent.atomic.AtomicReference<Future<Void>> stop = new java.util.concurrent.atomic.AtomicReference<>();
        c1.onStop = () -> stop.set(restarting.stop());   // the node's stop, called just as the broken c1 is stopped
        Future<Void> start = restarting(c1, false).start();
        until(start::isComplete, "it runs");
        c1.breakNow("dropped");
        until(() -> stop.get() != null, "the stop came as c1 was given up; log " + log);
        assertFalse(stop.get().isComplete(), "the broken consumer's stop has not settled");
        c1.heldStop.complete();
        until(stop.get()::isComplete, "completes once it did");
        assertEquals(0, timer.pending(), "no attempt after the stop");
    }

    // --- never two at once

    @Test
    void aPollingConsumerStartsOnlyOnceTheOneBeforeItStopped() {
        Inner c1 = inner().holdStop();
        Future<Void> start = restarting(c1, true).start();
        until(start::isComplete, "it runs");
        c1.breakNow("the session dropped");
        waitsFor(Duration.ofSeconds(1), 1);
        clock.advance(Duration.ofSeconds(1));
        until(() -> timer.pending() == 1, "the attempt waits for c1's stop, bounded on the timer for its WARNING");
        clock.advance(BOUND);
        until(() -> logged(Level.WARNING).stream().anyMatch(r -> r.getMessage().contains("starts once it did")), "a WARNING at the bound: " + logged);
        clock.advance(Duration.ofHours(1));
        assertEquals(1, built.size(), "no second consumer while the first has not stopped: " + log);
        c1.heldStop.complete();
        runs(2);
        assertEquals(List.of("build c1", "start c1", "stop c1", "stopped c1", "build c2", "start c2"), log);
    }

    @Test
    void anyOtherConsumerWaitsForTheOneBeforeItAtMostTheBound() {
        Inner c1 = inner().holdStop();
        Future<Void> start = restarting(c1, false).start();
        until(start::isComplete, "it runs");
        c1.breakNow("the listener closed");
        waitsFor(Duration.ofSeconds(1), 1);
        clock.advance(Duration.ofSeconds(1));
        until(() -> timer.pending() == 1, "the attempt waits for c1's stop, at most the bound");
        clock.advance(BOUND.minusMillis(1));
        assertEquals(1, built.size(), "not before the bound: " + log);
        clock.advance(Duration.ofMillis(1));
        runs(2);
        assertTrue(logged(Level.WARNING).stream().anyMatch(r -> r.getMessage().contains("starts all the same")), "" + logged);
    }

    @Test
    void theAttemptAfterAStartThatOutlastedTheBoundWaitsForItsLateStop() {
        Inner c1 = inner().holdStart();
        Future<Void> start = restarting(c1, true).start();
        until(() -> c1.starts.get() == 1 && timer.pending() == 1, "the start is bounded");
        clock.advance(BOUND);
        until(start::isComplete, "the attempt failed at the bound");
        restarting.retry(start.cause());
        waitsFor(Duration.ofSeconds(1), 1);
        clock.advance(Duration.ofSeconds(1));
        until(() -> timer.pending() == 1, "the attempt waits for c1");
        clock.advance(Duration.ofMinutes(5));
        assertEquals(1, built.size(), "c1 has not stopped: " + log);
        c1.heldStart.complete();
        runs(2);
        assertEquals(1, c1.stops.get(), "c1 stopped once its late start completed, before c2 was built");
        assertTrue(log.indexOf("stopped c1") < log.indexOf("build c2"), "" + log);
    }

    /** A timer over the case's fake one that refuses its {@code failAt}th schedule. */
    final class Refusing implements dev.rail8.api.Timer {
        final int failAt;
        final AtomicInteger calls = new AtomicInteger();

        Refusing(int failAt) { this.failAt = failAt; }

        @Override public Cancellable schedule(Duration delay, Runnable task) {
            if (calls.incrementAndGet() == failAt) throw new IllegalStateException("the timer is closing");
            return timer.schedule(delay, task);
        }
    }

    /**
     * A retry whose next attempt the timer refuses to arm: the retry does not throw, the consumer waits (listed RESTARTING)
     * with nothing armed, and {@link RestartingConsumer#rearm} arms it; a second rearm arms nothing more.
     */
    @Test
    void aRetryWhoseArmingIsRefusedWaitsAndIsArmedAgain() {
        Refusing refusing = new Refusing(2);   // the first start's bound, then the retry's next attempt
        restarting = new RestartingConsumer(FLOW, new Inner(0).failStart("the partner is away"), fresh, false, BOUND, refusing, clock, UnaryOperator.identity());
        Future<Void> start = restarting.start();
        until(start::isComplete, "the first start failed; log " + log);

        restarting.retry(start.cause());
        assertTrue(restarting.waiting().isPresent(), "it waits for its next attempt: the flow is listed RESTARTING");
        assertEquals(0, timer.pending(), "the timer refused the next attempt");

        restarting.rearm();
        restarting.rearm();
        assertEquals(1, timer.pending(), "rearm arms the next attempt, once");
        clock.advance(timer.nextDelay());
        startedAttempt(1);
        until(() -> restarting.waiting().isEmpty(), "the fresh consumer runs; log " + log);
    }

    /** A break whose next attempt the timer refuses: the consumer waits with nothing armed, and rearm arms it. */
    @Test
    void aBreakWhoseArmingIsRefusedWaitsAndIsArmedAgain() {
        Refusing refusing = new Refusing(2);   // the first start's bound, then the break's next attempt
        Inner first = new Inner(0);
        restarting = new RestartingConsumer(FLOW, first, fresh, false, BOUND, refusing, clock, UnaryOperator.identity());
        assertTrue(restarting.start().await() == null);
        first.breakNow("the session dropped");
        until(() -> restarting.waiting().isPresent(), "it waits for its next attempt; log " + log);
        assertEquals(0, timer.pending(), "the timer refused the next attempt");

        restarting.rearm();
        assertEquals(1, timer.pending(), "rearm arms it");
    }

    /**
     * A restart after a break whose next attempt the timer refused arms that attempt itself: a rearm while its start runs arms no
     * second one, so two fresh consumers never run side by side.
     */
    @Test
    void aRestartAfterARefusedArmingLeavesNothingForRearmToArm() {
        Inner c1 = inner();
        next(Inner::holdStart);
        restarting = new RestartingConsumer(FLOW, c1, fresh, false, BOUND, new Refusing(2), clock, UnaryOperator.identity());
        assertTrue(restarting.start().await() == null);
        c1.breakNow("the session dropped");
        until(() -> restarting.waiting().isPresent() && timer.pending() == 0, "the timer refused the next attempt; log " + log);

        restarting.restart();
        clock.advance(Duration.ZERO);
        startedAttempt(2);   // its start is held: the consumer still waits
        int before = timer.pending();   // the held start's bound
        restarting.rearm();
        assertEquals(before, timer.pending(), "the restart armed the attempt that runs: rearm arms no second one");
        c(2).heldStart.complete();
        runs(2);
        clock.advance(Duration.ofHours(1));
        assertEquals(2, built.size(), "one fresh consumer: " + log);
    }

    /** A timer that keeps every task for the case to run, and answers a cancel false once the case marked the task fired. */
    static final class Held implements dev.rail8.api.Timer {
        record Task(Duration delay, Runnable run, java.util.concurrent.atomic.AtomicBoolean gone) {}
        final List<Task> tasks = new java.util.concurrent.CopyOnWriteArrayList<>();

        @Override public Cancellable schedule(Duration delay, Runnable task) {
            Task t = new Task(delay, task, new java.util.concurrent.atomic.AtomicBoolean());
            tasks.add(t);
            return () -> t.gone().compareAndSet(false, true);
        }

        /** The latest task armed with {@code delay}. */
        Task last(Duration delay) {
            return tasks.reversed().stream().filter(t -> t.delay().equals(delay)).findFirst().orElseThrow();
        }
    }

    /**
     * A restart that lands after the timer took the next attempt but before that attempt began: of the attempt taken and the
     * restart's own, one runs, and the stop stops the one consumer that runs.
     */
    @Test
    void aRestartRacingAnAttemptTheTimerTookStartsOneConsumer() {
        Held held = new Held();
        Inner c1 = inner();
        restarting = new RestartingConsumer(FLOW, c1, fresh, false, BOUND, held, clock, UnaryOperator.identity());
        assertTrue(restarting.start().await() == null);
        c1.breakNow("the session dropped");
        until(() -> restarting.waiting().isPresent(), "it waits for its next attempt; log " + log);

        Held.Task taken = held.last(RestartingConsumer.FIRST);
        taken.gone().set(true);   // the timer took it: a cancel finds it fired
        restarting.restart();
        Held.Task restart = held.last(Duration.ZERO);
        taken.run().run();
        restart.run().run();
        startedAttempt(2);
        until(() -> restarting.waiting().isEmpty(), "c2 runs; log " + log);
        restarting.stop().await();

        assertEquals(2, built.size(), "one fresh consumer: " + log);
        assertEquals(1, c(2).stops.get(), "the stop stops the one that runs: " + log);
    }

    /** A restart whose arming the timer refuses: the consumer that ran stops all the same and is listed waiting; rearm arms it. */
    @Test
    void aRestartTheTimerRefusesStopsTheOldConsumerAndWaitsForRearm() {
        Inner c1 = inner();
        restarting = new RestartingConsumer(FLOW, c1, fresh, false, BOUND, new Refusing(2), clock, UnaryOperator.identity());   // the start's bound, then the restart
        assertTrue(restarting.start().await() == null);

        assertDoesNotThrow(restarting::restart);
        until(() -> c1.stops.get() == 1, "the consumer that ran is stopped; log " + log);
        assertTrue(restarting.waiting().isPresent(), "listed waiting for its next attempt");
        restarting.rearm();
        clock.advance(Duration.ZERO);
        runs(2);
        restarting.stop().await();
    }

    /** A restart that replaces an armed retry and whose own arming the timer refuses: rearm arms it. */
    @Test
    void aRestartReplacingAnArmedRetryTheTimerRefusesWaitsForRearm() {
        Inner c1 = inner();
        restarting = new RestartingConsumer(FLOW, c1, fresh, false, BOUND, new Refusing(3), clock, UnaryOperator.identity());   // bound, retry, restart
        assertTrue(restarting.start().await() == null);
        c1.breakNow("the session dropped");
        waitsFor(Duration.ofSeconds(1), 1);

        assertDoesNotThrow(restarting::restart);
        assertEquals(0, timer.pending(), "the retry was cancelled and the restart refused");
        restarting.rearm();
        clock.advance(Duration.ZERO);
        runs(2);
    }

    /** An attempt whose start bound the timer refuses fails like a start that failed: the next one is armed, and it runs. */
    @Test
    void anAttemptWhoseStartBoundTheTimerRefusesIsTriedAgain() {
        Inner c1 = inner();
        restarting = new RestartingConsumer(FLOW, c1, fresh, false, BOUND, new Refusing(3), clock, UnaryOperator.identity());   // bound, retry, c2's bound
        assertTrue(restarting.start().await() == null);
        c1.breakNow("the session dropped");
        waitsFor(Duration.ofSeconds(1), 1);

        clock.advance(Duration.ofSeconds(1));
        waitsFor(Duration.ofSeconds(2), 2);
        clock.advance(Duration.ofSeconds(2));
        runs(3);
        restarting.stop().await();
    }

    /** A first start whose bound the timer refuses fails with the refusal instead of throwing. */
    @Test
    void aFirstStartWhoseBoundTheTimerRefusesFails() {
        restarting = new RestartingConsumer(FLOW, inner(), fresh, false, BOUND, new Refusing(1), clock, UnaryOperator.identity());
        Future<Void> start = assertDoesNotThrow(() -> restarting.start());
        until(start::isComplete, "the start completes");
        assertEquals("the timer is closing", start.cause().getMessage());
    }

    /** An attempt whose wait for the previous stop the timer refuses to bound fails: the next one waits for that stop, then runs. */
    @Test
    void anAttemptWhoseWaitForThePreviousStopCannotBeBoundedIsTriedAgain() {
        Inner c1 = inner().holdStop();
        restarting = new RestartingConsumer(FLOW, c1, fresh, false, BOUND, new Refusing(3), clock, UnaryOperator.identity());   // bound, retry, the wait's bound
        assertTrue(restarting.start().await() == null);
        c1.breakNow("the session dropped");
        waitsFor(Duration.ofSeconds(1), 1);

        clock.advance(Duration.ofSeconds(1));
        waitsFor(Duration.ofSeconds(2), 2);
        assertEquals(1, built.size(), "nothing is built while c1's stop runs: " + log);
        c1.heldStop.complete();
        clock.advance(Duration.ofSeconds(2));
        runs(2);
        restarting.stop().await();
    }

    /** A timer whose cancel of a task armed with a delay {@code throwing} accepts takes effect and then throws. */
    final class CancelThrows implements dev.rail8.api.Timer {
        final java.util.function.Predicate<Duration> throwing;

        CancelThrows(java.util.function.Predicate<Duration> throwing) { this.throwing = throwing; }

        @Override public Cancellable schedule(Duration delay, Runnable task) {
            Cancellable c = timer.schedule(delay, task);
            if (!throwing.test(delay)) return c;
            return () -> {
                c.cancel();
                throw new IllegalStateException("the timer is closing");
            };
        }
    }

    /** A start bound whose cancel throws: the consumer that started runs all the same, and the stop stops it. */
    @Test
    void aStartBoundWhoseCancelThrowsLeavesTheConsumerRunning() {
        Inner c1 = inner();
        restarting = new RestartingConsumer(FLOW, c1, fresh, false, BOUND, new CancelThrows(BOUND::equals), clock, UnaryOperator.identity());
        assertTrue(restarting.start().await() == null);
        restarting.stop().await();
        assertEquals(1, c1.stops.get(), "the consumer that ran is stopped: " + log);
    }

    /** A restart whose cancel of the armed retry throws arms its own attempt all the same. */
    @Test
    void aRestartWhoseCancelOfTheRetryThrowsArmsItsAttempt() {
        Inner c1 = inner();
        restarting = new RestartingConsumer(FLOW, c1, fresh, false, BOUND, new CancelThrows(RestartingConsumer.FIRST::equals), clock, UnaryOperator.identity());
        assertTrue(restarting.start().await() == null);
        c1.breakNow("the session dropped");
        waitsFor(Duration.ofSeconds(1), 1);

        assertDoesNotThrow(restarting::restart);
        assertEquals(1, timer.pending(), "the restart's attempt is armed: " + log);
        clock.advance(Duration.ZERO);
        runs(2);
    }

    /** A start that completes after its bound, before the stop: the stop waits for that consumer's stop. */
    @Test
    void aStopWaitsForAConsumerWhoseLateStartCompletedBeforeIt() {
        Inner c1 = inner().holdStart().holdStop();
        Future<Void> start = restarting(c1, false).start();
        clock.advance(BOUND);
        until(start::isComplete, "the start fails at its bound");
        c1.heldStart.complete();
        until(() -> c1.stops.get() == 1, "the late consumer is told to stop; log " + log);

        Future<Void> stop = restarting.stop();
        assertFalse(stop.isComplete(), "the stop waits for c1's stop");
        c1.heldStop.complete();
        stop.await();
    }

    /**
     * A start that completes after its bound just as the stop begins: the stop waits for that consumer's stop. The case holds
     * the consumer's lock while the late start completes and while it calls stop(), so nothing the completion does under that
     * lock has happened yet when the stop reads what it waits for.
     */
    @Test
    void aStopWaitsForALateStartThatCompletedAsItBegan() throws Exception {
        Inner c1 = inner().holdStart().holdStop();
        Future<Void> start = restarting(c1, false).start();
        clock.advance(BOUND);
        until(start::isComplete, "the start fails at its bound");
        java.lang.reflect.Field attempt = RestartingConsumer.class.getDeclaredField("attempt");
        attempt.setAccessible(true);
        until(() -> {
            try {
                return ((Future<?>) attempt.get(restarting)).isComplete();
            } catch (IllegalAccessException e) {
                throw new AssertionError(e);
            }
        }, "the attempt ended");

        Future<Void> stop;
        Thread late;
        synchronized (restarting) {
            late = Thread.ofPlatform().name("late-start").start(c1.heldStart::complete);
            until(() -> late.getState() == Thread.State.BLOCKED || late.getState() == Thread.State.TERMINATED,
                    "the late start completed, up to the consumer's lock");
            stop = restarting.stop();
        }
        assertTrue(late.join(Duration.ofSeconds(5)), "the late start's completion ended");
        until(() -> c1.stops.get() == 1, "the late consumer is told to stop; log " + log);
        assertFalse(stop.isComplete(), "the stop waits for c1's stop; log " + log);
        c1.heldStop.complete();
        stop.await();
    }

    /** The value of the consumer's private field {@code name}, read to see its state where nothing else shows it. */
    Object field(String name) {
        try {
            java.lang.reflect.Field f = RestartingConsumer.class.getDeclaredField(name);
            f.setAccessible(true);
            return f.get(restarting);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * A start that completes after its bound, whose first listener is still running when the stop begins: the start's own
     * future is complete, and the stop waits for that consumer's stop.
     */
    @Test
    void aStopWaitsForALateStartWhoseFutureCompletedWhileItsListenersRun() throws Exception {
        java.util.concurrent.CountDownLatch inListener = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch letGo = new java.util.concurrent.CountDownLatch(1);
        Inner c1 = new Inner(1) {
            @Override public Future<Void> start() {
                Future<Void> started = super.start();
                started.onComplete(r -> {   // the adapter's own first listener: it runs before any the consumer adds
                    inListener.countDown();
                    try {
                        letGo.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
                return started;
            }
        }.holdStart();
        built.add(c1);
        Future<Void> start = restarting(c1, false).start();
        clock.advance(BOUND);
        until(start::isComplete, "the start fails at its bound");
        until(() -> ((Future<?>) field("attempt")).isComplete(), "the attempt ended");

        Thread late = Thread.ofPlatform().name("late-start").start(c1.heldStart::complete);
        Future<Void> stop;
        try {
            assertTrue(inListener.await(5, java.util.concurrent.TimeUnit.SECONDS), "fixture: the start completed, its first listener runs");
            stop = restarting.stop();
            assertFalse(stop.isComplete(), "the stop waits for c1's stop; log " + log);
        } finally {
            letGo.countDown();
        }
        assertTrue(late.join(Duration.ofSeconds(5)), "the late start's completion ended");
        stop.await();
        assertEquals(1, c1.stops.get(), "c1 was stopped before the stop completed: " + log);
    }

    /** A timer whose cancel of a retry (a task armed with {@link RestartingConsumer#FIRST}) runs that task inline, as one already taken, and answers false. */
    final class CancelRunsTaken implements dev.rail8.api.Timer {
        @Override public Cancellable schedule(Duration delay, Runnable task) {
            Cancellable c = timer.schedule(delay, task);
            if (!delay.equals(RestartingConsumer.FIRST)) return c;
            return () -> {
                c.cancel();
                task.run();
                return false;
            };
        }
    }

    /** A restart that replaces a retry whose task the timer runs inside the cancel: that task is stale, one attempt follows. */
    @Test
    void aRetryTheTimerRunsInsideItsCancelStartsNothing() {
        Inner c1 = inner();
        next(Inner::holdStart, Inner::holdStart);
        restarting = new RestartingConsumer(FLOW, c1, fresh, true, BOUND, new CancelRunsTaken(), clock, UnaryOperator.identity());
        assertTrue(restarting.start().await() == null);
        c1.breakNow("the session dropped");
        waitsFor(Duration.ofSeconds(1), 1);

        restarting.restart();
        assertTrue(((Future<?>) field("attempt")).isComplete(), "no attempt began inside the cancel; log " + log);
        clock.advance(Duration.ZERO);
        startedAttempt(2);
        c(2).release();
        runs(2);
        assertEquals(2, built.size(), "one consumer after c1: " + log);
    }

    /** The stops owed for given-up consumers, read to see that none is left once they settled. */
    @SuppressWarnings("unchecked")
    List<Object> owed() {
        return (List<Object>) field("owed");
    }

    /** Runs the consumer's timer to the next task each time the consumer is quiet, until {@code done}. */
    void timeUntil(java.util.function.BooleanSupplier done) {
        while (!done.getAsBoolean()) {
            until(() -> done.getAsBoolean() || timer.pending() == 1, "one task armed; log " + log);
            if (!done.getAsBoolean()) clock.advance(timer.nextDelay());
        }
    }

    /** Consumers given up at their start's bound, whose late starts then complete and whose stops settle, leave nothing owed. */
    @Test
    void givenUpConsumersLeaveNothingOwedOnceTheirStopsSettled() {
        Inner c1 = inner();
        next(Inner::holdStart, Inner::holdStart);
        restarting(c1, false);
        assertTrue(restarting.start().await() == null);
        c1.breakNow("the session dropped");
        timeUntil(() -> built.size() == 4 && c(4).starts.get() == 1);   // c2 and c3 given up at their bounds, c4 starts
        runs(4);

        c(2).release();
        c(3).release();
        until(() -> c(2).stops.get() == 1 && c(3).stops.get() == 1, "the late consumers are stopped; log " + log);
        until(() -> owed().isEmpty(), "nothing owed once their stops settled: " + owed());
    }

    /** Starts that never complete, given up one after another: what the consumer keeps of them is bounded. */
    @Test
    void theStartsGivenUpThatNeverCompleteAreKeptBounded() {
        Inner c1 = inner();
        int many = RestartingConsumer.MAX_HANGING + 3;
        for (int i = 0; i < many; i++) next(Inner::holdStart);
        restarting(c1, false);
        assertTrue(restarting.start().await() == null);
        c1.breakNow("the session dropped");
        timeUntil(() -> built.size() == many + 2 && c(many + 2).starts.get() == 1);
        runs(many + 2);
        assertTrue(owed().size() <= RestartingConsumer.MAX_HANGING, "at most " + RestartingConsumer.MAX_HANGING + " kept: " + owed().size());
        assertFalse(logged(Level.WARNING).stream().noneMatch(r -> r.getMessage().contains("its stop no longer waits for")),
                "a WARNING names the start dropped");
    }

    /** An attempt after one whose start bound the timer refused waits for the stop of that attempt's consumer. */
    @Test
    void anAttemptAfterARefusedStartBoundWaitsForThatConsumersStop() {
        Inner c1 = inner();
        next(Inner::holdStop);   // c2: its start bound is refused, its stop held
        restarting = new RestartingConsumer(FLOW, c1, fresh, false, BOUND, new Refusing(3), clock, UnaryOperator.identity());   // bound, retry, c2's bound
        assertTrue(restarting.start().await() == null);
        c1.breakNow("the session dropped");
        waitsFor(Duration.ofSeconds(1), 1);

        clock.advance(Duration.ofSeconds(1));
        waitsFor(Duration.ofSeconds(2), 2);
        until(() -> c(2).stops.get() == 1, "c2, never started, is told to stop; log " + log);
        clock.advance(Duration.ofSeconds(2));
        until(() -> timer.pending() == 1 && timer.nextDelay().equals(BOUND), "an attempt waits, bounded; log " + log);
        assertEquals(2, built.size(), "nothing is built while c2's stop runs: " + log);
        c(2).heldStop.complete();
        runs(3);
        restarting.stop().await();
    }

    /** A restart whose wait for the consumer before cannot be bounded: the attempt fails, the consumer waits, then runs. */
    @Test
    void aRestartWhoseWaitBoundIsRefusedWaitsForItsNextAttempt() {
        Inner c1 = inner().holdStop();
        restarting = new RestartingConsumer(FLOW, c1, fresh, false, BOUND, new Refusing(3), clock, UnaryOperator.identity());   // bound, restart, the wait's bound
        assertTrue(restarting.start().await() == null);

        restarting.restart();
        clock.advance(Duration.ZERO);
        until(() -> restarting.waiting().isPresent(), "listed waiting for its next attempt; log " + log);
        c1.heldStop.complete();
        clock.advance(Duration.ofSeconds(1));
        runs(2);
        restarting.stop().await();
    }

    /** A first start whose bound the timer refuses stops the consumer it was given. */
    @Test
    void aFirstStartWhoseBoundIsRefusedStopsItsConsumer() {
        Inner c1 = inner();
        restarting = new RestartingConsumer(FLOW, c1, fresh, false, BOUND, new Refusing(1), clock, UnaryOperator.identity());
        until(restarting.start()::isComplete, "the start fails");
        restarting.stop().await();
        assertEquals(1, c1.stops.get(), "the consumer given is stopped: " + log);
    }

    /** A restart that replaces a waiting retry and whose arming the timer refuses lists the attempt due now. */
    @Test
    void aRefusedRestartListsItsAttemptDueNow() {
        Inner c1 = inner();
        restarting = new RestartingConsumer(FLOW, c1, fresh, false, BOUND, new Refusing(3), clock, UnaryOperator.identity());   // bound, retry, restart
        assertTrue(restarting.start().await() == null);
        c1.breakNow("the session dropped");
        waitsFor(Duration.ofSeconds(1), 1);

        restarting.restart();
        assertEquals(clock.instant(), restarting.waiting().orElseThrow().next(), "due now");
    }

    @Test
    void theDelaysAreOneTwoFourEightSixteenThenThirtySeconds() {
        assertEquals(List.of(1L, 2L, 4L, 8L, 16L, 30L, 30L, 30L),
                java.util.stream.IntStream.rangeClosed(1, 8).mapToObj(n -> RestartingConsumer.delay(n).toSeconds()).toList());
        assertEquals(Duration.ofSeconds(30), RestartingConsumer.delay(Integer.MAX_VALUE), "no overflow, however long it fails");
    }
}
