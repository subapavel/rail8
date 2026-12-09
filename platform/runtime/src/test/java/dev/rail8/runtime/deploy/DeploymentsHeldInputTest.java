package dev.rail8.runtime.deploy;

import dev.rail8.api.Ack;
import dev.rail8.api.Component;
import dev.rail8.api.Consumer;
import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.Health;
import dev.rail8.api.Inbound;
import dev.rail8.api.Outbound;
import dev.rail8.api.Producer;
import dev.rail8.api.Refused;
import dev.rail8.api.Runtime;
import dev.rail8.api.settings.Forms;
import dev.rail8.core.admission.Targets;
import dev.rail8.core.dlq.InMemoryDlq;
import dev.rail8.core.flow.Intake;
import dev.rail8.core.flow.SequentialIntake;
import dev.rail8.core.flow.WorkSignals;
import dev.rail8.core.flow.Workers;
import dev.rail8.core.node.InMemoryMembership;
import dev.rail8.core.node.Inputs;
import dev.rail8.core.queue.InMemoryWorkQueue;
import dev.rail8.core.record.InMemoryMessageStore;
import dev.rail8.runtime.node.NodeConfig;
import dev.rail8.runtime.secret.MemorySecretStores;
import dev.rail8.runtime.secret.SecretStore;
import dev.rail8.runtime.node.OnVirtualThread;
import dev.rail8.testkit.FakeRuntime;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

import static dev.rail8.runtime.deploy.Spin.until;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Two nodes of one pool deploy a flow from a polled place: each holds the place in the pool's inputs (in memory, beside the
 * membership, on the shared fake clock) and receives on it only while it holds it. A node that stops its consumer keeps the place
 * until that stop settled, however long its drain takes; a start that never settles keeps it, the node named in the flow's
 * restart cause; a flow that takes the place over from another flow waits for the old one's holder. Nothing a node does with its
 * wall clock opens a gate the fence closed.
 */
@Timeout(120)
class DeploymentsHeldInputTest {

    static final String PLACE = "drop";
    static final Duration NODE_LEASE = Duration.ofSeconds(30);
    /** How long an input's start may take (the node's stop deadline): well over a few ticks, well under {@link #TWO_MINUTES}. */
    static final Duration START_BOUND = Duration.ofMinutes(1);
    static final Duration TWO_MINUTES = Duration.ofMinutes(2);

    @TempDir Path tmp;

    final FakeRuntime rt = FakeRuntime.create();
    final InMemoryMembership membership = new InMemoryMembership(rt.clock());
    final List<Node> nodes = new ArrayList<>();
    GitRepos repos;
    /** Each version of {@code shop} committed once, by its version and flows. */
    final Map<String, String> commits = new java.util.HashMap<>();

    @AfterEach
    void closeAll() throws Exception {
        for (Node n : nodes) n.doors.releaseAll();
        for (Node n : nodes) {
            if (!n.closed) OnVirtualThread.call(() -> {
                n.deployments.close();
                return null;
            });
        }
    }

    // --- fixture

    /** The {@code poll} scheme: a {@link Doors} each of whose in endpoints polls the place named after it. */
    static final class Polled implements Component {
        final Doors inner = new Doors("poll");

        @Override public String scheme() { return inner.scheme(); }

        @Override public Forms forms() { return inner.forms(); }

        @Override public Consumer consumer(Inbound in, Function<Envelope, Future<Ack>> handler) { return inner.consumer(in, handler); }

        @Override public Consumer consumer(Inbound in, dev.rail8.api.Entry entry) { return inner.consumer(in, entry); }

        @Override public Producer producer(Outbound out) { return inner.producer(out); }

        @Override public Future<Health> health() { return inner.health(); }

        @Override public Optional<String> polledPlace(Inbound in) { return Optional.of(inner.endpoint(in).name()); }
    }

