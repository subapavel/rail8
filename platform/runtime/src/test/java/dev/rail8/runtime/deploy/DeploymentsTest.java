package dev.rail8.runtime.deploy;

import dev.rail8.api.settings.Direction;
import dev.rail8.core.flow.EndpointUse;
import dev.rail8.api.Ack;
import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.Health;
import dev.rail8.api.NackException;
import dev.rail8.api.Runtime;
import dev.rail8.api.StepFactory;
import dev.rail8.core.dlq.InMemoryDlq;
import dev.rail8.core.dlq.Parked;
import dev.rail8.core.record.InMemoryMessageStore;
import dev.rail8.core.record.Snapshot;
import dev.rail8.runtime.deploy.DeployRefusedException.Kind;
import dev.rail8.runtime.git.CredentialsCheck;
import dev.rail8.runtime.git.GitSettings;
import dev.rail8.runtime.node.NodeConfig;
import dev.rail8.runtime.node.OnVirtualThread;
import dev.rail8.schemas.Schemas;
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
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * P1-09d1b (D-059, D-060 a/b): {@code Deployments} unpacks a package archive into {@code <dataDir>/packages/<name>/<sha256>/},
 * validates the whole package — every problem in one {@link Kind#INVALID} refusal, nothing started before every check
 * passed — builds and starts every flow under its qualified id {@code <package>/<flow>}, lists the flows and packages, and
 * stops them on close. Everything runs in memory: the {@link Doors} component on every endpoint (its producers a
 * {@code RecordingComponent}), in-memory message store, DLQ and work queue, and a fake clock that drives every timer —
 * worker ticks and stop deadlines — so nothing here waits on wall time.
 *
 * <p>Each package is committed to a {@link GitRepos} repository of its name and deployed at that commit, as
 * {@code deploy(repository, commit, actor)} on a node whose {@code RAIL8_GIT_BASE} names those repositories.
 */
class DeploymentsTest {

    static final String NODE = "node-1";
    static final Duration STOP_DEADLINE = Duration.ofSeconds(37);
    static final long DURABLE_MAX = 4096;
    static final long MAX_PACKAGE = 2L * 1024 * 1024;
    static final Duration BOUND = Duration.ofSeconds(10);

    @TempDir Path tmp;
    Path data;
    GitRepos repos;

    final FakeRuntime rt = FakeRuntime.create();
    final Doors doors = new Doors();
    final InMemoryMessageStore messages = new InMemoryMessageStore();
    final InMemoryDlq dlq = new InMemoryDlq();
    final List<CountDownLatch> holds = new CopyOnWriteArrayList<>();
    TracingTimer timer;
    CountingQueue queue;
    NodeConfig config;
    Deployments deployments;

    @BeforeEach
    void wire() {
        data = tmp.resolve("data");
        repos = new GitRepos(tmp.resolve("repos"));
        timer = new TracingTimer(rt.timer());
        queue = new CountingQueue(rt.clock());
        config = NodeConfig.from(env("dev"));
        deployments = deployments(config);
    }

    @AfterEach
    void releaseWhatACaseHeld() {
        for (CountDownLatch l : holds) l.countDown();
        doors.releaseAll();
    }

    // --- fixture

    Map<String, String> env(String rail8Env) {
        Map<String, String> env = new HashMap<>();
        env.put("RAIL8_ENV", rail8Env);
        env.put("RAIL8_NODE_ID", NODE);
        env.put("RAIL8_DATA_DIR", data.toString());
        env.put("RAIL8_STOP_DEADLINE", STOP_DEADLINE.toString());
        env.put("RAIL8_BLOB_DURABLE_MAX", Long.toString(DURABLE_MAX));
        env.put("RAIL8_MAX_PACKAGE_BYTES", Long.toString(MAX_PACKAGE));
        boolean deployed = !rail8Env.equals("dev") && !rail8Env.equals("ci");   // a deployed node reads its repositories over https only
        env.put("RAIL8_GIT_BASE", deployed ? GitRepos.UNSERVED : repos.base().toString());
        if (deployed) env.put("RAIL8_GIT_REF", "refs/heads/main");
        return env;
    }

    /** The node's runtime: the fake clock, the tracing timer over the fake one, the fake ids and blob store, {@link Doors} as the only component. */
    Runtime runtime() {
        return new Runtime(rt.clock(), timer, rt.ids(), rt.blobs(), rt.hasher(), Map.of(Doors.SCHEME, doors));
    }

    /**
     * The node's step factories (P1-09f): {@link OptionSchemaSteps.Sheet} and a {@link OptionSchemaSteps.Garbled} whose schema is not
     * JSON. No baseline package uses either type: an unused factory, whatever its schema, refuses nothing.
     */
    static final List<StepFactory> STEPS = List.of(new OptionSchemaSteps.Sheet(), new OptionSchemaSteps.Garbled(OptionSchemaSteps.Garbled.NOT_JSON));

    Deployments deployments(NodeConfig c) {
        return deployments(c, STEPS);
    }

    Deployments deployments(NodeConfig c, List<StepFactory> steps) {
        return new Deployments(c, runtime(), Map.of(Doors.SCHEME, doors), rt.clock(), timer, steps, List.of(), messages, dlq, queue, () -> 0L);
    }

    /**
     * {@code name} 1.0.0: {@code orders} (sync, 2.1.0, max 4096 B), {@code audit} (at-least-once, 1.0.3, max 1024 B) and {@code ping}
     * (at-most-once, 0.0.1, max 2048 B), each from its own {@code in} endpoint and each sending to the {@code out} endpoint {@code partner}.
     */
    static PackageDraft shop(String name) {
        return PackageDraft.of(name, "1.0.0")
                .endpoint("orders-in", "in", new JsonObject().put("path", "/orders"))
                .endpoint("audit-in", "in", new JsonObject().put("path", "/audit"))
                .endpoint("ping-in", "in", new JsonObject().put("path", "/ping"))
                .endpoint("partner", "out", new JsonObject().put("url", "rec://partner"))
                .flow("orders", "2.1.0", "sync", "orders-in", 4096, PackageDraft.toPartner())
                .flow("audit", "1.0.3", "at-least-once", "audit-in", 1024, PackageDraft.toPartner())
                .flow("ping", "0.0.1", "at-most-once", "ping-in", 2048, PackageDraft.toPartner());
    }

    /** {@code name} 1.0.0 with one in endpoint and one flow per entry of {@code flows} (flow id → delivery mode), each to {@code partner}. */
    static PackageDraft flows(String name, Map<String, String> flows) {
        PackageDraft p = PackageDraft.of(name, "1.0.0").endpoint("partner", "out", new JsonObject().put("url", "rec://partner"));
        flows.forEach((id, mode) -> p.endpoint(id + "-in", "in", new JsonObject().put("path", "/" + id)).flow(id, "1.0.0", mode, id + "-in", 1024, PackageDraft.toPartner()));
        return p;
    }

    /** Commits {@code p} to {@code repository}; the deploy of that commit on {@code d}, started. */
    OnVirtualThread.Call<DeployResult> deploying(Deployments d, String repository, PackageDraft p) {
        String commit = repos.commit(repository, p);
        return OnVirtualThread.start(() -> d.deploy(repository, commit, Deployments.ANY, TestActors.named("test")));
    }

    /** The package a deploy of {@code p}, committed to the repository of its name, answers. */
    DeployedPackage deploy(PackageDraft p) throws Exception {
        return OnVirtualThread.join(deploying(deployments, p.name(), p)).pkg();
    }

    DeployRefusedException refused(Deployments d, String repository, PackageDraft p) throws Exception {
        return joinRefused(deploying(d, repository, p), "the deploy of " + repository + " is refused");
    }

    DeployRefusedException refused(String repository, PackageDraft p) throws Exception {
        return refused(deployments, repository, p);
    }

    /** The refusal of a deploy of {@code commitOrRef} of {@code repository} on {@code d}. */
    static DeployRefusedException refused(Deployments d, String repository, String commitOrRef) {
        return assertThrows(DeployRefusedException.class, () -> OnVirtualThread.call(() -> d.deploy(repository, commitOrRef, Deployments.ANY, TestActors.named("test"))),
                "the deploy of " + repository + " at " + commitOrRef + " is refused");
    }

    /** A message sent through a consumer, and its answer. */
    record Sent(Envelope e, Future<Ack> answer) {
        String id() { return e.id(); }
    }

    Envelope envelope(String flow) {
        return rt.ingress(flow, Headers.empty(), Buffer.buffer("<order/>"));
    }

    /** A message delivered through the consumer the deploy built with the flow option {@code flow}, as that consumer would. */
    Sent send(String flow) {
        Envelope e = envelope(flow);
        return new Sent(e, doors.door(flow).deliver(e));
    }

    /** The next send to the partner is held until the case ends or counts the latch down. */
    CountDownLatch hold() {
        CountDownLatch l = doors.partner().holdNext(1);
        holds.add(l);
        return l;
    }

    static <T> T within(Future<T> f, String what) throws Exception {
        try {
            return f.await(BOUND.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException stuck) {
            return fail(what + ": not within " + BOUND);
        }
    }

    static void reached(CountDownLatch latch, String what, OnVirtualThread.Call<?> call) throws InterruptedException {
        if (!latch.await(BOUND.toMillis(), TimeUnit.MILLISECONDS)) {
            fail(what + ": not within " + BOUND + (call == null ? "" : "; the call sits at " + Arrays.toString(call.thread().getStackTrace())));
        }
    }

    /** The name of the directory a package of {@code content} is written into: the hex of its digest. */
    static String hex(String content) {
        return content.substring("sha256:".length());
    }

    /** The refusal {@code call} ends with, within {@link #BOUND}; anything else fails naming {@code what}. */
    static DeployRefusedException joinRefused(OnVirtualThread.Call<?> call, String what) throws Exception {
        try {
            Object ok = call.outcome().get(BOUND.toMillis(), TimeUnit.MILLISECONDS);
            return fail(what + ": the deploy was not refused, it answered " + ok);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof DeployRefusedException r) return r;
            throw new AssertionError(what + ": the deploy failed with something else than a refusal", e.getCause());
        } catch (TimeoutException stillRunning) {
            return fail(what + ": still running after " + BOUND + ", at " + Arrays.toString(call.thread().getStackTrace()));
        }
    }

    /** Spins (never sleeps) until {@code condition} holds; fails after 20 s naming what never happened. */
    static void until(BooleanSupplier condition, String what) {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) fail("not within 20 s: " + what);
            Thread.onSpinWait();
            Thread.yield();
        }
    }

    /** Every regular file below {@code dir}, relative, {@code /}-separated; empty when {@code dir} does not exist. */
    static List<String> regularFiles(Path dir) throws IOException {
        if (!Files.exists(dir)) return List.of();
        try (Stream<Path> s = Files.walk(dir)) {
            return s.filter(Files::isRegularFile).map(p -> dir.relativize(p).toString().replace('\\', '/')).sorted().toList();
        }
    }

    /** Every regular file below the data directory but its git cache, which keeps each commit fetched ({@link #regularFiles}). */
    List<String> unpacked() throws IOException {
        return regularFiles(data).stream().filter(f -> !f.startsWith("git/")).toList();
    }

    /** The entries directly in {@code dir}; empty when it does not exist. */
    static List<String> children(Path dir) throws IOException {
        if (!Files.exists(dir)) return List.of();
        try (Stream<Path> s = Files.list(dir)) {
            return s.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    /** A listed flow as one line: {@code <id> <pkg>@<packageVersion> commit=<commit|-> flow@<flowVersion> <delivery>}. */
    static Set<String> rows(List<DeployedFlow> flows) {
        return flows.stream().map(f -> f.id() + " " + f.pkg() + "@" + f.packageVersion() + " commit=" + f.commit().orElse("-") + " flow@" + f.flowVersion() + " " + f.delivery())
                .collect(Collectors.toSet());
    }

    static List<String> sorted(List<String> ids) {
        return ids.stream().sorted().toList();
    }

    static Map<String, String> files(DeployedPackage p) {
        Map<String, String> files = new TreeMap<>();
        p.files().forEach(f -> files.put(f.path(), f.sha256()));
        return files;
    }

    /** A config value that is an object, whichever map type carries it. */
    @SuppressWarnings("unchecked")
    static JsonObject json(Object value) {
        if (value instanceof JsonObject o) return o;
        if (value instanceof Map<?, ?> m) return new JsonObject((Map<String, Object>) m);
        return fail("an object, was " + value);
    }

    List<String> startEvents() {
        return doors.events().stream().filter(e -> e.startsWith("start ")).toList();
    }

    // --- a first deploy

    @Test
    void aFirstDeployStartsEveryFlowAndListsIt() throws Exception {
        PackageDraft shop = shop("shop");
        assertTrue(deployments.incomingDir().startsWith(data) && deployments.incomingDir().getFileName().toString().equals(".incoming"),
                "commits are written into .incoming under the data directory (one file system: the move is atomic): " + deployments.incomingDir());

        DeployedPackage p = deploy(shop);

        assertEquals("shop", p.name());
        assertEquals("1.0.0", p.version());
        assertEquals(Optional.of("shop"), p.repository());
        assertEquals(Optional.of(shop.commit()), p.commit(), "the commit's full id");
        assertEquals(shop.content(), p.content(), "the content digest of the package's files");
        assertEquals(List.of("shop/audit", "shop/orders", "shop/ping"), sorted(p.flows()), "every flow, by its qualified id");
        String at = " commit=" + shop.commit();
        assertEquals(Set.of("shop/audit shop@1.0.0" + at + " flow@1.0.3 at-least-once", "shop/orders shop@1.0.0" + at + " flow@2.1.0 sync",
                "shop/ping shop@1.0.0" + at + " flow@0.0.1 at-most-once"), rows(deployments.flows()), "flows() lists every flow of the package with its commit");
        assertEquals(List.of("shop"), deployments.packages().stream().map(DeployedPackage::name).toList(), "packages() lists the package");

        Path dir = data.resolve("packages").resolve("shop").resolve(hex(p.content()));
        for (Map.Entry<String, byte[]> f : shop.files().entrySet()) {
            assertArrayEquals(f.getValue(), Files.readAllBytes(dir.resolve(f.getKey())), "<dataDir>/packages/<name>/<content hex>/" + f.getKey());
        }
        assertEquals(List.of(), children(deployments.incomingDir()), "nothing is left in .incoming: the unpacked directory was moved");
        for (String flow : List.of("shop/orders", "shop/audit", "shop/ping")) assertTrue(doors.door(flow).started(), flow + "'s consumer started: " + doors.events());

        Sent sync = send("shop/orders");
        Ack reply = within(sync.answer(), "the sync answer");
        assertEquals(sync.id(), assertInstanceOf(Ack.Reply.class, reply, "a sync flow answers with its reply").reply().id());
        Sent alo = send("shop/audit");
        assertEquals(new Ack.Accepted(alo.id()), within(alo.answer(), "the at-least-once answer"), "an at-least-once flow accepts");
        Sent amo = send("shop/ping");
        assertInstanceOf(Ack.Accepted.class, within(amo.answer(), "the at-most-once answer"), "an at-most-once flow accepts");
        doors.partner().awaitSent(3);
        assertEquals(Set.of(sync.id(), alo.id(), amo.id()), doors.partner().sentTo("partner").stream().map(Envelope::id).collect(Collectors.toSet()),
                "every flow ran to its partner, the at-least-once one on its worker");
        assertEquals(List.of("shop/audit"), queue.enqueued(), "the at-least-once message was queued under the qualified flow id");

        int before = queue.claims().size();
        rt.clock().advance(Duration.ofHours(1));
        assertTrue(queue.claims().subList(before, queue.claims().size()).contains(NODE + " shop/audit"),
                "the at-least-once worker was started: it polls on its timer, as worker " + NODE + " (the node id): " + queue.claims());
    }

    /**
     * The node keeps each flow's title and its package's as the deployed files have them; a redeploy that renames both lists
     * the new titles.
     */
    @Test
    void theNodeKeepsTheTitlesOfTheDeployedFiles() throws Exception {
        PackageDraft shop = shop("shop");
        shop.manifest().put("title", "Shop orders");
        shop.flowDoc("orders").put("title", "Orders from the shop");

        DeployedPackage first = deploy(shop);

        assertEquals(Optional.of("Shop orders"), first.title());
        assertEquals(Map.of("shop/orders", "Orders from the shop", "shop/audit", "Flow audit", "shop/ping", "Flow ping"), titles(deployments.flows()));

        shop.manifest().put("title", "Shop");
        shop.flowDoc("orders").put("title", "Orders");
        DeployedPackage renamed = deploy(shop);

        assertEquals(Optional.of("Shop"), renamed.title());
        assertEquals("Orders", titles(deployments.flows()).get("shop/orders"));
        assertEquals(Optional.of("Shop"), deployments.packages().getFirst().title());
    }

    static Map<String, String> titles(List<DeployedFlow> flows) {
        Map<String, String> titles = new HashMap<>();
        for (DeployedFlow f : flows) titles.put(f.id(), f.title());
        return titles;
    }

    @Test
    void theNodeBuildsEachConsumerOverAnEntryOfItsFlow() throws Exception {
        deploy(shop("shop"));
        assertEquals(java.util.Set.of("shop/orders", "shop/audit", "shop/ping"), java.util.Set.copyOf(doors.entered()));
        assertEquals(doors.doors().size(), doors.entered().size(), "no consumer was built over a bare handler");
    }

    @Test
    void theConsumerGetsTheFlowIdAndTheFlowsMaxBody() throws Exception {
        deploy(shop("shop"));

        Map<String, Long> maxBody = Map.of("shop/orders", 4096L, "shop/audit", 1024L, "shop/ping", 2048L);
        Map<String, String> path = Map.of("shop/orders", "/orders", "shop/audit", "/audit", "shop/ping", "/ping");
        for (String flow : maxBody.keySet()) {
            Map<String, Object> options = doors.door(flow).cfg().options();
            assertEquals(flow, options.get("flow"), "the consumer option flow is the qualified flow id: " + options);
            assertInstanceOf(Number.class, options.get("maxBodyBytes"), "the consumer option maxBodyBytes is a number: " + options);
            assertEquals(maxBody.get(flow), ((Number) options.get("maxBodyBytes")).longValue(), "the consumer option maxBodyBytes is the flow's limit: " + options);
            assertEquals(path.get(flow), options.get("path"), "the endpoint's own config stays beside them: " + options);
        }
    }

    @Test
    void theEnvironmentOverlayReplacesConfigKeys() throws Exception {
        PackageDraft p = shop("shop");
        JsonObject inBase = new JsonObject().put("path", "/orders").put("level", "wrong").put("tags", new JsonObject().put("a", "x").put("b", "y"));
        p.endpointDoc("orders-in").put("config", inBase).put("environments", new JsonObject()
                .put("dev", new JsonObject().put("config", new JsonObject().put("level", "high").put("tags", new JsonObject().put("c", "z"))))
                .put("prod", new JsonObject().put("config", new JsonObject().put("path", "/prod").put("level", "low"))));
        p.endpointDoc("partner").put("config", new JsonObject().put("url", "rec://partner-base").put("tags", new JsonObject().put("a", "x"))).put("environments", new JsonObject()
                .put("dev", new JsonObject().put("config", new JsonObject().put("url", "rec://partner-dev")))
                .put("prod", new JsonObject().put("config", new JsonObject().put("url", "rec://partner-prod"))));
        assertFalse(EndpointUse.check(Doors.FORMS, Direction.IN, inBase.getMap()).isEmpty(), "fixture: the base config alone fails the component's forms (level: wrong)");

        deploy(p);   // the node is dev: the component's schema judges the config with dev's keys laid over it

        Map<String, Object> in = doors.door("shop/orders").cfg().options();
        assertEquals("high", in.get("level"), "dev's overlay replaced the key: " + in);
        assertEquals(new JsonObject().put("c", "z"), json(in.get("tags")), "an overlaid key is replaced as a whole, never merged: " + in);
        assertEquals("/orders", in.get("path"), "a key the overlay does not name stays; prod's overlay is not dev's: " + in);
        List<dev.rail8.api.EndpointConfig> partner = doors.producerConfigs("partner");
        assertFalse(partner.isEmpty(), "fixture: the flows' producers were built");
        for (dev.rail8.api.EndpointConfig c : partner) {
            assertEquals("rec://partner-dev", c.options().get("url"), "an out endpoint is overlaid too: " + c.options());
            assertEquals(new JsonObject().put("a", "x"), json(c.options().get("tags")), "and keeps the keys the overlay does not name: " + c.options());
        }
    }

    // --- validation

    static Arguments rule(String name, Consumer<PackageDraft> breaks, List<List<String>> expected) {
        return Arguments.of(name, breaks, expected);
    }

    /** Each rule of the validation, broken alone; then every rule that leaves the documents readable, broken together. */
    static Stream<Arguments> invalidPackages() {
        Map<String, Consumer<PackageDraft>> one = new LinkedHashMap<>();
        Map<String, List<String>> words = new LinkedHashMap<>();
        one.put("a document its schema refuses", p -> p.endpoint("spare", "sideways", new JsonObject()));
        words.put("a document its schema refuses", List.of("endpoints/spare.yaml at '/direction'"));
        one.put("dependencies", p -> p.manifest().put("dependencies", new JsonArray().add(new JsonObject().put("name", "common").put("version", "1.0.0"))));
        words.put("dependencies", List.of("dependencies"));
        one.put("a scheme no component on the node serves", p -> p.endpoint("archive", "sftp", "out", new JsonObject().put("url", "sftp://archive")));
        words.put("a scheme no component on the node serves", List.of("archive", "sftp"));
        one.put("a config the component's schema refuses once the environment's keys are laid over it", p -> p.endpointDoc("audit-in")
                .put("environments", new JsonObject().put("dev", new JsonObject().put("config", new JsonObject().put("level", "wrong")))));
        words.put("a config the component's schema refuses once the environment's keys are laid over it", List.of("audit-in", "level"));
        one.put("an in endpoint that sets flow", p -> p.endpointDoc("orders-in").getJsonObject("config").put("flow", "mine"));
        words.put("an in endpoint that sets flow", List.of("orders-in", "flow"));
        one.put("an in endpoint that sets maxBodyBytes", p -> p.endpointDoc("ping-in").getJsonObject("config").put("maxBodyBytes", 10));
        words.put("an in endpoint that sets maxBodyBytes", List.of("ping-in", "maxBodyBytes"));
        one.put("one from endpoint for two flows", p -> p.flow("refunds", "1.0.0", "sync", "orders-in", 1024, PackageDraft.toPartner()));
        words.put("one from endpoint for two flows", List.of("orders-in", "orders", "refunds"));
        one.put("a flow FlowDefinition refuses", p -> p.flowDoc("ping").getJsonObject("limits").put("maxInFlightBytes", 1024));
        words.put("a flow FlowDefinition refuses", List.of("ping", "maxInFlightBytes"));
        one.put("an at-least-once flow above the durable bound", p -> p.flowDoc("audit").getJsonObject("limits").put("maxBodyBytes", DURABLE_MAX + 1));
        words.put("an at-least-once flow above the durable bound", List.of("audit", Long.toString(DURABLE_MAX)));

        Map<String, Consumer<PackageDraft>> build = new LinkedHashMap<>();
        build.put("a sync flow whose pipeline does not build", p -> p.flowDoc("orders").put("steps", new JsonArray().add(new JsonObject().put("type", "frobnicate").put("name", "f"))));
        words.put("a sync flow whose pipeline does not build", List.of("orders", "frobnicate"));
        build.put("an at-least-once flow whose worker does not build", p -> p.flowDoc("audit").put("steps", new JsonArray().add(new JsonObject().put("type", "stamp").put("name", "s"))));
        words.put("an at-least-once flow whose worker does not build", List.of("audit", "stamp"));
        build.put("a consumer its component refuses to build", p -> p.endpointDoc("ping-in").getJsonObject("config").put("refuse", "no door today"));
        words.put("a consumer its component refuses to build", List.of("ping", "no door today"));

        List<Arguments> rows = new ArrayList<>();
        Stream.of(one, build).forEach(rules -> rules.forEach((name, breaks) -> rows.add(rule(name, breaks, List.of(words.get(name))))));
        rows.addAll(stepOptions());
        rows.add(rule("a file that does not parse (load stops at it)", p -> p.file("flows/broken.yaml", "id: [unclosed\n"), List.of(List.of("flows/broken.yaml"))));
        for (Map<String, Consumer<PackageDraft>> rules : List.of(one, build)) {
            List<List<String>> all = rules.keySet().stream().map(words::get).toList();
            rows.add(rule("all at once: " + rules.keySet(), p -> rules.values().forEach(b -> b.accept(p)), all));
        }
        return rows.stream();
    }

    /**
     * P1-09f: a step's options (the step map without {@code type}, {@code name}, {@code retryable}) are judged by its factory's
     * {@code configSchema()}; a problem is the line {@code flow '<flow>' step <n> '<name>' (type '<type>') option at '<path>': <message>},
     * n the 1-based position in {@code steps}. Each row breaks only the steps it names, so rows never overwrite each other.
     */
    static List<Arguments> stepOptions() {
        return List.of(
                rule("a step option its factory's schema refuses (template: 7, the second step)",
                        p -> steps(p, "orders", OptionSchemaSteps.Sheet.step("good", "maps/order.xsl"), OptionSchemaSteps.Sheet.step("bad", 7)),
                        List.of(List.of("flow '", "orders'", "step 2 'bad' (type 'sheet') option at '/template'"))),
                rule("a step option its factory's schema requires is missing",
                        p -> steps(p, "audit", OptionSchemaSteps.Sheet.step("bare", null)),
                        List.of(List.of("flow '", "audit'", "step 1 'bare' (type 'sheet') option at ''", "template"))),
                rule("two bad steps in two flows are both reported",
                        p -> {
                            steps(p, "orders", OptionSchemaSteps.Sheet.step("bad", 7));
                            steps(p, "audit", OptionSchemaSteps.Sheet.step("bare", null));
                        },
                        List.of(List.of("orders'", "step 1 'bad' (type 'sheet') option at '/template'"),
                                List.of("audit'", "step 1 'bare' (type 'sheet') option at ''", "template"))),
                rule("two bad steps in one flow are both reported",
                        p -> steps(p, "ping", OptionSchemaSteps.Sheet.step("first", 7), OptionSchemaSteps.Sheet.step("second", "")),
                        List.of(List.of("ping'", "step 1 'first' (type 'sheet') option at '/template'"),
                                List.of("ping'", "step 2 'second' (type 'sheet') option at '/template'"))),
                rule("a step option its factory's schema refuses inside a local process (named and numbered by its place in the run)",
                        p -> {
                            steps(p, "orders", OptionSchemaSteps.Sheet.step("good", "maps/order.xsl"), call("enrich", "prepare"));
                            p.flowDoc("orders").put("processes", new JsonObject().put("prepare", new JsonObject()
                                    .put("steps", new JsonArray().add(OptionSchemaSteps.Sheet.step("fine", "x.xsl")).add(OptionSchemaSteps.Sheet.step("bad", 7)))));
                        },
                        List.of(List.of("orders'", "step 3 'enrich/bad' (type 'sheet') option at '/template'"))),
                rule("a step factory whose configSchema is not a schema",
                        p -> steps(p, "orders", new JsonObject().put("type", OptionSchemaSteps.Garbled.TYPE).put("name", "g")),
                        List.of(List.of("orders'", "garbled"))));
    }

    /** A step that runs the local process {@code process} of its flow. */
    static JsonObject call(String name, String process) {
        return new JsonObject().put("type", "process").put("name", name).put("process", process);
    }

    /** Sets flow {@code flow}'s steps to {@code steps} followed by the send to {@code partner}. */
    static void steps(PackageDraft p, String flow, JsonObject... steps) {
        JsonArray all = new JsonArray();
        for (JsonObject s : steps) all.add(s);
        p.flowDoc(flow).put("steps", all.addAll(PackageDraft.toPartner()));
    }

    /**
     * One 422 carries every problem (a line per problem, each naming what is wrong), and nothing of the package starts, is listed or
     * stays on disk. A problem line never carries an absolute path. "All at once" rows break several rules in one package: each
     * shows up. The build rules (pipeline, worker, consumer) are broken together in a package whose documents are all valid.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidPackages")
    void everyInvalidPackageIs422WithAllProblemsAndNothingStarts(String rule, Consumer<PackageDraft> breaks, List<List<String>> expected) throws Exception {
        PackageDraft p = shop("shop");
        breaks.accept(p);

        DeployRefusedException refused = refused("shop", p);

        String all = refused.error() + "\n  " + String.join("\n  ", refused.problems());
        assertEquals(Kind.INVALID, refused.kind(), rule + ": " + all);
        assertFalse(refused.error().isBlank(), "the 422 has an error line");
        for (List<String> problem : expected) {
            assertTrue(refused.problems().stream().anyMatch(l -> problem.stream().allMatch(l::contains)), rule + ": a problem line names " + problem + ":\n  " + all);
        }
        for (String l : refused.problems()) {
            assertFalse(l.contains(tmp.toString()) || l.contains(tmp.toRealPath().toString()), "a problem line names no absolute path: " + l);
        }
        assertEquals(List.of(), startEvents(), "no consumer of the invalid package was started: " + doors.events());
        assertEquals(List.of(), deployments.flows(), "nothing is listed");
        assertEquals(List.of(), deployments.packages(), "no package is listed");
        assertEquals(List.of(), unpacked(), "the unpacked package is deleted");
        rt.clock().advance(Duration.ofHours(1));
        assertEquals(List.of(), queue.claims(), "no worker of the invalid package polls");
    }

    /**
     * P1-09f positive control: a step whose options its factory's schema accepts deploys as before. The step also carries
     * {@code retryable}, and the schema allows no key but {@code template}: the structural keys are not judged as options.
     */
    @Test
    void aStepWhoseOptionsMatchItsSchemaDeploys() throws Exception {
        PackageDraft p = shop("shop");
        steps(p, "orders", OptionSchemaSteps.Sheet.step("good", "maps/order.xsl").put("retryable", true), OptionSchemaSteps.Sheet.step("again", "x.xsl"));
        assertTrue(Schemas.check(OptionSchemaSteps.Sheet.SCHEMA, new JsonObject().put("template", "x.xsl")).valid(), "fixture: the options alone pass");
        assertFalse(Schemas.check(OptionSchemaSteps.Sheet.SCHEMA, OptionSchemaSteps.Sheet.step("good", "x.xsl")).valid(),
                "fixture: the whole step map (type, name) fails the schema");

        DeployedPackage deployed = deploy(p);

        assertEquals(List.of("shop/audit", "shop/orders", "shop/ping"), sorted(deployed.flows()), "the package deployed");
        Sent sync = send("shop/orders");
        assertEquals(sync.id(), assertInstanceOf(Ack.Reply.class, within(sync.answer(), "the sync answer"), "the flow runs its sheet steps").reply().id());
    }

    /**
     * A flow whose steps call a local process deploys and runs: the process's steps run where the call stands, and their options
     * are judged by their factory's schema like any step's.
     */
    @Test
    void aFlowThatCallsALocalProcessDeploysAndRunsItsSteps() throws Exception {
        PackageDraft p = shop("shop");
        steps(p, "orders", call("enrich", "prepare"), OptionSchemaSteps.Sheet.step("after", "x.xsl"));
        p.flowDoc("orders").put("processes", new JsonObject().put("prepare", new JsonObject()
                .put("steps", new JsonArray().add(OptionSchemaSteps.Sheet.step("good", "maps/order.xsl")).add(OptionSchemaSteps.Sheet.step("again", "x.xsl")))));

        DeployedPackage deployed = deploy(p);

        assertEquals(List.of("shop/audit", "shop/orders", "shop/ping"), sorted(deployed.flows()), "the package deployed");
        Sent sync = send("shop/orders");
        assertEquals(sync.id(), assertInstanceOf(Ack.Reply.class, within(sync.answer(), "the sync answer"), "the flow runs its steps").reply().id());
    }

    /**
     * P1-09f [A]: a step's {@code recording} is the platform's key (FlowBuilder hands it to {@code RecordingPolicy.from}), not a
     * factory option: a step type whose schema allows no key but {@code template} still deploys and runs with {@code recording} set.
     */
    @Test
    void aStepThatSetsRecordingIsNotJudgedByItsFactorysSchema() throws Exception {
        JsonObject recording = new JsonObject().put("level", "ends").put("payload", "metadata-only");
        PackageDraft p = shop("shop");
        steps(p, "orders", OptionSchemaSteps.Sheet.step("good", "maps/order.xsl").put("recording", recording));
        assertFalse(Schemas.check(OptionSchemaSteps.Sheet.SCHEMA, new JsonObject().put("template", "x.xsl").put("recording", recording)).valid(),
                "fixture: the factory's schema refuses recording as an option");

        DeployedPackage deployed = deploy(p);

        assertEquals(List.of("shop/audit", "shop/orders", "shop/ping"), sorted(deployed.flows()), "the package deployed");
        Sent sync = send("shop/orders");
        assertEquals(sync.id(), assertInstanceOf(Ack.Reply.class, within(sync.answer(), "the sync answer"), "the flow runs its sheet step").reply().id());
    }

    /**
     * P1-09f: a factory whose {@code configSchema()} cannot be used as a schema — not JSON, JSON but no object, a keyword of the wrong
     * shape, a {@code $ref} to nowhere (each throws out of {@code Schemas.check}) — is one 422 problem line naming the step type, never
     * an exception out of the deploy; nothing starts.
     */
    @ParameterizedTest
    @ValueSource(strings = {OptionSchemaSteps.Garbled.NOT_JSON, "[1]", "{\"required\":\"stylesheet\"}", "{\"$ref\":\"#/nowhere\"}"})
    void aStepFactoryWhoseConfigSchemaIsNotASchemaIsOneProblemLineNamingTheType(String schema) throws Exception {
        Deployments d = deployments(config, List.of(new OptionSchemaSteps.Garbled(schema)));
        PackageDraft p = shop("shop");
        steps(p, "orders", new JsonObject().put("type", OptionSchemaSteps.Garbled.TYPE).put("name", "g"));

        DeployRefusedException refused = refused(d, "shop", p);

        assertEquals(Kind.INVALID, refused.kind(), refused.error() + " " + refused.problems());
        assertEquals(1, refused.problems().size(), "one line for the step whose factory's schema is unusable: " + refused.problems());
        assertTrue(refused.problems().getFirst().contains(OptionSchemaSteps.Garbled.TYPE), "the line names the step type: " + refused.problems());
        assertEquals(List.of(), startEvents(), "nothing started: " + doors.events());
        assertEquals(List.of(), d.flows(), "nothing is listed");
    }

    /** P1-09f: an unknown step type stays the one "does not build" problem; the option check adds no second line for it. */
    @Test
    void anUnknownStepTypeIsOnlyItsDoesNotBuildLine() throws Exception {
        PackageDraft p = shop("shop");
        steps(p, "orders", new JsonObject().put("type", "frobnicate").put("name", "f").put("template", 7));

        DeployRefusedException refused = refused("shop", p);

        assertEquals(Kind.INVALID, refused.kind(), refused.error() + " " + refused.problems());
        assertEquals(1, refused.problems().size(), "one line: " + refused.problems());
        assertTrue(refused.problems().getFirst().contains("does not build") && refused.problems().getFirst().contains("frobnicate"),
                "the line is the build problem naming the type: " + refused.problems());
    }

    /** A flow's {@code from} names the endpoint it consumes: one with direction {@code out} is a producer, and the package is refused. */
    @Test
    void aFromEndpointWithDirectionOutIs422() throws Exception {
        PackageDraft p = PackageDraft.of("shop", "1.0.0")
                .endpoint("orders-in", "in", new JsonObject().put("path", "/orders"))
                .endpoint("partner", "out", new JsonObject().put("url", "rec://partner"))
                .flow("orders", "1.0.0", "sync", "orders-in", 1024, PackageDraft.toPartner())
                .flow("loop", "1.0.0", "sync", "partner", 1024, PackageDraft.toPartner());

        DeployRefusedException refused = refused("shop", p);

        assertEquals(Kind.INVALID, refused.kind(), refused.error() + " " + refused.problems());
        assertTrue(refused.problems().stream().anyMatch(l -> l.contains("loop") && l.contains("partner")),
                "a problem names the flow and its out endpoint: " + refused.problems());
        assertEquals(List.of(), doors.events(), "no consumer was built, on the out endpoint or any other: " + doors.events());
        assertEquals(List.of(), deployments.flows());
        assertEquals(List.of(), unpacked(), "the unpacked package is deleted");
    }

    @Test
    void atLeastOnceAtTheDurableBoundDeploysOneAboveIs422() throws Exception {
        assertEquals(DURABLE_MAX, config.blobs().durableMax(), "fixture: RAIL8_BLOB_DURABLE_MAX");
        PackageDraft edge = flows("edge", Map.of("audit", "at-least-once", "orders", "sync"));
        edge.flowDoc("audit").getJsonObject("limits").put("maxBodyBytes", DURABLE_MAX);
        edge.flowDoc("orders").getJsonObject("limits").put("maxBodyBytes", 2 * DURABLE_MAX);   // the bound is the at-least-once flows' only

        DeployedPackage deployed = deploy(edge);

        assertEquals(List.of("edge/audit", "edge/orders"), sorted(deployed.flows()), "at the bound it deploys; a sync flow above it too");
        assertEquals(DURABLE_MAX, ((Number) doors.door("edge/audit").cfg().options().get("maxBodyBytes")).longValue());

        PackageDraft over = flows("over", Map.of("audit", "at-least-once"));
        over.flowDoc("audit").getJsonObject("limits").put("maxBodyBytes", DURABLE_MAX + 1);
        DeployRefusedException refused = refused("over", over);

        assertEquals(Kind.INVALID, refused.kind(), refused.error() + " " + refused.problems());
        assertTrue(refused.problems().stream().anyMatch(l -> l.contains("audit") && l.contains(Long.toString(DURABLE_MAX))),
                "a problem names the flow and the bound RAIL8_BLOB_DURABLE_MAX: " + refused.problems());
        assertFalse(doors.events().stream().anyMatch(e -> e.startsWith("start over/")), "nothing of the refused package started: " + doors.events());
    }

    // --- refusals before the unpack

    /**
     * A deployed environment takes deploys: a bad repository name, a bad commit and a ref are 400 before anything is fetched, and a
     * commit goes on to its fetch, here from a git host no one serves: the node's FAILED, never a 403.
     */
    @Test
    void aDeployInADeployedEnvironmentGoesOnToTheFetch() throws Exception {
        NodeConfig prod = NodeConfig.from(env("prod"));
        assertTrue(prod.deployed(), "fixture: prod is a deployed environment");
        Deployments d = deployments(prod);
        String commit = repos.commit(shop("shop"));
        assertEquals(Kind.BAD_REQUEST, refused(d, "Shop!", commit).kind(), "the repository is checked first (deploy order 1)");
        assertEquals(Kind.BAD_REQUEST, refused(d, "shop", "not a ref").kind(), "and the commit");
        assertEquals(Kind.BAD_REQUEST, refused(d, "shop", "refs/heads/main").kind(), "a ref is refused in a deployed environment");

        DeployRefusedException refused = refused(d, "shop", commit);

        assertEquals(Kind.FAILED, refused.kind(), "the deploy fetched, and the unserved git host failed it: " + refused.error());
        assertEquals(List.of(), doors.events(), "no consumer was built");
    }

    // --- identity (D-060 a)

    @Test
    void twoPackagesWithTheSameFlowIdBothDeployAndAreListedQualified() throws Exception {
        PackageDraft shop = PackageDraft.of("shop", "1.0.0")
                .endpoint("in", "in", new JsonObject().put("path", "/shop")).endpoint("partner", "out", new JsonObject().put("url", "rec://shop-partner"))
                .flow("orders", "2.1.0", "sync", "in", 4096, PackageDraft.toPartner());
        PackageDraft store = PackageDraft.of("store", "3.0.0")
                .endpoint("in", "in", new JsonObject().put("path", "/store")).endpoint("partner", "out", new JsonObject().put("url", "rec://store-partner"))
                .flow("orders", "5.0.0", "sync", "in", 4096, PackageDraft.toPartner());

        DeployedPackage a = deploy(shop);
        DeployedPackage b = deploy(store);

        assertEquals(List.of("shop/orders"), a.flows());
        assertEquals(List.of("store/orders"), b.flows());
        assertEquals(Set.of("shop/orders shop@1.0.0 commit=" + shop.commit() + " flow@2.1.0 sync", "store/orders store@3.0.0 commit=" + store.commit()
                + " flow@5.0.0 sync"), rows(deployments.flows()),
                "flow ids are unique per package only: both are listed, qualified");
        assertEquals(Set.of("shop", "store"), deployments.packages().stream().map(DeployedPackage::name).collect(Collectors.toSet()));
        assertEquals("/shop", doors.door("shop/orders").cfg().options().get("path"), "each package's consumer has its own endpoint's config");
        assertEquals("/store", doors.door("store/orders").cfg().options().get("path"));

        Map<String, String> version = Map.of("shop/orders", "2.1.0", "store/orders", "5.0.0");
        for (String flow : version.keySet()) {
            Sent m = send(flow);
            assertInstanceOf(Ack.Reply.class, within(m.answer(), flow + "'s answer"), flow + " runs");
            List<Snapshot> timeline = messages.timeline(m.id()).await();
            assertFalse(timeline.isEmpty(), "fixture: " + flow + " records its messages");
            for (Snapshot s : timeline) {
                assertEquals(flow, s.flow(), "a snapshot names the qualified flow");
                assertEquals(flow + "@" + version.get(flow), s.versions().get("flow"), "the flow version is the qualified id's: " + s.versions());
            }
        }
    }

    // --- one deploy at a time

    @Test
    void aDeployWhileOneRunsIs409() throws Exception {
        Doors.Gate gate = doors.holdStart(1);
        OnVirtualThread.Call<DeployResult> running = deploying(deployments, "shop", shop("shop"));
        reached(gate.reached(), "the first deploy starts its first consumer", running);

        DeployRefusedException refused = joinRefused(deploying(deployments, "store", shop("store")),
                "a deploy while another runs answers at once (it does not wait for the lock)");

        assertEquals(Kind.CONFLICT, refused.kind(), refused.error());
        assertFalse(refused.error().isBlank());
        assertFalse(running.isDone(), "the first deploy still waits on its consumer's start");
        assertFalse(Files.exists(data.resolve("packages").resolve("store")), "the refused package was never unpacked");
        gate.release();
        assertEquals("shop", OnVirtualThread.join(running).pkg().name(), "the first deploy completes");
        assertEquals("store", deploy(shop("store")).name(), "the lock is free again once the first deploy is done");
    }

    /** A directory an earlier node left at {@code <name>/<content hex>} (nothing deployed here) is replaced by the write, not merged. */
    @Test
    void aLeftoverDirectoryOfTheSameContentIsReplaced() throws Exception {
        PackageDraft p = shop("shop");
        Path dir = data.resolve("packages").resolve("shop").resolve(hex(p.content()));
        Files.createDirectories(dir.resolve("flows"));
        Files.writeString(dir.resolve("stale.txt"), "left by an earlier node");
        Files.writeString(dir.resolve("package.yaml"), "not the archive's manifest");

        DeployedPackage deployed = deploy(p);

        assertEquals(List.of("shop/audit", "shop/orders", "shop/ping"), sorted(deployed.flows()));
        assertEquals(new ArrayList<>(p.files().keySet()), regularFiles(dir), "the directory holds exactly the commit's files: the leftover was replaced");
        assertArrayEquals(p.files().get("package.yaml"), Files.readAllBytes(dir.resolve("package.yaml")));
    }

    // --- a refusal cleans up

    /** After a refusal at any stage past the name checks no file of the package is left under the data directory. */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"a manifest whose name is a path", "an invalid package", "a consumer that does not start"})
    void aRefusedDeployLeavesNoDirectory(String why) throws Exception {
        PackageDraft p = shop("shop");
        Kind expected;
        switch (why) {
            case "a manifest whose name is a path" -> {
                p.manifest().put("name", "../escaped");
                expected = Kind.INVALID;
            }
            case "an invalid package" -> {
                p.manifest().put("dependencies", new JsonArray().add(new JsonObject().put("name", "common").put("version", "1.0.0")));
                expected = Kind.INVALID;
            }
            case "a consumer that does not start" -> {
                doors.failStart(2, "address in use");
                expected = Kind.FAILED;
            }
            default -> throw new IllegalArgumentException(why);
        }

        DeployRefusedException refused = refused("shop", p);

        assertEquals(expected, refused.kind(), why + ": " + refused.error() + " " + refused.problems());
        assertEquals(List.of(), unpacked(), "no file of the package is left under the data directory");
        assertFalse(Files.exists(data.resolve("packages").resolve("shop")), "the refused first deploy of shop leaves no packages/shop/ directory");
        assertFalse(Files.exists(data.resolve("escaped")), "nor one its manifest's name points at");
        assertEquals(List.of(), children(deployments.incomingDir()), "nothing is left in .incoming");
        assertTrue(regularFiles(tmp).stream().allMatch(f -> f.startsWith("repos/") || f.startsWith("data/git/")),
                "nothing was written outside the data directory and the git cache either: " + regularFiles(tmp));
        assertEquals(List.of(), deployments.flows());
        assertEquals(List.of(), deployments.packages());
    }

    // --- start

    /**
     * The package's fourth consumer start fails (whichever flow it is); the three before it started, one of them a sync flow with
     * a message in flight at the partner. The refusal is a 500 naming the flow; every flow of the package stops — deliveries with a
     * zero deadline (the message in flight is cancelled at once, the clock never moves), workers, consumers — its directory is
     * deleted and its name is free again; another package's flow keeps running.
     */
    @Test
    void aFailedStartStopsThePackagesFlowsAnd500s() throws Exception {
        deploy(flows("store", Map.of("orders", "sync")));
        Set<String> otherListed = rows(deployments.flows());
        Map<String, String> modes = new LinkedHashMap<>();
        modes.put("audit", "at-least-once");
        modes.put("orders", "sync");
        modes.put("refunds", "sync");
        modes.put("relay", "at-least-once");
        PackageDraft shop = flows("shop", modes);
        Doors.Gate fourth = doors.holdStart(4);
        OnVirtualThread.Call<DeployResult> deploying = deploying(deployments, "shop", shop);
        reached(fourth.reached(), "the package's fourth consumer start", deploying);

        List<Doors.Door> shopDoors = doors.doors().stream().filter(d -> d.flow().startsWith("shop/")).toList();
        List<Doors.Door> started = shopDoors.stream().filter(Doors.Door::started).toList();
        assertEquals(3, started.size(), "fixture: three consumers of the package started before the fourth start: " + doors.events());
        Doors.Door sync = started.stream().filter(d -> d.flow().equals("shop/orders") || d.flow().equals("shop/refunds")).findFirst().orElseThrow();
        hold();
        Envelope inFlight = envelope(sync.flow());
        Future<Ack> inFlightAnswer = sync.deliver(inFlight);
        doors.partner().awaitSent(1);

        fourth.fail("address in use");
        DeployRefusedException refused = joinRefused(deploying, "the failed start answers without the clock moving (its deliveries stop with a zero deadline)");

        assertEquals(Kind.FAILED, refused.kind(), refused.error());
        assertTrue(refused.error().startsWith("flow '" + fourth.door().flow() + "' did not start: "), "names the flow by its qualified id: " + refused.error());
        assertTrue(refused.error().contains("address in use"), "and the cause: " + refused.error());
        Ack cancelled = within(inFlightAnswer, "the answer to the message in flight");
        Ack.Nack nack = assertInstanceOf(Ack.Nack.class, cancelled, "the message in flight is cancelled, not drained: " + cancelled);
        assertTrue(nack.retryable(), "its sender may try again: " + nack);
        assertTrue(nack.reason().contains(Duration.ZERO.toString()), "cancelled by a stop with a zero deadline: " + nack.reason());
        for (Doors.Door d : shopDoors) assertTrue(d.stopped(), d + " was stopped: " + doors.events());
        for (Doors.Door d : started) {
            Ack a = within(d.deliver(envelope(d.flow())), d + "'s answer after the failed start");
            assertTrue(a instanceof Ack.Nack n && n.retryable(), d + "'s delivery was stopped: it refuses a new message, was " + a);
        }
        int claims = queue.claims().size();
        rt.clock().advance(Duration.ofHours(1));
        assertEquals(claims, queue.claims().size(), "no worker of the package polls any more: " + queue.claims());
        assertFalse(doors.door("store/orders").stopped(), "another package's flow keeps running");
        assertEquals(otherListed, rows(deployments.flows()), "only the other package's flows are listed");
        assertEquals(List.of("store"), deployments.packages().stream().map(DeployedPackage::name).toList());
        assertFalse(Files.exists(data.resolve("packages").resolve("shop").resolve(hex(shop.content()))), "the package's directory is deleted");

        assertEquals(4, deploy(shop).flows().size(), "the name is free: the same package deploys once its consumers start");
    }

    // --- versions on every message

    @Test
    void messagesCarryPackageAndCommitNoCommitKeyWithoutOne() throws Exception {
        PackageDraft shop = shop("shop");
        deploy(shop);

        Sent m = send("shop/orders");
        assertInstanceOf(Ack.Reply.class, within(m.answer(), "the sync answer"));
        List<Snapshot> timeline = messages.timeline(m.id()).await();
        assertFalse(timeline.isEmpty(), "fixture: the flow records its messages");
        for (Snapshot s : timeline) {
            assertEquals("shop/orders", s.flow());
            assertEquals(Map.of("flow", "shop/orders@2.1.0", "package", "shop@1.0.0", "commit", shop.commit()), s.versions(), "snapshot " + s.stepName());
        }

        doors.partner().failNext(1, () -> new NackException("partner refused", false));   // CORE-14a: a final failure parks at once
        Sent parked = send("shop/audit");
        assertEquals(new Ack.Accepted(parked.id()), within(parked.answer(), "the at-least-once answer"));
        until(() -> dlq.size() == 1, "the worker parks the message the partner refused");
        Parked row = dlq.get(parked.id()).await().orElseThrow();
        assertEquals("shop/audit", row.flow(), "a DLQ row names the qualified flow");
        assertEquals(Map.of("flow", "shop/audit@1.0.3", "package", "shop@1.0.0", "commit", shop.commit()), row.versions(), "a DLQ row carries the same versions");

        PackageDraft store = shop("store");
        store.manifest().put("version", "3.0.0");
        Path folder = store.folderIn(tmp.resolve("folders"));
        OnVirtualThread.call(() -> deployments.deploy("store", folder));   // a deploy from a folder: no commit
        Sent n = send("store/orders");
        assertInstanceOf(Ack.Reply.class, within(n.answer(), "the sync answer"));
        List<Snapshot> noCommit = messages.timeline(n.id()).await();
        assertFalse(noCommit.isEmpty(), "fixture: the flow records its messages");
        for (Snapshot s : noCommit) {
            assertEquals(Map.of("flow", "store/orders@2.1.0", "package", "store@3.0.0"), s.versions(), "without a commit there is no commit key: " + s.stepName());
        }
    }

    // --- close

    /**
     * Close stops every flow in parallel: the worker first (its tick is cancelled when its consumer's stop is called), then the
     * delivery with the node's stop deadline and the consumer together. A message in flight that answers in time drains; one
     * still in flight at the deadline (on the fake clock: not a millisecond before) is cancelled; close returns once both are
     * answered. A deploy while closing, and after, is 503.
     */
    @Test
    void closeStopsWorkersThenDrainsDeliveryAndConsumerAndRefusesDeploys503() throws Exception {
        Map<String, String> modes = new LinkedHashMap<>();
        modes.put("audit", "at-least-once");
        modes.put("orders", "sync");
        modes.put("refunds", "sync");
        deploy(flows("shop", modes));
        List<TracingTimer.Task> ticks = timer.live();
        assertEquals(1, ticks.size(), "fixture: the at-least-once worker's poll tick is the only live timer task: " + timer.all());
        AtomicReference<Boolean> tickLiveAtAuditStop = new AtomicReference<>();
        doors.onStop(d -> { if (d.flow().equals("shop/audit")) tickLiveAtAuditStop.set(ticks.get(0).live()); });
        CountDownLatch ordersHeld = hold();
        Sent orders = send("shop/orders");
        doors.partner().awaitSent(1);
        hold();
        Sent refunds = send("shop/refunds");
        doors.partner().awaitSent(2);

        OnVirtualThread.Call<Void> closing = OnVirtualThread.start(deployments::close);

        until(() -> doors.door("shop/audit").stopped() && doors.door("shop/orders").stopped() && doors.door("shop/refunds").stopped(),
                "close stops every flow's consumer while two of them still drain a message: in parallel, not one flow after the other");
        assertEquals(Boolean.FALSE, tickLiveAtAuditStop.get(), "the worker was stopped before its consumer: its tick was cancelled first");
        assertFalse(orders.answer().isComplete() || refunds.answer().isComplete(), "both messages are still in flight");
        assertFalse(closing.isDone(), "close waits for them");
        assertEquals(Kind.STOPPING, refused("store", shop("store")).kind(), "a deploy while closing is 503");
        until(() -> timer.all().stream().filter(t -> t.owner().equals("Delivery") && t.delay().equals(STOP_DEADLINE)).count() >= 2,
                "both deliveries with a message in flight were stopped with the node's stop deadline " + STOP_DEADLINE + " (their deadline timers): " + timer.all());

        ordersHeld.countDown();
        Ack drained = within(orders.answer(), "the drained message's answer");
        assertEquals(orders.id(), assertInstanceOf(Ack.Reply.class, drained, "a message answered in time drains: " + drained).reply().id());
        assertFalse(closing.isDone(), "close still waits for the other message");
        rt.clock().advance(STOP_DEADLINE.minusMillis(1));
        assertFalse(refunds.answer().isComplete(), "not cancelled a millisecond before the stop deadline " + STOP_DEADLINE);
        assertFalse(closing.isDone());
        rt.clock().advance(Duration.ofMillis(1));
        Ack cancelled = within(refunds.answer(), "the answer at the deadline");
        Ack.Nack nack = assertInstanceOf(Ack.Nack.class, cancelled, "a message still in flight at the deadline is cancelled: " + cancelled);
        assertTrue(nack.retryable() && nack.reason().contains(STOP_DEADLINE.toString()), "by the node's stop deadline (RAIL8_STOP_DEADLINE): " + nack);
        OnVirtualThread.join(closing);

        DeployRefusedException after = refused("store", shop("store"));
        assertEquals(Kind.STOPPING, after.kind(), "a deploy after close is 503: " + after.error());
        assertFalse(after.error().isBlank());
    }

    @Test
    void closeWaitsForARunningDeployThenStopsItsFlows() throws Exception {
        Doors.Gate gate = doors.holdStart(1);
        OnVirtualThread.Call<DeployResult> deploying = deploying(deployments, "shop", shop("shop"));
        reached(gate.reached(), "the deploy starts its first consumer", deploying);

        OnVirtualThread.Call<Void> closing = OnVirtualThread.start(deployments::close);

        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (true) {   // 409 while the deploy holds the lock and close has not begun; 503 once it has
            DeployRefusedException r = refused("store", shop("store"));
            if (r.kind() == Kind.STOPPING) break;
            assertEquals(Kind.CONFLICT, r.kind(), "before close begins a deploy meets the running one: " + r.error());
            if (System.nanoTime() > deadline) fail("close never began refusing deploys");
            Thread.onSpinWait();
        }
        assertFalse(closing.isDone(), "close waits for the running deploy");
        assertFalse(deploying.isDone(), "fixture: the deploy is still held");
        assertFalse(doors.doors().stream().anyMatch(Doors.Door::stopped), "nothing is stopped while the deploy runs: " + doors.events());

        gate.release();
        assertEquals("shop", OnVirtualThread.join(deploying).pkg().name(), "the running deploy completes");
        OnVirtualThread.join(closing);
        for (String flow : List.of("shop/orders", "shop/audit", "shop/ping")) {
            assertTrue(doors.door(flow).stopped(), "close then stops the flows that deploy started: " + flow + " " + doors.events());
        }
    }

    @Test
    void closeRethrowsTheFirstStopFailureAfterEveryFlowStopped() throws Exception {
        Map<String, String> modes = new LinkedHashMap<>();
        modes.put("audit", "at-least-once");
        modes.put("orders", "sync");
        modes.put("refunds", "sync");
        deploy(flows("shop", modes));
        doors.failStop("shop/orders", "socket stuck");
        CountDownLatch held = hold();
        Sent refunds = send("shop/refunds");
        doors.partner().awaitSent(1);

        OnVirtualThread.Call<Void> closing = OnVirtualThread.start(deployments::close);

        until(() -> doors.doors().stream().allMatch(Doors.Door::stopped), "close stops every consumer");
        assertFalse(closing.isDone(), "orders' stop failed at once, but close waits until every flow has stopped: refunds still drains");
        held.countDown();
        assertInstanceOf(Ack.Reply.class, within(refunds.answer(), "the drained answer"));
        Exception thrown = assertThrows(Exception.class, () -> OnVirtualThread.join(closing), "close rethrows the stop failure");
        List<String> chain = new ArrayList<>();
        for (Throwable t = thrown; t != null; t = t.getCause()) chain.add(String.valueOf(t.getMessage()));
        assertTrue(chain.stream().anyMatch(m -> m.contains("socket stuck")), "the failure rethrown is orders' stop failure: " + chain);
        int claims = queue.claims().size();
        rt.clock().advance(Duration.ofHours(1));
        assertEquals(claims, queue.claims().size(), "the at-least-once worker was stopped all the same");
    }

    // --- files

    @Test
    void aDeployRecordsEveryFileWithItsHash() throws Exception {
        byte[] binary = new byte[256];
        for (int i = 0; i < binary.length; i++) binary[i] = (byte) i;
        PackageDraft p = shop("shop").file("flows/map.xsl", "<xsl:stylesheet version=\"3.0\" xmlns:xsl=\"http://www.w3.org/1999/XSL/Transform\"/>")
                .file("fixtures/deep/sample.bin", binary).file("README.md", "notes");
        rt.clock().advance(Duration.ofMinutes(90));
        Instant at = rt.clock().instant();

        DeployedPackage deployed = deploy(p);

        Map<String, String> expected = new TreeMap<>();
        p.files().forEach((path, bytes) -> expected.put(path, PackageDraft.sha256(bytes)));
        assertEquals(expected, files(deployed), "every file of the commit (no directory), by its /-separated path from the package root, with its SHA-256");
        assertEquals(at, deployed.deployedAt(), "deployedAt is the node's clock at the deploy");
        assertEquals(Optional.of(p.commit()), deployed.commit());
        DeployedPackage listed = deployments.packages().stream().filter(x -> x.name().equals("shop")).findFirst().orElseThrow();
        assertEquals(expected, files(listed), "packages() carries the same files");
        assertEquals(at, listed.deployedAt());
        assertEquals(p.content(), listed.content());
    }

    // --- the check of the git credentials

    /** Waits until the check scheduled its next run on the node's timer. */
    void nextCheckScheduled() {
        until(() -> timer.live().stream().anyMatch(t -> t.owner().equals("CredentialsCheck")), "the next check of the git credentials is scheduled");
    }

    /**
     * The node's check of the git credentials asks about a repository it runs. Once the git host no longer shows that repository,
     * as a host answers for a repository a token no longer reaches, the next check finds the credentials REFUSED, and the node
     * serves messages all the same: its flows run, its health names nothing.
     */
    @Test
    void refusedCredentialsLeaveTheNodeServingMessages() throws Exception {
        deploy(shop("shop"));
        CredentialsCheck check = deployments.credentials().orElseThrow();
        try {
            check.start();
            nextCheckScheduled();
            assertEquals(CredentialsCheck.State.WORKING, check.last().orElseThrow().state(), "the first check, at the start: " + check.last());

            Files.move(tmp.resolve("repos"), tmp.resolve("repos-gone"));   // the host no longer shows the repository
            rt.clock().advance(GitSettings.CHECK_EVERY_DEFAULT);
            until(() -> check.last().orElseThrow().state() == CredentialsCheck.State.REFUSED, "the next check finds the credentials refused");
            assertEquals("shop at HEAD: not found", check.last().orElseThrow().reason());

            assertEquals(Health.up(), deployments.health(), "the node is healthy for traffic");
            Sent sync = send("shop/orders");
            assertInstanceOf(Ack.Reply.class, within(sync.answer(), "the sync answer"), "a sync flow answers with its reply");
            Sent alo = send("shop/audit");
            assertEquals(new Ack.Accepted(alo.id()), within(alo.answer(), "the at-least-once answer"));
            doors.partner().awaitSent(2);
        } finally {
            check.close();
        }
    }
}
