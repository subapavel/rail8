package dev.rail8.runtime.deploy;

import dev.rail8.api.Component;
import dev.rail8.api.Headers;
import dev.rail8.api.Presented;
import dev.rail8.api.Props;
import dev.rail8.api.Runtime;
import dev.rail8.api.adapter.Adapter;
import dev.rail8.api.adapter.Arrival;
import dev.rail8.api.adapter.Description;
import dev.rail8.api.adapter.Exchange;
import dev.rail8.api.adapter.InputScope;
import dev.rail8.api.adapter.Mode;
import dev.rail8.api.adapter.Receive;
import dev.rail8.api.adapter.ReceiveSide;
import dev.rail8.api.adapter.Receives;
import dev.rail8.api.plugin.ComponentContext;
import dev.rail8.api.plugin.HttpIngress;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Forms;
import dev.rail8.api.settings.Settings;
import dev.rail8.core.node.Inputs;
import dev.rail8.core.admission.Targets;
import dev.rail8.core.cache.InMemoryCache;
import dev.rail8.core.dlq.InMemoryDlq;
import dev.rail8.core.flow.SequentialIntake;
import dev.rail8.core.flow.WorkSignals;
import dev.rail8.core.flow.Workers;
import dev.rail8.core.node.InMemoryMembership;
import dev.rail8.core.queue.InMemoryWorkQueue;
import dev.rail8.core.record.InMemoryMessageStore;
import dev.rail8.runtime.adapter.AdapterComponent;
import dev.rail8.runtime.config.ConnectionState;
import dev.rail8.runtime.config.InMemoryEnvironment;
import dev.rail8.runtime.node.NodeConfig;
import dev.rail8.runtime.node.OnVirtualThread;
import dev.rail8.runtime.secret.MemorySecretStores;
import dev.rail8.runtime.secret.SecretStore;
import dev.rail8.testkit.ChunkedReadStream;
import dev.rail8.testkit.FakeClock;
import dev.rail8.testkit.FakeRuntime;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A flow of {@code schemaVersion: 2} from an adapter that receives in rounds, deployed on a node that runs alone: the node builds
 * the part, holds the input's place for each round by the flow's schedule, and the round's messages reach the flow. The first
 * round runs at once, the next one a period later, and none in between. A redeploy keeps the input's pause and names it.
 */
@Timeout(60)
class DeploymentsRoundsTest {

    @TempDir Path tmp;
    final FakeRuntime rt = FakeRuntime.create();
    final InMemoryEnvironment env = new InMemoryEnvironment("dev");
    final Doors doors = new Doors().describe(DeploymentsConnectionsTest.CONNECTION);
    final Ticks ticks = new Ticks();
    final InMemoryMembership membership = new InMemoryMembership(rt.clock());
    final Recorded inputs = new Recorded(new OneNodeInputs(rt.clock()), rt.clock());
    /** The pool's records over {@link #membership}; a case can hold the next save. */
    final Ledger records = new Ledger(line -> {}, new InMemoryDeploymentStore(membership));
    Vertx vertx;
    GitRepos repos;
    Deployments deployments;

    /**
     * The adapter {@code tick}, which receives in rounds over a connection: each round delivers every message waiting.
     * {@code rounds} counts the rounds begun, {@code ended} those whose last look at {@code waiting} found it empty.
     */
    static final class Ticks implements Receives {
        final Queue<String> waiting = new ConcurrentLinkedQueue<>();
        final AtomicInteger rounds = new AtomicInteger();
        final AtomicInteger ended = new AtomicInteger();

        @Override public Description describe() {
            return Description.of("tick", Adapter.API).forms(new Forms(Settings.of(dev.rail8.api.settings.Field.text("url", "URL", "Where it is.")
                            .required().server().in()), Settings.NONE,
                    Map.of(Direction.IN, Forms.Reach.CONNECTION))).receive(ReceiveSide.of(Mode.ROUNDS, Exchange.ONE_WAY)).build();
        }

        @Override public Receive receive(InputScope input) {
            return (Receive.Rounds) () -> {
                rounds.incrementAndGet();
                for (String m = waiting.poll(); m != null; m = waiting.poll()) {
                    Arrival arrival = input.arrive(new Presented.Nothing(Presented.Via.of("", false))).await();
                    arrival.deliver(Headers.empty(), Props.empty(), new ChunkedReadStream(List.of(Buffer.buffer(m)))).await();
                }
                ended.incrementAndGet();
            };
        }
    }

