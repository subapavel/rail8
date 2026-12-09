package dev.rail8.runtime.deploy;

import dev.rail8.api.Ack;
import dev.rail8.api.Component;
import dev.rail8.api.Consumer;
import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.Health;
import dev.rail8.api.Inbound;
import dev.rail8.api.NackException;
import dev.rail8.api.Outbound;
import dev.rail8.api.Producer;
import dev.rail8.api.Runtime;
import dev.rail8.api.Secret;
import dev.rail8.api.settings.Field;
import dev.rail8.api.settings.Forms;
import dev.rail8.api.settings.Settings;
import dev.rail8.core.admission.Targets;
import dev.rail8.core.cache.InMemoryCache;
import dev.rail8.core.dlq.InMemoryDlq;
import dev.rail8.core.dlq.Parked;
import dev.rail8.core.flow.SequentialIntake;
import dev.rail8.core.flow.WorkSignals;
import dev.rail8.core.flow.Workers;
import dev.rail8.core.node.Inputs;
import dev.rail8.core.record.InMemoryMessageStore;
import dev.rail8.core.record.Page;
import dev.rail8.runtime.config.Actor;
import dev.rail8.runtime.config.Change;
import dev.rail8.runtime.config.ConfigRefusal;
import dev.rail8.runtime.config.ConfigStore;
import dev.rail8.runtime.config.ConnectionState;
import dev.rail8.runtime.config.InMemoryEnvironment;
import dev.rail8.runtime.config.MemoryConfigStores;
import dev.rail8.runtime.config.Ref;
import dev.rail8.runtime.deploy.DeploymentStore.ConnectionUse;
import dev.rail8.runtime.node.NodeConfig;
import dev.rail8.runtime.node.OnVirtualThread;
import dev.rail8.runtime.refusal.RefusalCode;
import dev.rail8.runtime.secret.MemorySecretStores;
import dev.rail8.runtime.secret.SecretStore;
import dev.rail8.steps.xslt.SaxonXml;
import dev.rail8.testkit.FakeRuntime;
import io.vertx.core.Future;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static dev.rail8.runtime.deploy.DeploymentsTest.within;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A deploy of flows of {@code schemaVersion: 2}: the checks against the environment, which defines every system and connection,
 * the refusal of a package that carries a system file, the record it writes, the sends and the sender through the environment's
 * values, and a sender started again when its connection changes.
 */
class DeploymentsConnectionsTest {

    /** The connection form of this test's adapter: a required {@code url} where it is, and a {@code token} secret. */
    static final Settings CONNECTION = Settings.of(Field.text("url", "URL", "Where it is.").required().server(),
            Field.secret("token", "Token", "Its login."));

    @TempDir Path tmp;
    GitRepos repos;
    final FakeRuntime rt = FakeRuntime.create();
    final InMemoryDeploymentStore pool = new InMemoryDeploymentStore();
    /** The node's store: {@link #pool}, whose next save a case can hold. */
    final Ledger records = new Ledger(line -> {}, pool);
    final InMemoryEnvironment env = new InMemoryEnvironment("dev");
    final MemorySecretStores stores = new MemorySecretStores();
    final Doors doors = new Doors().describe(CONNECTION);
    /** The adapter the node runs: {@link #doors} unless a case set another. */
    Component adapter = doors;
    /** The node's inputs: {@link OneNodeInputs}, whose start barrier a case can hold closed. */
    final BarredInputs inputs = new BarredInputs(new OneNodeInputs(rt.clock()));
    Deployments deployments;
    SecretStore store;
    InMemoryDlq dlq;
    CountingQueue queue;
    Workers workers;

    @AfterEach
    void close() throws Exception {
        doors.releaseAll();
        records.releaseAll();
        if (deployments != null) OnVirtualThread.call(() -> {
            deployments.close();
            return null;
        });
    }

    /** The node of this test, over {@link #env} and a secret store of its own. */
    Deployments node() {
        return node("node-1");
    }

    /** The node {@code id} of this test, over {@link #env}, the repositories and the pool of the test, and a secret store of its own. */
    Deployments node(String id) {
        repos = new GitRepos(tmp.resolve("repos"));
        Map<String, String> variables = new HashMap<>(DeploymentsSecretStoreTest.KEY);
        variables.put("RAIL8_ENV", "dev");
        variables.put("RAIL8_INSTALLATION", "test");
        variables.put("RAIL8_NODE_ID", id);
        variables.put("RAIL8_DATA_DIR", tmp.resolve(id).toString());
        variables.put("RAIL8_GIT_BASE", repos.base().toString());
        store = stores.start(id, variables, rt.clock(), rt.timer());
        NodeConfig config = NodeConfig.from(variables);
        config = config.withSecrets(config.secrets().withStore(store));
        Map<String, Component> components = Map.of(Doors.SCHEME, adapter);
        Runtime runtime = new Runtime(rt.clock(), rt.timer(), rt.ids(), rt.blobs(), rt.hasher(), components);
        InMemoryMessageStore messages = new InMemoryMessageStore();
        queue = new CountingQueue(rt.clock());
        dlq = new InMemoryDlq();
        workers = new Workers();
        deployments = new Deployments(config, runtime, components, rt.clock(), rt.timer(), List.of(), new SaxonXml().languages(), messages, dlq, queue,
                () -> 0L, records, new SequentialIntake(messages, queue, workers, "node-1"), inputs,
                new Targets(config.targets().defaults(), config.targets().overrides(), rt.timer()), () -> true, workers, WorkSignals.NONE,
                new InMemoryCache(rt.clock(), InMemoryCache.MAX_ENTRIES, InMemoryCache.MAX_BYTES), 0, env, () -> 0L);
        return deployments;
    }

    DeployResult deploy(PackageDraft p) throws Exception {
        String commit = repos.commit(p);
        return OnVirtualThread.call(() -> deployments.deploy(p.name(), commit, Deployments.ANY, TestActors.named("test")));
    }

    DeployRefusedException refused(PackageDraft p) {
        String commit = repos.commit(p);
        return assertThrows(DeployRefusedException.class, () -> OnVirtualThread.call(() -> deployments.deploy(p.name(), commit, Deployments.ANY,
                TestActors.named("test"))));
    }

