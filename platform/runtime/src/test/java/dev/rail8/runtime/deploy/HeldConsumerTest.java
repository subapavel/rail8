package dev.rail8.runtime.deploy;

import dev.rail8.api.Consumer;
import dev.rail8.core.node.Inputs;
import dev.rail8.runtime.adapter.InputGate;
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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.UnaryOperator;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static dev.rail8.runtime.deploy.Spin.until;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * One generation of an exclusive input on the node's holding of its place: it takes its place at once, asks the start barrier
 * every period, claims once that cleared and its wait passed, and builds and starts its inner consumer only once a tick granted
 * the place. Its gate is open only while it was not given up and the node's fence is open. A failed start, a break and a stop
 * each close the gate, stop the inner once its start settled and release the holding once that stop settled; a start that does
 * not settle at the bound keeps the holding, names the node in an ERROR and in its cause, and releases once it settles.
 */
@Timeout(60)
class HeldConsumerTest {

    static final String FLOW = "shop/feed";
    static final String NODE = "node-a";
    static final String PLACE = "conn /inbox";
    static final String REVISION = "r1";
    static final Duration BOUND = Duration.ofSeconds(30);
    static final Duration PERIOD = Duration.ofSeconds(5);

    final FakeClock clock = FakeClock.at(FakeRuntime.T0);
    final FakeTimer timer = new FakeTimer(clock);
    /** Every event in the order made: the inner's start and stop, with its gate as it was then, and each release. */
    final List<String> log = new CopyOnWriteArrayList<>();
    final Places places = new Places();
    final AtomicBoolean fence = new AtomicBoolean(true);
    /** What the barrier answers next; every ask counted. */
    final AtomicReference<Future<Optional<Duration>>> barrier = new AtomicReference<>(Future.succeededFuture(Optional.of(Duration.ZERO)));
    final AtomicInteger asked = new AtomicInteger();
    /** The thread of each ask, which asks the barrier. */
    final List<Thread> askers = new CopyOnWriteArrayList<>();
    /** The places a generation told the node's queue it starts claiming. */
    final List<String> claimed = new CopyOnWriteArrayList<>();
    final List<Inner> built = new CopyOnWriteArrayList<>();
    final List<LogRecord> logged = new CopyOnWriteArrayList<>();
    final Logger logger = Logger.getLogger(HeldConsumer.class.getName());
    final Handler handler = new Handler() {
        @Override public void publish(LogRecord r) { logged.add(r); }

        @Override public void flush() {}

        @Override public void close() {}
    };

    @BeforeEach
    void listen() {
        logger.addHandler(handler);
    }

    @AfterEach
    void unlisten() {
        logger.removeHandler(handler);
        built.forEach(Inner::settle);
    }

    // --- fixture

    /** The node's places: one consumer per place, every release logged and answered at once. */
    final class Places implements HeldConsumer.Places {
        final Map<String, Claimer> held = new ConcurrentHashMap<>();

        @Override public boolean take(String place, Claimer consumer) { return held.putIfAbsent(place, consumer) == null; }

        @Override public void leave(String place, Claimer consumer) { held.remove(place, consumer); }

        @Override public Optional<Claimer> of(String place) { return Optional.ofNullable(held.get(place)); }

        @Override
        public Future<Void> release(Inputs.Holding holding, Inputs.Round round, Inputs.Result result) {
            throw new AssertionError("a lasting holding runs no round");
        }

        @Override
        public void claimsAgain(String place) {
            throw new AssertionError("a lasting holding runs no round");
        }

        @Override
        public void claims(String place) {
            claimed.add(place);
        }

        @Override
        public Future<Void> release(Inputs.Holding holding) {
            log.add("release " + holding.token());
            return Future.succeededFuture();
        }
    }

