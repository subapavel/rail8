package dev.rail8.runtime.deploy;

import dev.rail8.api.Ack;
import dev.rail8.api.Component;
import dev.rail8.api.Consumer;
import dev.rail8.api.Envelope;
import dev.rail8.api.settings.Forms;
import dev.rail8.api.Headers;
import dev.rail8.api.Health;
import dev.rail8.api.Inbound;
import dev.rail8.api.Outbound;
import dev.rail8.api.Producer;
import dev.rail8.api.Refused;
import dev.rail8.api.Runtime;
import dev.rail8.core.dlq.InMemoryDlq;
import dev.rail8.core.record.InMemoryMessageStore;
import dev.rail8.runtime.deploy.DeployRefusedException.Kind;
import dev.rail8.runtime.node.NodeConfig;
import dev.rail8.runtime.node.OnVirtualThread;
import dev.rail8.runtime.refusal.RefusalCode;
import dev.rail8.testkit.FakeRuntime;
import io.vertx.core.Future;
import io.vertx.core.buffer.Buffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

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
    GitRepos repos;
    Deployments deployments;

    @AfterEach
    void releaseWhatACaseHeld() {
        doors.releaseAll();
        records.releaseAll();
    }

    /** The node under test, its components {@code doors} under its scheme, or {@code component} in its place. */
    Deployments node(Component component) {
        repos = new GitRepos(tmp.resolve("repos"));
        Map<String, String> env = new HashMap<>();
        env.put("RAIL8_ENV", "dev");
        env.put("RAIL8_NODE_ID", NODE);
        env.put("RAIL8_DATA_DIR", tmp.resolve("data").toString());
        env.put("RAIL8_STOP_DEADLINE", STOP_DEADLINE.toString());
        env.put("RAIL8_MAX_PACKAGE_BYTES", Long.toString(2L * 1024 * 1024));
        Runtime runtime = new Runtime(rt.clock(), rt.timer(), rt.ids(), rt.blobs(), rt.hasher(), Map.of(Doors.SCHEME, component));
        deployments = new Deployments(NodeConfig.from(repos.env(env)), runtime, Map.of(Doors.SCHEME, component), rt.clock(), rt.timer(), List.of(), List.of(),
                new InMemoryMessageStore(), new InMemoryDlq(), queue, () -> 0L, records);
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
        rt.clock().advance(Duration.ofSeconds(30));   // many a poll of a worker, within the record's wait
        assertEquals(List.of(), queue.claims(), "its worker claims nothing while shut");
        save.release();
        OnVirtualThread.join(d);
        Envelope e = order("shop/q");
        assertEquals(new Ack.Accepted(e.id()), within(last("shop/q").deliver(e), "q's answer"), "q accepts once recorded");
        assertEquals(List.of("shop/q"), queue.enqueued());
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

    @Test
    void aFirstDeployRefusedAtItsSaveNeverTookAMessage() throws Exception {
        node();
        records.failNextSave("connection reset by peer");
        DeployRefusedException refused = joinRefused(deploying(sync("1.0.0")), "the first deploy is refused");
        assertEquals(Kind.FAILED, refused.kind(), refused.getMessage());
        for (Doors.Door door : doors.doors()) busy(door, door.flow() + " was never opened");
        assertEquals(0, sent());
    }
}