    /** {@code p} with a system file at {@code path}: a YAML whose {@code kind} is {@code system}, which no package carries. */
    static PackageDraft withSystemFile(PackageDraft p, String path) {
        return p.file(path, "schemaVersion: 1\nkind: system\nname: erp\nconnections:\n  rest:\n    adapter: rec\n");
    }

    /** What the line that refuses a system file says after its path. */
    static final String SYSTEM_FILE_LINE = "a system file: a system and its connections are set in the environment, never in a package; delete this file";

    /** The line that refuses the system file at {@code path}. */
    static String systemFile(String path) {
        return path + ": " + SYSTEM_FILE_LINE;
    }

    /** A flow {@code id} of {@code schemaVersion: 2}: from {@code from}, delivery {@code mode}, one send step to {@code to}. */
    static PackageDraft withFlow(PackageDraft p, String id, String mode, String from, String to) {
        return withFlow(p, id, new JsonObject().put("mode", mode), from, to);
    }

    /** A flow {@code id} of {@code schemaVersion: 2} as {@link #withFlow(PackageDraft, String, String, String, String)}, of {@code delivery}. */
    static PackageDraft withFlow(PackageDraft p, String id, JsonObject delivery, String from, String to) {
        JsonObject doc = new JsonObject().put("schemaVersion", 2).put("kind", "flow").put("title", "Flow " + id).put("id", id).put("version", "1.0.0")
                .put("from", new JsonObject().put("adapter", Doors.SCHEME).put("connection", from))
                .put("delivery", delivery).put("limits", new JsonObject().put("maxBodyBytes", 4096))
                .put("steps", new JsonArray().add(new JsonObject().put("type", "to").put("id", "a00001").put("name", "send").put("adapter", Doors.SCHEME)
                        .put("connection", to).put("settings", new JsonObject().put("level", "high"))));
        return p.file("flows/" + id + ".yaml", doc.encodePrettily());
    }

    /** The package {@code erp} with no flow, which {@link #withFlow} fills. */
    static PackageDraft erp() {
        return PackageDraft.of("erp", "1.0.0");
    }

    /** The package {@code shop}: the flow {@code orders}, from {@code acme/erp/inbox} to {@code acme/erp/rest}. */
    static PackageDraft shop() {
        return withFlow(PackageDraft.of("shop", "1.0.0"), "orders", "sync", "acme/erp/inbox", "acme/erp/rest");
    }

    /** The values of a connection of this test's adapter, at {@code version}. */
    static ConnectionState values(long version, String url) {
        return new ConnectionState.Values(Doors.SCHEME, version, Map.of("url", url), Optional.empty());
    }

    /** {@link #env} serving both connections of {@code acme/erp}, with its instance name. */
    void serving() {
        env.connection("acme/erp/inbox", values(1, "rec://inbox")).connection("acme/erp/rest", values(2, "rec://rest"))
                .instanceName("acme/erp", "ACME-ERP-DEV");
    }

    /** A message the sync flow {@code flow} answers with its partner's reply. */
    void accept(String flow) throws Exception {
        Envelope e = rt.ingress(flow, Headers.empty(), Buffer.buffer("<order/>"));
        Doors.Door door = doors.door(flow);
        assertInstanceOf(Ack.Reply.class, within(door.deliver(e), door + "'s answer"), "fixture: " + door + " answers");
    }

    /**
     * A deploy writes, with its record, every connection its flows reach and the generation it checked; its sender and its send
     * step get the environment's values.
     */
    @Test
    void aDeployRecordsItsUsesAndTheGenerationAndItsFlowGetsTheValues() throws Exception {
        node();
        serving();
        deploy(withFlow(erp(), "orders", "sync", "acme/erp/inbox", "acme/erp/rest"));

        assertEquals(List.of(new ConnectionUse("erp", "erp/orders", "from", "acme/erp/inbox", Doors.SCHEME, "in", false, Optional.empty()),
                new ConnectionUse("erp", "erp/orders", "a00001", "acme/erp/rest", Doors.SCHEME, "out", false, Optional.empty())),
                within(pool.connectionUses(), "uses"));
        assertEquals(Optional.of(env.current().generation()), pool.configGeneration("erp"));

        assertEquals("rec://inbox", doors.door("erp/orders").cfg().options().get("url"), "the sender gets the connection's values");
        accept("erp/orders");
        assertEquals(List.of("rec://rest"), doors.producerConfigs("acme/erp/rest").stream().map(c -> c.options().get("url")).toList(),
                "the send step's producer is built from the connection's values");
    }

    /** Once a deploy started its flows, the producer of each connection they send through is built before their first message. */
    @Test
    void aDeployBuildsTheProducerOfEachConnectionItsFlowsSendThroughAheadOfTheFirstMessage() throws Exception {
        node();
        serving();
        deploy(withFlow(erp(), "orders", "sync", "acme/erp/inbox", "acme/erp/rest"));

        DeploymentsRetriesTest.until(() -> doors.producerConfigs("acme/erp/rest").size() == 1, () -> "the send step's producer is built");
        accept("erp/orders");
        assertEquals(1, doors.producerConfigs("acme/erp/rest").size(), "the first message takes the producer built ahead of it");
    }

    /** A connection administrator who also gives consent, as the configuration's store records its writes. */
    static final Actor ADMIN = new Actor(TestActors.named("admin"), true);

    /** {@code change} written to {@code ref} of {@code config}, its expect the etag of the object as it is, or of no row. */
    static void write(ConfigStore config, Ref ref, Function<String, Change> change) {
        String etag;
        try {
            etag = config.read(ref).etag();
        } catch (ConfigRefusal none) {
            etag = none.object().orElseThrow().etag();
        }
        config.write(ADMIN, ref, change.apply(etag));
    }

    /** A connection of {@code config} at {@code key} named {@code name}, of the store's adapter {@code web}. */
    static void connection(ConfigStore config, String key, String name) {
        write(config, Ref.connection(key), etag -> new Change.Save(etag, "web", Map.of("url", "https://plain.example/api", "inbox", "/in"),
                Optional.empty(), Optional.of(name)));
    }

