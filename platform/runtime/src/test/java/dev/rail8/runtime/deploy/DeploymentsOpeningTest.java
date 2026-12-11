package dev.rail8.runtime.deploy;

import dev.rail8.api.Ack;
import dev.rail8.api.Component;
import dev.rail8.api.Consumer;
import dev.rail8.api.Envelope;
import dev.rail8.api.NackException;
import dev.rail8.api.settings.Forms;
import dev.rail8.api.Headers;
import dev.rail8.api.Health;
import dev.rail8.api.Inbound;
import dev.rail8.api.Outbound;
import dev.rail8.api.Producer;
import dev.rail8.api.Refused;
import dev.rail8.api.Runtime;
import dev.rail8.api.Timer;
import dev.rail8.core.dlq.InMemoryDlq;
import dev.rail8.core.flow.SequentialIntake;
import dev.rail8.core.flow.Workers;
import dev.rail8.core.node.Inputs;
import dev.rail8.core.record.InMemoryMessageStore;
import dev.rail8.core.record.Snapshot;
import dev.rail8.runtime.deploy.DeployRefusedException.Kind;
import dev.rail8.runtime.node.NodeConfig;
import dev.rail8.runtime.node.OnVirtualThread;
import dev.rail8.runtime.refusal.RefusalCode;
import dev.rail8.runtime.secret.MemorySecretStores;
import dev.rail8.runtime.secret.SecretStore;
import dev.rail8.testkit.FakeRuntime;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.RecordComponent;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static dev.rail8.runtime.deploy.DeploymentsRedeployTest.FIRST_TICKS;
import static dev.rail8.runtime.deploy.DeploymentsRedeployTest.changed;
import static dev.rail8.runtime.deploy.DeploymentsRedeployTest.reachedWhile;
import static dev.rail8.runtime.deploy.DeploymentsRedeployTest.syncFlows;
import static dev.rail8.runtime.deploy.DeploymentsRedeployTest.untilWhile;
import static dev.rail8.runtime.deploy.DeploymentsTest.joinRefused;
import static dev.rail8.runtime.deploy.DeploymentsTest.until;
import static dev.rail8.runtime.deploy.DeploymentsTest.within;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * No flow an install brings takes a message before the install knows its record is written. The install closes the ways in of
 * the flows it replaces, starts the new ones shut — their entries refuse {@code busy} before any byte of a body is read, their
 * workers claim nothing — writes the record, and only then opens them, publishes the listing and retires what it replaced. A
 * refusal before or at the commit, and a lost answer, open nothing prepared: the old ways in open again through fresh consumers
 * over the old flows' own deliveries, and nothing of the old version is built again.
 *
 * <p>Fixtures as in {@link DeploymentsRecordTest}: {@link Doors} at the SPI boundary, its partner as the target, the package
 * committed to a {@link GitRepos} repository and {@link Ledger} as the record store, on a fake clock.
 */
class DeploymentsOpeningTest {

    static final String NODE = "node-1";
    static final Duration STOP_DEADLINE = Duration.ofSeconds(37);

    @TempDir Path tmp;

    final FakeRuntime rt = FakeRuntime.create().withClockAt(Instant.parse("2026-10-27T09:30:00Z"));
    final Doors doors = new Doors();
    final CountingQueue queue = new CountingQueue(rt.clock());
    final Ledger records = new Ledger(line -> {});
    /** The pool's message store, which every node of a case shares. */
    final InMemoryMessageStore messages = new InMemoryMessageStore();
    /** While above zero, the schedule of a worker's first tick throws and counts it down: that worker's start throws. */
    final AtomicInteger firstTickThrows = new AtomicInteger();
    GitRepos repos;
    /** The secret store of the node under test, holding {@value #TOKEN_NAME} as {@code t-1}. */
    SecretStore secrets;
    Deployments deployments;
    /** The node's inputs, or null for its own ({@link OneNodeInputs}). */
    Inputs inputs;

    @AfterEach
    void releaseWhatACaseHeld() {
        doors.releaseAll();
        records.releaseAll();
    }

    /** The node under test, its components {@code doors} under its scheme, or {@code component} in its place. */
    Deployments node(Component component) {
        return node(component, "data");
    }

    /**
     * As {@link #node(Component)}, with its data directory {@code data}: a second node over the same repositories and records. Its
     * timer throws at the schedule of a worker's first tick while {@link #firstTickThrows} is above zero.
     */
    Deployments node(Component component, String data) {
        if (repos == null) repos = new GitRepos(tmp.resolve("repos"));
        Map<String, String> env = new HashMap<>(DeploymentsSecretStoreTest.KEY);
        env.put("RAIL8_ENV", "dev");
        env.put("RAIL8_INSTALLATION", "test");
        env.put("RAIL8_NODE_ID", NODE);
        env.put("RAIL8_DATA_DIR", tmp.resolve(data).toString());
        env.put("RAIL8_STOP_DEADLINE", STOP_DEADLINE.toString());
        env.put("RAIL8_RETRIES_INTERVAL", "PT1S");   // a failed send is due again a second later
        env.put("RAIL8_MAX_PACKAGE_BYTES", Long.toString(2L * 1024 * 1024));
        Timer timer = (delay, task) -> {
            if (FIRST_TICKS.contains(delay) && firstTickThrows.getAndUpdate(n -> Math.max(0, n - 1)) > 0) throw new AssertionError("the first tick cannot be scheduled");
            return rt.timer().schedule(delay, task);
        };
        secrets = new MemorySecretStores().start(NODE, env, rt.clock(), rt.timer());
        MemorySecretStores.createValue(secrets, TOKEN_NAME, "t-1");
        NodeConfig config = NodeConfig.from(repos.env(env));
        config = config.withSecrets(config.secrets().withStore(secrets));
        Runtime runtime = new Runtime(rt.clock(), timer, rt.ids(), rt.blobs(), rt.hasher(), Map.of(Doors.SCHEME, component));
        deployments = inputs == null
                ? new Deployments(config, runtime, Map.of(Doors.SCHEME, component), rt.clock(), timer, List.of(), List.of(), messages, new InMemoryDlq(),
                        queue, () -> 0L, records)
                : new Deployments(config, runtime, Map.of(Doors.SCHEME, component), rt.clock(), timer, List.of(), List.of(), messages, new InMemoryDlq(),
                        queue, () -> 0L, records, new SequentialIntake(messages, queue, new Workers(), NODE), inputs);
        return deployments;
    }