    /** An inner consumer that gates its own messages: its start and stop logged with the gate as it was then, each held on demand. */
    final class Inner implements Consumer, InputGate {
        final int n;
        final Promise<Void> start = Promise.promise();
        final Promise<Void> stop = Promise.promise();
        final Promise<Void> broken = Promise.promise();
        volatile BooleanSupplier gate;
        volatile boolean holdStart;
        volatile boolean holdStop;
        /** When set, start() blocks its caller until it counts down, then completes. */
        volatile java.util.concurrent.CountDownLatch blockStart;

        Inner(int n) { this.n = n; }

        @Override public void gate(BooleanSupplier open) { gate = open; }

        @Override
        public Future<Void> start() {
            log.add("start c" + n + " gate " + open());
            java.util.concurrent.CountDownLatch block = blockStart;
            if (block != null) {
                try {
                    block.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (!holdStart) start.tryComplete();
            return start.future();
        }

        @Override
        public Future<Void> stop() {
            log.add("stop c" + n + " gate " + open());
            if (!holdStop) stop.tryComplete();
            return stop.future();
        }

        @Override public Future<Void> broken() { return broken.future(); }

        boolean open() { return gate != null && gate.getAsBoolean(); }

        void settle() {
            java.util.concurrent.CountDownLatch block = blockStart;
            if (block != null) block.countDown();
            start.tryComplete();
            stop.tryComplete();
        }
    }

    /** What each next build of the inner does before it is handed out. */
    volatile UnaryOperator<Inner> shape = UnaryOperator.identity();

    HeldConsumer generation() {
        return new HeldConsumer(FLOW, NODE, PLACE, REVISION, places, () -> {
            asked.incrementAndGet();
            askers.add(Thread.currentThread());
            return barrier.get();
        }, open -> {
            Inner c = shape.apply(new Inner(built.size() + 1));
            built.add(c);
            return c;
        }, fence::get, BOUND, PERIOD, timer, UnaryOperator.identity());
    }

    /** Starts {@code g}, lets its barrier clear and its claim begin; the start succeeded at once. */
    HeldConsumer claiming(HeldConsumer g) {
        assertTrue(g.start().succeeded(), "a start takes the place and completes at once");
        int before = asked.get();
        clock.advance(Duration.ZERO);
        // the claim, due at once, may run within that same advance
        until(() -> asked.get() > before && (timer.pending() == 1 || g.claiming()), "the barrier was asked and the claim scheduled after its wait");
        clock.advance(Duration.ZERO);
        until(g::claiming, "it claims its place");
        return g;
    }

    /** {@code g} granted holding {@code token}; waits until its inner {@code c<n>} was started. */
    Inner granted(HeldConsumer g, long token, int n) {
        g.granted(new Inputs.Holding(PLACE, token));
        until(() -> built.size() >= n && log.contains("start c" + n + " gate true"), "c" + n + " was built and started with its gate open; log " + log);
        return built.get(n - 1);
    }

    /** {@code g} running on holding {@code token}, its inner {@code c<n>} started. */
    Inner running(HeldConsumer g, long token, int n) {
        Inner c = granted(claiming(g), token, n);
        until(() -> timer.pending() == 0, "the start's bound was cancelled");
        return c;
    }

    List<String> errors() {
        return logged.stream().filter(r -> r.getLevel() == Level.SEVERE).map(LogRecord::getMessage).toList();
    }

    // --- cases

    @Test
    void aGenerationBuildsNothingUntilATickGrantsItsPlaceAndThenTakesWhileItsGateIsOpen() {
        HeldConsumer g = claiming(generation());
        assertEquals(List.of(), built, "claimed, not granted: nothing built");
        assertEquals(Optional.of(g), places.of(PLACE), "the place is the generation's");
        Inner c1 = granted(g, 7, 1);
        assertTrue(c1.open(), "granted, the fence open: messages pass");
        fence.set(false);
        assertFalse(c1.open(), "the node's fence closed: no message passes");
        fence.set(true);
        assertTrue(c1.open());
    }

    @Test
    void aBarredGenerationAsksAgainEachPeriodAndClaimsOnlyAfterTheWaitItWasGiven() {
        barrier.set(Future.succeededFuture(Optional.empty()));
        HeldConsumer g = generation();
        assertTrue(g.start().succeeded());
        clock.advance(Duration.ZERO);
        until(() -> asked.get() == 1 && timer.pending() == 1, "asked once, the next ask scheduled");
        assertEquals(PERIOD, timer.nextDelay(), "a barred generation asks again a period later");
        assertFalse(g.claiming(), "barred: it does not claim");
        barrier.set(Future.succeededFuture(Optional.of(Duration.ofSeconds(12))));
        clock.advance(PERIOD);
        until(() -> asked.get() == 2 && timer.pending() == 1, "asked again; the claim scheduled after the wait");
        assertEquals(Duration.ofSeconds(12), timer.nextDelay(), "an older generation's fence may be open until then");
        clock.advance(Duration.ofSeconds(11));
        assertFalse(g.claiming(), "not before the wait passed");
        clock.advance(Duration.ofSeconds(1));
        assertTrue(g.claiming(), "the wait passed: it claims");
    }

    @Test
    void anAnswerInFlightWhenTheFlowOpensIsSupersededAndLeavesOneNextAsk() {
        Promise<Optional<Duration>> answer = Promise.promise();
        barrier.set(answer.future());
        HeldConsumer g = generation();
        assertTrue(g.start().succeeded());
        clock.advance(Duration.ZERO);
        until(() -> asked.get() == 1, "the first ask waits for its answer");
        g.opened();
        until(() -> asked.get() == 2, "asked again at once");
        answer.complete(Optional.empty());
        askers.forEach(t -> until(() -> t.getState() == Thread.State.TERMINATED, "an ask ended"));
        assertEquals(1, timer.pending(), "one next ask: the answer of the ask the opening superseded schedules nothing");
        assertEquals(PERIOD, timer.nextDelay());
    }

    @Test
    void aBarredGenerationAsksAgainAtOnceWhenItsFlowOpensWithOneNextAskLeft() {
        barrier.set(Future.succeededFuture(Optional.empty()));
        HeldConsumer g = generation();
        assertTrue(g.start().succeeded());
        clock.advance(Duration.ZERO);
        until(() -> asked.get() == 1 && timer.pending() == 1, "asked while its flow is shut: barred, the next ask a period later");
        g.opened();
        until(() -> asked.get() == 2 && timer.pending() == 1, "asked again at once, the clock not moved");
        assertEquals(PERIOD, timer.nextDelay(), "still barred: one next ask, a period later, the earlier one cancelled");
        barrier.set(Future.succeededFuture(Optional.of(Duration.ZERO)));
        g.opened();
        until(() -> asked.get() == 3 && (timer.pending() == 1 || g.claiming()), "asked again; the claim scheduled after its wait");
        clock.advance(Duration.ZERO);
        until(g::claiming, "it claims without the clock moving by a period");
        assertEquals(List.of(PLACE), claimed, "and the node's queue ticks at once");
        g.opened();
        clock.advance(PERIOD);
        assertEquals(3, asked.get(), "claiming, it asks nothing more");
    }

    @Test
    void aBarrierThatCannotBeReadIsAskedAgainAPeriodLater() {
        barrier.set(Future.failedFuture("the store is down"));
        HeldConsumer g = generation();
        assertTrue(g.start().succeeded(), "a store down never fails the start");
        clock.advance(Duration.ZERO);
        until(() -> asked.get() == 1 && timer.pending() == 1, "asked once");
        assertFalse(g.claiming());
        barrier.set(Future.succeededFuture(Optional.of(Duration.ZERO)));
        clock.advance(PERIOD);
        until(() -> asked.get() == 2 && (timer.pending() == 1 || g.claiming()), "asked again");
        clock.advance(Duration.ZERO);
        until(g::claiming, "it claims");
    }

    @Test
    void aClosedFenceAtTheGrantReleasesTheHoldingUnusedAndClaimsAgainAPeriodLater() {
        HeldConsumer g = claiming(generation());
        fence.set(false);
        g.granted(new Inputs.Holding(PLACE, 3));
        until(() -> log.contains("release 3") && timer.pending() == 1, "the holding went back; the next claim is scheduled");
        assertEquals(List.of(), built, "no inner built under a closed fence");
        assertFalse(g.claiming());
        fence.set(true);
        clock.advance(PERIOD);
        assertTrue(g.claiming(), "it claims again");
        granted(g, 4, 1);
    }

    @Test
    void aFailedStartClosesTheGateStopsTheInnerThenReleasesThenBreaks() {
        shape = c -> {
            c.holdStart = true;
            c.holdStop = true;
            return c;
        };
        HeldConsumer g = claiming(generation());
        Inner c1 = granted(g, 9, 1);
        c1.start.fail("address in use");
        until(() -> log.contains("stop c1 gate false"), "the inner is stopped, its gate closed first; log " + log);
        assertFalse(log.contains("release 9"), "no release while its stop has not settled");
        assertFalse(g.broken().isComplete(), "not broken before the release");
        c1.stop.complete();
        until(() -> g.broken().failed(), "broken once released");
        assertEquals(List.of("start c1 gate true", "stop c1 gate false", "release 9"), log);
        assertEquals("address in use", g.broken().cause().getMessage());
        assertEquals(Optional.empty(), places.of(PLACE), "the place left");
    }

    @Test
    void aBreakClosesTheGateStopsTheInnerReleasesOnceThatStopSettledThenFailsBroken() {
        shape = c -> {
            c.holdStop = true;
            return c;
        };
        HeldConsumer g = generation();
        Inner c1 = running(g, 11, 1);
        c1.broken.fail("the session dropped");
        until(() -> log.contains("stop c1 gate false"), "the inner is stopped with its gate closed; log " + log);
        assertFalse(c1.open(), "given up: the gate stays closed");
        assertFalse(log.contains("release 11"), "the holding stays while a message handed to the flow may still be settling");
        assertFalse(g.broken().isComplete());
        c1.stop.complete();
        until(() -> g.broken().failed(), "broken once released");
        assertEquals(List.of("start c1 gate true", "stop c1 gate false", "release 11"), log);
        assertEquals("the session dropped", g.broken().cause().getMessage());
    }

    @Test
    void aStopOfAGenerationBeingGivenUpCompletesOnlyOnceItsHoldingWasReleased() {
        shape = c -> {
            c.holdStop = true;
            return c;
        };
        HeldConsumer g = generation();
        Inner c1 = running(g, 12, 1);
        c1.broken.fail("the session dropped");
        until(() -> log.contains("stop c1 gate false"), "the break's stop is under way");
        Future<Void> stop = g.stop();
        assertFalse(stop.isComplete(), "the inner has not stopped, the holding is not released");
        c1.stop.complete();
        until(stop::isComplete, "completes once released");
        assertTrue(log.contains("release 12"));
    }

    @Test
    void aStopClosesTheGateAndReleasesOnlyOnceTheInnersStopSettled() {
        shape = c -> {
            c.holdStop = true;
            return c;
        };
        HeldConsumer g = generation();
        Inner c1 = running(g, 5, 1);
        Future<Void> stop = g.stop();
        assertFalse(c1.open(), "the gate closed at once");
        until(() -> log.contains("stop c1 gate false"), "the inner is stopped");
        assertFalse(stop.isComplete(), "the inner drains");
        assertFalse(log.contains("release 5"), "the holding stays while it drains, however long that takes");
        clock.advance(Duration.ofHours(1));
        assertFalse(log.contains("release 5"), "a drain of an hour keeps the holding");
        c1.stop.complete();
        until(stop::isComplete, "the stop completes once released");
        assertTrue(stop.succeeded());
        assertEquals(List.of("start c1 gate true", "stop c1 gate false", "release 5"), log);
        assertEquals(Optional.empty(), places.of(PLACE));
    }

    @Test
    void aStopWhileBarredOrClaimingReleasesNothingAndCompletesAtOnce() {
        barrier.set(Future.succeededFuture(Optional.empty()));
        HeldConsumer barred = generation();
        assertTrue(barred.start().succeeded());
        assertTrue(barred.stop().succeeded(), "barred: nothing to release");
        assertEquals(Optional.empty(), places.of(PLACE));
        barrier.set(Future.succeededFuture(Optional.of(Duration.ZERO)));
        HeldConsumer claiming = claiming(generation());
        assertTrue(claiming.stop().succeeded(), "claiming: nothing held");
        assertFalse(claiming.claiming(), "a stopped generation claims nothing");
        assertEquals(List.of(), log);
    }

    @Test
    void aGrantThatCameAfterTheStopIsRefusedSoTheQueueReleasesIt() {
        HeldConsumer g = claiming(generation());
        assertTrue(g.stop().succeeded());
        IllegalStateException refused = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> g.granted(new Inputs.Holding(PLACE, 2)));
        assertTrue(refused.getMessage().contains("no longer claims"), refused.getMessage());
        assertEquals(List.of(), built);
    }

