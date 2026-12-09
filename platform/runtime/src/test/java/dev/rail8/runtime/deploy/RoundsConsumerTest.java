package dev.rail8.runtime.deploy;

import dev.rail8.api.Consumer;
import dev.rail8.api.Timer;
import dev.rail8.core.node.Inputs;
import dev.rail8.core.node.Schedule;
import dev.rail8.runtime.adapter.InputGate;
import dev.rail8.runtime.adapter.RoundsInput;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static dev.rail8.runtime.deploy.Spin.until;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * One generation of an input in rounds: it builds its part once the barrier cleared, then claims its place; each grant runs one
 * round in a window closed by the limit, the stop or the fence, and releases the holding with the round's result once the
 * round returned and its Acks settled. A stop releases before it stops the part, once; a round that does not return keeps the
 * place and is an ERROR naming the node.
 */
@Timeout(60)
class RoundsConsumerTest {

    static final String FLOW = "shop/feed";
    static final String NODE = "node-a";
    static final String PLACE = "conn /inbox";
    static final Duration PERIOD = Duration.ofSeconds(5);
    static final Schedule EVERY = Schedule.parse(Map.of("every", "30s"));
    static final Inputs.Round ROUND = Inputs.Round.of(3, EVERY, FakeRuntime.T0.minusSeconds(30), FakeRuntime.T0, false, false);

    final FakeClock clock = FakeClock.at(FakeRuntime.T0);
    final FakeTimer timer = new FakeTimer(clock);
    /** Every event in the order made. */
    final List<String> log = new CopyOnWriteArrayList<>();
    final List<Inputs.Result> results = new CopyOnWriteArrayList<>();
    /** The places the generation told the node's queue it claims again. */
    final List<String> again = new CopyOnWriteArrayList<>();
    /** The places the generation told the node's queue it starts claiming. */
    final List<String> claimed = new CopyOnWriteArrayList<>();
    final Places places = new Places();
    final AtomicBoolean fence = new AtomicBoolean(true);
    final Part part = new Part();
    /** What the barrier answers next; every ask counted. */
    final AtomicReference<Future<Optional<Duration>>> barrier = new AtomicReference<>(Future.succeededFuture(Optional.of(Duration.ZERO)));
    final AtomicInteger asked = new AtomicInteger();
    /** The thread of each ask, which asks the barrier. */
    final List<Thread> askers = new CopyOnWriteArrayList<>();
    final List<LogRecord> logged = new CopyOnWriteArrayList<>();
    final Logger logger = Logger.getLogger(RoundsConsumer.class.getName());
    final Handler handler = new Handler() {
        @Override public void publish(LogRecord r) { logged.add(r); }

        @Override public void flush() {}

        @Override public void close() {}
    };

    @BeforeEach
    void listen() {
        logger.setLevel(Level.ALL);
        logger.addHandler(handler);
    }

    @AfterEach
    void unlisten() {
        logger.removeHandler(handler);
        part.returns.countDown();
    }

    /** The node's places: one consumer per place, every release logged and answered at once. */
    final class Places implements HeldConsumer.Places {
        final Map<String, Claimer> held = new ConcurrentHashMap<>();

        @Override public boolean take(String place, Claimer consumer) { return held.putIfAbsent(place, consumer) == null; }

        @Override public void leave(String place, Claimer consumer) {
            log.add("leave");
            held.remove(place, consumer);
        }

        @Override public Optional<Claimer> of(String place) { return Optional.ofNullable(held.get(place)); }

        @Override public Future<Void> release(Inputs.Holding holding) {
            log.add("release " + holding.token() + " with no round");
            return Future.succeededFuture();
        }

        @Override public Future<Void> release(Inputs.Holding holding, Inputs.Round round, Inputs.Result result) {
            log.add("release " + holding.token() + " " + result.outcome());
            results.add(result);
            return Future.succeededFuture();
        }

        @Override public void claimsAgain(String place) { again.add(place); }

        @Override public void claims(String place) { claimed.add(place); }
    }

    /** The part's consumer: each round logged with its window; a round blocks until {@link #returns} when {@link #blocks}, and throws {@link #throwing}. */
    final class Part implements Consumer, RoundsInput, InputGate {
        volatile BooleanSupplier gate;
        volatile BooleanSupplier window;
        volatile boolean blocks;
        volatile Exception throwing;
        volatile RuntimeException opening;
        final CountDownLatch returns = new CountDownLatch(1);
        final Promise<Void> acks = Promise.promise();
        volatile boolean holdAcks;
        final Promise<Void> broken = Promise.promise();