    Deployments node() {
        return node(doors);
    }

    /** {@code shop} at {@code version} with these flows (id → delivery mode), each from its own in endpoint to the partner. */
    static PackageDraft shop(String version, Map<String, String> modes) {
        PackageDraft p = DeploymentsTest.flows("shop", modes);
        p.manifest().put("version", version);
        return p;
    }

    static PackageDraft sync(String version) {
        PackageDraft p = syncFlows("a", "b");
        p.manifest().put("version", version);
        return p;
    }

    OnVirtualThread.Call<DeployResult> deploying(PackageDraft p) {
        String commit = repos.commit(p);
        return OnVirtualThread.start(() -> deployments.deploy("shop", commit, Deployments.ANY, TestActors.named("ops")));
    }

    DeployResult deploy(PackageDraft p) throws Exception {
        return OnVirtualThread.join(deploying(p));
    }

    static void parked(OnVirtualThread.Call<?> d, String what) {
        untilWhile(d, () -> d.thread().getState() == Thread.State.WAITING || d.thread().getState() == Thread.State.TIMED_WAITING, what);
    }

    Envelope order(String flow) {
        return rt.ingress(flow, Headers.empty(), Buffer.buffer("<order/>"));
    }

    /** What {@code door} answers a message: its ack, or the failure its handler answered. */
    Future<Ack> answer(Doors.Door door) {
        Future<Ack> answer = door.deliver(order(door.flow()));
        until(answer::isComplete, "the answer of " + door);
        return answer;
    }

    /** That {@code door} refuses a message {@code busy}, with a second to wait, and handed nothing to its flow. */
    void busy(Doors.Door door, String what) {
        Future<Ack> answer = answer(door);
        Refused refused = assertInstanceOf(Refused.class, answer.cause(), what + ": refused, answered " + answer);
        assertEquals(Refused.Reason.BUSY, refused.reason(), what);
        assertEquals(java.util.Optional.of(Duration.ofSeconds(1)), refused.retryAfter(), what + ": try again in a second");
    }

    /** The doors of {@code flow} that started and were not stopped since. */
    List<Doors.Door> live(String flow) {
        return doors.doors().stream().filter(d -> d.flow().equals(flow) && d.started() && !d.stopped()).toList();
    }

    Doors.Door last(String flow) {
        List<Doors.Door> of = doors.doors().stream().filter(d -> d.flow().equals(flow)).toList();
        return of.getLast();
    }

    int sent() {
        return doors.partner().sent().size();
    }

    @Test
    void aFirstDeployTakesNothingUntilItsRecordIsWrittenThenServes() throws Exception {
        node();
        Ledger.Hold save = records.holdNextSave();
        OnVirtualThread.Call<DeployResult> d = deploying(sync("1.0.0"));
        reachedWhile(d, save.reached(), "the deploy saves its record");
        parked(d, "the deploy waits for its record");
        Doors.Door a = last("shop/a");
        assertTrue(a.started(), "a's consumer started, shut: " + a.history());
        for (int i = 0; i < 100; i++) busy(a, "a shut flow, call " + i);
        assertEquals(0, sent(), "nothing reached the partner");
        save.release();
        OnVirtualThread.join(d);
        assertInstanceOf(Ack.Reply.class, within(a.deliver(order("shop/a")), "a's answer"), "the same consumer answers once its record is written");
        assertEquals(1, sent());
    }

    @Test
    void aRedeployedFlowTakesNothingWhileItsRecordIsWrittenAndItsOldWayInIsClosed() throws Exception {
        node();
        deploy(sync("1.0.0"));
        Doors.Door a1 = last("shop/a");
        Doors.Door b1 = last("shop/b");
        Ledger.Hold save = records.holdNextSave();
        OnVirtualThread.Call<DeployResult> d = deploying(changed(sync("2.0.0"), "a", "v2"));
        reachedWhile(d, save.reached(), "the redeploy saves its record");
        parked(d, "the redeploy waits for its record");
        Doors.Door a2 = last("shop/a");
        assertTrue(a2 != a1 && a2.started(), "v2's a started, shut");
        assertTrue(a1.stopped(), "v1's a way in is closed before the record");
        busy(a2, "v2's a while its record is written");
        assertFalse(b1.stopped(), "b, unchanged, serves on");
        int before = sent();
        assertInstanceOf(Ack.Reply.class, within(b1.deliver(order("shop/b")), "b's answer"));
        assertEquals(before + 1, sent(), "only b's message reached the partner");
        save.release();
        DeployResult r = OnVirtualThread.join(d);
        assertEquals("2.0.0", r.pkg().version());
        assertInstanceOf(Ack.Reply.class, within(a2.deliver(order("shop/a")), "v2's a answer"), "v2's a serves once recorded");
    }