    /**
     * The pool's inputs as one node calls them: each tick's claims and grants, in order, and the places its ticks released as
     * orphans. The answer of the next tick that claims a place can be held back until a promise completes.
     */
    static final class Calls implements Inputs {
        final Inputs pool;
        final List<String> ticks = new CopyOnWriteArrayList<>();
        final List<String> orphans = new CopyOnWriteArrayList<>();
        /** When set, the next tick that claims a place answers only once this completes; the store has granted it already. */
        final AtomicReference<@Nullable Promise<Void>> holdNextClaim = new AtomicReference<>();

        Calls(Inputs pool) { this.pool = pool; }

        @Override
        public Future<Tick> tick(String node, long epoch, long attempt, Duration fence, List<Claim> claims, Set<Long> adopted) {
            Future<Tick> answer = pool.tick(node, epoch, attempt, fence, claims, adopted).onSuccess(t -> {
                t.released().forEach(h -> orphans.add(h.place()));
                ticks.add("claims " + claims.stream().map(Claim::place).toList() + " granted " + t.granted().stream().map(g -> g.holding().place()).toList());
            });
            @Nullable Promise<Void> hold = claims.isEmpty() ? null : holdNextClaim.getAndSet(null);
            return hold == null ? answer : hold.future().compose(v -> answer);
        }

        @Override public Future<Boolean> release(String node, long epoch, Holding holding) { return pool.release(node, epoch, holding); }

        @Override public Future<java.util.Optional<Due>> release(String node, long epoch, Holding holding, Round round, Result result) {
            return pool.release(node, epoch, holding, round, result);
        }

        @Override public Future<Optional<Duration>> barrier(String flow, String revision, @Nullable String place) { return pool.barrier(flow, revision, place); }
    }

    /** A wall clock that may step back: the fake clock's instant plus an offset. */
    static final class Stepping extends Clock {
        final Clock base;
        final AtomicReference<Duration> offset = new AtomicReference<>(Duration.ZERO);

        Stepping(Clock base) { this.base = base; }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }

        @Override public Clock withZone(ZoneId zone) { return this; }