    /**
     * The configuration of {@link #theSystemsAreTheUsedOnesByTheirNamesAndWithEveryRowAlsoTheUnusedOnes}: the partner ACME
     * Corporation and the partner Initech, which no system names; the used system {@code acme/erp} as ACME ERP under ACME,
     * with its used connection {@code acme/erp/rest} as REST API and the unused one {@code acme/erp/archive} as Archive, its
     * used {@code acme/erp/inbox} without a row; the unused system Billing with its connection SFTP outbox; and a system
     * removed since.
     */
    ConfigStore configured() {
        ConfigStore config = new MemoryConfigStores().start("node-1", 1, store, rt.clock());
        String acme = config.create(ADMIN, new ConfigStore.Create.Partner("ACME Corporation", Optional.of("The customer."))).json().getString("key");
        config.create(ADMIN, new ConfigStore.Create.Partner("Initech", Optional.empty()));
        write(config, Ref.system("acme/erp"), etag -> new Change.SaveSystem(etag, "ACME-ERP-DEV", Optional.of("ACME ERP")));
        write(config, Ref.system("acme/erp"), etag -> new Change.Name(etag, Optional.empty(), Optional.of(Optional.of("Orders and invoices.")),
                Optional.of(Optional.of(acme))));
        connection(config, "acme/erp/rest", "REST API");
        connection(config, "acme/erp/archive", "Archive");
        String billing = config.create(ADMIN, new ConfigStore.Create.System("Billing", Optional.empty(), Optional.empty(), "BILL-DEV")).json().getString("key");
        connection(config, billing + "/sftp-outbox", "SFTP outbox");
        String gone = config.create(ADMIN, new ConfigStore.Create.System("Books", Optional.empty(), Optional.empty(), "BOOKS")).json().getString("key");
        write(config, Ref.system(gone), Change.Remove::new);
        write(config, Ref.system(gone), etag -> new Change.Activate(etag, Optional.empty(), Optional.empty()));
        return config;
    }

    /**
     * The systems are those the uses name, no system file defining any, each with only its used connections, by their names in
     * the configuration, a used connection with no row unnamed; every row of the configuration but a removed one joins them when
     * asked, with every partner. Each connection has its state in the environment, {@code missing} where it sets none, and the
     * flows of every package that reach it with their titles and their package's repository, never a value; no entry names a
     * package of its own.
     */
    @Test
    void theSystemsAreTheUsedOnesByTheirNamesAndWithEveryRowAlsoTheUnusedOnes() throws Exception {
        node();
        serving();
        env.connection("acme/erp/files", values(3, "rec://files"));
        deploy(withFlow(erp(), "invoices", "sync", "acme/erp/inbox", "acme/erp/files"));
        env.remove("acme/erp/files");
        String shopCommit = repos.commit("shop-repository", shop());
        OnVirtualThread.call(() -> deployments.deploy("shop-repository", shopCommit, Deployments.ANY, TestActors.named("test")));
        env.connection("acme/erp/inbox", new ConnectionState.Values(Doors.SCHEME, 1, Map.of("url", "rec://inbox"),
                Optional.of(new ConnectionState.Stop("ops", Instant.parse("2026-11-26T10:00:00Z")))));
        ConfigStore config = configured();

        JsonObject used = OnVirtualThread.call(() -> deployments.systems(Optional.of(config), false));
        JsonObject acme = new JsonObject("""
                {"key": "acme/erp", "name": "ACME ERP", "description": "Orders and invoices.", "party": {"key": "acme-corporation", "name": "ACME Corporation"},
                 "instanceName": "ACME-ERP-DEV",
                 "connections": [
                   {"key": "acme/erp/rest", "name": "REST API", "description": null, "adapter": "rec", "state": "set",
                    "flows": [{"flow": {"id": "shop/orders", "title": "Flow orders"}, "package": {"name": "shop", "title": "Package shop", "repository": "shop-repository"}, "path": "a00001", "labels": [{"name": "send", "type": "to"}]}]},
                   {"key": "acme/erp/files", "name": null, "description": null, "adapter": "rec", "state": "missing",
                    "flows": [{"flow": {"id": "erp/invoices", "title": "Flow invoices"}, "package": {"name": "erp", "title": "Package erp", "repository": "erp"}, "path": "a00001", "labels": [{"name": "send", "type": "to"}]}]},
                   {"key": "acme/erp/inbox", "name": null, "description": null, "adapter": "rec", "state": "stopped",
                    "flows": [{"flow": {"id": "erp/invoices", "title": "Flow invoices"}, "package": {"name": "erp", "title": "Package erp", "repository": "erp"}, "path": "from", "labels": null},
                              {"flow": {"id": "shop/orders", "title": "Flow orders"}, "package": {"name": "shop", "title": "Package shop", "repository": "shop-repository"}, "path": "from", "labels": null}]}]}
                """);
        assertEquals(new JsonObject().put("environment", "dev")
                .put("parties", new JsonArray().add(new JsonObject().put("key", "acme-corporation").put("name", "ACME Corporation").put("description", "The customer.")))
                .put("systems", new JsonArray().add(acme)), used, "only what a use names");

        JsonObject every = OnVirtualThread.call(() -> deployments.systems(Optional.of(config), true));
        JsonObject withArchive = acme.copy();
        withArchive.getJsonArray("connections").add(0, new JsonObject().put("key", "acme/erp/archive").put("name", "Archive").putNull("description")
                .put("adapter", "web").put("state", "missing").put("flows", new JsonArray()));
        assertEquals(new JsonObject().put("environment", "dev")
                .put("parties", new JsonArray().add(new JsonObject().put("key", "acme-corporation").put("name", "ACME Corporation").put("description", "The customer."))
                        .add(new JsonObject().put("key", "initech").put("name", "Initech").putNull("description")))
                .put("systems", new JsonArray().add(withArchive).add(new JsonObject("""
                        {"key": "billing", "name": "Billing", "description": null, "party": null, "instanceName": null,
                         "connections": [{"key": "billing/sftp-outbox", "name": "SFTP outbox", "description": null, "adapter": "web", "state": "missing", "flows": []}]}
                        """))), every, "every row but the removed one, the systems of no partner last");
        assertTrue(!every.encode().contains("rec://") && !every.encode().contains("plain.example"), "no value of a connection");
    }