    @Test
    void aRefusedSaveReopensTheOldWayInAndBuildsNothingOfTheOldVersionAgain() throws Exception {
        node();
        deploy(sync("1.0.0"));
        Doors.Door a1 = last("shop/a");
        List<Doors.Out> open = doors.openProducers();
        records.failNextSave("connection reset by peer");
        DeployRefusedException refused = joinRefused(deploying(changed(sync("2.0.0"), "a", "v2")), "the redeploy is refused");
        assertEquals(RefusalCode.ROLLED_BACK_UNRECORDED, refused.code(), refused.getMessage());
        Doors.Door a2 = doors.doors().stream().filter(x -> x.flow().equals("shop/a")).toList().get(1);
        busy(a2, "v2's a never opened");
        assertTrue(a2.stopped(), "v2's a is stopped");
        Doors.Door again = last("shop/a");
        assertTrue(again != a1 && again != a2 && again.started() && !again.stopped(), "v1's a way in opened again through a fresh consumer");
        assertEquals(List.of(again), live("shop/a"));
        assertInstanceOf(Ack.Reply.class, within(again.deliver(order("shop/a")), "v1's a answer"), "v1's a serves again");
        assertEquals(open, doors.openProducers(), "v1's producers run on and none is built again; v2's are closed: nothing of v1 was rebuilt");
        assertEquals("1.0.0", deployments.packages().getFirst().version());
    }

    @Test
    void anUnknownAnswerOpensNothingPreparedAndTheNodeRunsTheVersionBeforeUntilItFollows() throws Exception {
        node();
        deploy(sync("1.0.0"));
        records.loseNextSaveReply();
        DeployRefusedException refused = joinRefused(deploying(changed(sync("2.0.0"), "a", "v2")), "the redeploy's answer is lost");
        assertEquals(RefusalCode.DEPLOY_RECORD_UNKNOWN, refused.code(), refused.getMessage());
        Doors.Door prepared = doors.doors().stream().filter(x -> x.flow().equals("shop/a")).toList().get(1);
        busy(prepared, "the prepared a never opened");
        until(() -> deployments.packages().getFirst().version().equals("2.0.0"), "the follow installs the record the lost answer wrote");
        until(() -> !live("shop/a").isEmpty(), "a serves");
        Doors.Door followed = live("shop/a").getFirst();
        assertTrue(followed != prepared, "the follow built its own");
        assertInstanceOf(Ack.Reply.class, within(followed.deliver(order("shop/a")), "the followed a answer"));
    }

    @Test
    void anAtLeastOnceFlowSavesNothingWhileItsRecordIsWrittenAndAGitInstallAdmitsNothingFromMemory() throws Exception {
        node();
        Map<String, String> modes = new LinkedHashMap<>();
        modes.put("q", "at-least-once");
        Ledger.Hold save = records.holdNextSave();
        OnVirtualThread.Call<DeployResult> d = deploying(shop("1.0.0", modes));
        reachedWhile(d, save.reached(), "the deploy saves its record");
        parked(d, "the deploy waits for its record");
        assertEquals(Set.of(), deployments.unrecorded(), "an install from git admits nothing from the node's memory");
        busy(last("shop/q"), "q while its record is written");
        assertEquals(List.of(), queue.enqueued(), "no row");
        queue.enqueue("m-waiting", "shop/q", 1, null).await();   // a row the flow's worker is to claim
        rt.clock().advance(Duration.ofSeconds(30));   // many a poll of a worker, within the record's wait
        assertEquals(List.of(), queue.claims(), "its worker claims nothing while shut");
        save.release();
        OnVirtualThread.join(d);
        until(() -> queue.claimedIds().contains("m-waiting"), "the opening wakes the worker: the row is claimed with no advance of the clock");
        Envelope e = order("shop/q");
        assertEquals(new Ack.Accepted(e.id()), within(last("shop/q").deliver(e), "q's answer"), "q accepts once recorded");
        assertEquals(List.of("shop/q", "shop/q"), queue.enqueued());
    }

    /**
     * A redeploy that changes an at-least-once flow with a row queued: while the record is written the old version's worker runs
     * that row through the old version's producer and the candidate sends nothing; once recorded the old version's producer is
     * closed only after the new version opened.
     */
    @Test
    void aQueuedRowWhileTheRecordIsWrittenIsRunByTheOldWorkerAndTheCandidateSendsNothing() throws Exception {
        node();
        Map<String, String> modes = Map.of("q", "at-least-once");
        deploy(shop("1.0.0", modes));
        Doors.Out v1 = doors.openProducers().getFirst();
        doors.partner().failNext(1, () -> new NackException("the partner is busy", true));
        Envelope e = order("shop/q");
        assertEquals(new Ack.Accepted(e.id()), within(last("shop/q").deliver(e), "q's answer"));
        until(() -> doors.partner().failuresLeft() == 0 && !queue.deferredAt().isEmpty(), "v1's first send fails and its row waits for its retry");

        Ledger.Hold save = records.holdNextSave();
        OnVirtualThread.Call<DeployResult> d = deploying(DeploymentsRedeployTest.changed(shop("1.0.1", modes), "q", "v2"));
        reachedWhile(d, save.reached(), "the redeploy saves its record");
        parked(d, "the redeploy waits for its record");
        Doors.Out v2 = doors.producers().getLast();
        assertTrue(v2 != v1, "fixture: the candidate built its producer");
        walkUntil(() -> v1.sentIds().size() == 2, "v1's worker runs the queued row again while the record is written: " + doors.producers());
        assertEquals(List.of(e.id(), e.id()), v1.sentIds(), "both sends of the row went through v1's producer");
        assertEquals(List.of(), v2.sentIds(), "the candidate sent nothing");
        assertEquals(0, v1.closes(), "v1's producer is open while the record is written");

        save.release();
        OnVirtualThread.join(d);
        until(() -> v1.closes() == 1, "v1 is retired once the new version opened, its producer closed");
        assertEquals(0, v2.closes(), "the new version's producer serves");
    }

    @Test
    void aListenerBuiltOnlyOnTheDefaultBridgeStartsAtTheOpening() throws Exception {
        node(bridged(doors));
        Ledger.Hold save = records.holdNextSave();
        OnVirtualThread.Call<DeployResult> d = deploying(sync("1.0.0"));
        reachedWhile(d, save.reached(), "the deploy saves its record");
        parked(d, "the deploy waits for its record");
        assertTrue(doors.doors().stream().noneMatch(Doors.Door::started), "no consumer built on the bridge starts before the record: " + doors.events());
        save.release();
        OnVirtualThread.join(d);
        until(() -> live("shop/a").size() == 1 && live("shop/b").size() == 1, "each starts at the opening");
        assertInstanceOf(Ack.Reply.class, within(live("shop/a").getFirst().deliver(order("shop/a")), "a's answer"));
    }

