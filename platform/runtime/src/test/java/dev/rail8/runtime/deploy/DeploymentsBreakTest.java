package dev.rail8.runtime.deploy;

import dev.rail8.api.Ack;
import dev.rail8.api.Headers;
import dev.rail8.api.Health;
import dev.rail8.api.Runtime;
import dev.rail8.core.dlq.InMemoryDlq;
import dev.rail8.core.queue.InMemoryWorkQueue;
import dev.rail8.core.record.InMemoryMessageStore;
import dev.rail8.runtime.node.NodeConfig;
import dev.rail8.runtime.node.OnVirtualThread;
import dev.rail8.testkit.FakeRuntime;
import io.vertx.core.buffer.Buffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static dev.rail8.runtime.deploy.DeploymentsTest.until;
import static dev.rail8.runtime.deploy.DeploymentsTest.within;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A consumer that breaks while its flow runs — its connection dropped, its listener closed — is stopped and, after a delay that
 * doubles with each failure in a row, replaced by a fresh consumer of the same endpoint, with no operator: the flow is listed
 * RESTARTING and the health DEGRADED meanwhile, and the other flows serve all along. The node runs on a fake clock.
 */
class DeploymentsBreakTest {

    @TempDir Path tmp;

    final FakeRuntime rt = FakeRuntime.create();
    final Doors doors = new Doors();
    Deployments deployments;

    @BeforeEach
    void node() {
        Map<String, String> e = Map.of("RAIL8_ENV", "dev", "RAIL8_NODE_ID", "node-1", "RAIL8_DATA_DIR", tmp.resolve("node-1").toString());
        Runtime runtime = new Runtime(rt.clock(), rt.timer(), rt.ids(), rt.blobs(), rt.hasher(), Map.of(Doors.SCHEME, doors));
        deployments = new Deployments(NodeConfig.from(e), runtime, Map.of(Doors.SCHEME, doors), rt.clock(), rt.timer(), List.of(), List.of(),
                new InMemoryMessageStore(), new InMemoryDlq(), new InMemoryWorkQueue(rt.clock()), () -> 0L, new InMemoryDeploymentStore());
    }

    @AfterEach
    void close() throws Exception {
        OnVirtualThread.call(() -> { deployments.close(); return null; });
    }

    List<Doors.Door> live(String flow) {
        return doors.doors().stream().filter(d -> d.flow().equals(flow) && d.started() && !d.stopped()).toList();
    }

    Ack send(String flow) throws Exception {
        List<Doors.Door> running = live(flow);
        assertEquals(1, running.size(), "one consumer of " + flow + " runs: " + doors.events());
        return within(running.getFirst().deliver(rt.ingress(flow, Headers.empty(), Buffer.buffer("<order/>"))), "the answer of " + flow);
    }

    DeployedFlow.State state(String flow) {
        return deployments.flows().stream().filter(f -> f.id().equals(flow)).findFirst().orElseThrow().state();
    }

    Health restarting(String flow, int failures, Instant next) {
        return new Health(Health.Status.DEGRADED, "RESTARTING: flow " + flow + " (failure " + failures + ", next attempt at " + next + ")");
    }

    @Test
    void aConsumerThatBreaksIsReplacedAfterAGrowingDelayAndTheOtherFlowsServeAllAlong() throws Exception {
        Path folder = DeploymentsRestoreGuardTest.pkg("shop", "a", "b").folderIn(tmp.resolve("folders"));
        OnVirtualThread.call(() -> deployments.deploy("shop", folder));
        Doors.Door b = doors.door("shop/b");
        assertEquals(Health.up(), deployments.health(), "fixture: everything runs");

        doors.door("shop/a").breakOff("connection reset");
        Instant broke = rt.clock().instant();
        until(() -> doors.door("shop/a").stopped() && state("shop/a") == DeployedFlow.State.RESTARTING, "a's broken consumer is stopped: " + doors.events());
        assertEquals(restarting("shop/a", 1, broke.plusSeconds(1)), deployments.health(), "the health names the flow, its failures and the next attempt");
        assertEquals(new Deployments.Restarting(1, broke.plusSeconds(1), "connection reset"), deployments.restarting().get("shop/a"), "the cause is kept for the admin API");
        assertEquals(List.of(), live("shop/a"), "nothing of a serves before its next attempt");
        assertInstanceOf(Ack.Reply.class, send("shop/b"), "b serves while a waits");

        rt.clock().advance(Duration.ofSeconds(1));
        until(() -> live("shop/a").size() == 1 && deployments.restarting().isEmpty(), "a fresh consumer of a runs: " + doors.events());
        assertEquals(DeployedFlow.State.RUNNING, state("shop/a"));
        assertEquals(Health.up(), deployments.health());
        assertInstanceOf(Ack.Reply.class, send("shop/a"), "a serves again");

        doors.door("shop/a").breakOff("connection reset");   // again, a second after its last failure: the delay doubles
        Instant again = rt.clock().instant();
        until(() -> state("shop/a") == DeployedFlow.State.RESTARTING, "a's second consumer is stopped: " + doors.events());
        assertEquals(new Deployments.Restarting(2, again.plusSeconds(2), "connection reset"), deployments.restarting().get("shop/a"));
        rt.clock().advance(Duration.ofSeconds(1));
        assertEquals(List.of(), live("shop/a"), "a second is not yet two");
        rt.clock().advance(Duration.ofSeconds(1));
        until(() -> live("shop/a").size() == 1 && deployments.restarting().isEmpty(), "a third consumer of a runs: " + doors.events());
        assertInstanceOf(Ack.Reply.class, send("shop/a"), "a serves again");

        assertEquals(List.of(b), doors.doors().stream().filter(d -> d.flow().equals("shop/b")).toList(), "b's consumer was never stopped or built again");
        assertFalse(b.stopped());
        assertEquals(3, doors.doors().stream().filter(d -> d.flow().equals("shop/a")).count(), "a ran three consumers: " + doors.events());
    }