    /**
     * Each connection a flow reaches that the environment cannot serve is one line naming the flow, the step, the key and the
     * environment, never a value; so is a system without an instance name. A stopped connection is not refused.
     */
    @Test
    void eachConnectionTheEnvironmentCannotServeIsALineOfTheRefusal() throws Exception {
        node();
        PackageDraft p = withFlow(erp(), "orders", "sync", "acme/erp/inbox", "acme/erp/rest");
        p = withFlow(p, "invoices", "sync", "acme/erp/inbox", "globex/erp/rest");
        env.connection("acme/erp/inbox", new ConnectionState.Values(Doors.SCHEME, 1, Map.of("url", "rec://inbox"),
                        Optional.of(new ConnectionState.Stop("ops", Instant.parse("2026-11-26T10:00:00Z")))))
                .connection("acme/erp/rest", new ConnectionState.Values(Doors.SCHEME, 2, Map.of(), Optional.empty()))
                .connection("globex/erp/rest", new ConnectionState.Values(Doors.SCHEME, 3, Map.of("url", "rec://globex", "token", "secret://globex-token"),
                        Optional.empty()))
                .instanceName("acme/erp", "ACME-ERP-DEV");

        DeployRefusedException refused = refused(p);
        assertEquals(RefusalCode.PACKAGE_INVALID, refused.code());
        assertEquals(List.of(
                "flow 'invoices' step 'send' connection 'globex/erp/rest' in the environment 'dev': not set: its field 'token': secret "
                        + "'secret://globex-token' is not set: enter it in the secret store",
                "flow 'invoices' step 'send' system 'globex/erp' has no instance name in the environment 'dev'",
                "flow 'orders' step 'send' connection 'acme/erp/rest' in the environment 'dev': incomplete for the out direction: url (required)"),
                refused.problems().stream().sorted().toList());
        assertEquals(List.of(), within(pool.connectionUses(), "uses"), "a refused deploy writes nothing");
    }

    /**
     * A package that carries system files is refused, one line for each naming the file and what replaces it, whatever the
     * file's name and folder; a validate of it answers the same lines. Nothing is recorded and nothing runs.
     */
    @Test
    void aPackageWithSystemFilesIsRefusedALineForEachAndNothingIsRecorded() throws Exception {
        node();
        serving();
        PackageDraft p = withFlow(erp(), "orders", "sync", "acme/erp/inbox", "acme/erp/rest");
        p = withSystemFile(withSystemFile(p, "systems/acme-erp.yaml"), "billing/folder.yaml");
        List<String> lines = List.of(systemFile("billing/folder.yaml"), systemFile("systems/acme-erp.yaml"));

        DeployRefusedException refused = refused(p);
        assertEquals(RefusalCode.PACKAGE_INVALID, refused.code());
        assertEquals(lines, refused.problems());
        Path dir = p.folderIn(tmp.resolve("checkout"));
        assertEquals(lines, OnVirtualThread.call(() -> deployments.validate("erp", dir)), "a validate finds the same");

        assertEquals(List.of(), deployments.packages(), "nothing deployed");
        assertEquals(List.of(), deployments.flows(), "nothing runs");
        assertEquals(List.of(), within(pool.connectionUses(), "uses"), "nothing recorded");
        assertEquals(Optional.empty(), pool.configGeneration("erp"), "no generation recorded");
    }

    /** A rollback is a deploy of an earlier commit: one whose package holds a system file is refused, and the version running stays. */
    @Test
    void aRollbackToACommitThatHoldsASystemFileIsRefused() throws Exception {
        node();
        serving();
        String earlier = repos.commit(withSystemFile(withFlow(erp(), "orders", "sync", "acme/erp/inbox", "acme/erp/rest"), "systems/acme-erp.yaml"));
        deploy(withFlow(PackageDraft.of("erp", "1.0.1"), "orders", "sync", "acme/erp/inbox", "acme/erp/rest"));

        DeployRefusedException refused = assertThrows(DeployRefusedException.class, () -> OnVirtualThread.call(() -> deployments.deploy("erp", earlier,
                Deployments.ANY, TestActors.named("test"))));
        assertEquals(List.of(systemFile("systems/acme-erp.yaml")), refused.problems());
        assertEquals(List.of("erp 1.0.1"), deployments.packages().stream().map(p -> p.name() + " " + p.version()).toList(), "the version running stays");
    }

    /**
     * A clean package deploys over the systems and connections the environment sets; two packages whose flows name one system
     * both deploy, and either undeploys while the other's flows still name it.
     */
    @Test
    void twoPackagesNamingOneSystemDeployAndEitherUndeploysFirst() throws Exception {
        node();
        serving();
        deploy(withFlow(erp(), "orders", "sync", "acme/erp/inbox", "acme/erp/rest"));
        deploy(withFlow(PackageDraft.of("shop", "1.0.0"), "invoices", "sync", "acme/erp/inbox", "acme/erp/rest"));
        assertEquals(List.of("erp/orders RUNNING", "shop/invoices RUNNING"),
                deployments.flows().stream().map(f -> f.id() + " " + f.state()).sorted().toList());

        OnVirtualThread.call(() -> deployments.undeploy("erp", Deployments.ANY, TestActors.named("test")));
        assertEquals(List.of("shop/invoices"), deployments.flows().stream().map(DeployedFlow::id).toList());
        assertEquals(List.of("shop"), within(pool.connectionUses(), "uses").stream().map(ConnectionUse::deployment).distinct().toList());

        deploy(withFlow(erp(), "orders", "sync", "acme/erp/inbox", "acme/erp/rest"));
        OnVirtualThread.call(() -> deployments.undeploy("shop", Deployments.ANY, TestActors.named("test")));
        assertEquals(List.of("erp/orders"), deployments.flows().stream().map(DeployedFlow::id).toList());
        OnVirtualThread.call(() -> deployments.undeploy("erp", Deployments.ANY, TestActors.named("test")));
        assertEquals(List.of(), within(pool.connectionUses(), "uses"), "the undeploys take their uses");
    }