    /**
     * A listener built only on the default bridge starts at the opening, and the deploy answers once that start has completed: a
     * caller that sends as soon as the deploy answered finds it serving.
     */
    @Test
    void aDeployAnswersOnceTheListenerItStartsAtTheOpeningHasStarted() throws Exception {
        node(bridged(doors));
        Doors.Gate start = doors.holdStartOf("shop/a");
        OnVirtualThread.Call<DeployResult> d = deploying(sync("1.0.0"));
        reachedWhile(d, start.reached(), "a starts at the opening");
        parked(d, "the deploy waits for the start of a");
        start.release();
        OnVirtualThread.join(d);
        assertEquals(1, live("shop/a").size(), "a serves once the deploy answered: " + doors.events());
        assertInstanceOf(Ack.Reply.class, within(live("shop/a").getFirst().deliver(order("shop/a")), "a's answer"));
    }

    /**
     * At the opening, the start barrier of a listener that starts there is read within the node's stop deadline: a work pool that
     * does not answer that reading holds the deploy no longer than the deadline, flow by flow. Each listener starts once its barrier
     * answers.
     */
    @Test
    void theOpeningWaitsForAListenersStartBarrierNoLongerThanTheStopDeadline() throws Exception {
        SilentInputs silent = new SilentInputs(new OneNodeInputs(rt.clock()));
        inputs = silent;
        node(bridged(doors));
        silent.silent = true;
        OnVirtualThread.Call<DeployResult> d = deploying(sync("1.0.0"));
        until(() -> silent.unanswered.size() == 1, "the opening reads the start barrier of a");
        parked(d, "the deploy waits for the reading");
        rt.clock().advance(STOP_DEADLINE);
        until(() -> silent.unanswered.size() == 2, "the reading of a timed out; the opening reads the start barrier of b");
        parked(d, "the deploy waits for the reading");
        rt.clock().advance(STOP_DEADLINE);
        assertEquals("1.0.0", OnVirtualThread.join(d).pkg().version(), "the deploy answers once both readings timed out");
        assertTrue(live("shop/a").isEmpty() && live("shop/b").isEmpty(), "neither listener started while its barrier was unread");

        silent.silent = false;
        walkUntil(() -> live("shop/a").size() == 1 && live("shop/b").size() == 1, "each listener starts once its barrier answers");
        assertInstanceOf(Ack.Reply.class, within(live("shop/a").getFirst().deliver(order("shop/a")), "a's answer"));
    }

    /** {@code store}, whose start barrier answers no reading while {@link #silent}; every reading it left unanswered is kept. */
    static final class SilentInputs implements Inputs {
        final Inputs store;
        final List<Promise<Optional<Duration>>> unanswered = new CopyOnWriteArrayList<>();
        volatile boolean silent;

        SilentInputs(Inputs store) { this.store = store; }

        @Override public Future<Tick> tick(String node, long epoch, long attempt, Duration fence, List<Claim> claims, Set<Long> adopted) {
            return store.tick(node, epoch, attempt, fence, claims, adopted);
        }

        @Override public Future<Boolean> release(String node, long epoch, Holding holding) {
            return store.release(node, epoch, holding);
        }

        @Override public Future<Optional<Due>> release(String node, long epoch, Holding holding, Round round, Result result) {
            return store.release(node, epoch, holding, round, result);
        }

        @Override public Future<Optional<Duration>> barrier(String flow, String revision, @Nullable String place) {
            if (!silent) return store.barrier(flow, revision, place);
            Promise<Optional<Duration>> never = Promise.promise();
            unanswered.add(never);
            return never.future();
        }
    }

    /** {@code doors} built only on {@link Component#consumer(Inbound, Function)}: the node's entry reaches it through the default bridge. */
    static Component bridged(Doors doors) {
        return new Component() {
            @Override public String scheme() { return doors.scheme(); }
            @Override public Forms forms() { return doors.forms(); }
            @Override public Consumer consumer(Inbound in, Function<Envelope, Future<Ack>> handler) { return doors.consumer(in, handler); }
            @Override public Producer producer(Outbound out) { return doors.producer(out); }
            @Override public Future<Health> health() { return doors.health(); }
        };
    }