    /**
     * A break whose next attempt the node's timer refuses to arm: the flow stays RESTARTING with nothing armed, and the node's
     * next tick arms it, so a fresh consumer runs once its delay passed.
     */
    @Test
    void aNextAttemptTheTimerRefusedIsArmedByTheNodesTick() throws Exception {
        java.util.concurrent.atomic.AtomicBoolean refuse = new java.util.concurrent.atomic.AtomicBoolean();
        dev.rail8.api.Timer refusing = (delay, task) -> {
            if (refuse.getAndSet(false)) throw new IllegalStateException("the timer is closing");
            return rt.timer().schedule(delay, task);
        };
        OnVirtualThread.call(() -> { deployments.close(); return null; });
        Map<String, String> e = Map.of("RAIL8_ENV", "dev", "RAIL8_NODE_ID", "node-1", "RAIL8_DATA_DIR", tmp.resolve("node-2").toString());
        Runtime runtime = new Runtime(rt.clock(), rt.timer(), rt.ids(), rt.blobs(), rt.hasher(), Map.of(Doors.SCHEME, doors));
        deployments = new Deployments(NodeConfig.from(e), runtime, Map.of(Doors.SCHEME, doors), rt.clock(), refusing, List.of(), List.of(),
                new InMemoryMessageStore(), new InMemoryDlq(), new InMemoryWorkQueue(rt.clock()), () -> 0L, new InMemoryDeploymentStore());
        Path folder = DeploymentsRestoreGuardTest.pkg("shop", "a").folderIn(tmp.resolve("folders"));
        OnVirtualThread.call(() -> deployments.deploy("shop", folder));
        deployments.startFollowing(rt.timer());

        refuse.set(true);   // the break's next attempt
        doors.door("shop/a").breakOff("connection reset");
        until(() -> doors.door("shop/a").stopped() && state("shop/a") == DeployedFlow.State.RESTARTING, "a's broken consumer is stopped: " + doors.events());
        assertFalse(refuse.get(), "fixture: the timer refused the next attempt");
        rt.clock().advance(Duration.ofSeconds(1));
        assertEquals(List.of(), live("shop/a"), "nothing was armed: no attempt at its due");

        rt.clock().advance(Deployments.FOLLOW_EVERY);   // the node's tick, on a thread of its own, arms it due at once: its due passed
        until(() -> {
            rt.clock().advance(Duration.ZERO);   // fires what the tick armed once it did, time unmoved
            return live("shop/a").size() == 1 && deployments.restarting().isEmpty();
        }, "a fresh consumer of a runs: " + doors.events());
    }