    /** A package that drops a flow drops the uses of its connections with it. */
    @Test
    void aPackageDropsAFlowAndItsUsesTogether() throws Exception {
        node();
        serving();
        deploy(withFlow(erp(), "orders", "sync", "acme/erp/inbox", "acme/erp/rest"));
        deploy(PackageDraft.of("erp", "1.0.1"));
        assertEquals(List.of(), within(pool.connectionUses(), "uses"));
    }

    /** {@link Doors} as a polling adapter: a sender polls its connection at the place its {@code address} names, {@code *} without one. */
    record Polling(Doors inner) implements Component {
        @Override public String scheme() { return inner.scheme(); }
        @Override public Forms forms() { return inner.forms(); }
        @Override public Consumer consumer(Inbound in, Function<Envelope, Future<Ack>> handler) { return inner.consumer(in, handler); }
        @Override public Producer producer(Outbound out) { return inner.producer(out); }
        @Override public Future<Health> health() { return inner.health(); }
        @Override public Optional<String> target(Outbound out) { return inner.target(out); }
        @Override public Optional<String> polledPlace(Inbound in) {
            return Optional.of(in.connection().orElseThrow().key() + " " + in.settings().getOrDefault("address", "*"));
        }
    }

    /** Two senders never poll one place of a connection: two flows of one package, nor a flow of another package. */
    @Test
    void twoSendersNeverPollOnePlaceOfAConnection() throws Exception {
        adapter = new Polling(doors);
        node();
        serving();
        deploy(erp());
        DeployRefusedException twice = refused(withFlow(shop(), "returns", "sync", "acme/erp/inbox", "acme/erp/rest"));
        assertEquals(1, twice.problems().size(), "" + twice.problems());
        assertTrue(twice.problems().getFirst().endsWith("polls: two senders never poll one place of a connection"), "" + twice.problems());

        deploy(shop());
        DeployRefusedException other = refused(withFlow(PackageDraft.of("billing", "1.0.0"), "orders", "sync", "acme/erp/inbox", "acme/erp/rest"));
        assertEquals(List.of("flow 'billing/orders' from connection 'acme/erp/inbox': it polls the place the flow 'shop/orders' polls: two senders "
                + "never poll one place of a connection"), other.problems());
    }

    /** {@link Doors} as an adapter that cannot say which place its sender polls: {@code polledPlace} throws. */
    record Unplaced(Doors inner) implements Component {
        @Override public String scheme() { return inner.scheme(); }
        @Override public Forms forms() { return inner.forms(); }
        @Override public Consumer consumer(Inbound in, Function<Envelope, Future<Ack>> handler) { return inner.consumer(in, handler); }
        @Override public Producer producer(Outbound out) { return inner.producer(out); }
        @Override public Future<Health> health() { return inner.health(); }
        @Override public Optional<String> polledPlace(Inbound in) { throw new IllegalStateException("no directory to poll"); }
    }

    /**
     * A sender whose adapter cannot say which place it polls refuses the deploy, with a line naming the flow, the connection
     * and the adapter's message: neither the check of two senders on one place nor the poller's lease can do without it.
     * Nothing is installed.
     */
    @Test
    void aSenderWhoseAdapterCannotSayWhereItPollsRefusesTheDeploy() throws Exception {
        adapter = new Unplaced(doors);
        node();
        serving();
        deploy(erp());
        DeployRefusedException refused = refused(shop());
        assertEquals(List.of("flow 'orders' from connection 'acme/erp/inbox': the adapter '" + Doors.SCHEME + "' cannot say which place it "
                + "polls: no directory to poll"), refused.problems());
        assertEquals(List.of(), deployments.flows(), "no flow runs");
        assertEquals(List.of("erp"), deployments.packages().stream().map(DeployedPackage::name).toList(), "only the package before");
        assertEquals(List.of(), within(pool.connectionUses(), "uses"), "no use recorded");
    }

    /** A flow that retires keeps the uses of its connections, under its own id, until its drain ends. */
    @Test
    void aRetiringFlowKeepsTheUsesOfItsConnections() throws Exception {
        node();
        serving();
        deploy(withFlow(erp(), "orders", "at-least-once", "acme/erp/inbox", "acme/erp/rest"));
        deploy(PackageDraft.of("erp", "1.0.1"));   // the flow retires
        assertEquals(List.of("erp/orders"), within(pool.read(), "the pool").marked(), "fixture: the flow is marked");

        assertEquals(List.of("erp/orders erp/orders a00001 acme/erp/rest", "erp/orders erp/orders from acme/erp/inbox"),
                within(pool.connectionUses(), "uses").stream().map(u -> u.deployment() + " " + u.flow() + " " + u.step() + " " + u.connection())
                        .sorted().toList());
    }

    /**
     * A flow that retires, by a deploy that leaves it out or by an undeploy, and is deployed again before its drain ends takes
     * its connections back: its sender polls its place again, no second sender of it.
     */
    @Test
    void aRetiringFlowDeployedAgainPollsItsPlaceAgain() throws Exception {
        adapter = new Polling(doors);
        node();
        serving();
        PackageDraft orders = withFlow(erp(), "orders", "at-least-once", "acme/erp/inbox", "acme/erp/rest");
        deploy(orders);
        deploy(PackageDraft.of("erp", "1.0.1"));   // the flow retires
        assertEquals(List.of("erp/orders"), within(pool.read(), "the pool").marked(), "fixture: the flow is marked");
        deploy(orders);

        OnVirtualThread.call(() -> deployments.undeploy("erp", Deployments.ANY, TestActors.named("test")));
        assertEquals(List.of("erp/orders"), within(pool.read(), "the pool").marked(), "fixture: the undeploy marks the flow");
        deploy(orders);
        assertEquals(DeployedFlow.State.RUNNING, deployments.flows().getFirst().state());
    }