    /**
     * A refused redeploy opens the closed way in again. A component that throws an Error, not a RuntimeException, while that way in
     * is built again is one problem line of the refusal, as a RuntimeException is: the flow is listed FAILED and nothing of it runs
     * on, its old producer closed. The other flow serves on.
     */
    @Test
    void anErrorBuildingAWayInAgainIsAProblemLineAndTheListingSaysWhatRuns() throws Exception {
        AtomicBoolean reopening = new AtomicBoolean();
        String unbuildable = "a's way in cannot be built again";
        node(new Component() {
            @Override public String scheme() { return doors.scheme(); }
            @Override public Forms forms() { return doors.forms(); }
            @Override public Consumer consumer(Inbound in, Function<Envelope, Future<Ack>> handler) { return doors.consumer(in, handler); }
            @Override public Consumer consumer(Inbound in, dev.rail8.api.Entry entry) { return doors.consumer(in, entry); }
            @Override public Producer producer(Outbound out) { return doors.producer(out); }
            @Override public Future<Health> health() { return doors.health(); }
            @Override public Optional<String> polledPlace(Inbound in) {
                if (reopening.get() && in.flow().equals("shop/a")) throw new AssertionError(unbuildable);
                return Optional.empty();
            }
        });
        deploy(sync("1.0.0"));
        Doors.Door b = last("shop/b");
        List<Doors.Out> v1 = doors.openProducers();
        Ledger.Hold save = records.holdNextSave();
        OnVirtualThread.Call<DeployResult> d = deploying(changed(sync("2.0.0"), "a", "v2"));
        reachedWhile(d, save.reached(), "the redeploy saves its record");
        reopening.set(true);
        save.fail("connection reset by peer");

        DeployRefusedException refused = joinRefused(d, "the redeploy is refused");
        assertEquals(RefusalCode.ROLLED_BACK_UNRECORDED, refused.code(), refused.getMessage());
        assertTrue(refused.problems().stream().anyMatch(l -> l.contains("'a'") && l.contains(unbuildable)), "a problem line names a: " + refused.problems());
        assertEquals(DeployedFlow.State.FAILED, state("shop/a"), "a is listed FAILED");
        assertEquals(List.of(), live("shop/a"), "no way in of a runs");
        until(() -> doors.openProducers().size() == v1.size() - 1, "a's old producer is closed: nothing of a runs on: " + doors.producers());
        assertTrue(v1.containsAll(doors.openProducers()), "no producer of v2 is open: " + doors.producers());
        assertEquals(DeployedFlow.State.RUNNING, state("shop/b"), "b runs on");
        assertInstanceOf(Ack.Reply.class, within(b.deliver(order("shop/b")), "b's answer"), "b serves on");
    }

    @Test
    void aFirstDeployRefusedAtItsSaveNeverTookAMessage() throws Exception {
        node();
        records.failNextSave("connection reset by peer");
        DeployRefusedException refused = joinRefused(deploying(sync("1.0.0")), "the first deploy is refused");
        assertEquals(Kind.FAILED, refused.kind(), refused.getMessage());
        for (Doors.Door door : doors.doors()) busy(door, door.flow() + " was never opened");
        assertEquals(0, sent());
    }

    // --- exclusive inputs, FAILED flows, and what follows the commit

    static final String TOKEN_NAME = "inbox-token";

    /** {@code doors} as a legacy component that polls: each in endpoint polls the place named after it, which one holder holds. */
    static Component polled(Doors doors) {
        return new Component() {
            @Override public String scheme() { return doors.scheme(); }
            @Override public Forms forms() { return doors.forms(); }
            @Override public Consumer consumer(Inbound in, Function<Envelope, Future<Ack>> handler) { return doors.consumer(in, handler); }
            @Override public Consumer consumer(Inbound in, dev.rail8.api.Entry entry) { return doors.consumer(in, entry); }
            @Override public Producer producer(Outbound out) { return doors.producer(out); }
            @Override public Future<Health> health() { return doors.health(); }
            @Override public Optional<String> polledPlace(Inbound in) { return Optional.of(doors.endpoint(in).name()); }
        };
    }

    /**
     * {@code shop} at {@code version}: the at-least-once flow {@code audit}, at version 1.0.0 whatever the package's, from
     * {@code audit-in}, whose {@code token} is the secret {@value #TOKEN_NAME}, to the partner.
     */
    static PackageDraft polledShop(String version) {
        return PackageDraft.of("shop", version).endpoint("partner", "out", new JsonObject().put("url", "rec://partner"))
                .endpoint("audit-in", "in", new JsonObject().put("path", "/audit").put("token", "secret://" + TOKEN_NAME))
                .flow("audit", "1.0.0", "at-least-once", "audit-in", 1024, PackageDraft.toPartner());
    }

    /** {@code shop} at {@code version}: {@code audit} at-least-once and {@code orders} sync, each from its own in endpoint. */
    static PackageDraft auditAndOrders(String version) {
        Map<String, String> modes = new LinkedHashMap<>();
        modes.put("audit", "at-least-once");
        modes.put("orders", "sync");
        return shop(version, modes);
    }

    /** The doors of {@code flow} built with the token value {@code token} whose start was called: each a poller that listed its place. */
    List<Doors.Door> polling(String flow, String token) {
        return doors.doors().stream().filter(d -> d.flow().equals(flow) && token.equals(d.cfg().options().get("token")) && d.history().contains("start")).toList();
    }

    /**
     * Moves the fake clock a second at a time, {@code seconds} times; after each move it gives the node's other threads (a held
     * generation asks for its place from a thread of its own) up to 20 ms of real time to act on it.
     */
    void walk(int seconds) {
        for (int i = 0; i < seconds; i++) step(() -> false);
    }

    /** Moves the fake clock a second at a time, as {@link #walk} does, until {@code done}, for at most two minutes of the clock. */
    void walkUntil(BooleanSupplier done, String what) {
        for (int i = 0; i < 120 && !done.getAsBoolean(); i++) step(done);
        assertTrue(done.getAsBoolean(), what);
    }

    private void step(BooleanSupplier done) {
        rt.clock().advance(Duration.ofSeconds(1));
        long settle = System.nanoTime() + Duration.ofMillis(20).toNanos();
        while (!done.getAsBoolean() && System.nanoTime() < settle) Thread.onSpinWait();
    }

    DeployedFlow.State state(String flow) {
        return deployments.flows().stream().filter(f -> f.id().equals(flow)).findFirst().orElseThrow(() -> new AssertionError(flow + " is not listed")).state();
    }

    /**
     * {@code p} deployed by a first node, which then closes; the node under test, a second one over the same repositories and
     * records, restores it with the first start of {@code audit}'s worker throwing: audit is listed FAILED.
     */
    void restoredWithAuditFailed(Component component, PackageDraft p) throws Exception {
        node(component, "data-1");
        deploy(p);
        OnVirtualThread.call(() -> {
            deployments.close();
            return null;
        });
        node(component, "data-2");
        firstTickThrows.set(1);
        OnVirtualThread.call(() -> {
            deployments.restore();
            return null;
        });
        assertEquals(0, firstTickThrows.get(), "fixture: audit's worker start threw");
        assertEquals(DeployedFlow.State.FAILED, state("shop/audit"));
    }