    @Test
    void aSecondGenerationOfThePlaceFailsItsStartWhileTheFirstIsStillStopping() {
        shape = c -> {
            c.holdStop = true;
            return c;
        };
        HeldConsumer first = generation();
        Inner c1 = running(first, 1, 1);
        Future<Void> stopping = first.stop();
        Future<Void> second = generation().start();
        assertInstanceOf(HeldConsumer.StillHeld.class, second.cause(), "the place is still the first one's");
        assertTrue(second.cause().getMessage().contains("node " + NODE + " still holds input '" + PLACE + "'"), second.cause().getMessage());
        c1.stop.complete();
        until(stopping::isComplete, "the first is stopped and released");
        shape = UnaryOperator.identity();
        HeldConsumer third = generation();
        running(third, 2, 2);
    }

    @Test
    void aStartThatDoesNotSettleAtTheBoundKeepsTheHoldingNamesTheNodeAndReleasesOnceItSettles() {
        shape = c -> {
            c.holdStart = true;
            return c;
        };
        HeldConsumer g = claiming(generation());
        Inner c1 = granted(g, 21, 1);
        until(() -> timer.pending() == 1, "the start's bound is scheduled");
        assertEquals(BOUND, timer.nextDelay(), "the start is bounded");
        clock.advance(BOUND);
        until(() -> g.broken().isComplete(), "broken at the bound");
        assertInstanceOf(HeldConsumer.StillHeld.class, g.broken().cause());
        String why = g.broken().cause().getMessage();
        assertTrue(why.contains("node " + NODE) && why.contains("restarting node " + NODE + " frees it"), "the cause names the node: " + why);
        assertFalse(c1.open(), "the gate closed: no message passes");
        assertEquals(1, errors().size(), "one ERROR: " + errors());
        assertTrue(errors().get(0).contains(FLOW) && errors().get(0).contains(why), errors().get(0));
        assertFalse(log.stream().anyMatch(e -> e.startsWith("release")), "the holding is kept: the part may still be opening the source");
        assertFalse(log.stream().anyMatch(e -> e.startsWith("stop")), "no stop before its start settled");
        assertEquals(Optional.of(g), places.of(PLACE), "the place is still this one's");

        Future<Void> later = generation().start();
        assertInstanceOf(HeldConsumer.StillHeld.class, later.cause(), "a later generation on this node waits");
        assertEquals(why, later.cause().getMessage(), "with the same cause naming the node");

        c1.start.complete();
        until(() -> log.contains("release 21"), "the late start settled: the inner is stopped and the holding released");
        assertEquals(List.of("start c1 gate false", "stop c1 gate false", "release 21"),
                log.stream().map(e -> e.replace("start c1 gate true", "start c1 gate false")).toList());
        until(() -> places.of(PLACE).isEmpty(), "the place left");
        assertTrue(generation().start().succeeded(), "a later generation takes the place now");
    }