    /**
     * A send through a connection that cannot serve is an ordinary send error: at-least-once, it is retried by
     * {@code delivery.retries}, goes through once the connection serves again, and is parked once the retries are spent; sync,
     * its caller gets the retryable failure, which the http door answers 503 with its fixed text. The parked failure and the
     * caller's failure name the connection and the reason.
     */
    @Test
    void aSendThroughAConnectionThatCannotServeIsRetriedThenParked() throws Exception {
        node();
        serving();
        JsonObject retried = new JsonObject().put("mode", "at-least-once").put("retries", new JsonObject().put("count", 1).put("interval", "1s"));
        deploy(withFlow(withFlow(erp(), "orders", retried, "acme/erp/inbox", "acme/erp/rest"), "check", "sync", "acme/erp/inbox", "acme/erp/rest"));
        ConnectionState.Stop stop = new ConnectionState.Stop("ops", Instant.parse("2026-11-26T10:00:00Z"));
        env.connection("acme/erp/rest", new ConnectionState.Values(Doors.SCHEME, 3, Map.of("url", "rec://rest"), Optional.of(stop)));

        Envelope first = rt.ingress("erp/orders", Headers.empty(), Buffer.buffer("<order/>"));
        assertEquals(new Ack.Accepted(first.id()), within(doors.door("erp/orders").deliver(first), "the answer"));
        DeploymentsRetriesTest.until(() -> queue.deferredAt().size() == 1, () -> "the first failure deferred: " + parked());
        assertEquals(List.of(), doors.partner().sent(), "nothing sent through the stopped connection");
        env.connection("acme/erp/rest", values(4, "rec://rest"));   // started again
        advancedUntil(() -> doors.partner().sent().size() == 1, () -> "the retry went through: " + parked());
        assertEquals(first.id(), doors.partner().sent().getFirst().id());

        env.remove("acme/erp/rest");
        Envelope second = rt.ingress("erp/orders", Headers.empty(), Buffer.buffer("<order/>"));
        assertEquals(new Ack.Accepted(second.id()), within(doors.door("erp/orders").deliver(second), "the answer"));
        DeploymentsRetriesTest.until(() -> queue.deferredAt().size() == 2, () -> "the second message's failure deferred: " + parked());
        advancedUntil(() -> !parked().isEmpty(), () -> "parked once its retries are spent");
        assertEquals(List.of(second.id()), parked().stream().map(Parked::messageId).toList());
        assertTrue(parked().getFirst().error().contains("connection 'acme/erp/rest' cannot serve the send: not set"), parked().getFirst().error());
        assertEquals(1, doors.partner().sent().size(), "nothing more sent");

        Envelope call = rt.ingress("erp/check", Headers.empty(), Buffer.buffer("<order/>"));
        Future<Ack> answer = doors.door("erp/check").deliver(call);
        answer.otherwiseEmpty().await();
        NackException refused = assertInstanceOf(NackException.class, answer.cause(), "the sync caller's answer: " + answer);
        assertTrue(refused.retryable(), "retryable: the http door answers 503");
        assertEquals("connection 'acme/erp/rest' cannot serve the send: not set", refused.reason());
    }

    /**
     * The fake clock moved a second at a time, each step once the node's work settled (no claim can still land, every row handed
     * out was answered and its worker let go of it, so no run is going when its time limit could pass and no worker has yet to
     * read a settle's answer), until {@code condition} holds; at most two
     * minutes of it: a retry's wake, armed as its run ends, fires on a later step.
     */
    void advancedUntil(BooleanSupplier condition, Supplier<String> what) {
        for (int s = 0; s < 120 && !condition.getAsBoolean(); s++) {
            DeploymentsRetriesTest.until(() -> queue.claimsSettled() && queue.runsSettled() && workers.unsettled() == 0,
                    () -> "the node's work settled: " + queue.claims() + ", items held " + workers.unsettled());
            rt.clock().advance(Duration.ofSeconds(1));
        }
        DeploymentsRetriesTest.until(condition, what);
    }

    /** {@code store}, with its start barrier closed while {@link #barred}. */
    static final class BarredInputs implements Inputs {
        final Inputs store;
        volatile boolean barred;

        BarredInputs(Inputs store) { this.store = store; }

        @Override public Future<Tick> tick(String node, long epoch, long attempt, Duration fence, List<Claim> claims, Set<Long> adopted) {
            return store.tick(node, epoch, attempt, fence, claims, adopted);
        }

        @Override public Future<Boolean> release(String node, long epoch, Holding holding) {
            return store.release(node, epoch, holding);
        }

        @Override public Future<Optional<Due>> release(String node, long epoch, Holding holding, Round round, Result result) {
            return store.release(node, epoch, holding, round, result);
        }

        @Override public Future<Optional<Duration>> barrier(String flow, String revision, String place) {
            return barred ? Future.succeededFuture(Optional.empty()) : store.barrier(flow, revision, place);
        }
    }

    /** The messages {@link BarrierWait} logs while {@code body} runs. */
    static List<String> barrierLines(ThrowingRunnable body) throws Exception {
        List<String> logged = new CopyOnWriteArrayList<>();
        Logger logger = Logger.getLogger(BarrierWait.class.getName());
        Handler capture = new Handler() {
            @Override public void publish(LogRecord r) { logged.add(r.getMessage()); }
            @Override public void flush() {}
            @Override public void close() {}
        };
        logger.addHandler(capture);
        try {
            body.run(logged);
        } finally {
            logger.removeHandler(capture);
        }
        return logged;
    }

    interface ThrowingRunnable {
        void run(List<String> logged) throws Exception;
    }

    /**
     * The fake clock moved a second at each look until {@code lines} holds a line, for at most {@link Spin#BOUND}. A barred
     * generation asks its barrier again only once it has read the last answer, on a thread of its own, and arms that ask from the
     * clock as it then stands: the clock keeps moving for as long as that thread takes, so a step taken before an ask was armed
     * is never the last one.
     */
    void advancedUntilLogged(List<String> lines, String what) {
        Spin.until(() -> {
            if (!lines.isEmpty()) return true;
            rt.clock().advance(Duration.ofSeconds(1));
            return false;
        }, what);
    }