    /**
     * The node's timer refuses the next tick (its queue full), twice: the node is DEGRADED and says so, with no reader needed, a
     * timer of its own tries to arm the tick again after 1 s, then after 2 s, and once the node's timer takes it the node is UP and
     * follows the pool's records again.
     */
    @Test
    void aNextTickTheTimerRefusesIsArmedAgainOnTheFallbackTimerWithABackoff() throws Exception {
        java.util.concurrent.atomic.AtomicInteger refusals = new java.util.concurrent.atomic.AtomicInteger();
        dev.rail8.api.Timer refusing = (delay, task) -> {
            if (delay.equals(Deployments.FOLLOW_EVERY) && refusals.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                throw new IllegalStateException("the event loop's queue is full");
            }
            return rt.timer().schedule(delay, task);
        };
        OnVirtualThread.call(() -> { deployments.close(); return null; });
        Map<String, String> e = Map.of("RAIL8_ENV", "dev", "RAIL8_NODE_ID", "node-1", "RAIL8_DATA_DIR", tmp.resolve("node-2").toString());
        Runtime runtime = new Runtime(rt.clock(), rt.timer(), rt.ids(), rt.blobs(), rt.hasher(), Map.of(Doors.SCHEME, doors));
        deployments = new Deployments(NodeConfig.from(e), runtime, Map.of(Doors.SCHEME, doors), rt.clock(), refusing, List.of(), List.of(),
                new InMemoryMessageStore(), new InMemoryDlq(), new InMemoryWorkQueue(rt.clock()), () -> 0L, new InMemoryDeploymentStore());
        deployments.startFollowing(rt.timer());   // the fallback: the fake timer itself, which never refuses
        assertEquals(1, rt.timer().pending(), "fixture: the first tick is armed");

        refusals.set(2);   // the tick's next one, and the first retry; not the deadlines the tick arms
        rt.clock().advance(Deployments.FOLLOW_EVERY);
        until(() -> deployments.health().status() == Health.Status.DEGRADED, "the node whose next tick was refused is DEGRADED");
        assertTrue(deployments.health().detail().contains("the node's timer refused its next tick"), "and says why: " + deployments.health());
        until(() -> rt.timer().pending() == 1, "the retry is armed on the fallback timer");
        assertEquals(Duration.ofSeconds(1), rt.timer().nextDelay(), "the first retry after 1 s");

        rt.clock().advance(Duration.ofSeconds(1));   // refused again
        assertEquals(0, refusals.get(), "fixture: the retry was refused");
        assertEquals(Health.Status.DEGRADED, deployments.health().status(), "still DEGRADED: no tick is armed");
        assertEquals(Duration.ofSeconds(2), rt.timer().nextDelay(), "the next retry after 2 s");

        rt.clock().advance(Duration.ofSeconds(2));   // taken
        assertEquals(Health.up(), deployments.health(), "UP once the tick is armed again");
        assertEquals(Deployments.FOLLOW_EVERY, rt.timer().nextDelay(), "the tick is armed");
        rt.clock().advance(Deployments.FOLLOW_EVERY);
        until(() -> rt.timer().pending() == 1 && rt.timer().nextDelay().equals(Deployments.FOLLOW_EVERY), "the tick ran and armed its next one");
    }

    /** A close while a retry of a refused tick is pending, whose cancel throws: the close stops the flows all the same. */
    @Test
    void aCloseWhoseCancelOfTheRetryThrowsStopsTheFlows() throws Exception {
        dev.rail8.api.Timer refusing = (delay, task) -> {
            if (delay.equals(Deployments.FOLLOW_EVERY)) throw new IllegalStateException("the event loop's queue is full");
            return rt.timer().schedule(delay, task);
        };
        dev.rail8.api.Timer cancelThrows = (delay, task) -> {
            dev.rail8.api.Timer.Cancellable armed = rt.timer().schedule(delay, task);
            return () -> {
                armed.cancel();
                throw new IllegalStateException("the timer is closed");
            };
        };
        OnVirtualThread.call(() -> { deployments.close(); return null; });
        Map<String, String> e = Map.of("RAIL8_ENV", "dev", "RAIL8_NODE_ID", "node-1", "RAIL8_DATA_DIR", tmp.resolve("node-2").toString());
        Runtime runtime = new Runtime(rt.clock(), rt.timer(), rt.ids(), rt.blobs(), rt.hasher(), Map.of(Doors.SCHEME, doors));
        deployments = new Deployments(NodeConfig.from(e), runtime, Map.of(Doors.SCHEME, doors), rt.clock(), refusing, List.of(), List.of(),
                new InMemoryMessageStore(), new InMemoryDlq(), new InMemoryWorkQueue(rt.clock()), () -> 0L, new InMemoryDeploymentStore());
        Path folder = DeploymentsRestoreGuardTest.pkg("shop", "a").folderIn(tmp.resolve("folders"));
        OnVirtualThread.call(() -> deployments.deploy("shop", folder));
        deployments.startFollowing(cancelThrows);
        assertEquals(Health.Status.DEGRADED, deployments.health().status(), "fixture: the tick was refused and its retry armed");

        assertDoesNotThrow(() -> OnVirtualThread.call(() -> { deployments.close(); return null; }));
        assertTrue(doors.door("shop/a").stopped(), "the flow's consumer is stopped: " + doors.events());
    }