    @Test
    void aStartThatBlocksItsCallerIsBoundedToo() {
        java.util.concurrent.CountDownLatch block = new java.util.concurrent.CountDownLatch(1);
        shape = c -> {
            c.blockStart = block;
            return c;
        };
        HeldConsumer g = claiming(generation());
        g.granted(new Inputs.Holding(PLACE, 51));
        until(() -> log.contains("start c1 gate true") && timer.pending() == 1, "c1's start blocks; its bound is scheduled");
        clock.advance(BOUND);
        until(() -> g.broken().isComplete(), "stalled at the bound, though its start still blocks");
        assertInstanceOf(HeldConsumer.StillHeld.class, g.broken().cause());
        assertFalse(log.contains("release 51"), "the holding is kept");
        block.countDown();
        until(() -> log.contains("release 51"), "the start returned: stopped and released");
    }

    @Test
    void aStopOfAStalledStartReleasesOnceThatStartSettles() {
        shape = c -> {
            c.holdStart = true;
            return c;
        };
        HeldConsumer g = claiming(generation());
        Inner c1 = granted(g, 31, 1);
        until(() -> timer.pending() == 1, "the start's bound is scheduled");
        clock.advance(BOUND);
        until(() -> g.broken().isComplete(), "stalled");
        Future<Void> stop = g.stop();
        assertFalse(stop.isComplete(), "its start has not settled: the holding stays");
        c1.start.complete();
        until(stop::isComplete, "stopped and released once the start settled");
        assertTrue(log.contains("stop c1 gate false") && log.contains("release 31"), "log " + log);
        assertEquals(1, log.stream().filter(e -> e.startsWith("release")).count(), "released once: " + log);
    }