    /** A sender whose start barrier stays closed logs one INFO line once it has waited the node's stop deadline. */
    @Test
    void aSenderWhoseStartBarrierStaysClosedLogsOneLineOnceItWaitedTheStopDeadline() throws Exception {
        List<String> logged = barrierLines(lines -> {
            inputs.barred = true;
            adapter = new Polling(doors);
            node();
            serving();
            deploy(withFlow(erp(), "orders", "sync", "acme/erp/inbox", "acme/erp/rest"));
            rt.clock().advance(Duration.ofSeconds(9));
            assertEquals(List.of(), lines, "nothing before the stop deadline");
            advancedUntilLogged(lines, "the line of the barred sender");
            rt.clock().advance(Duration.ofSeconds(30));
        });
        assertEquals(1, logged.size(), "one line for the generation: " + logged);
        assertTrue(logged.getFirst().startsWith("flow 'erp/orders': its input 'acme/erp/inbox"), logged.getFirst());
        assertTrue(logged.getFirst().contains("has waited 10s or longer at the start barrier of revision "), logged.getFirst());
    }

    /** A flow whose input is not exclusive, restored while its start barrier stays closed, logs one line that names no input. */
    @Test
    void aRestoredFlowWithNoPlaceWhoseStartBarrierStaysClosedLogsOneLine() throws Exception {
        node();
        serving();
        deploy(withFlow(erp(), "orders", "sync", "acme/erp/inbox", "acme/erp/rest"));
        OnVirtualThread.call(() -> {
            deployments.close();
            return null;
        });
        List<String> logged = barrierLines(lines -> {
            inputs.barred = true;
            Deployments restarted = node("node-2");
            OnVirtualThread.call(() -> {
                restarted.restore();
                return null;
            });
            advancedUntilLogged(lines, "the line of the barred flow");
            rt.clock().advance(Duration.ofSeconds(30));
        });
        assertEquals(1, logged.size(), "one line for the generation: " + logged);
        assertTrue(logged.getFirst().startsWith("flow 'erp/orders' has waited 10s or longer at the start barrier of revision "), logged.getFirst());
    }

    List<Parked> parked() {
        return dlq.list(Optional.empty(), Page.MAX_LIMIT).await().items();
    }

    /**
     * A restore installs what the deploy checked, the connections of the environment unchecked: a connection the environment no
     * longer sets fails the sends through it, not the node's start.
     */
    @Test
    void aRestoreInstallsWhatTheDeployCheckedWhateverTheEnvironmentHoldsNow() throws Exception {
        node();
        serving();
        deploy(withFlow(erp(), "orders", "sync", "acme/erp/inbox", "acme/erp/rest"));
        OnVirtualThread.call(() -> {
            deployments.close();
            return null;
        });
        env.remove("acme/erp/rest");
        assertTrue(refusedHere(withFlow(erp(), "orders", "sync", "acme/erp/inbox", "acme/erp/rest")).getMessage().contains("not set"),
                "fixture: a deploy now is refused");

        Deployments restarted = node("node-2");
        OnVirtualThread.call(() -> {
            restarted.restore();
            return null;
        });
        assertEquals(List.of("erp/orders RUNNING"), restarted.flows().stream().map(f -> f.id() + " " + f.state()).toList());
    }

    /** {@code p} deployed on a node of its own over this test's pool and environment, which is closed after: what it refused. */
    DeployRefusedException refusedHere(PackageDraft p) throws Exception {
        node("node-check");
        try {
            return refused(p);
        } finally {
            OnVirtualThread.call(() -> {
                deployments.close();
                return null;
            });
        }
    }

    /**
     * A flow that drains polls nothing: a new flow of its package, or a flow of another package, may poll the place it polled
     * while it drains, and a deploy of the package again while it drains is no second sender either.
     */
    @Test
    void aDrainingFlowPollsNothing() throws Exception {
        adapter = new Polling(doors);
        node();
        serving();
        deploy(withFlow(PackageDraft.of("erp", "1.0.0"), "orders", "at-least-once", "acme/erp/inbox", "acme/erp/rest"));
        PackageDraft renamed = withFlow(PackageDraft.of("erp", "1.0.1"), "orders2", "at-least-once", "acme/erp/inbox", "acme/erp/rest");
        deploy(renamed);   // orders2 takes the place orders polled
        assertEquals(List.of("erp/orders"), within(pool.read(), "the pool").marked(), "fixture: the flow orders drains");
        renamed.manifest().put("version", "1.0.2");
        deploy(renamed);
        assertEquals(List.of("erp/orders2"), deployments.flows().stream().map(DeployedFlow::id).toList());

        OnVirtualThread.call(() -> deployments.undeploy("erp", Deployments.ANY, TestActors.named("test")));
        deploy(withFlow(PackageDraft.of("shop", "1.0.0"), "orders", "at-least-once", "acme/erp/inbox", "acme/erp/rest"));
        assertEquals(List.of("erp/orders", "erp/orders2"), within(pool.read(), "the pool").marked(), "fixture: both of erp's flows drain");
        assertEquals(List.of(DeployedFlow.State.RUNNING), deployments.flows().stream().map(DeployedFlow::state).toList(),
                "another package's flow polls the place of erp's draining flows");
    }

    /**
     * A sender whose connection is stopped does not start and is listed RESTARTING, a deploy all the same; the activation that
     * starts it again restarts it at once, with no delay, and it runs on the connection's new values.
     */
    @Test
    void aSenderStartsOnceItsConnectionServesAndAgainWhenItChanges() throws Exception {
        node();
        serving();
        deploy(erp());
        ConnectionState.Stop stop = new ConnectionState.Stop("ops", Instant.parse("2026-11-26T10:00:00Z"));
        env.connection("acme/erp/inbox", new ConnectionState.Values(Doors.SCHEME, 1, Map.of("url", "rec://inbox"), Optional.of(stop)));
        deploy(shop());
        assertEquals(DeployedFlow.State.RESTARTING, deployments.flows().getFirst().state(), "its start failed: it is tried again");
        assertEquals(0, doors.doors().size());

        env.connection("acme/erp/inbox", values(1, "rec://inbox"));
        restarted(1);
        assertEquals(DeployedFlow.State.RUNNING, deployments.flows().getFirst().state());
        accept("shop/orders");

        env.connection("acme/erp/inbox", values(4, "rec://moved"));
        restarted(2);
        assertEquals("rec://moved", doors.door("shop/orders").cfg().options().get("url"), "the new values start");

        env.instanceName("acme/erp", "ACME-ERP-DEV-2");   // an activation that leaves its connection as it was restarts nothing
        rt.clock().advance(Duration.ZERO);
        assertEquals(2, doors.doors().size());
    }