    /**
     * A tick waits for the end of the pool's marks, which the store answers later, and the timer throws as the tick cancels that
     * wait's bound (after cancelling it): the tick ends all the same and arms the next one.
     */
    @Test
    void aTickWhoseBoundCancelThrowsEndsAndArmsTheNext() throws Exception {
        io.vertx.core.Promise<Void> marks = io.vertx.core.Promise.promise();
        java.util.concurrent.atomic.AtomicBoolean asked = new java.util.concurrent.atomic.AtomicBoolean();
        InMemoryDeploymentStore store = new InMemoryDeploymentStore();
        DeploymentStore answeringLater = (DeploymentStore) java.lang.reflect.Proxy.newProxyInstance(DeploymentStore.class.getClassLoader(),
                new Class<?>[] {DeploymentStore.class}, (proxy, method, args) -> {
                    if (method.getName().equals("endMarks") && !asked.getAndSet(true)) return marks.future();
                    try {
                        return method.invoke(store, args);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        Map<String, String> e = Map.of("RAIL8_ENV", "dev", "RAIL8_NODE_ID", "node-1", "RAIL8_DATA_DIR", tmp.resolve("node-2").toString());
        Duration deadline = NodeConfig.from(e).stopDeadline();
        dev.rail8.api.Timer cancelThrows = (delay, task) -> {
            dev.rail8.api.Timer.Cancellable armed = rt.timer().schedule(delay, task);
            if (!delay.equals(deadline)) return armed;
            return () -> {
                armed.cancel();
                throw new IllegalStateException("the timer is closed");
            };
        };
        Deployments before = deployments;
        OnVirtualThread.call(() -> { deployments.close(); return null; });
        Runtime runtime = new Runtime(rt.clock(), rt.timer(), rt.ids(), rt.blobs(), rt.hasher(), Map.of(Doors.SCHEME, doors));
        deployments = new Deployments(NodeConfig.from(e), runtime, Map.of(Doors.SCHEME, doors), rt.clock(), cancelThrows, List.of(), List.of(),
                new InMemoryMessageStore(), new InMemoryDlq(), new InMemoryWorkQueue(rt.clock()), () -> 0L, answeringLater);
        deployments.startFollowing(rt.timer());

        rt.clock().advance(Deployments.FOLLOW_EVERY);   // the tick, on a thread of its own: it waits for the end of the marks
        until(() -> asked.get() && rt.timer().pending() == 1 && rt.timer().nextDelay().equals(deadline), "the tick waits, bounded");
        Thread.ofPlatform().name("store").start(marks::complete).join(Duration.ofSeconds(5));
        try {
            until(() -> rt.timer().pending() == 1 && rt.timer().nextDelay().equals(Deployments.FOLLOW_EVERY), "the tick ended and armed the next one");
        } catch (AssertionError stuck) {
            deployments = before;   // the stuck tick holds the deploy lock: the teardown closes the one already closed instead
            throw stuck;
        }
    }

    /** A second call of startFollowing while a refused tick waits for its retry starts no second chain of ticks. */
    @Test
    void aSecondStartFollowingStartsNoSecondChain() throws Exception {
        java.util.concurrent.atomic.AtomicBoolean refuse = new java.util.concurrent.atomic.AtomicBoolean(true);
        dev.rail8.api.Timer refusing = (delay, task) -> {
            if (delay.equals(Deployments.FOLLOW_EVERY) && refuse.getAndSet(false)) throw new IllegalStateException("the event loop's queue is full");
            return rt.timer().schedule(delay, task);
        };
        OnVirtualThread.call(() -> { deployments.close(); return null; });
        Map<String, String> e = Map.of("RAIL8_ENV", "dev", "RAIL8_NODE_ID", "node-1", "RAIL8_DATA_DIR", tmp.resolve("node-2").toString());
        Runtime runtime = new Runtime(rt.clock(), rt.timer(), rt.ids(), rt.blobs(), rt.hasher(), Map.of(Doors.SCHEME, doors));
        deployments = new Deployments(NodeConfig.from(e), runtime, Map.of(Doors.SCHEME, doors), rt.clock(), refusing, List.of(), List.of(),
                new InMemoryMessageStore(), new InMemoryDlq(), new InMemoryWorkQueue(rt.clock()), () -> 0L, new InMemoryDeploymentStore());
        deployments.startFollowing(rt.timer());
        assertEquals(Deployments.RETRY_FIRST, rt.timer().nextDelay(), "fixture: the tick was refused and its retry armed");

        deployments.startFollowing(rt.timer());
        rt.clock().advance(Deployments.RETRY_FIRST);
        assertEquals(1, rt.timer().pending(), "one tick armed, no second chain");
        assertEquals(Deployments.FOLLOW_EVERY, rt.timer().nextDelay());
    }
}