    @Test
    void anInnerThatBuildsNothingFailsTheGenerationAndReleases() {
        HeldConsumer g = claiming(new HeldConsumer(FLOW, NODE, PLACE, REVISION, places, () -> {
            asked.incrementAndGet();
            askers.add(Thread.currentThread());
            return barrier.get();
        }, open -> {
            throw new IllegalArgumentException("the connection cannot serve");
        }, fence::get, BOUND, PERIOD, timer, UnaryOperator.identity()));
        g.granted(new Inputs.Holding(PLACE, 41));
        until(() -> g.broken().isComplete(), "broken");
        assertEquals("the connection cannot serve", g.broken().cause().getMessage());
        assertEquals(List.of("release 41"), log);
        assertEquals(Optional.empty(), places.of(PLACE));
    }

    @Test
    void aStopThatCameWhileTheInnerWasBuildingReleasesTheHoldingWhenThatBuildThrows() throws InterruptedException {
        java.util.concurrent.CountDownLatch building = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch fail = new java.util.concurrent.CountDownLatch(1);
        HeldConsumer g = claiming(new HeldConsumer(FLOW, NODE, PLACE, REVISION, places, () -> {
            asked.incrementAndGet();
            askers.add(Thread.currentThread());
            return barrier.get();
        }, open -> {
            building.countDown();
            try {
                fail.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalArgumentException("the connection cannot serve");
        }, fence::get, BOUND, PERIOD, timer, UnaryOperator.identity()));
        g.granted(new Inputs.Holding(PLACE, 43));
        building.await();
        Future<Void> stop = g.stop();
        assertFalse(stop.isComplete(), "granted and still building: the build's end releases the holding");
        fail.countDown();
        until(stop::isComplete, "the stop completes once the holding was released");
        assertEquals(List.of("release 43"), log);
        assertEquals(Optional.empty(), places.of(PLACE), "the place is left, so a next generation can take it");
    }
}