        @Override public void gate(BooleanSupplier open) { gate = open; }

        @Override public Future<Void> start() {
            log.add("start");
            return Future.succeededFuture();
        }

        @Override public Future<Void> stop() {
            log.add("stop");
            return Future.succeededFuture();
        }

        @Override public Future<Void> broken() { return broken.future(); }

        @Override public Round open(BooleanSupplier open) {
            if (opening != null) throw opening;
            window = open;
            return new Round() {
                @Override public void run() throws Exception {
                    log.add("round window " + open.getAsBoolean());
                    if (blocks) returns.await();
                    log.add("returned window " + open.getAsBoolean());
                    if (throwing != null) throw throwing;
                }

                @Override public Future<Void> close() {
                    log.add("close");
                    if (!holdAcks) acks.tryComplete();
                    return acks.future();
                }

                @Override public long found() { return 2; }

                @Override public long delivered() { return 1; }
            };
        }
    }

    RoundsConsumer generation(Timer timer) {
        return new RoundsConsumer(FLOW, NODE, PLACE, "r1", EVERY, places, () -> {
            asked.incrementAndGet();
            askers.add(Thread.currentThread());
            return barrier.get();
        }, open -> part,
                fence::get, Duration.ofSeconds(30), PERIOD, timer, t -> new IllegalStateException("scrubbed: " + t.getMessage()));
    }

    /** A generation whose barrier cleared and whose part was built: it claims its place. */
    RoundsConsumer claiming() {
        return claiming(timer);
    }

    /** The same on {@code timer}. */
    RoundsConsumer claiming(Timer timer) {
        RoundsConsumer g = generation(timer);
        assertTrue(g.start().succeeded(), "a start takes the place and completes at once");
        until(() -> {
            clock.advance(Duration.ZERO);
            return g.claiming();
        }, "it built its part and claims its place");
        assertEquals(List.of("start"), log, "the part opens nothing at its start");
        return g;
    }

    List<String> at(Level level) {
        return logged.stream().filter(r -> r.getLevel() == level).map(LogRecord::getMessage).toList();
    }

    @Test
    void aRoundRunsInAnOpenWindowAndIsReleasedWithItsCountsThenItClaimsAgain() {
        RoundsConsumer g = claiming();
        g.granted(new Inputs.Holding(PLACE, 7), ROUND);
        until(() -> log.contains("release 7 DONE"), "the round was released; log " + log);
        assertEquals(List.of("start", "round window true", "returned window true", "close", "release 7 DONE"), log);
        assertEquals(new Inputs.Result(2, 1, Inputs.Outcome.DONE, null), results.getFirst());
        until(g::claiming, "it claims again");
        until(() -> again.equals(List.of(PLACE)), "and tells the node's queue so");
        assertEquals(0, timer.pending(), "no limit or watch is left armed");
        assertTrue(at(Level.INFO).stream().anyMatch(m -> m.contains("shop/feed") && m.contains(PLACE) && m.contains("found 2")),
                "a round that found something is logged at INFO, naming the flow and the place: " + at(Level.INFO));
    }

    @Test
    void anAnswerInFlightWhenTheFlowOpensIsSupersededAndLeavesOneNextAsk() {
        Promise<Optional<Duration>> answer = Promise.promise();
        barrier.set(answer.future());
        RoundsConsumer g = generation(timer);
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
        RoundsConsumer g = generation(timer);
        assertTrue(g.start().succeeded());
        clock.advance(Duration.ZERO);
        until(() -> asked.get() == 1 && timer.pending() == 1, "asked while its flow is shut: barred, the next ask a period later");
        g.opened();
        until(() -> asked.get() == 2 && timer.pending() == 1, "asked again at once, the clock not moved");
        assertEquals(PERIOD, timer.nextDelay(), "still barred: one next ask, a period later, the earlier one cancelled");
        barrier.set(Future.succeededFuture(Optional.of(Duration.ZERO)));
        g.opened();
        until(() -> asked.get() == 3 && (timer.pending() == 1 || g.claiming()), "asked again; the build scheduled after its wait");
        until(() -> {
            clock.advance(Duration.ZERO);
            return g.claiming();
        }, "it built its part and claims without the clock moving by a period");
        until(() -> claimed.equals(List.of(PLACE)), "and the node's queue ticks at once");
        g.opened();
        clock.advance(PERIOD);
        assertEquals(3, asked.get(), "claiming, it asks nothing more");
    }