    /**
     * An at-least-once flow that polls, redeployed with its hash unchanged and only its endpoint's secret value changed: the
     * candidate's start barrier answers barred until the flow opens, so while its record is written no poller of the candidate is
     * granted the place the closed one released, and once the save is refused none ever is; the old version's fresh generation
     * polls the place again. A node alone ({@link OneNodeInputs}), whose barrier never bars.
     */
    @Test
    void aPollerWhoseValueAloneChangedListsNothingBeforeItsRecordAndNothingOnceTheSaveIsRefused() throws Exception {
        node(polled(doors));
        deploy(polledShop("1.0.0"));
        walkUntil(() -> polling("shop/audit", "t-1").size() == 1, "v1's poller is granted its place");
        Doors.Door v1 = polling("shop/audit", "t-1").getFirst();
        String hash = deployments.flows().getFirst().hash();
        MemorySecretStores.overwriteValue(secrets, TOKEN_NAME, "t-2");
        Ledger.Hold save = records.holdNextSave();
        OnVirtualThread.Call<DeployResult> d = deploying(polledShop("1.0.1"));
        reachedWhile(d, save.reached(), "the redeploy saves its record");
        parked(d, "the redeploy waits for its record");
        assertTrue(v1.stopped(), "v1's poller is closed: its place is free");
        walk(20);   // four holding ticks, within the stop deadline
        assertEquals(List.of(), polling("shop/audit", "t-2"), "no poller of the candidate lists the place while its record is written");
        save.fail("connection reset by peer");
        joinRefused(d, "the save is refused");
        walkUntil(() -> polling("shop/audit", "t-1").size() == 2, "the old version's fresh generation polls the place again");
        assertEquals(List.of(), polling("shop/audit", "t-2"), "no poller of the refused version ever listed the place");

        deploy(polledShop("1.0.1"));
        assertEquals(hash, deployments.flows().getFirst().hash(), "fixture: the value is not in the hash");
        walkUntil(() -> polling("shop/audit", "t-2").size() == 1, "once recorded, the new version polls");
    }

    /**
     * A restore onto nothing whose {@code audit} worker does not start lists exactly audit FAILED: its consumer never opened, so it
     * took no message, and no row was written; orders runs. The next deploy of the package starts audit, which accepts.
     */
    @Test
    void aRestoredFlowWhoseWorkerDoesNotStartIsFailedTookNothingAndTheNextDeployStartsIt() throws Exception {
        restoredWithAuditFailed(doors, auditAndOrders("1.0.0"));
        assertEquals(DeployedFlow.State.RUNNING, state("shop/orders"));
        Doors.Door audit = last("shop/audit");
        assertTrue(audit.stopped(), "the FAILED flow's consumer was stopped: " + audit.history());
        assertEquals(0, deployments.pendingFlows(), "the FAILED flow is left to no activation");
        busy(audit, "the FAILED flow's consumer never opened");
        assertEquals(List.of(), queue.enqueued(), "no row");

        deploy(auditAndOrders("1.0.1"));
        assertEquals(DeployedFlow.State.RUNNING, state("shop/audit"), "the next deploy starts the FAILED flow");
        Envelope e = order("shop/audit");
        assertEquals(new Ack.Accepted(e.id()), within(last("shop/audit").deliver(e), "audit's answer"));
    }

    /** A version without a FAILED flow removes it, with nothing of it to stop; the node is UP again. */
    @Test
    void aVersionWithoutAFailedFlowRemovesItWithNothingToStop() throws Exception {
        restoredWithAuditFailed(doors, auditAndOrders("1.0.0"));
        List<LogRecord> warned = new CopyOnWriteArrayList<>();
        Logger rail8 = Logger.getLogger("dev.rail8");
        Handler capture = new Handler() {
            @Override public void publish(LogRecord r) {
                if (r.getLevel() == Level.WARNING) warned.add(r);
            }
            @Override public void flush() {}
            @Override public void close() {}
        };
        rail8.addHandler(capture);
        try {
            deploy(shop("1.0.1", Map.of("orders", "sync")));
        } finally {
            rail8.removeHandler(capture);
        }
        assertEquals(List.of(), warned.stream().flatMap(r -> DeploymentsProducersTest.texts(r).stream()).filter(t -> t.contains("shop/audit")).toList(),
                "nothing of the FAILED flow is stopped: no stop of it fails");
        assertEquals(List.of("shop/orders"), deployments.flows().stream().map(DeployedFlow::id).toList());
        assertEquals(DeployedFlow.State.RUNNING, state("shop/orders"));
        assertEquals(Health.up(), deployments.health(), "nothing is listed FAILED any more");
    }

    /**
     * A FAILED flow that polls counts as added to the next version, its revision the one its row names: its candidate is
     * granted nothing while its record is written, and a refused save leaves the flow FAILED, nothing of it polling.
     */
    @Test
    void aFailedPollerIsGrantedNothingBeforeItsRecordAndARefusedSaveLeavesItFailed() throws Exception {
        restoredWithAuditFailed(polled(doors), polledShop("1.0.0"));
        walk(20);
        int before = polling("shop/audit", "t-1").size();   // the first node's poller, and the restore's if it listed before its worker threw
        Ledger.Hold save = records.holdNextSave();
        OnVirtualThread.Call<DeployResult> d = deploying(polledShop("1.0.1"));
        reachedWhile(d, save.reached(), "the deploy saves its record");
        parked(d, "the deploy waits for its record");
        walk(20);
        assertEquals(before, polling("shop/audit", "t-1").size(), "no poller of the candidate lists the place while its record is written");
        save.fail("connection reset by peer");
        joinRefused(d, "the save is refused");
        walk(20);
        assertEquals(before, polling("shop/audit", "t-1").size(), "none once the save is refused");
        assertEquals(DeployedFlow.State.FAILED, state("shop/audit"), "a refused deploy leaves it FAILED: nothing of it ran to close or open again");
    }

