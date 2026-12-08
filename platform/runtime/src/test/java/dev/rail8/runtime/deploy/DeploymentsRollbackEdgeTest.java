package dev.rail8.runtime.deploy;

import dev.rail8.api.Ack;
import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.Health;
import dev.rail8.api.Runtime;
import dev.rail8.api.Stage;
import dev.rail8.api.StepConfig;
import dev.rail8.api.StepFactory;
import dev.rail8.api.StepResources;
import dev.rail8.api.Timer;
import dev.rail8.core.dlq.InMemoryDlq;
import dev.rail8.core.record.InMemoryMessageStore;
import dev.rail8.runtime.deploy.DeployRefusedException.Kind;
import dev.rail8.runtime.node.NodeConfig;
import dev.rail8.runtime.node.OnVirtualThread;
import dev.rail8.testkit.FakeRuntime;
import io.vertx.core.Future;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static dev.rail8.runtime.deploy.DeploymentsRedeployTest.STOP_DEADLINE;
import static dev.rail8.runtime.deploy.DeploymentsRedeployTest.FIRST_TICKS;
import static dev.rail8.runtime.deploy.DeploymentsRedeployTest.firstTick;
import static dev.rail8.runtime.deploy.DeploymentsRedeployTest.assertResult;
import static dev.rail8.runtime.deploy.DeploymentsRedeployTest.byId;
import static dev.rail8.runtime.deploy.DeploymentsRedeployTest.changed;
import static dev.rail8.runtime.deploy.DeploymentsRedeployTest.consumerEvents;
import static dev.rail8.runtime.deploy.DeploymentsRedeployTest.reachedWhile;
import static dev.rail8.runtime.deploy.DeploymentsRedeployTest.shop;
import static dev.rail8.runtime.deploy.DeploymentsRedeployTest.syncFlows;
import static dev.rail8.runtime.deploy.DeploymentsRedeployTest.untilWhile;
import static dev.rail8.runtime.deploy.DeploymentsTest.joinRefused;
import static dev.rail8.runtime.deploy.DeploymentsTest.within;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * P1-09d2c, what {@link DeploymentsRollbackTest} leaves open (implementer): a FAILED flow the next version no longer has is
 * removed with nothing to stop; a flow phase A stopped whose kept directory no longer builds it is FAILED, its problem line naming
 * the file from the package root; a consumer stopped once its late start completed whose stop fails is a WARNING naming the flow;
 * a stop that throws while the rollback stops the failed version ends suppressed in the refusal, and the other flows are stopped
 * and run again all the same. Review round 1: an Error the component throws building a consumer in the rollback leaves that flow
 * FAILED (suppressed in the refusal), and the next deploy restarts it. Round 1b: the rollback's break-off is a problem line, and an
 * Error a step factory throws building a changed flow again in the rollback breaks it off the same way. Round 3: a delivery stop
 * that throws in phase A is a WARNING and the swap goes on.
 */
class DeploymentsRollbackEdgeTest {

    @TempDir Path tmp;
    Path data;
    GitRepos repos;
    /** The commit each deploy's label named, by its label. */
    final Map<String, String> commits = new HashMap<>();

    final FakeRuntime rt = FakeRuntime.create();
    final Doors doors = new Doors();
    final List<LogRecord> logged = new CopyOnWriteArrayList<>();
    /** Strongly held: JUL keeps loggers weakly, and a collected logger loses its handler. */
    final Logger rail8 = Logger.getLogger("dev.rail8");
    final Handler capture = new Handler() {
        @Override public void publish(LogRecord r) { logged.add(r); }
        @Override public void flush() {}
        @Override public void close() {}
    };
    TracingTimer timer;
    /** While set, cancelling a worker's poll tick throws an Error: the worker's stop() throws it. */
    volatile boolean tickCancelsThrow;
    /**
     * Armed, the next schedule of a worker's poll tick throws an Error ({@link #TICK_UNSCHEDULABLE}) and disarms: that worker's
     * start() throws it, the next worker's start schedules its tick (d2c r3, FIX-44).
     */
    final AtomicBoolean tickSchedulesThrow = new AtomicBoolean();
    static final String TICK_UNSCHEDULABLE = "the poll tick cannot be scheduled";
    /** The Error the tick hook threw last, and how many it threw: the witness that a worker's start() threw. */
    final AtomicReference<AssertionError> tickError = new AtomicReference<>();
    final AtomicInteger tickThrows = new AtomicInteger();
    /**
     * Armed, the next schedule of a delivery's stop deadline (a {@code Delivery} task after the node's stop deadline: a delivery
     * schedules it only while a message is in flight) throws {@link #DEADLINE_UNSCHEDULABLE} and disarms: that delivery's
     * stop(deadline) throws it (d2c r3).
     */
    final AtomicBoolean deadlineSchedulesThrow = new AtomicBoolean();
    static final String DEADLINE_UNSCHEDULABLE = "the delivery's stop deadline cannot be scheduled";
    /** The exception the deadline hook threw, null before: the witness that a delivery's stop(deadline) threw. */
    final AtomicReference<IllegalStateException> deadlineError = new AtomicReference<>();
    /** The directory (as text) each build of a {@code probe} step was made from, in order. */
    final List<String> probeBuilds = new CopyOnWriteArrayList<>();
    /** While set, a {@code probe} step built from a directory whose path contains it throws {@link #PROBE_ERROR} as an AssertionError. */
    volatile String probeThrowsBuildingFrom;
    static final String PROBE_ERROR = "the probe step cannot be built again";
    Deployments deployments;