    @Test
    void theLimitClosesTheWindowAndTheRoundIsReleasedCut() {
        RoundsConsumer g = claiming();
        part.blocks = true;
        g.granted(new Inputs.Holding(PLACE, 7), ROUND);
        until(() -> log.contains("round window true"), "the round runs");
        clock.advance(RoundsConsumer.LIMIT);
        assertFalse(part.window.getAsBoolean(), "the limit closed the window");
        part.returns.countDown();
        until(() -> log.contains("release 7 CUT"), "released cut; log " + log);
        assertTrue(log.contains("returned window false"));
    }

    @Test
    void aFenceThatClosesClosesTheWindowForGoodAlsoWhenItOpensAgainBeforeTheWatch() {
        RoundsConsumer g = claiming();
        part.blocks = true;
        g.granted(new Inputs.Holding(PLACE, 7), ROUND);
        until(() -> log.contains("round window true"), "the round runs");
        fence.set(false);
        assertFalse(part.window.getAsBoolean(), "a closed fence closes the window");
        fence.set(true);
        assertFalse(part.window.getAsBoolean(), "and the window stays closed when the fence opens again before the next watch");
        part.returns.countDown();
        until(() -> log.contains("release 7 DONE"), "released; log " + log);
        assertTrue(log.contains("returned window false"));
    }

    @Test
    void aRoundThatThrowsIsReleasedFailedWithItsErrorScrubbedAndTheFirstFailureInARowIsAWarning() {
        RoundsConsumer g = claiming();
        part.throwing = new java.io.IOException("login refused");
        g.granted(new Inputs.Holding(PLACE, 7), ROUND);
        until(() -> log.contains("release 7 FAILED"), "released failed; log " + log);
        assertEquals("java.lang.IllegalStateException: scrubbed: login refused", results.getFirst().error());
        until(g::claiming, "it claims again");
        g.granted(new Inputs.Holding(PLACE, 8), ROUND);
        until(() -> log.contains("release 8 FAILED"), "released failed again");
        assertEquals(1, at(Level.WARNING).size(), "only the first failure in a row is a WARNING: " + at(Level.WARNING));
        assertTrue(at(Level.INFO).stream().anyMatch(m -> m.contains("2 in a row")), "the next one is INFO: " + at(Level.INFO));
    }

    @Test
    void aGrantWithTheFenceClosedIsReleasedWithNoRound() {
        RoundsConsumer g = claiming();
        fence.set(false);
        g.granted(new Inputs.Holding(PLACE, 7), ROUND);
        until(() -> log.contains("release 7 with no round"), "released unused; log " + log);
        assertFalse(log.stream().anyMatch(e -> e.startsWith("round")), "no round ran");
        until(g::claiming, "it claims again");
    }

    @Test
    void aStopClosesTheWindowAndReleasesAfterTheRoundAndItsAcksThenStopsThePartOnceAndLeaves() {
        RoundsConsumer g = claiming();
        part.blocks = true;
        part.holdAcks = true;
        g.granted(new Inputs.Holding(PLACE, 7), ROUND);
        until(() -> log.contains("round window true"), "the round runs");
        Future<Void> stopped = g.stop();
        assertFalse(part.window.getAsBoolean(), "the stop closed the window");
        assertThrows(IllegalStateException.class, () -> g.granted(new Inputs.Holding(PLACE, 8), ROUND), "a stopping generation takes no grant");
        part.returns.countDown();
        until(() -> log.contains("close"), "the round returned");
        assertFalse(log.stream().anyMatch(e -> e.startsWith("release")), "nothing is released before the round's Acks settled");
        part.acks.complete();
        stopped.await();
        assertEquals(List.of("start", "round window true", "returned window false", "close", "release 7 DONE", "stop", "leave"), log);
        assertTrue(g.stop().succeeded(), "a second stop stops nothing more");
        assertEquals(1, log.stream().filter("stop"::equals).count());
    }