    /**
     * The node's store of inputs, counting the holdings it grants and the rounds it is told were released. A tick the clock's
     * timer sends is answered on the clock's thread, so a grant it makes is counted before the clock's advance returns.
     */
    static final class Recorded implements Inputs {
        final Inputs store;
        final AtomicInteger granted = new AtomicInteger();
        final AtomicInteger released = new AtomicInteger();
        final FakeClock clock;
        /** When the place's next round is due, as the last round release answered. */
        volatile Instant slot;

        Recorded(Inputs store, FakeClock clock) {
            this.store = store;
            this.clock = clock;
        }

        @Override public Future<Tick> tick(String node, long epoch, long attempt, Duration fence, List<Claim> claims, Set<Long> adopted) {
            return store.tick(node, epoch, attempt, fence, claims, adopted).onSuccess(t -> granted.addAndGet(t.granted().size()));
        }

        @Override public Future<Boolean> release(String node, long epoch, Holding holding) {
            return store.release(node, epoch, holding);
        }

        @Override public Future<Optional<Due>> release(String node, long epoch, Holding holding, Round round, Result result) {
            return store.release(node, epoch, holding, round, result).onSuccess(due -> {
                due.ifPresent(d -> slot = clock.instant().plus(d.in()));
                released.incrementAndGet();
            });
        }

        @Override public Future<Optional<Duration>> barrier(String flow, String revision, String place) {
            return store.barrier(flow, revision, place);
        }
    }

    @BeforeEach
    void wire() {
        vertx = Vertx.vertx();
        repos = new GitRepos(tmp.resolve("repos"));
        Map<String, String> variables = new HashMap<>(DeploymentsSecretStoreTest.KEY);
        variables.put("RAIL8_ENV", "dev");
        variables.put("RAIL8_INSTALLATION", "test");
        variables.put("RAIL8_NODE_ID", "node-1");
        variables.put("RAIL8_DATA_DIR", tmp.resolve("node-1").toString());
        variables.put("RAIL8_GIT_BASE", repos.base().toString());
        SecretStore store = new MemorySecretStores().start("node-1", variables, rt.clock(), rt.timer());
        NodeConfig config = NodeConfig.from(variables);
        config = config.withSecrets(config.secrets().withStore(store));
        Map<String, Component> components = Map.of(Doors.SCHEME, doors, "tick",
                new AdapterComponent(ticks, ticks.describe(), new ComponentContext(vertx, rt.blobs(), rt.ids(), rt.timer(), rt.clock(), HttpIngress.NONE)));
        Runtime runtime = new Runtime(rt.clock(), rt.timer(), rt.ids(), rt.blobs(), rt.hasher(), components);
        InMemoryMessageStore messages = new InMemoryMessageStore();
        InMemoryWorkQueue queue = new InMemoryWorkQueue(rt.clock());
        Workers workers = new Workers();
        deployments = new Deployments(config, runtime, components, rt.clock(), rt.timer(), List.of(), List.of(), messages, new InMemoryDlq(), queue,
                () -> 0L, records, new SequentialIntake(messages, queue, workers, "node-1"), inputs,
                new Targets(config.targets().defaults(), config.targets().overrides(), rt.timer()), () -> true, workers, WorkSignals.NONE,
                new InMemoryCache(rt.clock(), InMemoryCache.MAX_ENTRIES, InMemoryCache.MAX_BYTES), 0, env, () -> 0L);
        env.connection("acme/erp/inbox", new ConnectionState.Values("tick", 1, Map.of("url", "rec://inbox"), Optional.empty()))
                .connection("acme/erp/rest", DeploymentsConnectionsTest.values(2, "rec://rest")).instanceName("acme/erp", "ACME-ERP-DEV");
    }

    @AfterEach
    void close() throws Exception {
        doors.releaseAll();
        records.releaseAll();
        OnVirtualThread.call(() -> {
            deployments.close();
            return null;
        });
        vertx.close().await();
    }

    /** The package {@code shop}: the flow {@code orders} from {@code acme/erp/inbox} every 30 s to {@code acme/erp/rest}. */
    PackageDraft shop() {
        return shop("1.0.0");
    }

    PackageDraft shop(String version) {
        JsonObject flow = new JsonObject().put("schemaVersion", 2).put("kind", "flow").put("title", "Orders").put("id", "orders").put("version", "1.0.0")
                .put("from", new JsonObject().put("adapter", "tick").put("connection", "acme/erp/inbox").put("schedule", new JsonObject().put("every", "30s")))
                .put("delivery", new JsonObject().put("mode", "at-most-once")).put("limits", new JsonObject().put("maxBodyBytes", 4096))
                .put("steps", new JsonArray().add(new JsonObject().put("type", "to").put("id", "a00001").put("name", "send").put("adapter", Doors.SCHEME)
                        .put("connection", "acme/erp/rest").put("settings", new JsonObject().put("level", "high"))));
        return PackageDraft.of("shop", version).file("flows/orders.yaml", flow.encodePrettily());
    }