    @BeforeEach
    void wire() {
        data = tmp.resolve("data");
        repos = new GitRepos(tmp.resolve("repos"));
        timer = new TracingTimer(rt.timer());
        Timer ticksMayThrow = (delay, task) -> {
            if (FIRST_TICKS.contains(delay) && tickSchedulesThrow.compareAndSet(true, false)) {   // a worker's start (B5)
                AssertionError unschedulable = new AssertionError(TICK_UNSCHEDULABLE);
                tickError.set(unschedulable);
                tickThrows.incrementAndGet();
                throw unschedulable;
            }
            if (delay.equals(STOP_DEADLINE) && TracingTimer.owner(task).equals("Delivery") && deadlineSchedulesThrow.compareAndSet(true, false)) {
                IllegalStateException unschedulable = new IllegalStateException(DEADLINE_UNSCHEDULABLE);
                deadlineError.set(unschedulable);
                throw unschedulable;
            }
            Timer.Cancellable scheduled = timer.schedule(delay, task);
            if (!FIRST_TICKS.contains(delay)) return scheduled;
            return () -> {
                if (tickCancelsThrow) throw new AssertionError("the poll tick cannot be cancelled");
                return scheduled.cancel();
            };
        };
        Map<String, String> env = new HashMap<>();
        env.put("RAIL8_ENV", "dev");
        env.put("RAIL8_INSTALLATION", "test");
        env.put("RAIL8_NODE_ID", "node-1");
        env.put("RAIL8_DATA_DIR", data.toString());
        env.put("RAIL8_BLOB_DURABLE_MAX", "4096");
        env.put("RAIL8_STOP_DEADLINE", STOP_DEADLINE.toString());
        Runtime runtime = new Runtime(rt.clock(), ticksMayThrow, rt.ids(), rt.blobs(), rt.hasher(), Map.of(Doors.SCHEME, doors));
        deployments = new Deployments(NodeConfig.from(repos.env(env)), runtime, Map.of(Doors.SCHEME, doors), rt.clock(), ticksMayThrow, List.of(new Probe()), List.of(),
                new InMemoryMessageStore(), new InMemoryDlq(), new CountingQueue(rt.clock()), () -> 0L);
        capture.setLevel(Level.ALL);
        rail8.addHandler(capture);
    }

    @AfterEach
    void release() {
        tickCancelsThrow = false;
        tickSchedulesThrow.set(false);
        deadlineSchedulesThrow.set(false);
        doors.releaseAll();
        rail8.removeHandler(capture);
    }

    Path packageDir(String sha256) {
        return data.resolve("packages").resolve("shop").resolve(sha256);
    }

    /** The commit the deploy labelled {@code label} deployed. */
    String commit(String label) {
        String id = commits.get(label);
        if (id == null) throw new AssertionError("fixture: no deploy labelled " + label);
        return id;
    }

    static String hex(String content) {
        return content.substring("sha256:".length());
    }

    DeployResult deploy(PackageDraft p, String label) throws Exception {
        return deploy(p.files(), label);
    }

    OnVirtualThread.Call<DeployResult> deploying(PackageDraft p, String label) {
        return deploying(p.files(), label);
    }

    /** Commits {@code files} to the repository {@code shop}, {@code label} naming the commit, and deploys it. */
    DeployResult deploy(Map<String, byte[]> files, String label) throws Exception {
        return OnVirtualThread.join(deploying(files, label));
    }

    OnVirtualThread.Call<DeployResult> deploying(Map<String, byte[]> files, String label) {
        String id = repos.commit("shop", files);
        commits.put(label, id);
        return OnVirtualThread.start(() -> deployments.deploy("shop", id, Deployments.ANY, TestActors.named("test")));
    }