        @Override public Instant instant() { return base.instant().plus(offset.get()); }
    }

    /** One node of the pool: its own components, deploy store and fence, joined to the shared membership. */
    final class Node {
        final String id;
        final Polled polled = new Polled();
        final Doors doors;
        final Doors partner = new Doors();
        final AtomicBoolean fence = new AtomicBoolean(true);
        /** The node's monotonic clock, in nanoseconds: moved only by a test. */
        final AtomicLong nanos = new AtomicLong();
        final Calls inputs = new Calls(membership.inputs());
        /** When set, the node's fence closes as a save reaches the intake: after the message entered, before the save's last write. */
        final AtomicBoolean closeAtSave = new AtomicBoolean();
        /** The saves the intake completed. */
        final java.util.concurrent.atomic.AtomicInteger saved = new java.util.concurrent.atomic.AtomicInteger();
        final Deployments deployments;
        /** The node's secret store, holding {@value #TOKEN_NAME} as {@code t-1}. */
        final SecretStore secrets;
        volatile boolean closed;

        Node(String id, Clock wall) {
            this(id, wall, new InMemoryDeploymentStore(membership));
        }

        /** A node whose deploy records are {@code records}, which other nodes may share. */
        Node(String id, Clock wall, DeploymentStore records) {
            this.id = id;
            this.doors = polled.inner;
            long epoch = membership.join(id, NODE_LEASE).result();
            if (repos == null) repos = new GitRepos(tmp.resolve("repos"));
            Map<String, String> env = repos.env(Map.of("RAIL8_ENV", "dev", "RAIL8_INSTALLATION", "test", "RAIL8_NODE_ID", id, "RAIL8_DATA_DIR", tmp.resolve("data-" + id).toString(),
                    "RAIL8_BLOB_DURABLE_MAX", "4096", "RAIL8_STOP_DEADLINE", START_BOUND.toString(), "RAIL8_SECRETS_KEY",
                    DeploymentsSecretStoreTest.KEY.get("RAIL8_SECRETS_KEY")));
            secrets = new MemorySecretStores().start(id, env, rt.clock(), rt.timer());
            MemorySecretStores.createValue(secrets, TOKEN_NAME, "t-1");
            NodeConfig config = NodeConfig.from(env);
            config = config.withSecrets(config.secrets().withStore(secrets));
            Map<String, Component> components = Map.of(Doors.SCHEME, partner, "poll", polled);
            Runtime runtime = new Runtime(wall, rt.timer(), rt.ids(), rt.blobs(), rt.hasher(), components);
            InMemoryMessageStore messages = new InMemoryMessageStore();
            InMemoryWorkQueue queue = new InMemoryWorkQueue(rt.clock());
            Intake sequential = new SequentialIntake(messages, queue);
            Intake intake = (arrived, ingress, flow, partitionKey, keepInput, abandoned, holds) -> {
                if (closeAtSave.get()) fence.set(false);
                return sequential.save(arrived, ingress, flow, partitionKey, keepInput, abandoned, holds).onSuccess(saveId -> saved.incrementAndGet());
            };
            deployments = new Deployments(config, runtime, components, wall, rt.timer(), List.of(), List.of(), messages, new InMemoryDlq(), queue,
                    () -> 0L, records, intake, inputs,
                    new Targets(config.targets().defaults(), config.targets().overrides(), rt.timer()), fence::get, new Workers(), WorkSignals.NONE,
                    new dev.rail8.core.cache.InMemoryCache(wall, dev.rail8.core.cache.InMemoryCache.MAX_ENTRIES, dev.rail8.core.cache.InMemoryCache.MAX_BYTES), epoch, nanos::get);
            nodes.add(this);
        }

        Node(String id) {
            this(id, rt.clock());
        }

        /** Deploys the commit {@code commit} of the package {@code shop}: its record, written with the rows of its exclusive inputs. */
        void deploy(String commit) throws Exception {
            OnVirtualThread.call(() -> deployments.deploy("shop", commit, Deployments.ANY, TestActors.named("test")));
        }

        /** Closes the node on a thread of its own; the close may wait for a drain. */
        Thread closing() {
            closed = true;
            return Thread.ofVirtual().start(() -> {
                try {
                    deployments.close();
                } catch (Exception outlasted) {
                    // a stop that outlasts the deadline fails the close; the drain goes on, and the place stays held until it ends
                }
            });
        }

        /** The doors of {@code flow} that started and were not stopped. */
        List<Doors.Door> live(String flow) {
            return doors.doors().stream().filter(d -> d.flow().equals(flow) && d.started() && !d.stopped()).toList();
        }

        /** The doors of {@code flow} whose start was called: the deploy builds one to check it, and never starts that one. */
        List<Doors.Door> built(String flow) {
            return doors.doors().stream().filter(d -> d.flow().equals(flow) && d.history().contains("start")).toList();
        }
    }

    /** The commit of {@code shop} at {@code version}: each of {@code flows} from the polled endpoint {@value #PLACE} to the partner. */
    String shop(String version, String... flows) {
        return commits.computeIfAbsent(version + " " + String.join(" ", flows), k -> commit(version, flows));
    }

    private String commit(String version, String... flows) {
        if (repos == null) repos = new GitRepos(tmp.resolve("repos"));
        PackageDraft p = PackageDraft.of("shop", version)
                .endpoint(PLACE, "poll", "in", new JsonObject().put("path", "/" + PLACE))
                .endpoint("partner", "out", new JsonObject().put("url", "rec://partner"));
        for (String f : flows) p = p.flow(f, version, "sync", PLACE, 4096, PackageDraft.toPartner());
        return repos.commit(p);
    }

    /** The commit of {@code shop} at {@code version}: the at-least-once flow {@code flow} from the polled endpoint {@value #PLACE} to the partner. */
    String acknowledged(String version, String flow) {
        if (repos == null) repos = new GitRepos(tmp.resolve("repos"));
        return commits.computeIfAbsent(version + " at-least-once " + flow, k -> repos.commit(PackageDraft.of("shop", version)
                .endpoint(PLACE, "poll", "in", new JsonObject().put("path", "/" + PLACE))
                .endpoint("partner", "out", new JsonObject().put("url", "rec://partner"))
                .flow(flow, version, "at-least-once", PLACE, 4096, PackageDraft.toPartner())));
    }

    static final String TOKEN_NAME = "drop-token";

    /**
     * The commit of {@code shop} at {@code version}: the at-least-once flow {@code orders}, at version 1.0.0 whatever the
     * package's, from the polled endpoint {@value #PLACE}, whose {@code token} is the secret {@value #TOKEN_NAME}, to the partner.
     */
    String tokened(String version) {
        if (repos == null) repos = new GitRepos(tmp.resolve("repos"));
        return commits.computeIfAbsent(version + " tokened", k -> repos.commit(PackageDraft.of("shop", version)
                .endpoint(PLACE, "poll", "in", new JsonObject().put("path", "/" + PLACE).put("token", "secret://" + TOKEN_NAME))
                .endpoint("partner", "out", new JsonObject().put("url", "rec://partner"))
                .flow("orders", "1.0.0", "at-least-once", PLACE, 4096, PackageDraft.toPartner())));
    }

    /** The commit of {@code shop} at {@code version}: the flow {@code flow} from the {@value Doors#SCHEME} endpoint {@code hook}, which listens, to the partner. */
    String listening(String version, String flow) {
        if (repos == null) repos = new GitRepos(tmp.resolve("repos"));
        return commits.computeIfAbsent(version + " listening " + flow, k -> repos.commit(PackageDraft.of("shop", version)
                .endpoint("hook", "in", new JsonObject().put("path", "/hook"))
                .endpoint("partner", "out", new JsonObject().put("url", "rec://partner"))
                .flow(flow, version, "sync", "hook", 4096, PackageDraft.toPartner())));
    }

    /**
     * Lets the barriers and claims due now run, then one tick period; waits until each open node ticked once more. A generation
     * that starts claiming has its node tick at once, so that tick may be the one.
     */
    void tick(Node... of) {
        int[] before = new int[of.length];
        for (int i = 0; i < of.length; i++) before[i] = of[i].inputs.ticks.size();
        rt.clock().advance(Duration.ZERO);
        rt.clock().advance(Duration.ZERO);
        rt.clock().advance(Deployments.HOLDING_TICK);
        for (int i = 0; i < of.length; i++) {
            int k = i;
            until(() -> of[k].inputs.ticks.size() > before[k], of[k].id + " ticked; its ticks " + of[k].inputs.ticks);
        }
    }

    /**
     * Ticks {@code ticking} until {@code done} holds, for at most {@link Spin#BOUND} of real time: a generation asks for its place
     * from a thread of its own, so the first ticks after a deploy may carry no claim yet.
     */
    void tickUntil(BooleanSupplier done, Node... ticking) {
        long deadline = System.nanoTime() + Spin.BOUND.toNanos();
        while (!done.getAsBoolean() && System.nanoTime() < deadline) tick(ticking);
    }

    /** Whether the last tick of {@code n} claimed the place. */
    static boolean claims(Node n) {
        List<String> t = n.inputs.ticks;
        return !t.isEmpty() && t.getLast().startsWith("claims [" + PLACE + "]");
    }

    /**
     * Whether a tick of {@code n} from now on granted it the place. A generation that starts claiming has its node tick at once,
     * so ticks of the period may follow that grant, leaving the place it holds out.
     */
    static BooleanSupplier granted(Node n) {
        int from = n.inputs.ticks.size();
        return () -> {
            List<String> t = List.copyOf(n.inputs.ticks);
            return t.subList(Math.min(from, t.size()), t.size()).stream().anyMatch(tick -> tick.endsWith("granted [" + PLACE + "]"));
        };
    }

    /**
     * Ticks until {@code n} runs one live consumer of {@code flow}: once a tick granted it the place, or the grant of a tick before
     * this call built that consumer, waits for that consumer.
     */
    Doors.Door runs(Node n, String flow, Node... ticking) {
        BooleanSupplier granted = granted(n);
        BooleanSupplier done = () -> granted.getAsBoolean() || n.live(flow).size() == 1;
        tickUntil(done, ticking);
        assertTrue(done.getAsBoolean(), n.id + " was granted the place: " + n.inputs.ticks);
        until(() -> n.live(flow).size() == 1, n.id + " runs one consumer of " + flow + ": " + n.doors.events());
        return n.live(flow).getFirst();
    }

    /** Ticks for {@code length}, each tick of both nodes waited for, asserting at each that {@code idle} built no consumer of {@code flow}. */
    void during(Duration length, Node idle, String flow, Node... ticking) {
        for (Duration d = Duration.ZERO; d.compareTo(length) < 0; d = d.plus(Deployments.HOLDING_TICK)) {
            tick(ticking);
            assertEquals(List.of(), idle.built(flow), idle.id + " built no consumer of " + flow + " at " + d + "; its ticks " + idle.inputs.ticks);
        }
    }

    /** Ticks until a tick grants one of {@code a} and {@code b} the place and it runs {@code flow}; then, at each of a few more ticks, still only that one. */
    void onlyOneRunsAgain(Node a, Node b, String flow) {
        BooleanSupplier grantedA = granted(a);
        BooleanSupplier grantedB = granted(b);
        tickUntil(() -> grantedA.getAsBoolean() || grantedB.getAsBoolean(), a, b);
        until(() -> a.live(flow).size() + b.live(flow).size() == 1, "one node runs " + flow + " again: a " + a.inputs.ticks + " " + a.doors.events()
                + ", b " + b.inputs.ticks + " " + b.doors.events());
        for (int i = 0; i < 5; i++) {
            tick(a, b);
            assertEquals(1, a.live(flow).size() + b.live(flow).size(), "one node runs " + flow + ": a " + a.inputs.ticks + " " + a.doors.events()
                    + ", b " + b.inputs.ticks + " " + b.doors.events() + ", restarting a " + a.deployments.restarting() + " b " + b.deployments.restarting());
        }
    }

    Ack send(Doors.Door door, String flow) throws Exception {
        return OnVirtualThread.call(() -> door.deliver(rt.ingress(flow, Headers.empty(), Buffer.buffer("<order/>"))).otherwiseEmpty().await());
    }

    Throwable refusal(Doors.Door door, String flow) throws Exception {
        Future<Ack> answer = OnVirtualThread.call(() -> {
            Future<Ack> a = door.deliver(rt.ingress(flow, Headers.empty(), Buffer.buffer("<order/>")));
            a.otherwiseEmpty().await();
            return a;
        });
        assertTrue(answer.failed(), "refused: " + answer);
        return answer.cause();
    }

    // --- cases

    @Test
    void twoNodesOnOnePlaceReceiveOneAtATimeAndTheOtherTakesItOnceTheFirstReleased() throws Exception {
        Node a = new Node("node-a");
        Node b = new Node("node-b");
        a.deploy(shop("1.0.0", "feed"));
        Doors.Door first = runs(a, "shop/feed", a);
        assertInstanceOf(Ack.Reply.class, send(first, "shop/feed"), "the holder receives");

        b.deploy(shop("1.0.0", "feed"));
        tickUntil(() -> claims(b), a, b);
        during(Duration.ofMinutes(1), b, "shop/feed", a, b);
        assertTrue(b.inputs.ticks.stream().anyMatch(t -> t.equals("claims [" + PLACE + "] granted []")), "b claims the place and is granted nothing: " + b.inputs.ticks);

        a.closing().join();
        Doors.Door second = runs(b, "shop/feed", b);
        assertTrue(first.stopped(), "a stopped before b started");
        assertInstanceOf(Ack.Reply.class, send(second, "shop/feed"));
    }

    /** Case a: a drain longer than the old lease's ttl keeps the input on its node; the other node takes it once the drain ends. */
    @Test
    void aDrainLongerThanTheOldLeaseTtlKeepsTheInputOnItsNode() throws Exception {
        Node a = new Node("node-a");
        Node b = new Node("node-b");
        a.deploy(shop("1.0.0", "feed"));
        Doors.Door draining = runs(a, "shop/feed", a);
        b.deploy(shop("1.0.0", "feed"));
        Doors.Gate drain = a.doors.holdStopOf("shop/feed");

        Thread close = a.closing();
        until(() -> draining.history().contains("stop"), "a drains: " + a.doors.events());
        tickUntil(() -> claims(b), b);
        assertTrue(claims(b), "b claims the place: " + b.inputs.ticks);
        during(TWO_MINUTES, b, "shop/feed", b);

        drain.release();
        close.join();
        runs(b, "shop/feed", b);
    }

    /**
     * A tick's answer that comes once its bound has passed on the node's monotonic clock is ignored, even before the timer of
     * that bound has run: the place it granted is released as an orphan by the next tick, and is used only once granted again.
     */
    @Test
    void aTickAnswerLateOnTheNodesMonotonicClockIsIgnoredAndItsGrantReleasedAsAnOrphan() throws Exception {
        Node a = new Node("node-a");
        Promise<Void> late = Promise.promise();
        a.inputs.holdNextClaim.set(late);
        a.deploy(shop("1.0.0", "feed"));
        BooleanSupplier granted = granted(a);
        tickUntil(granted, a);
        assertTrue(granted.getAsBoolean(), "the store granted the place: " + a.inputs.ticks);

        a.nanos.addAndGet(NODE_LEASE.dividedBy(2).toNanos());
        late.complete();
        tick(a);
        assertEquals(List.of(PLACE), a.inputs.orphans, "the next tick released the late grant as an orphan: " + a.inputs.ticks);
        Doors.Door door = runs(a, "shop/feed", a);
        assertInstanceOf(Ack.Reply.class, send(door, "shop/feed"), "the place granted again receives");
    }

    /** Case b: the gate is the node's fence on its monotonic clock; a wall clock stepped back never opens it again. */
    @Test
    void aWallClockSteppedBackNeverReopensAGateTheFenceClosed() throws Exception {
        Stepping wall = new Stepping(rt.clock());
        Node a = new Node("node-a", wall);
        a.deploy(shop("1.0.0", "feed"));
        Doors.Door door = runs(a, "shop/feed", a);
        assertInstanceOf(Ack.Reply.class, send(door, "shop/feed"), "fixture: the gate is open");

        a.fence.set(false);
        assertEquals(Refused.Reason.BUSY, assertInstanceOf(Refused.class, refusal(door, "shop/feed")).reason(), "the fence closed: refused");
        wall.offset.set(Duration.ofHours(-1));
        assertEquals(Refused.Reason.BUSY, assertInstanceOf(Refused.class, refusal(door, "shop/feed")).reason(),
                "the wall clock an hour back: still refused");
        a.fence.set(true);
        assertInstanceOf(Ack.Reply.class, send(door, "shop/feed"), "the fence open again: it receives");
    }

    /**
     * Case c: a start that never settles keeps the input on its node, its gate closed; the flow's restart cause and an ERROR name
     * the node; the other node never starts beside it. Once that start settles, the node stops it and gives the place back.
     */
    @Test
    void aStartThatNeverSettlesKeepsTheInputHeldAndNamesTheNode() throws Exception {
        Node a = new Node("node-a");
        Node b = new Node("node-b");
        Doors.Gate hung = a.doors.holdStartOf("shop/feed");
        a.deploy(shop("1.0.0", "feed"));
        tickUntil(granted(a), a);
        until(() -> !a.built("shop/feed").isEmpty(), "a was granted the place and calls the start: " + a.inputs.ticks);
        Doors.Door stuck = a.built("shop/feed").getFirst();
        b.deploy(shop("1.0.0", "feed"));
        tickUntil(() -> claims(b), a, b);
        assertTrue(claims(b), "b claims the place: " + b.inputs.ticks);

        during(TWO_MINUTES, b, "shop/feed", a, b);
        until(() -> a.deployments.restarting().containsKey("shop/feed"), "the flow waits to restart: " + a.deployments.restarting());
        String cause = a.deployments.restarting().get("shop/feed").cause();
        assertTrue(cause.contains("restarting node node-a frees it"), "the flow's restart cause names the node: " + cause);
        assertEquals(Refused.Reason.BUSY, assertInstanceOf(Refused.class, refusal(stuck, "shop/feed")).reason(),
                "the stalled generation's gate is closed");

        hung.release();
        until(stuck::stopped, "the late start settled: a stops it");
        onlyOneRunsAgain(a, b, "shop/feed");
    }

    /**
     * A flow whose input a deploy changes from one that receives on one node at a time to one that listens: on the node that
     * deploys, whose deploy holds the pool's lock, the listening input starts only once the old one drained and released its place.
     */
    @Test
    void anInputChangedToOneThatListensStartsOnTheDeployingNodeOnlyOnceTheOldOneReleased() throws Exception {
        Node a = new Node("node-a");
        a.deploy(shop("1.0.0", "feed"));
        Doors.Door old = runs(a, "shop/feed", a);

        Doors.Gate drain = a.doors.holdStopOf("shop/feed");
        Thread redeploy = Thread.ofVirtual().start(() -> {
            try {
                a.deploy(listening("1.1.0", "feed"));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        until(() -> old.history().contains("stop"), "a drains the old input: " + a.doors.events());
        for (Duration d = Duration.ZERO; d.compareTo(TWO_MINUTES) < 0; d = d.plus(Deployments.HOLDING_TICK)) {
            tick(a);
            assertEquals(List.of(), listens(a), "the listening input does not start while the old one drains, at " + d + ": " + a.partner.events());
        }

        drain.release();
        redeploy.join();
        tickUntil(() -> !listens(a).isEmpty(), a);
        assertEquals(1, listens(a).size(), "the listening input starts once: " + a.partner.events());
        assertTrue(old.stopped(), "the old input stopped first");
    }

    /** The started doors of {@code n}'s listening input of {@code shop/feed}. */
    @Test
    void anInputDeployedBeforeDeploysWroteRowsGetsItsRowAndRunsOnTheNodeThatFollowsItsRecord() throws Exception {
        InMemoryDeploymentStore records = new InMemoryDeploymentStore(membership);
        Node a = new Node("node-a", rt.clock(), records);
        a.deploy(shop("1.0.0", "feed"));
        runs(a, "shop/feed", a);
        a.closing().join();
        membership.inputs().gone(PLACE);
        until(() -> {
            tick();
            return membership.inputs().delete(PLACE);
        }, "the row of " + PLACE + " is deleted, as if the record were written before deploys wrote rows");

        Node b = new Node("node-b", rt.clock(), records);
        OnVirtualThread.call(() -> {
            b.deployments.follow();
            return null;
        });
        Doors.Door door = runs(b, "shop/feed", b);
        assertInstanceOf(Ack.Reply.class, send(door, "shop/feed"), "the input deployed before rows receives on the node that made its row");
    }

    @Test
    void anAtLeastOnceSaveWhoseGateClosedAfterTheMessageEnteredIsRefusedBusyAndSavesNothing() throws Exception {
        Node a = new Node("node-a");
        a.deploy(acknowledged("1.0.0", "feed"));
        Doors.Door door = runs(a, "shop/feed", a);
        assertInstanceOf(Ack.Accepted.class, send(door, "shop/feed"), "the holder's save is accepted");
        assertEquals(1, a.saved.get());

        a.closeAtSave.set(true);
        assertEquals(Refused.Reason.BUSY, assertInstanceOf(Refused.class, refusal(door, "shop/feed")).reason(),
                "the gate closed between the message's entry and its save's last write: refused, never accepted");
        assertEquals(1, a.saved.get(), "nothing saved for the refused message");
    }

    static List<Doors.Door> listens(Node n) {
        return n.partner.doors().stream().filter(d -> d.flow().equals("shop/feed") && d.history().contains("start")).toList();
    }

    /**
     * A source a deploy moves to another flow: the new flow, deployed on the other node, waits for the old flow's holder to
     * release the place, however long the old flow drains.
     */
    @Test
    void aSourceMovedToAnotherFlowWaitsForTheOldHolder() throws Exception {
        Node a = new Node("node-a");
        Node b = new Node("node-b");
        a.deploy(shop("1.0.0", "feed"));
        Doors.Door old = runs(a, "shop/feed", a);

        Doors.Gate drain = a.doors.holdStopOf("shop/feed");
        b.deploy(shop("2.0.0", "sort"));
        Thread redeploy = Thread.ofVirtual().start(() -> {
            try {
                a.deploy(shop("2.0.0", "sort"));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        until(() -> old.history().contains("stop"), "a drains the old flow: " + a.doors.events());
        tickUntil(() -> claims(b), a, b);
        assertTrue(claims(b), "b claims the place: " + b.inputs.ticks);
        during(TWO_MINUTES, b, "shop/sort", a, b);
        assertEquals(List.of(), a.built("shop/sort"), "nor does a start the new flow beside its own drain");

        drain.release();
        redeploy.join();
        onlyOneRunsAgain(a, b, "shop/sort");
        assertTrue(old.stopped());
    }

    /** The doors of {@code flow} on {@code n} built with the token value {@code token} whose start was called: each a poller that listed the place. */
    static List<Doors.Door> polling(Node n, String flow, String token) {
        return n.built(flow).stream().filter(d -> token.equals(d.cfg().options().get("token"))).toList();
    }

    /**
     * In a pool, an at-least-once flow that polls, redeployed with its hash unchanged and only its endpoint's secret value
     * changed: the row of its input names the candidate's revision already, so the pool's start barrier is clear for it; the
     * candidate is granted nothing while its record is written all the same, and nothing once the save is refused; the old
     * version's fresh generation is granted the place again.
     */
    @Test
    void aPollerWhoseValueAloneChangedIsGrantedNothingBeforeItsRecordAndNothingOnceTheSaveIsRefused() throws Exception {
        Ledger records = new Ledger(line -> {}, new InMemoryDeploymentStore(membership));
        Node a = new Node("a", rt.clock(), records);
        a.deploy(tokened("1.0.0"));
        Doors.Door v1 = runs(a, "shop/orders", a);
        assertEquals("t-1", v1.cfg().options().get("token"), "fixture: v1 polls with the first value");
        String hash = a.deployments.flows().getFirst().hash();
        MemorySecretStores.overwriteValue(a.secrets, TOKEN_NAME, "t-2");
        Ledger.Hold save = records.holdNextSave();
        String commit = tokened("1.0.1");
        OnVirtualThread.Call<DeployResult> d = OnVirtualThread.start(() -> a.deployments.deploy("shop", commit, Deployments.ANY, TestActors.named("test")));
        DeploymentsRedeployTest.reachedWhile(d, save.reached(), "the redeploy saves its record");
        DeploymentsOpeningTest.parked(d, "the redeploy waits for its record");
        assertTrue(v1.stopped(), "v1's poller is closed: its place is released");
        for (int i = 0; i < 4; i++) {
            tick(a);
            assertEquals(List.of(), polling(a, "shop/orders", "t-2"), "no poller of the candidate lists the place while its record is written: " + a.inputs.ticks);
        }
        save.fail("connection reset by peer");
        DeploymentsTest.joinRefused(d, "the save is refused");
        tickUntil(() -> polling(a, "shop/orders", "t-1").size() == 2, a);
        assertEquals(2, polling(a, "shop/orders", "t-1").size(), "the old version's fresh generation is granted the place again: " + a.inputs.ticks);
        assertEquals(List.of(), polling(a, "shop/orders", "t-2"), "no poller of the refused version ever listed the place");

        a.deploy(commit);
        assertEquals(hash, a.deployments.flows().getFirst().hash(), "fixture: the value is not in the hash");
        tickUntil(() -> polling(a, "shop/orders", "t-2").size() == 1, a);
        assertEquals(1, polling(a, "shop/orders", "t-2").size(), "once recorded, the new version is granted the place");
    }
}