    /** Moves the fake clock by {@code step} until {@code done}, at most ten steps, each given a moment to settle. */
    void advancedUntil(Duration step, BooleanSupplier done, String what) {
        advancedUntil(step, 10, done, what);
    }

    /** Moves the fake clock by {@code step} until {@code done}, at most {@code most} steps, each given a moment to settle. */
    void advancedUntil(Duration step, int most, BooleanSupplier done, String what) {
        for (int i = 0; i < most && !done.getAsBoolean(); i++) {
            rt.clock().advance(step);
            long settled = System.nanoTime() + Duration.ofMillis(200).toNanos();
            while (!done.getAsBoolean() && System.nanoTime() < settled) Thread.yield();
        }
        Spin.until(done, what);
    }

    @Test
    void aFlowFromAnAdapterInRoundsReceivesItsMessagesInARoundAtEachSlot() throws Exception {
        ticks.waiting.add("one");
        ticks.waiting.add("two");
        String commit = repos.commit(shop());
        OnVirtualThread.call(() -> deployments.deploy("shop", commit, Deployments.ANY, TestActors.named("test")));
        advancedUntil(Duration.ofSeconds(1), () -> doors.partner().sent().size() == 2, "the first round ran at the first tick that claimed, and both messages reached the flow");
        assertEquals(List.of("one", "two"), doors.partner().sent().stream().map(e -> e.body().whole().toString()).sorted().toList());
        // the flow may have sent both before the round looked at the queue a last time: a message left now is the next round's
        Spin.until(() -> ticks.ended.get() == 1 && inputs.released.get() == 1, "the round was over and released");
        ticks.waiting.add("three");
        rt.clock().advance(Duration.between(rt.clock().instant(), inputs.slot).minusMillis(1));
        assertEquals(1, inputs.granted.get(), "no round is granted before the next slot");
        assertEquals(1, ticks.rounds.get(), "no round before the next slot");
        advancedUntil(Duration.ofSeconds(1), () -> doors.partner().sent().size() == 3, "the round of the next slot");
        assertEquals(2, ticks.rounds.get());
    }

    /**
     * While the deploy saves its record the flow is shut and its input's barrier answers barred, also at the asks the clock's
     * moves bring. Once the record is written the flow opens: its input asks again at once and the node's queue ticks as soon as
     * it claims, so the first round is granted with the clock moved less than a barrier period since the opening.
     */
    @Test
    void anInputBarredWhileItsFlowIsShutIsGrantedItsFirstRoundSoonAfterTheFlowOpens() throws Exception {
        Ledger.Hold save = records.holdNextSave();
        String commit = repos.commit(shop());
        OnVirtualThread.Call<DeployResult> d = OnVirtualThread.start(() -> deployments.deploy("shop", commit, Deployments.ANY, TestActors.named("test")));
        DeploymentsRedeployTest.reachedWhile(d, save.reached(), "the deploy saves its record");
        for (int i = 0; i < 7; i++) {   // the input asks at the first move, and again a period later
            rt.clock().advance(Duration.ofSeconds(1));
            long settled = System.nanoTime() + Duration.ofMillis(200).toNanos();
            while (System.nanoTime() < settled) Thread.yield();
        }
        assertEquals(0, inputs.granted.get(), "no round is granted while the flow is shut");
        save.release();
        OnVirtualThread.join(d);
        advancedUntil(Duration.ofSeconds(1), 2, () -> inputs.granted.get() == 1, "the first round is granted within two seconds of the opening, not a barrier period later");
        Spin.until(() -> ticks.rounds.get() == 1, "and runs");
    }

    @Test
    void aRedeployNamesTheFlowWhoseInputInRoundsIsPaused() throws Exception {
        String first = repos.commit(shop());
        DeployResult deployed = OnVirtualThread.call(() -> deployments.deploy("shop", first, Deployments.ANY, TestActors.named("test")));
        assertEquals(List.of(), deployed.paused());
        String place = "acme/erp/inbox ";
        assertTrue(membership.inputs().has(place), "fixture: the deploy wrote the input's row");
        membership.inputs().pause(place);
        String second = repos.commit(shop("1.0.1"));
        DeployResult redeployed = OnVirtualThread.call(() -> deployments.deploy("shop", second, Deployments.ANY, TestActors.named("test")));
        assertEquals(List.of("shop/orders"), redeployed.paused(), "the pause the redeploy kept");
    }
}