    /**
     * After the commit nothing fails the deploy: a write of what the node runs that fails is a warning, the deploy answers with the
     * new version, which serves, and the next tick writes the listing.
     */
    @Test
    void aListingWriteThatFailsAfterTheCommitIsNoFailureOfTheDeploy() throws Exception {
        node();
        deploy(sync("1.0.0"));
        records.failNextListing();
        DeployResult r = deploy(changed(sync("2.0.0"), "a", "v2"));
        assertEquals("2.0.0", r.pkg().version());
        assertInstanceOf(Ack.Reply.class, within(last("shop/a").deliver(order("shop/a")), "v2's a answer"));
        assertFalse(listed("2.0.0"), "fixture: the write of what the node runs failed");
        follow();
        assertTrue(listed("2.0.0"), "the next tick writes what the node runs: " + records.listings().await().nodes());
    }

    /**
     * A deploy with no origin writes no record: until its flows open they refuse {@code busy}, while its at-least-once flow is
     * admitted from the node's memory; once open it accepts. A deploy with no origin that does not start leaves nothing admitted
     * and no row.
     */
    @Test
    void aDeployWithNoOriginTakesNothingUntilItOpensIsAdmittedFromMemoryAndLeavesNoRowWhenRefused() throws Exception {
        node();
        Map<String, String> modes = new LinkedHashMap<>();
        modes.put("q", "at-least-once");
        modes.put("z", "sync");
        Doors.Gate z = doors.holdStartOf("shop/z");
        Path folder = shop("1.0.0", modes).folderIn(tmp.resolve("folders"));
        OnVirtualThread.Call<DeployResult> d = OnVirtualThread.start(() -> deployments.deploy("shop", folder));
        reachedWhile(d, z.reached(), "the deploy starts z");
        assertEquals(Set.of("shop/q"), deployments.unrecorded(), "an install with no origin admits its at-least-once flow from the node's memory");
        busy(last("shop/q"), "q before it opens");
        assertEquals(List.of(), queue.enqueued(), "no row");
        z.release();
        OnVirtualThread.join(d);
        Envelope e = order("shop/q");
        assertEquals(new Ack.Accepted(e.id()), within(last("shop/q").deliver(e), "q's answer"), "q accepts once open");
        assertEquals(List.of("shop/q"), queue.enqueued());

        doors.failStartOf("other/z", "address in use");
        Path refused = DeploymentsTest.flows("other", Map.of("q", "at-least-once", "z", "sync")).folderIn(tmp.resolve("folders"));
        DeployRefusedException failed = joinRefused(OnVirtualThread.start(() -> deployments.deploy("other", refused)), "the deploy that does not start");
        assertEquals(Kind.FAILED, failed.kind(), failed.getMessage());
        assertEquals(Set.of("shop/q"), deployments.unrecorded(), "nothing of the refused deploy is admitted");
        assertEquals(List.of("shop/q"), queue.enqueued(), "no row of it");
    }

    /**
     * An install builds its listing and its result before it writes its record: a failure while building them refuses the deploy
     * with the pool's generation unmoved, no record saved, and the old version serving on. The fixture makes the node forget the
     * directories it kept for the running version, so building the new listing throws.
     */
    @Test
    void aFailureWhileBuildingTheListingRefusesBeforeTheSaveWithTheGenerationUnmoved() throws Exception {
        node();
        deploy(sync("1.0.0"));
        long generation = records.read().await().generation();
        int saves = records.saves().size();
        forgetKeptDirectories("shop");
        OnVirtualThread.Call<DeployResult> d = deploying(changed(sync("2.0.0"), "a", "v2"));
        ExecutionException failed = assertThrows(ExecutionException.class,
                () -> d.outcome().get(OnVirtualThread.BOUND.toMillis(), TimeUnit.MILLISECONDS), "the deploy fails");
        assertInstanceOf(NullPointerException.class, failed.getCause(), "fixture: building the listing threw");
        assertEquals(generation, records.read().await().generation(), "the pool's generation did not move");
        assertEquals(saves, records.saves().size(), "no record was saved");
        assertEquals("1.0.0", deployments.packages().getFirst().version(), "the old version is listed");
        assertEquals(1, live("shop/a").size(), "the old way in of a opened again");
        assertInstanceOf(Ack.Reply.class, within(live("shop/a").getFirst().deliver(order("shop/a")), "v1's a answer"), "the old version serves");
    }

    /** Replaces the node's listing of {@code pkg} with the same listing that names none of the directories it kept. */
    @SuppressWarnings("unchecked")
    void forgetKeptDirectories(String pkg) throws ReflectiveOperationException {
        Field field = Deployments.class.getDeclaredField("deployed");
        field.setAccessible(true);
        Map<String, Object> listed = (Map<String, Object>) field.get(deployments);
        Object running = listed.get(pkg);
        RecordComponent[] parts = running.getClass().getRecordComponents();
        Class<?>[] types = new Class<?>[parts.length];
        Object[] values = new Object[parts.length];
        for (int i = 0; i < parts.length; i++) {
            types[i] = parts[i].getType();
            Method accessor = parts[i].getAccessor();
            accessor.setAccessible(true);
            values[i] = parts[i].getName().equals("kept") ? Map.of() : accessor.invoke(running);
        }
        Constructor<?> copy = running.getClass().getDeclaredConstructor(types);
        copy.setAccessible(true);
        listed.put(pkg, copy.newInstance(values));
    }

    /** Whether the pool's listing says the node runs {@code shop} at {@code version}. */
    boolean listed(String version) {
        return records.listings().await().nodes().getOrDefault(NODE, List.of()).stream().anyMatch(p -> p.name().equals("shop") && p.version().equals(version));
    }