    /** Waits until {@code call} ended, however (at most {@link OnVirtualThread#BOUND}); what it ended with is read afterwards. */
    static void ended(OnVirtualThread.Call<?> call, String what) throws Exception {
        try {
            call.outcome().handle((result, thrown) -> null).get(OnVirtualThread.BOUND.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException stillRunning) {
            fail(what + ": still running after " + OnVirtualThread.BOUND + ", at " + Arrays.toString(call.thread().getStackTrace()));
        }
    }

    static PackageDraft version(PackageDraft p, String version) {
        p.manifest().put("version", version);
        return p;
    }

    /** {@code p} with a {@code probe} step ahead of flow {@code id}'s steps. */
    static PackageDraft probed(PackageDraft p, String id) {
        p.flowDoc(id).put("steps", new JsonArray().add(new JsonObject().put("type", "probe").put("name", "probe")).addAll(PackageDraft.toPartner()));
        return p;
    }

    /** Step {@code probe}: passes the message on; records the directory it is built from, and throws an Error where the case says. */
    final class Probe implements StepFactory {
        @Override public String type() { return "probe"; }
        @Override public String configSchema() { return "{\"type\":\"object\"}"; }
        @Override public Stage create(StepConfig step, StepResources resources) {
            String from = resources.baseDir().toString();
            probeBuilds.add(from);
            String throwsFrom = probeThrowsBuildingFrom;
            if (throwsFrom != null && from.contains(throwsFrom)) throw new AssertionError(PROBE_ERROR);
            return (e, rest) -> rest.apply(e);
        }
    }

    /**
     * v1 runs a; its yaml is deleted from v1's kept directory; v2 changes a, whose start fails. The refusal reads no kept
     * directory and builds nothing again: a's way in opens again over v1's delivery, a is listed under its v1 record, RUNNING, and
     * serves; v1's producer of a, open throughout, sends it.
     */
    @Test
    void aRefusalReadsNoKeptDirectory() throws Exception {
        String sha1 = hex(deploy(syncFlows("a"), "r1").pkg().content());
        List<DeployedFlow> before = deployments.flows();
        List<Doors.Out> running = doors.openProducers();
        Files.delete(packageDir(sha1).resolve("flows/a.yaml"));
        doors.failStartOf("shop/a", "address in use");

        DeployRefusedException refused = joinRefused(deploying(version(changed(syncFlows("a"), "a", "v2"), "2.0.0"), "r2"), "v2, whose a does not start");

        assertEquals(Kind.FAILED, refused.kind(), refused.error() + " " + refused.problems());
        assertEquals("version 2.0.0 did not start; 1.0.0 runs again", refused.error());
        assertEquals(before, deployments.flows(), "a is listed under its v1 record, RUNNING");
        Envelope e = rt.ingress("shop/a", Headers.empty(), Buffer.buffer("<order/>"));
        assertInstanceOf(Ack.Reply.class, within(doors.door("shop/a").deliver(e), "a's answer"), "a serves");
        assertTrue(running.contains(producerOf(e)), "v1's producer of a sends it: " + doors.producers());
        DeploymentsTest.until(() -> doors.openProducers().equals(running), "only v1's producers are open: " + doors.producers());
    }

    /**
     * A first deploy whose only consumer start never completes is FAILED at the node's stop deadline; when that start then
     * succeeds, the consumer is stopped, and a stop that fails then is a WARNING naming the flow.
     */
    @Test
    void aLateStartWhoseStopFailsIsAWarning() throws Exception {
        Doors.Gate stuck = doors.holdStartOf("shop/b");
        OnVirtualThread.Call<DeployResult> d = deploying(syncFlows("b"), "r1");
        reachedWhile(d, stuck.reached(), "the deploy calls b's start");
        // the fake timer's own count: TracingTimer lists a task a moment before the fake timer holds it
        untilWhile(d, () -> rt.timer().pending() == 1, "b's start is bounded on the node's timer: " + timer.all());
        assertEquals(STOP_DEADLINE, rt.timer().nextDelay(), "by the node's stop deadline");
        rt.clock().advance(STOP_DEADLINE);
        assertEquals(Kind.FAILED, joinRefused(d, "b's start that never completes").kind());
        doors.failStop("shop/b", "socket stuck");

        stuck.release();

        DeploymentsTest.until(() -> logged.stream().anyMatch(r -> r.getLevel() == Level.WARNING && DeploymentsProducersTest.texts(r).stream()
                .anyMatch(t -> t.contains("shop/b") && t.contains("late start"))), "a WARNING names b, whose late stop failed: " + logged);
        assertTrue(stuck.door().last("stop") > stuck.door().first("started"), "b was stopped after its late start: " + stuck.door().history());
    }

    /**
     * v1 runs orders, audit (at-least-once) and ping; v2 changes orders and audit. v2's audit starts (its worker's tick scheduled),
     * then v2's orders does not start, and the refusal's stop of v2's audit throws an Error (its tick cannot be cancelled). The
     * refusal is FAILED with that Error suppressed; v2's orders is stopped all the same, and v1's orders and audit run again.
     */
    @Test
    void anErrorAStopThrowsInARefusalIsSuppressedInIt() throws Exception {
        deploy(shop(), "r1");
        Doors.Gate ordersStart = doors.holdStartOf("shop/orders");
        OnVirtualThread.Call<DeployResult> d = deploying(version(changed(changed(shop(), "audit", "v2"), "orders", "v2"), "2.0.0"), "r2");
        reachedWhile(d, ordersStart.reached(), "phase B calls v2 orders' start");
        Doors.Door auditV2 = doors.door("shop/audit");
        untilWhile(d, () -> auditV2.started() && timer.live().stream().filter(t -> t.delay().equals(firstTick("shop/audit"))).count() == 2,
                "v2's audit and its worker started, v1's worker ticks on: " + timer.all());
        tickCancelsThrow = true;

        ordersStart.fail("address in use");
        DeployRefusedException refused = joinRefused(d, "v2, whose orders does not start");
        tickCancelsThrow = false;

        assertEquals(Kind.FAILED, refused.kind(), refused.error());
        assertEquals("version 2.0.0 did not start; 1.0.0 runs again", refused.error(), "no flow is FAILED");
        assertTrue(Arrays.stream(refused.getSuppressed()).anyMatch(e -> e instanceof AssertionError && "the poll tick cannot be cancelled".equals(e.getMessage())),
                "the Error is added to the refusal: " + Arrays.toString(refused.getSuppressed()));
        assertTrue(ordersStart.door().stopped() && auditV2.stopped(), "v2's orders and audit are stopped all the same");
        for (String flow : List.of("shop/orders", "shop/audit")) {
            Doors.Door again = doors.door(flow);
            assertTrue(again.started() && !again.stopped(), flow + " runs again: " + again.history());
        }
        assertFalse(deployments.flows().stream().anyMatch(f -> f.state() == DeployedFlow.State.FAILED), "every flow runs: " + deployments.flows());
    }

    /**
     * v1 runs a and b; v2 changes b, whose start fails. The refusal opens b's way in again, and the component throws an Error (not
     * a RuntimeException) building its consumer at the first attempt: b is RESTARTING under its v1 record — never FAILED — and the
     * refusal names no FAILED flow, a problem line saying b's consumer is tried again with the Error's reason. A second later b's
     * consumer is built and serves; v1's archive deployed again changes nothing, and close then stops every consumer the node
     * built exactly once and closes every producer once.
     */
    @Test
    void anErrorBuildingAConsumerAtTheReopeningLeavesTheFlowRestarting() throws Exception {
        Map<String, byte[]> pkg1 = syncFlows("a", "b").files();
        deploy(pkg1, "r1");
        Map<String, DeployedFlow> v1 = byId(deployments.flows());
        Doors.Door aDoor = doors.door("shop/a");
        doors.failStartOf("shop/b", "address in use");   // v2's b
        String unbuildable = "b's consumer cannot be built again";
        AtomicInteger bBuilds = new AtomicInteger();
        doors.onConsumer(cfg -> {
            if ("shop/b".equals(cfg.options().get("flow")) && bBuilds.incrementAndGet() == 2) throw new AssertionError(unbuildable);   // the reopening's b
        });

        DeployRefusedException refused = joinRefused(deploying(version(changed(syncFlows("a", "b"), "b", "v2"), "2.0.0"), "r2"),
                "v2, whose b does not start and whose consumer cannot be built at the reopening");

        assertEquals(2, bBuilds.get(), "fixture: v2 built b's consumer, then the reopening tried once");
        assertEquals(Kind.FAILED, refused.kind(), refused.error() + " " + refused.problems());
        assertEquals("version 2.0.0 did not start; 1.0.0 runs again", refused.error());
        assertTrue(refused.problems().stream().anyMatch(l -> l.contains("shop/b") && l.contains(unbuildable) && l.contains("its consumer is tried again")),
                "a problem line says b's consumer is tried again, with the Error's reason: " + refused.problems());
        Map<String, DeployedFlow> after = byId(deployments.flows());
        assertEquals(DeployedFlow.State.RESTARTING, after.get("shop/b").state(), "b is RESTARTING: " + after.get("shop/b"));
        assertEquals(v1.get("shop/a"), after.get("shop/a"), "a runs on as it was");

        rt.clock().advance(Duration.ofSeconds(1));
        DeploymentsTest.until(() -> deployments.restarting().isEmpty(), "b's consumer is built and runs: " + doors.events());

        assertEquals(v1, byId(deployments.flows()), "every flow is listed as before v2");
        Doors.Door bAgain = doors.door("shop/b");
        assertInstanceOf(Ack.Reply.class, within(bAgain.deliver(rt.ingress("shop/b", Headers.empty(), Buffer.buffer("<order/>"))), "b's answer"), "b serves");
        int mark = doors.events().size();
        assertResult(List.of(), List.of(), List.of(), deploy(pkg1, "r3"));
        assertEquals(List.of(), consumerEvents(doors.events().subList(mark, doors.events().size())), "v1 again builds, stops and starts nothing");
        assertTrue(aDoor == doors.door("shop/a") && !aDoor.stopped(), "a's consumer runs on, untouched: " + aDoor.history());
        closeNode();
        for (Doors.Door x : doors.doors()) assertEquals(1, x.stops(), x + " is stopped once: " + x.history());
        DeploymentsTest.until(() -> doors.openProducers().isEmpty(), "every producer is closed: " + doors.producers());
        assertEquals(List.of(), doors.producersClosedTwice(), "each producer is closed once: " + doors.producers());
    }

    /**
     * v1 runs a and b, b with a {@code probe} step; v2 changes b, whose start fails. The refusal builds no step again: b's probe
     * was built by v1 from its directory and by v2 from its own, once each, and never from v1's directory again (a build from there
     * would throw). b and a run on as listed before v2; close then stops every consumer once and closes every producer once.
     */
    @Test
    void aRefusalBuildsNoStepAgain() throws Exception {
        String sha1 = hex(deploy(probed(syncFlows("a", "b"), "b"), "r1").pkg().content());
        Map<String, DeployedFlow> v1 = byId(deployments.flows());
        Doors.Door aDoor = doors.door("shop/a");
        doors.failStartOf("shop/b", "address in use");   // v2's b
        probeThrowsBuildingFrom = sha1;   // a build of b from v1's directory again would throw

        DeployRefusedException refused = joinRefused(deploying(probed(version(changed(syncFlows("a", "b"), "b", "v2"), "2.0.0"), "b"), "r2"),
                "v2, whose b does not start");

        assertEquals(List.of(true, false), probeBuilds.stream().map(dir -> dir.contains(sha1)).toList(),
                "b's probe was built by v1 from its directory and by v2 from its own, once each, and not again: " + probeBuilds);
        assertEquals(Kind.FAILED, refused.kind(), refused.error() + " " + refused.problems());
        assertEquals("version 2.0.0 did not start; 1.0.0 runs again", refused.error());
        assertEquals(v1, byId(deployments.flows()), "a and b are listed as before v2");
        assertTrue(aDoor == doors.door("shop/a") && !aDoor.stopped(), "a's consumer runs on, untouched: " + aDoor.history());
        assertInstanceOf(Ack.Reply.class, within(doors.door("shop/b").deliver(rt.ingress("shop/b", Headers.empty(), Buffer.buffer("<order/>"))), "b's answer"),
                "b serves with v1's build");
        closeNode();
        for (Doors.Door x : doors.doors()) assertEquals(1, x.stops(), x + " is stopped once: " + x.history());
        DeploymentsTest.until(() -> doors.openProducers().isEmpty(), "every producer is closed: " + doors.producers());
        assertEquals(List.of(), doors.producersClosedTwice(), "each producer is closed once: " + doors.producers());
    }

    // --- d2c r3 (D-063 "Listing", FIX-44): a worker start that throws is its flow's failed start

    /** {@code shop} 1.0.0: {@code a} (at-least-once: a worker, whose start schedules its poll tick) and {@code u} (sync), each from its own in endpoint to {@code partner}. */
    static PackageDraft queuedAndSync() {
        return PackageDraft.of("shop", "1.0.0").endpoint("partner", "out", new JsonObject().put("url", "rec://partner"))
                .endpoint("a-in", "in", new JsonObject().put("path", "/a")).flow("a", "1.0.0", "at-least-once", "a-in", 1024, PackageDraft.toPartner())
                .endpoint("u-in", "in", new JsonObject().put("path", "/u")).flow("u", "1.0.0", "sync", "u-in", 1024, PackageDraft.toPartner());
    }

    /**
     * The live poll ticks of workers: one per worker that started and has not stopped. B5: a started worker's tick is due at its
     * flow's first tick; no case counting them moves the clock past one, so none has a later tick yet.
     */
    long liveTicks() {
        return timer.live().stream().filter(t -> FIRST_TICKS.contains(t.delay()) && t.owner().equals("FlowWorker")).count();
    }

    /** The doors built for {@code flow}, in build order. */
    List<Doors.Door> doorsOf(String flow) {
        return doors.doors().stream().filter(x -> x.flow().equals(flow)).toList();
    }

    void closeNode() throws Exception {
        OnVirtualThread.call(() -> {
            deployments.close();
            return null;
        });
    }

    /**
     * v1 runs a (at-least-once) and u (sync); v2 (2.0.0) changes a. The install starts v2's a: its consumer starts, then its
     * worker's start throws an Error (its poll tick cannot be scheduled, armed for v2's a only) — that is a's failed start, never a
     * Throwable lost in a listener. The deploy is refused (500) "version 2.0.0 did not start; 1.0.0 runs again", a problem line
     * naming shop/a and the Error's message. The listing is the one before v2 — a RUNNING under its v1 record, u untouched — and a
     * runs again with nothing built again: a fresh consumer of it runs over v1's delivery, and v1's worker, which never stopped,
     * ticks. v2's a is stopped once and every producer v2 built is closed once; v1's producers stay open. {@code then close}: close stops every consumer once. {@code then v1 again}: v1's archive
     * deployed again changes nothing — nothing added, swapped or removed, nothing built, stopped or started.
     */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"then close", "then v1 again"})
    void aWorkerStartThatThrowsIsAFailedStartAndNothingIsBuiltAgain(String then) throws Exception {
        Map<String, byte[]> pkg1 = queuedAndSync().files();
        deploy(pkg1, "r1");
        List<DeployedFlow> flowsBefore = deployments.flows();
        List<DeployedPackage> packagesBefore = deployments.packages();
        Doors.Door aV1 = doors.door("shop/a");
        Doors.Door uDoor = doors.door("shop/u");
        assertEquals(1, liveTicks(), "fixture: v1's a worker ticks: " + timer.all());
        int producersBefore = doors.producers().size();
        List<Doors.Out> running = doors.openProducers();
        AtomicInteger v2Built = new AtomicInteger(-1);   // the producers built once v2 builds a's consumer: v2's flows are built by then, the rollback's not yet
        AtomicInteger aConsumers = new AtomicInteger();
        doors.onConsumer(cfg -> {
            if ("shop/a".equals(cfg.options().get("flow")) && aConsumers.incrementAndGet() == 1) v2Built.set(doors.producers().size());
        });
        tickSchedulesThrow.set(true);   // v2's a: the first worker start from here on

        DeployRefusedException refused = joinRefused(deploying(version(changed(queuedAndSync(), "a", "v2"), "2.0.0"), "r2"),
                "v2, whose a's worker start throws");

        assertEquals(1, tickThrows.get(), "fixture: starting v2's a's worker threw the Error once: " + tickError.get());
        List<Doors.Door> aDoors = doorsOf("shop/a");
        assertEquals(3, aDoors.size(), "fixture: a's consumer was built by v1, v2 and the reopening: " + doors.events());
        Doors.Door aV2 = aDoors.get(1);
        Doors.Door aAgain = aDoors.get(2);
        assertTrue(aV2.started(), "fixture: v2's a consumer started before its worker's start threw: " + aV2.history());
        assertEquals(Kind.FAILED, refused.kind(), refused.error() + " " + refused.problems());
        assertEquals("version 2.0.0 did not start; 1.0.0 runs again", refused.error(), "a runs again: no flow is FAILED");
        assertTrue(refused.problems().stream().anyMatch(l -> l.contains("shop/a") && l.contains(TICK_UNSCHEDULABLE)),
                "a problem line names a and the Error's message: " + refused.problems());
        assertEquals(flowsBefore, deployments.flows(), "the listing is the one before v2: a RUNNING under its v1 record and hash, u as it was");
        assertEquals(packagesBefore, deployments.packages(), "the package record is v1's");
        assertTrue(aAgain.started() && !aAgain.stopped(), "the reopening's consumer of a runs: " + aAgain.history());
        assertEquals(1, liveTicks(), "v1's worker of a ticks, and no other worker of a: " + timer.all());
        assertEquals(1, aV2.stops(), "v2's a is stopped once: " + aV2.history());
        assertEquals(1, aV1.stops(), "the install closed v1's a's way in once: " + aV1.history());
        assertTrue(uDoor == doors.door("shop/u") && !uDoor.stopped(), "u's consumer runs on, untouched: " + uDoor.history());
        List<Doors.Out> v2Producers = doors.producers().stream().filter(o -> o.ordinal() > producersBefore && o.ordinal() <= v2Built.get()).toList();
        assertFalse(v2Producers.isEmpty(), "fixture: v2's build opened producers (v2 built them by producer #" + v2Built.get() + "): " + doors.producers());
        DeploymentsTest.until(() -> v2Producers.stream().allMatch(o -> o.closes() > 0), "every producer v2 built is closed: " + v2Producers);
        assertEquals(List.of(), doors.producersClosedTwice(), "each producer is closed once: " + doors.producers());
        assertEquals(List.of(), doors.producers().stream().filter(o -> o.ordinal() > v2Built.get()).toList(), "nothing is built again: " + doors.producers());
        assertTrue(running.stream().allMatch(o -> o.closes() == 0), "the producers that ran before v2 stay open: " + running);
        int mark = doors.events().size();

        if (then.equals("then close")) {
            closeNode();
            for (Doors.Door x : doors.doors()) assertEquals(1, x.stops(), x + " is stopped once: " + x.history());
            DeploymentsTest.until(() -> doors.openProducers().isEmpty(), "every producer is closed: " + doors.producers());
            assertEquals(List.of(), doors.producersClosedTwice(), "each producer is closed once: " + doors.producers());
        } else {
            DeployResult r = deploy(pkg1, "r3");
            assertResult(List.of(), List.of(), List.of(), r);
            assertEquals(List.of(), consumerEvents(doors.events().subList(mark, doors.events().size())), "nothing is built, stopped or started");
            assertEquals(flowsBefore, deployments.flows(), "every flow runs on as it was: a under its v1 record");
            assertTrue(aAgain == doors.door("shop/a") && !aAgain.stopped(), "a's consumer runs on, untouched: " + aAgain.history());
            assertEquals(1, liveTicks(), "a's worker ticks: " + timer.all());
        }
    }

    /**
     * v1 runs a (at-least-once) and u (sync); v2 (2.0.0) changes a, whose consumer does not start (its worker is not started:
     * no tick is scheduled). The refusal starts no worker again: v1's worker of a never stopped and ticks on, and a worker start
     * armed to throw from here on is never made. a is listed under its v1 record, RUNNING, u runs on as it was, the package record
     * is v1's. {@code then close}: close stops a's reopened consumer and u's. {@code then v1 again}: v1's archive deployed again
     * builds, stops and starts nothing, and a serves.
     */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"then close", "then v1 again"})
    void aRefusalStartsNoWorkerAgain(String then) throws Exception {
        Map<String, byte[]> pkg1 = queuedAndSync().files();
        deploy(pkg1, "r1");
        Map<String, DeployedFlow> v1 = byId(deployments.flows());
        List<DeployedPackage> packagesBefore = deployments.packages();
        Doors.Door uDoor = doors.door("shop/u");
        doors.failStartOf("shop/a", "address in use");   // v2's a: its worker is not started
        tickSchedulesThrow.set(true);                     // the first worker start from here on

        DeployRefusedException refused = joinRefused(deploying(version(changed(queuedAndSync(), "a", "v2"), "2.0.0"), "r2"),
                "v2, whose a does not start");

        assertEquals(0, tickThrows.get(), "no worker was started: " + tickError.get());
        assertEquals(Kind.FAILED, refused.kind(), refused.error() + " " + refused.problems());
        assertEquals("version 2.0.0 did not start; 1.0.0 runs again", refused.error());
        assertEquals(v1, byId(deployments.flows()), "a and u are listed as before v2");
        assertEquals(packagesBefore, deployments.packages(), "the package record is v1's");
        assertEquals(1, liveTicks(), "v1's worker of a ticks on: " + timer.all());
        assertTrue(uDoor == doors.door("shop/u") && !uDoor.stopped(), "u's consumer runs on, untouched: " + uDoor.history());
        Doors.Door aAgain = doors.door("shop/a");
        assertTrue(aAgain.started() && !aAgain.stopped(), "a's way in is open again: " + aAgain.history());
        int mark = doors.events().size();

        if (then.equals("then close")) {
            closeNode();
            assertEquals(Set.of("stop shop/a", "stop shop/u"), Set.copyOf(consumerEvents(doors.events().subList(mark, doors.events().size()))),
                    "close stops a's reopened consumer and u's");
            for (Doors.Door x : doors.doors()) assertEquals(1, x.stops(), x + " is stopped once: " + x.history());
            DeploymentsTest.until(() -> doors.openProducers().isEmpty(), "every producer is closed: " + doors.producers());
            assertEquals(List.of(), doors.producersClosedTwice(), "each producer is closed once: " + doors.producers());
        } else {
            tickSchedulesThrow.set(false);
            assertResult(List.of(), List.of(), List.of(), deploy(pkg1, "r3"));
            assertEquals(List.of(), consumerEvents(doors.events().subList(mark, doors.events().size())), "nothing is built, stopped or started");
            Ack accepted = within(aAgain.deliver(rt.ingress("shop/a", Headers.empty(), Buffer.buffer("<order/>"))), "a's answer");
            assertInstanceOf(Ack.Accepted.class, accepted, "a serves");
        }
    }

    /**
     * v1 runs a, r and u (sync); a message to a is in flight, its send to the partner held. v2 (2.0.0) changes a and removes r.
     * The install closes a's and r's ways in, a's within the stop deadline, as its message is still in flight; v2's a starts and
     * opens. The retire stops a and r: a's delivery's stop throws (the node's timer cannot schedule its stop deadline). The retire
     * never throws: a's stop is a WARNING naming a and carrying that exception, it counts as settled, and it keeps r from nothing
     * — r is stopped and closed all the same, and the deploy answers (a swapped, r removed). The listing is
     * v2's — a RUNNING under its 2.0.0 record, u as it was — and the producer of the message still in flight is not closed under
     * it. Each door is stopped at most once (v1's a and r once, u and v2's a not), v2's a serves, and close then stops v2's a and
     * u once each: every door is stopped exactly once.
     */
    @Test
    void aDeliveryStopThatThrowsInTheRetireIsAWarningAndTheDeployGoesOn() throws Exception {
        deploy(syncFlows("a", "r", "u"), "r1");
        Map<String, DeployedFlow> v1 = byId(deployments.flows());
        Doors.Door aV1 = doors.door("shop/a");
        Doors.Door rV1 = doors.door("shop/r");
        Doors.Door uDoor = doors.door("shop/u");
        Envelope toR = rt.ingress("shop/r", Headers.empty(), Buffer.buffer("<order/>"));
        assertInstanceOf(Ack.Reply.class, within(rV1.deliver(toR), "r's answer"), "fixture: r serves");
        Doors.Out rOut = producerOf(toR);
        int sent = doors.partner().sent().size();
        CountDownLatch held = doors.partner().holdNext(1);
        try {
            Envelope toA = rt.ingress("shop/a", Headers.empty(), Buffer.buffer("<order/>"));
            Future<Ack> inFlight = aV1.deliver(toA);
            doors.partner().awaitSent(sent + 1);
            Doors.Out aOut = producerOf(toA);
            assertNotSame(rOut, aOut, "fixture: a and r each own their producer of the partner: " + doors.producers());
            deadlineSchedulesThrow.set(true);

            OnVirtualThread.Call<DeployResult> d = deploying(version(changed(syncFlows("a", "u"), "a", "v2"), "2.0.0"), "r2");
            // the close stops both ways in, each bounded by the stop deadline, and waits: a's stop drains its message in flight
            untilWhile(d, () -> aV1.stopped() && rV1.stopped() && d.thread().getState() == Thread.State.WAITING,
                    "the install closes v1's a's way in, which waits for its message in flight within the stop deadline: " + timer.all());
            rt.clock().advance(STOP_DEADLINE);
            ended(d, "the deploy of v2, whose stop of v1's a throws in its retire");

            IllegalStateException thrown = deadlineError.get();
            assertTrue(thrown != null && !deadlineSchedulesThrow.get(), "fixture: stopping v1's a scheduled its delivery's stop deadline, and the timer threw");
            assertFalse(inFlight.isComplete(), "fixture: a's message is still in flight: " + inFlight);
            assertFalse(d.outcome().isCompletedExceptionally(), "the deploy answers, the retire never throws: " + DeploymentsRedeployTest.ended(d));
            DeployResult r = d.outcome().getNow(null);
            assertResult(List.of(), List.of("shop/a"), List.of("shop/r"), r);
            assertTrue(logged.stream().anyMatch(l -> l.getLevel() == Level.WARNING && l.getThrown() == thrown && DeploymentsProducersTest.texts(l).stream()
                    .anyMatch(t -> t.contains("shop/a") && t.contains("did not stop cleanly"))), "a WARNING names a, carrying the exception its stop threw: " + logged);

            assertEquals(1, aV1.stops(), "v1's a is stopped once: " + aV1.history());
            assertEquals(1, rV1.stops(), "r is stopped once, a's stop that threw notwithstanding: " + rV1.history());
            assertEquals(1, rOut.closes(), "r's producer is closed once its stop settled: " + rOut);
            assertEquals(0, aOut.closes(), "the producer of a's message still in flight is not closed under it: " + aOut);
            assertTrue(uDoor == doors.door("shop/u") && !uDoor.stopped(), "u's consumer runs on, untouched: " + uDoor.history());
            List<Doors.Door> aDoors = doorsOf("shop/a");
            assertEquals(2, aDoors.size(), "fixture: a's consumer was built by v1 and v2: " + doors.events());
            Doors.Door aV2 = aDoors.get(1);
            assertTrue(aV2.started() && !aV2.stopped(), "the install started v2's a: " + aV2.history());

            Map<String, DeployedFlow> after = byId(deployments.flows());
            assertEquals(List.of("shop/a", "shop/u"), List.copyOf(after.keySet()), "a and u are listed, r is not: " + after);
            DeployedFlow a = after.get("shop/a");
            assertEquals(DeployedFlow.State.RUNNING, a.state(), "a runs: " + a);
            assertEquals("2.0.0", a.packageVersion(), "a is listed under its v2 record: " + a);
            assertNotEquals(v1.get("shop/a").hash(), a.hash(), "a is listed with v2's hash: " + a);
            assertEquals(v1.get("shop/u"), after.get("shop/u"), "u is listed as it was");
            assertEquals(List.of(r.pkg()), deployments.packages(), "the package record is v2's");
            assertEquals("2.0.0", r.pkg().version());
            assertInstanceOf(Ack.Reply.class, within(aV2.deliver(rt.ingress("shop/a", Headers.empty(), Buffer.buffer("<order/>"))), "v2 a's answer"),
                    "v2's a serves");

            closeNode();
            assertTrue(aV2.stopped() && uDoor.stopped(), "close stops v2's a and u");
            for (Doors.Door x : doors.doors()) assertEquals(1, x.stops(), x + " is stopped exactly once: " + x.history());
        } finally {
            held.countDown();
        }
    }

    /** The producer {@code e} was sent through; fails the case when none was. */
    Doors.Out producerOf(Envelope e) {
        return doors.producers().stream().filter(o -> o.sentIds().contains(e.id())).findFirst()
                .orElseGet(() -> fail("message " + e.id() + " reached no producer: " + doors.producers()));
    }
}