    @Test
    void aRoundStillRunningAMinuteAfterItsWindowClosedIsAnErrorNamingTheNodeAndKeepsThePlace() {
        RoundsConsumer g = claiming();
        part.blocks = true;
        g.granted(new Inputs.Holding(PLACE, 7), ROUND);
        until(() -> log.contains("round window true"), "the round runs");
        fence.set(false);
        clock.advance(PERIOD);   // the watch reads the closed fence
        assertTrue(at(Level.SEVERE).isEmpty());
        clock.advance(RoundsConsumer.STALL);
        assertEquals(1, at(Level.SEVERE).size(), "one ERROR");
        assertTrue(at(Level.SEVERE).getFirst().contains("node " + NODE), at(Level.SEVERE).getFirst());
        Future<Void> stopped = g.stop();
        assertFalse(stopped.isComplete(), "the stop waits for the round");
        assertTrue(places.held.containsKey(PLACE), "the place stays taken");
        assertTrue(g.stalled() != null && g.stalled().contains(NODE), "the next generation's refusal names the node");
        part.returns.countDown();
        stopped.await();
        assertTrue(log.contains("release 7 DONE"));
    }

    @Test
    void aStallFiringAsTheRoundReturnsIsNoErrorAndLeavesNoStall() {
        Timer late = (delay, task) -> {   // a cancel that comes too late: the task already started, as a real timer's can
            timer.schedule(delay, task);
            return () -> false;
        };
        RoundsConsumer g = claiming(late);
        part.blocks = true;
        part.holdAcks = true;
        g.granted(new Inputs.Holding(PLACE, 7), ROUND);
        until(() -> log.contains("round window true"), "the round runs");
        fence.set(false);
        clock.advance(PERIOD);   // the watch reads the closed fence: the window closes and the stall is armed
        part.returns.countDown();
        until(() -> log.contains("close"), "the round returned");
        clock.advance(RoundsConsumer.STALL);   // the stall fires after the round returned
        part.acks.complete();
        until(() -> log.contains("release 7 DONE"), "released; log " + log);
        assertTrue(at(Level.SEVERE).isEmpty(), "a round that returned is no stall: " + at(Level.SEVERE));
        assertEquals(null, g.stalled(), "no stall is left for the next generation's refusal");
    }

    @Test
    void aThrowOfThePlatformsOwnCodeAroundTheRoundStillReleasesTheHoldingFailedAndItClaimsAgain() {
        RoundsConsumer g = claiming();
        part.opening = new IllegalStateException("no window");
        g.granted(new Inputs.Holding(PLACE, 7), ROUND);
        until(() -> log.contains("release 7 FAILED"), "released failed; log " + log);
        assertEquals("java.lang.IllegalStateException: scrubbed: no window", results.getFirst().error());
        until(g::claiming, "it claims again");
        part.opening = null;
        g.granted(new Inputs.Holding(PLACE, 8), ROUND);
        until(() -> log.contains("release 8 DONE"), "the next round runs; log " + log);
        assertEquals(List.of("start", "release 7 FAILED", "round window true", "returned window true", "close", "release 8 DONE"), log,
                "the next round runs as any");
    }

    @Test
    void aBreakOfThePartEndsTheGenerationAfterItsRound() {
        RoundsConsumer g = claiming();
        part.blocks = true;
        g.granted(new Inputs.Holding(PLACE, 7), ROUND);
        until(() -> log.contains("round window true"), "the round runs");
        part.broken.fail(new IllegalStateException("gone"));
        assertFalse(part.window.getAsBoolean(), "the break closed the window");
        part.returns.countDown();
        g.broken().otherwiseEmpty().await();
        assertEquals("gone", g.broken().cause().getMessage());
        assertEquals(List.of("start", "round window true", "returned window false", "close", "release 7 DONE", "stop", "leave"), log);
    }

    @Test
    void aClaimantAtTheNodesQueueIsListedInRoundsUntilItsStop() {
        RoundsConsumer g = claiming();
        assertEquals(dev.rail8.api.adapter.Mode.ROUNDS, g.mode());
        assertThrows(IllegalStateException.class, () -> g.granted(new Inputs.Holding(PLACE, 7)), "a grant with no round is not used");
        g.stop().await();
        assertFalse(g.claiming());
        assertEquals(List.of("start", "stop", "leave"), log);
    }
}