    /**
     * An activation while a deploy's record is written reaches the flow it started shut: once open, it serves on the
     * connection's new values.
     */
    @Test
    void anActivationWhileTheRecordIsWrittenReachesTheShutFlow() throws Exception {
        node();
        serving();
        deploy(erp());
        Ledger.Hold save = records.holdNextSave();
        String commit = repos.commit(shop());
        OnVirtualThread.Call<DeployResult> d = OnVirtualThread.start(() -> deployments.deploy("shop", commit, Deployments.ANY, TestActors.named("test")));
        DeploymentsRedeployTest.reachedWhile(d, save.reached(), "the deploy saves its record");
        DeploymentsOpeningTest.parked(d, "the deploy waits for its record");
        env.connection("acme/erp/inbox", values(4, "rec://moved"));
        save.release();
        OnVirtualThread.join(d);
        DeploymentsCustomCodeTest.until(() -> {
            rt.clock().advance(Duration.ZERO);
            return doors.doors().size() == 2 && !doors.door("shop/orders").stopped() && deployments.flows().getFirst().state() == DeployedFlow.State.RUNNING;
        }, "the shut flow restarts on the activation: " + doors.events());
        assertEquals("rec://moved", doors.door("shop/orders").cfg().options().get("url"), "it serves on the new values");
    }

    /**
     * A first deploy refused because one of its flows does not start leaves nothing an activation reaches: a later change of the
     * connection its other flow reads starts no consumer of the refused deploy again.
     */
    @Test
    void aRefusedDeployLeavesNothingAnActivationRestarts() throws Exception {
        node();
        serving();
        deploy(erp());
        doors.failStartOf("shop/z", "address in use");
        refused(withFlow(shop(), "z", "sync", "acme/erp/rest", "acme/erp/inbox"));
        int built = doors.doors().size();
        env.connection("acme/erp/inbox", values(3, "rec://moved"));
        for (int i = 0; i < 20; i++) rt.clock().advance(Duration.ofSeconds(1));
        assertEquals(built, doors.doors().size(), "no consumer of the refused deploy started again: " + doors.events());
        assertTrue(doors.doors().stream().allMatch(Doors.Door::stopped), "every consumer it built is stopped: " + doors.events());
        assertEquals(0, deployments.pendingFlows(), "the refused deploy left no flow for an activation to reach");
    }

    /**
     * Waits until {@code count} consumers started and the first flow is listed RUNNING again, its start completed, firing the
     * timer's due tasks meanwhile: a restart asked while the previous start attempt is still ending is armed once that attempt
     * ended, after the activation returned.
     */
    void restarted(int count) {
        DeploymentsCustomCodeTest.until(() -> {
            rt.clock().advance(Duration.ZERO);
            return doors.doors().size() == count && deployments.flows().getFirst().state() == DeployedFlow.State.RUNNING;
        }, "the restart");
    }

    /**
     * A send that stands only in a way of a router with branches reaches its connection as any send does: the deploy checks the
     * connection and the secret it names, refusing while the secret is not set, then records the use under the step's id and
     * hands the secret to the producer live.
     */
    @Test
    void aConnectionAndItsSecretNamedOnlyInAWayAreCheckedAndUsed() throws Exception {
        node();
        serving();
        env.connection("acme/erp/rest", new ConnectionState.Values(Doors.SCHEME, 2, Map.of("url", "rec://rest", "token", "secret://rest-token"),
                Optional.empty()));
        PackageDraft shop = shop();
        JsonObject flow = new JsonObject(new String(shop.files().get("flows/orders.yaml"), java.nio.charset.StandardCharsets.UTF_8));
        JsonArray send = flow.getJsonArray("steps");
        flow.put("steps", new JsonArray().add(new JsonObject().put("type", "route").put("id", "r00001").put("name", "pick")
                .put("routes", new JsonArray().add(new JsonObject().put("id", "w00001").put("when", "true()").put("steps", send)))));
        PackageDraft routed = shop.file("flows/orders.yaml", flow.encodePrettily());

        DeployRefusedException refused = refused(routed);

        assertEquals(1, refused.problems().size(), refused.problems().toString());
        assertTrue(refused.problems().getFirst().contains("connection 'acme/erp/rest'") && refused.problems().getFirst().contains("'secret://rest-token' is not set"),
                refused.problems().toString());
        MemorySecretStores.createValue(store, "rest-token", "t-1");
        deploy(routed);
        assertEquals(List.of(new ConnectionUse("shop", "shop/orders", "from", "acme/erp/inbox", Doors.SCHEME, "in", false, Optional.empty()),
                new ConnectionUse("shop", "shop/orders", "a00001", "acme/erp/rest", Doors.SCHEME, "out", false, Optional.empty())),
                within(pool.connectionUses(), "uses"));
        accept("shop/orders");
        Object token = doors.producerConfigs("acme/erp/rest").getFirst().options().get("token");
        assertEquals("t-1", token instanceof Secret s ? s.value() : token, "the send in the way gets the secret");
    }

    /** A secret a connection names is read as a live handle: set once the deploy refused, the deploy goes through. */
    @Test
    void aSecretOfAConnectionIsCheckedAndHandedLive() throws Exception {
        node();
        serving();
        env.connection("acme/erp/rest", new ConnectionState.Values(Doors.SCHEME, 2, Map.of("url", "rec://rest", "token", "secret://rest-token"),
                Optional.empty()));
        deploy(erp());
        assertEquals(1, refused(shop()).problems().size());
        MemorySecretStores.createValue(store, "rest-token", "t-1");
        deploy(shop());
        accept("shop/orders");
        Object token = doors.producerConfigs("acme/erp/rest").getFirst().options().get("token");
        assertEquals("t-1", token instanceof Secret s ? s.value() : token);
    }
}