    /** One tick of the node's follow of the pool's records. */
    void follow() throws Exception {
        OnVirtualThread.call(() -> {
            deployments.follow();
            return null;
        });
    }

    /** The commits of version A and version B, and the id of the row of q that waits for its retry. */
    record ThreeDeploys(String a, String b, String row) {}

    /** Commits {@code p} and deploys that commit on the node under test; returns the commit. */
    String deployed(PackageDraft p) throws Exception {
        String commit = repos.commit(p);
        OnVirtualThread.join(OnVirtualThread.start(() -> deployments.deploy("shop", commit, Deployments.ANY, TestActors.named("ops"))));
        return commit;
    }

    /**
     * On the node under test: version A runs the at-least-once flow {@code q} and the sync flow {@code s}; version B changes
     * {@code s} alone, so {@code q} runs on as A built it; a message of {@code q} fails its first try on that build and its row
     * waits for its retry, the clock held; version C removes {@code q}.
     */
    ThreeDeploys aThenBChangingASiblingThenCRemovingAFlowWithARowWaiting() throws Exception {
        Map<String, String> modes = new LinkedHashMap<>();
        modes.put("q", "at-least-once");
        modes.put("s", "sync");
        String a = deployed(shop("1.0.0", modes));
        String b = deployed(changed(shop("2.0.0", modes), "s", "v2"));
        doors.partner().failNext(1, () -> new NackException("the partner is busy", true));
        Envelope e = order("shop/q");
        assertEquals(new Ack.Accepted(e.id()), within(live("shop/q").getFirst().deliver(e), "q's answer"));
        until(() -> doors.partner().failuresLeft() == 0 && !queue.deferredAt().isEmpty(), "q's first try fails and its row waits for its retry");
        until(() -> !timeline(e.id()).isEmpty(), "the first try is recorded");
        assertEquals(Set.of(a), commits(timeline(e.id())), "fixture: the first try ran on A's build of q, which B kept");
        deployed(DeploymentsRedeployTest.removed(shop("3.0.0", modes), "q"));
        assertEquals(1, queue.size(), "fixture: the row of q waits");
        return new ThreeDeploys(a, b, e.id());
    }

    List<Snapshot> timeline(String id) {
        return messages.timeline(id).await();
    }

    static Set<String> commits(List<Snapshot> snapshots) {
        return snapshots.stream().map(s -> s.versions().get("commit")).collect(Collectors.toSet());
    }

    /**
     * A, then B changing a sibling of q, then C removing q while a row of q waits: the row runs on a drain built from B's record,
     * which C's removal copies into the mark, stamped with B's commit — not on A's build of q, which ran until C.
     */
    @Test
    void aRowOfAFlowRemovedAfterASiblingChangedRunsOnADrainStampedWithTheRecordItReplaced() throws Exception {
        node();
        ThreeDeploys d = aThenBChangingASiblingThenCRemovingAFlowWithARowWaiting();
        int before = timeline(d.row()).size();
        walkUntil(() -> queue.size() == 0, "the drain runs the row");
        List<Snapshot> drained = timeline(d.row()).subList(before, timeline(d.row()).size());
        assertFalse(drained.isEmpty(), "the drain's run is recorded");
        assertEquals(Set.of(d.b()), commits(drained), "the drain is stamped with B's commit");
    }

    /**
     * The same three deploys, and the deploying node closes before the row's retry: a node that restores the mark runs the row on
     * a drain stamped with B's commit too.
     */
    @Test
    void aNodeThatRestoresTheMarkRunsTheRowOnADrainStampedWithTheRecordItReplaced() throws Exception {
        Deployments first = node(doors, "data-1");
        ThreeDeploys d = aThenBChangingASiblingThenCRemovingAFlowWithARowWaiting();
        OnVirtualThread.call(() -> {
            first.close();
            return null;
        });
        assertEquals(1, queue.size(), "fixture: the row of q waits once the deploying node closed");
        int before = timeline(d.row()).size();
        node(doors, "data-2");
        OnVirtualThread.call(() -> {
            deployments.restore();
            return null;
        });
        walkUntil(() -> queue.size() == 0, "the restored drain runs the row");
        List<Snapshot> drained = timeline(d.row()).subList(before, timeline(d.row()).size());
        assertFalse(drained.isEmpty(), "the drain's run is recorded");
        assertEquals(Set.of(d.b()), commits(drained), "the restored drain is stamped with B's commit");
    }

    /**
     * A follow that replaces the running package and cannot start a flow (its worker's start throws): the old version runs on and
     * is listed, its closed way in opens again and serves, the package is behind, and the next tick follows the record.
     */
    @Test
    void aFollowThatCannotStartAFlowKeepsTheOldVersionServingAndThePackageBehind() throws Exception {
        Deployments follower = node(doors, "data-1");
        deploy(auditAndOrders("1.0.0"));
        Deployments writer = node(doors, "data-2");
        deploy(changed(auditAndOrders("2.0.0"), "audit", "v2"));
        OnVirtualThread.call(() -> {
            writer.close();
            return null;
        });
        deployments = follower;
        firstTickThrows.set(2);   // the tick tries a refused record twice
        follow();
        assertEquals(0, firstTickThrows.get(), "fixture: v2's audit worker start threw at both tries");
        assertEquals("1.0.0", deployments.packages().getFirst().version(), "the old version is listed");
        until(() -> live("shop/audit").size() == 1, "the old way in of audit opens again");
        Envelope e = order("shop/audit");
        assertEquals(new Ack.Accepted(e.id()), within(live("shop/audit").getFirst().deliver(e), "audit's answer"), "the old version serves");
        assertTrue(deployments.health().detail().contains("BEHIND: package shop runs version 1.0.0"), "behind: " + deployments.health());
        assertEquals(0, deployments.pendingFlows(), "the follow that could not start left nothing for an activation to reach");
        follow();
        assertEquals("2.0.0", deployments.packages().getFirst().version(), "the next tick follows the record");
    }
}
