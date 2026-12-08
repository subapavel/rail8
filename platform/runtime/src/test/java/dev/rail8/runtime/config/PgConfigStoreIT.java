package dev.rail8.runtime.config;

import dev.rail8.core.key.Keys;
import dev.rail8.runtime.db.Migrations;
import dev.rail8.runtime.deploy.DeploymentRecord;
import dev.rail8.runtime.deploy.DeploymentStore;
import dev.rail8.runtime.deploy.PgDeploymentStore;
import dev.rail8.runtime.deploy.TestActors;
import dev.rail8.runtime.secret.MemorySecretStores;
import dev.rail8.runtime.secret.SecretStore;
import dev.rail8.runtime.secret.StoreKey;
import dev.rail8.runtime.store.Retention;
import dev.rail8.testkit.FakeClock;
import dev.rail8.testkit.FakeTimer;
import dev.rail8.testkit.SharedPostgres;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.pgclient.PgConnection;
import io.vertx.pgclient.PgException;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.random.RandomGenerator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Postgres store passes the {@link ConfigStoreContract}: the nodes' stores share one database, and SQL plays its writer.
 * Beside the contract: the secret store's acts merged into the history by their time, and the retention of the history and of
 * removed objects by age.
 */
class PgConfigStoreIT extends ConfigStoreContract {

    static final SharedPostgres pg = SharedPostgres.database();
    static Vertx vertx;
    static Pool pool;
    static PgConnectOptions connect;

    final List<String> snapshots = new ArrayList<>();
    /** What each store a test starts from now on reads its rows through. */
    Function<ConfigRows, ConfigRows> rowsOf = Function.identity();

    @BeforeAll
    static void start() {
        pg.start();
        vertx = Vertx.vertx();
        connect = new PgConnectOptions().setHost(pg.getHost()).setPort(pg.getMappedPort(5432)).setDatabase(pg.getDatabaseName())
                .setUser(pg.getUsername()).setPassword(pg.getPassword());
        pool = PgBuilder.pool().connectingTo(connect).with(new PoolOptions().setMaxSize(8)).using(vertx).build();
        Migrations.migrate(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
    }

    @AfterAll
    static void stop() {
        pool.close().await();
        vertx.close().await();
        pg.stop();
    }

    @BeforeEach
    void empty() {
        sql("truncate config_objects, config_history, deployment_connection_uses, secrets, secret_uses, audit, deployments, retiring, work, step_labels cascade");
        sql("delete from nodes");
        sql("update secret_store set generation = 0, stamp = 1");
        sql("update config_store set generation = 0, stamp = 1, mocks_allowed = false");
        sql("insert into secret_uses values ('installation', 'rail8.git', 'platform', 'git', '{credentials}')");
    }

    @AfterEach
    void dropSnapshots() {
        for (String s : snapshots) sql("drop table " + s + "_objects, " + s + "_history, " + s + "_store");
    }

    static List<Row> sql(String sql, Object... args) {
        List<Row> rows = new ArrayList<>();
        pool.preparedQuery(sql).execute(Tuple.from(args)).await().forEach(rows::add);
        return rows;
    }

    @Override
    SecretStore secretStore(String node, Map<String, String> env, FakeClock clock, FakeTimer timer) {
        long epoch = sql("insert into nodes (node, epoch, lease_until) values ($1, 1, now() + interval '1 hour') on conflict (node) do update"
                + " set epoch = nodes.epoch + 1, lease_until = excluded.lease_until returning epoch", node).getFirst().getLong(0);
        SecretStore store = SecretStore.postgres(pool, StoreKey.fromEnv(env).orElseThrow(), node, clock, timer);
        await(store.start(epoch, SecretStore.Import.none()));
        return store;
    }

    @Override
    ConfigObjects configStore(SecretStore secrets, Function<String, Optional<ConfigObjects.Adapter>> adapters, Clock clock, RandomGenerator random,
                              Consumer<String> warn, ConfigFiles files) {
        return new ConfigObjects(rowsOf.apply(new PgConfigRows(pool, secrets, PgConfigRows.LOCK_WAIT)), secrets, adapters, clock, random, warn, files);
    }

    @Override
    void use(String flow, String step, String connection, String adapter, String direction, boolean address) {
        sql("insert into deployment_connection_uses (deployment, flow, step, connection, adapter, direction, address) values ('pkg', $1, $2, $3, $4, $5, $6)",
                flow, step, connection, adapter, direction, address);
    }

    @Override
    void auditFails(boolean fails) {
        sql(fails ? "alter table audit add constraint no_audit_now check (false) not valid" : "alter table audit drop constraint no_audit_now");
    }

    @Override
    List<JsonObject> audit(String action) {
        return sql("select actor, subject, detail from audit where action = $1 order by id", action).stream()
                .map(r -> new JsonObject().put("actor", r.getString(0)).put("subject", r.getString(1)).put("detail", (JsonObject) r.getValue(2))).toList();
    }

    @Override
    void tamperBody(Ref ref, JsonObject body) {
        sql("update config_objects set body = $1 where kind = $2 and key = $3", body, ref.kind().id(), ref.key());
    }

    @Override
    void unbind(Ref ref) {
        sql("update config_objects set key_id = null, tag = null where kind = $1 and key = $2", ref.kind().id(), ref.key());
    }

    @Override
    void tamperDraft(Ref ref, JsonObject draft) {
        sql("update config_objects set draft = $1 where kind = $2 and key = $3", draft, ref.kind().id(), ref.key());
    }

    @Override
    void tamperHistoryBody(Ref ref, int version, JsonObject body) {
        int changed = sql("update config_history set body = $1 where kind = $2 and key = $3 and change = 'activate' and version = $4 returning 1",
                body, ref.kind().id(), ref.key(), version).size();
        assertEquals(1, changed);
    }

    @Override
    JsonObject consentOf(Ref ref) {
        Row r = sql("select consent, consent_key_id, consent_tag, consent_at, consent_by from config_objects where kind = $1 and key = $2",
                ref.kind().id(), ref.key()).getFirst();
        return new JsonObject().put("consent", base64(r.getBuffer(0))).put("keyId", base64(r.getBuffer(1))).put("tag", base64(r.getBuffer(2)))
                .put("at", r.getOffsetDateTime(3) == null ? null : r.getOffsetDateTime(3).toInstant().toString()).put("by", r.getString(4));
    }

    private static String base64(Buffer bytes) {
        return bytes == null ? null : Base64.getEncoder().encodeToString(bytes.getBytes());
    }

    @Override
    void putConsent(Ref ref, JsonObject consent) {
        Base64.Decoder b64 = Base64.getDecoder();
        sql("update config_objects set consent = $1, consent_key_id = $2, consent_tag = $3, consent_at = $4, consent_by = $5 where kind = $6 and key = $7",
                Buffer.buffer(b64.decode(consent.getString("consent"))), Buffer.buffer(b64.decode(consent.getString("keyId"))),
                Buffer.buffer(b64.decode(consent.getString("tag"))), Instant.parse(consent.getString("at")).atOffset(ZoneOffset.UTC),
                consent.getString("by"), ref.kind().id(), ref.key());
    }

    @Override
    void copyIds(Ref from, Ref to) {
        sql("update config_objects t set incarnation = f.incarnation, draft_id = f.draft_id, activation = f.activation from config_objects f"
                + " where f.kind = $1 and f.key = $2 and t.kind = $3 and t.key = $4", from.kind().id(), from.key(), to.kind().id(), to.key());
    }

    @Override
    void tamperSecret(String name) {
        sql("update secrets set sealed = set_byte(sealed, 0, get_byte(sealed, 0) # 1) where name = $1", name);
    }

    @Override
    void deleteRow(Ref ref) {
        sql("delete from config_history where kind = $1 and key = $2", ref.kind().id(), ref.key());
        sql("delete from config_objects where kind = $1 and key = $2", ref.kind().id(), ref.key());
    }

    @Override
    Object snapshot() {
        String s = "config_snapshot_" + snapshots.size();
        sql("create table " + s + "_objects as select * from config_objects");
        sql("create table " + s + "_history as select * from config_history");
        sql("create table " + s + "_store as select * from config_store");
        snapshots.add(s);
        return s;
    }

    @Override
    void setBack(Object snapshot) {
        String s = (String) snapshot;
        sql("delete from config_history");
        sql("delete from config_objects");
        sql("insert into config_objects select * from " + s + "_objects");
        sql("insert into config_history overriding system value select * from " + s + "_history");
        sql("update config_store c set generation = s.generation, stamp = s.stamp, mocks_allowed = s.mocks_allowed from " + s + "_store s");
    }

    @Override
    void setBackKeepingHistory(Object snapshot) {
        String s = (String) snapshot;
        sql("delete from config_objects");
        sql("insert into config_objects select * from " + s + "_objects");
        sql("update config_store c set generation = s.generation, stamp = s.stamp, mocks_allowed = s.mocks_allowed from " + s + "_store s");
    }

    @Override
    int historyRows(Ref ref) {
        return sql("select count(*) from config_history where kind = $1 and key = $2", ref.kind().id(), ref.key()).getFirst().getInteger(0);
    }

    // ------------------------------------------------------------------------------------------------- only in Postgres

    @Test
    void aSecretOverwrittenBetweenTwoActivationsShowsBetweenThemInTheHistory() {
        Node a = node("a");
        partnerSecrets(a);
        inForce(a, API, PARTNER);
        values.add("the-new-token-value");
        await(a.secrets.overwrite(MemorySecretStores.ADMIN, "partner.token", new JsonObject().put("kind", "value").put("value", "the-new-token-value")));
        sql("update audit set at = $1 where action = 'secret.overwrite'", START.plusSeconds(30).atOffset(ZoneOffset.UTC));
        a.clock.advance(Duration.ofMinutes(1));
        inForce(a, API, with(PARTNER, "path", "/v2"));
        List<JsonObject> rows = history(a, API);
        assertEquals(List.of("activate", "save", "secret.overwrite", "activate", "save"),
                rows.stream().map(h -> h.getString("change")).toList(), rows.toString());
        assertEquals("partner.token", rows.get(2).getString("secret"));
        assertEquals("admin", rows.get(2).getString("actor"));
        List<JsonObject> first = new ArrayList<>();
        a.store.history(API, OptionalLong.empty(), 2).items().forEach(h -> first.add(h.json()));
        assertEquals(List.of("activate", "save"), first.stream().map(h -> h.getString("change")).toList(), "a page ends at its last row's time");
        String next = a.store.history(API, OptionalLong.empty(), 2).next().orElseThrow();
        List<String> second = a.store.history(API, OptionalLong.of(Long.parseLong(next)), 2).items().stream().map(h -> h.json().getString("change")).toList();
        assertEquals(List.of("secret.overwrite", "activate", "save"), second, "the act between the pages is on the later one");
    }

    @Test
    void retentionByAgeKeepsTheActivationsOfAQuietObjectAndDropsTheHistoryButNotTheRowOfARemovedOne() {
        Node a = node("a");
        Ref partner = partner(a, "ACME");
        Ref waiting = system(a, "ERP", Optional.of(partner));
        assertEquals("acme", system(a, "Acme", Optional.empty()).key());
        inForce(a, API, PLAIN);
        inForce(a, API, with(PLAIN, "path", "/v2"));
        write(a, CONNECTIONS, API, new Change.Stop(read(a, API).run()));
        inForce(a, FILES, PLAIN);
        write(a, CONNECTIONS, FILES, new Change.Remove(etag(a, FILES)));
        activate(a, FILES);
        FakeClock later = FakeClock.at(START.plus(Duration.ofDays(400)));
        Retention job = new Retention(pool, later, new FakeTimer(later), new Retention.Config(Duration.ofDays(7), Duration.ofDays(365),
                Duration.ofHours(1), 1000));
        Retention.Run run = await(job.runOnce());
        assertEquals(List.of("activate", "activate"), history(a, API).stream().map(h -> h.getString("change")).toList());
        assertEquals(3 + 4 + 2, run.configHistory(), "the two saves and the stop of the quiet object, every row of the removed one and the"
                + " saves of the two systems never activated");
        assertEquals(0, run.configObjects(), "no row of a connection, a system or a partner is deleted");
        JsonObject removed = read(a, FILES).json();
        assertEquals(List.of(2, true, nameOf(FILES)), List.of(removed.getInteger("version"), removed.getJsonObject("inForce").getBoolean("removed"),
                removed.getString("name")), "the removed object keeps its key and its last name");
        assertEquals("ACME", read(a, partner).json().getString("name"), "a partner stays");
        assertEquals("ERP", read(a, waiting).json().getString("name"), "a system never activated stays");
        assertEquals(List.of(), history(a, FILES), "the history of a removal older than the age goes");
        ConfigStore.ObjectView back = write(a, CONNECTIONS, API, new Change.GoBack(etag(a, API), 1));
        assertEquals(body(PLAIN).getJsonObject("values"), back.json().getJsonObject("draft").getJsonObject("values"));
        for (int v = 3; v <= 102; v++) {
            sql("insert into config_history (kind, key, at, actor, via, change, revision, version, diff) values ('connection', 'acme/api', $1, 'x', 'session',"
                    + " 'activate', 1, $2, '[]')", START.atOffset(ZoneOffset.UTC), v);
        }
        Retention.Run again = await(job.runOnce());
        assertEquals(2 + 1, again.configHistory(), "the activations with 100 newer ones, and the save of going back");
        assertTrue(sql("select 1 from config_history where key = 'acme/api' and version in (1, 2)").isEmpty());
        assertEquals(100, historyRows(API), "the 100 newest activations stay");
        assertEquals(2, read(a, API).json().getInteger("version"), "the object itself stays");
        assertEquals("files-2", Ref.connection(create(a, new ConfigStore.Create.Connection("acme", "Files", Optional.empty(), "web", PLAIN,
                Optional.empty())).json().getString("key")).key().substring("acme/".length()), "a create never makes the removed key again");
    }

    @Test
    void bindingAgainClearsAHistoryRowThatNamesNoObjectAndGoesOnToTheRowsAfterIt() {
        Node a = node("a");
        inForce(a, API, PLAIN);
        for (String[] named : List.of(new String[]{"connection", "acme"}, new String[]{"pipe", "acme/api"})) {
            assertEquals(1, sql("insert into config_history (kind, key, at, actor, user_id, via, credential, change, revision, generation, version,"
                    + " format, body, incarnation, activation, key_id, tag, diff, note) select $1, $2, at, actor, user_id, via, credential, change,"
                    + " revision, generation, version, format, body, incarnation, activation, key_id, tag, diff, note from config_history"
                    + " where kind = 'connection' and key = 'acme/api' and change = 'activate' returning 1", named[0], named[1]).size());
        }
        inForce(a, FILES, PLAIN);
        restart(a, K2, K1);
        for (int i = 0; i < 4; i++) a.tick();
        JsonObject key = await(a.secrets.list()).getJsonObject("key");
        assertEquals(0L, key.getLong("rowsUnderAnotherKey"), "no row is left under the previous key");
        assertFalse(key.getBoolean("previousSet"), "the previous key is retired");
        assertEquals(2L, a.warnings.stream().filter(w -> w.contains("names no object") && w.contains("cleared")).count(), a.warnings.toString());
        Row cleared = sql("select count(*) filter (where tag is null), count(*) filter (where key_id <> (select key_id from config_objects"
                + " where kind = 'connection' and key = 'acme/api')) from config_history where not (kind = 'connection' and key in ('acme/api', 'acme/files'))")
                .getFirst();
        assertEquals(2L, cleared.getLong(0), "each tag is cleared");
        assertEquals(2L, cleared.getLong(1), "each key id is kept: the previous key's");
        assertEquals("ok", read(a, FILES).json().getJsonObject("inForce").getString("binding"), "the rows after them are bound again");
    }

    /** Runs each of {@code calls} on a virtual thread of its own and answers what each returned or threw, in their order. */
    static List<Object> race(java.util.concurrent.Callable<?>... calls) throws InterruptedException {
        Object[] out = new Object[calls.length];
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < calls.length; i++) {
            int at = i;
            threads.add(Thread.ofVirtual().start(() -> out[at] = attempt(calls[at])));
        }
        for (Thread t : threads) assertTrue(t.join(Duration.ofSeconds(30)), "a call of the race ended");
        return java.util.Arrays.asList(out);
    }

    /** What {@code call} returned, or the exception it threw. */
    static Object attempt(java.util.concurrent.Callable<?> call) {
        try {
            return call.call();
        } catch (Exception thrown) {
            return thrown;
        }
    }

    /** {@code outcome} as {@code "<status> <code>"} for a refusal, or {@code "written"} for an object. */
    static String outcome(Object outcome) {
        return switch (outcome) {
            case ConfigRefusal r -> r.status() + " " + r.code();
            case ConfigStore.ObjectView v -> "written";
            default -> throw new AssertionError("the call threw " + outcome, (Throwable) outcome);
        };
    }

    @Test
    void twoRenamesToOneNameEachCheckedBeforeTheOtherCommitsAndExactlyOneCommits() throws InterruptedException {
        java.util.concurrent.atomic.AtomicInteger left = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.CyclicBarrier both = new java.util.concurrent.CyclicBarrier(2);
        rowsOf = rows -> after(rows, Set.of("named"), () -> left.getAndDecrement() > 0, () -> {
            try {
                both.await(20, java.util.concurrent.TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new AssertionError("both renames checked the name", e);
            }
        });
        Node a = node("a");
        save(a, API, PLAIN);
        save(a, FILES, PLAIN);
        String api = etag(a, API);
        String files = etag(a, FILES);
        left.set(2);
        List<String> outcomes = race(() -> a.store.write(CONNECTIONS, API, rename(api, "Twin")),
                () -> a.store.write(CONNECTIONS, FILES, rename(files, "twin"))).stream().map(PgConfigStoreIT::outcome).sorted().toList();
        assertEquals(List.of("409 name-taken", "written"), outcomes, "the unique index refuses the one that commits second");
        assertEquals(1, sql("select count(*) from config_objects where name_fold = 'twin'").getFirst().getInteger(0));
    }

    @Test
    void aMoveIntoAPartnerAndThePartnersRemovalRaceAndTheOneThatLocksSecondIsRefused() throws InterruptedException {
        AtomicBoolean armed = new AtomicBoolean();
        java.util.concurrent.atomic.AtomicReference<Runnable> second = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<Thread> started = new java.util.concurrent.atomic.AtomicReference<>();
        rowsOf = rows -> after(rows, Set.of("share", "systemsOf"), () -> armed.compareAndSet(true, false),
                () -> started.set(Thread.ofVirtual().start(second.get())));
        Node a = node("a");
        Ref acme = partner(a, "ACME");
        Ref erp = system(a, "ERP", Optional.empty());
        Ref crm = system(a, "CRM", Optional.empty());
        java.util.concurrent.atomic.AtomicReference<Object> late = new java.util.concurrent.atomic.AtomicReference<>();

        String removal = etag(a, acme);
        second.set(() -> late.set(attempt(() -> a.store.write(BOTH, acme, new Change.Remove(removal)))));
        armed.set(true);
        write(a, CONNECTIONS, erp, move(etag(a, erp), Optional.of(acme)));
        started.get().join(Duration.ofSeconds(30));
        assertEquals("409 party-in-use", outcome(late.get()), "the move read the partner first, so the removal waits and sees the system");

        write(a, CONNECTIONS, erp, move(etag(a, erp), Optional.empty()));
        String move = etag(a, crm);
        second.set(() -> late.set(attempt(() -> a.store.write(CONNECTIONS, crm, move(move, Optional.of(acme))))));
        armed.set(true);
        write(a, BOTH, acme, new Change.Remove(etag(a, acme)));
        started.get().join(Duration.ofSeconds(30));
        assertEquals("422 invalid", outcome(late.get()), "the removal read the systems first, so the move waits and sees it");
        assertNull(read(a, crm).json().getValue("party"));
    }

    @Test
    void aDeploysRecordCannotCommitWhileAMoveHoldsTheStoreSoTheMoveNeverMissesAFlowThatUsesTheSystem() {
        AtomicBoolean armed = new AtomicBoolean();
        java.util.concurrent.atomic.AtomicReference<Object> record = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.Callable<Object> deploy = () -> pool.withTransaction(c -> c.query("select generation from config_store for share nowait")
                .execute().compose(locked -> c.preparedQuery("insert into deployment_connection_uses (deployment, flow, step, connection, adapter,"
                        + " direction, address) values ('pkg', 'orders/send', 'out', 'erp/rest', 'web', 'out', true)").execute())).await();
        rowsOf = rows -> after(rows, Set.of("row"), () -> armed.compareAndSet(true, false), () -> record.set(attempt(deploy)));
        Node a = node("a");
        Ref acme = partner(a, "ACME");
        Ref erp = system(a, "ERP", Optional.empty());
        assertEquals("erp", erp.key());
        String etag = etag(a, erp);
        armed.set(true);
        write(a, CONNECTIONS, erp, move(etag, Optional.of(acme)));
        assertFalse(armed.get(), "the deploy's record was tried while the move held the system's row");
        assertTrue(record.get() instanceof PgException pg && "55P03".equals(pg.getSqlState()),
                "the move holds config_store, so the deploy's record, which takes it for share, does not commit before it: " + record.get());

        assertFalse(attempt(deploy) instanceof Exception, "once the move committed the record commits");
        refused(409, "system-in-use", () -> a.store.write(CONNECTIONS, erp, move(etag(a, erp), Optional.empty())));
    }

    /**
     * {@code rows}, whose transactions run {@code then} once {@code armed}, after their first read of the deployment's tables,
     * and disarm.
     */
    static ConfigRows afterADeploymentRead(ConfigRows rows, AtomicBoolean armed, Runnable then) {
        return after(rows, Set.of("inputs", "uses"), () -> armed.compareAndSet(true, false), then);
    }

    /** {@code rows}, whose transactions run {@code then} after a call of one of {@code methods} for which {@code take} answers true. */
    static ConfigRows after(ConfigRows rows, Set<String> methods, java.util.function.BooleanSupplier take, Runnable then) {
        Function<ConfigRows.Tx, ConfigRows.Tx> watched = tx -> (ConfigRows.Tx) Proxy.newProxyInstance(ConfigRows.Tx.class.getClassLoader(),
                new Class<?>[] {ConfigRows.Tx.class}, (proxy, method, args) -> {
                    Object result;
                    try {
                        result = method.invoke(tx, args);
                    } catch (InvocationTargetException thrown) {
                        throw thrown.getCause();
                    }
                    if (methods.contains(method.getName()) && take.getAsBoolean()) then.run();
                    return result;
                });
        return new ConfigRows() {
            @Override
            public <T> T read(Function<Tx, T> work) {
                return rows.read(tx -> work.apply(watched.apply(tx)));
            }

            @Override
            public <T> T write(Function<Tx, T> work) {
                return rows.write(tx -> work.apply(watched.apply(tx)));
            }

            @Override
            public <T> T rolledBack(Function<Tx, T> work) {
                return rows.rolledBack(tx -> work.apply(watched.apply(tx)));
            }

            @Override
            public <T> io.vertx.core.Future<T> within(io.vertx.sqlclient.SqlConnection tx, Function<Tx, T> work) {
                return rows.within(tx, t -> work.apply(watched.apply(t)));
            }

            @Override
            public void holds(String node, long epoch, long generation, long stamp, ConfigStore.Refused refused) {
                rows.holds(node, epoch, generation, stamp, refused);
            }
        };
    }

    @Test
    @Tag("2.5") @Tag("R4.2")
    void anEvaluationReadsTheDeploymentAsOneStateWhileAnotherTransactionCommitsANewOne() {
        AtomicBoolean armed = new AtomicBoolean();
        rowsOf = rows -> afterADeploymentRead(rows, armed, () -> pool.withTransaction(c -> c.preparedQuery(
                        "delete from deployment_connection_uses where connection = $1").execute(Tuple.of(API.key()))
                .compose(deleted -> c.preparedQuery("insert into deployment_connection_uses (deployment, flow, step, connection, adapter, direction,"
                        + " address) values ('pkg', 'billing/pull', 'files', $1, 'sftp', 'out', false)").execute(Tuple.of(API.key())))).await());
        Node a = node("a");
        use("orders/send", "partner", API.key(), "web", "out", true);
        save(a, API, PLAIN);
        String etag = etag(a, API);
        armed.set(true);
        JsonObject saved = seen(a.store.write(CONNECTIONS, API, new Change.Save(etag, "web", with(PLAIN, "path", "/v2"), Optional.empty()))).json();
        assertFalse(armed.get(), "the other transaction committed while the save ran");
        String adapter = saved.getString("deployedAdapter");
        List<String> flows = saved.getJsonObject("usedBy").getJsonArray("flows").stream().map(u -> ((JsonObject) u).getString("flow")).toList();
        assertTrue(adapter.equals("web") && flows.equals(List.of("orders/send")) || adapter.equals("sftp") && flows.equals(List.of("billing/pull")),
                "the adapter and the uses of one deployment: " + saved.encode());
    }

    @Override
    long epoch(String node) {
        return sql("select epoch from nodes where node = $1", node).getFirst().getLong(0);
    }

    @Override
    void lapse(String node) {
        sql("update nodes set lease_until = now() - interval '1 minute' where node = $1", node);
    }

    @Override
    void clearTag(Ref ref) {
        assertEquals(1, sql("update config_objects set tag = null where kind = $1 and key = $2 returning 1", ref.kind().id(), ref.key()).size());
    }

    @Override
    void clearTag(Ref ref, int version) {
        assertEquals(1, sql("update config_history set tag = null where kind = $1 and key = $2 and change = 'activate' and version = $3 returning 1",
                ref.kind().id(), ref.key(), version).size());
    }

    @Override
    void removeVersion(Ref ref, int version) {
        assertEquals(1, sql("delete from config_history where kind = $1 and key = $2 and change = 'activate' and version = $3 returning 1",
                ref.kind().id(), ref.key(), version).size());
    }

    @Override
    void consentBy(Ref ref, String by) {
        assertEquals(1, sql("update config_objects set consent_by = $1 where kind = $2 and key = $3 returning 1", by, ref.kind().id(), ref.key()).size());
    }

    @Override
    void counters(Ref ref, long revision, long generation) {
        assertEquals(1, sql("update config_objects set revision = $1 where kind = $2 and key = $3 returning 1", revision, ref.kind().id(), ref.key()).size());
        assertEquals(1, sql("update config_history h set generation = $1 from config_objects o where o.kind = $2 and o.key = $3 and h.kind = o.kind"
                + " and h.key = o.key and h.change = 'activate' and h.version = o.version returning 1", generation, ref.kind().id(), ref.key()).size());
    }

    @Override
    void unuse(String connection) {
        sql("delete from deployment_connection_uses where connection = $1", connection);
    }

    @Override
    List<String> secretUses(Ref ref) {
        return sql("select name || ' ' || kinds::text from secret_uses where user_kind = 'connection' and user_id = $1 order by name", ref.key())
                .stream().map(r -> r.getString(0)).toList();
    }

    @Override
    void storeDraft(Ref ref, String text) {
        assertEquals(1, sql("update config_objects set draft = $1::text::jsonb where kind = $2 and key = $3 returning 1", text, ref.kind().id(), ref.key()).size());
    }

    @Override
    void draftFormat(Ref ref, int format) {
        assertEquals(1, sql("update config_objects set draft_format = $1 where kind = $2 and key = $3 returning 1", (short) format, ref.kind().id(), ref.key()).size());
    }

    @Override
    void storeBody(Ref ref, String text) {
        assertEquals(1, sql("update config_objects set body = $1::text::jsonb where kind = $2 and key = $3 returning 1", text, ref.kind().id(), ref.key()).size());
    }

    @Override
    void storeKeptBody(Ref ref, int version, String text) {
        assertEquals(1, sql("update config_history set body = $1::text::jsonb where kind = $2 and key = $3 and change = 'activate' and version = $4 returning 1",
                text, ref.kind().id(), ref.key(), version).size());
    }

    @Override
    void bodyFormat(Ref ref, int format) {
        assertEquals(1, sql("update config_objects set format = $1 where kind = $2 and key = $3 returning 1", format, ref.kind().id(), ref.key()).size());
    }

    @Override
    void keptFormat(Ref ref, int version, int format) {
        assertEquals(1, sql("update config_history set format = $1 where kind = $2 and key = $3 and change = 'activate' and version = $4 returning 1",
                format, ref.kind().id(), ref.key(), version).size());
    }

    @Override
    JsonObject storedDraft(Ref ref) {
        Row r = sql("select draft::text, draft_id, draft_format from config_objects where kind = $1 and key = $2", ref.kind().id(), ref.key()).getFirst();
        return new JsonObject().put("text", r.getString(0)).put("id", r.getLong(1) == null ? null : Long.toString(r.getLong(1)))
                .put("format", r.getValue(2) == null ? null : r.getInteger(2));
    }

    @Override
    boolean storesTextAsWritten() {
        return false;
    }

    @Override
    JsonObject storedBody(Ref ref) {
        Row r = sql("select body::text, format from config_objects where kind = $1 and key = $2", ref.kind().id(), ref.key()).getFirst();
        return new JsonObject().put("text", r.getString(0)).put("format", r.getValue(1) == null ? null : r.getInteger(1));
    }

    @Override
    JsonObject storedKeptBody(Ref ref, int version) {
        Row r = sql("select body::text, format from config_history where kind = $1 and key = $2 and change = 'activate' and version = $3",
                ref.kind().id(), ref.key(), version).getFirst();
        return new JsonObject().put("text", r.getString(0)).put("format", r.getValue(1) == null ? null : r.getInteger(1));
    }

    @Override
    void dropKeptBody(Ref ref, int version) {
        assertEquals(1, sql("update config_history set body = null, format = null where kind = $1 and key = $2 and change = 'activate' and version = $3"
                + " returning 1", ref.kind().id(), ref.key(), version).size());
    }

    @Override
    void bindChange(Ref ref, String change) {
        assertEquals(1, sql("update config_history h set key_id = v.key_id, tag = v.tag from config_history v"
                + " where v.kind = $1 and v.key = $2 and v.change = 'activate' and v.version = 1"
                + " and h.id = (select min(id) from config_history where kind = $1 and key = $2 and change = $3) returning 1",
                ref.kind().id(), ref.key(), change).size());
    }

    /** The SQL state of {@code sql}'s refusal, null when it goes through. */
    static String state(String sql, Object... args) {
        try {
            sql(sql, args);
            return null;
        } catch (PgException e) {
            return e.getSqlState();
        }
    }

    @Test
    @Tag("4.6") @Tag("R2.12")
    void theStoreReturnsOneOfTwoEqualNamesAndItsOwnSpellingOfANumberAndHoldsNoBodyButAnObject() {
        Node a = node("a");
        inForce(a, API, PLAIN);
        save(a, API, with(PLAIN, "path", "/v2"));
        storeDraft(API, "{\"adapter\":\"web\",\"values\":{\"inbox\":\"/old\",\"inbox\":\"/in\",\"timeoutMs\":3.0E+4,\"url\":\"https://plain.example/api\"}}");
        assertEquals("{\"values\": {\"url\": \"https://plain.example/api\", \"inbox\": \"/in\", \"timeoutMs\": 30000}, \"adapter\": \"web\"}",
                storedDraft(API).getString("text"));
        assertNull(refusal(read(a, API).json()), "the text the store returns is the one a save of these values writes");

        String api = "where kind = 'connection' and key = 'acme/api'";
        for (String column : List.of("body", "draft")) {
            for (String text : List.of("[1]", "\"x\"", "1", "null")) {
                assertEquals("23514", state("update config_objects set " + column + " = $1::text::jsonb " + api, text), column + " = " + text);
            }
        }
        for (String text : List.of("[1]", "\"x\"", "1", "null")) {
            assertEquals("23514", state("update config_history set body = $1::text::jsonb " + api + " and change = 'activate'", text), text);
        }
        assertEquals("23514", state("update config_history set format = null " + api + " and change = 'activate'"), "a kept body has its format");
        assertEquals("23514", state("update config_history set body = null " + api + " and change = 'activate'"), "a kept format has its body");
        assertEquals(null, state("update config_history set body = null, format = null " + api + " and change = 'activate'"), "a kept removal holds neither");
    }

    @Test
    void theTablesHoldNoBodyLongerThanTheStoreReads() {
        Node a = node("a");
        inForce(a, API, PLAIN);
        save(a, API, with(PLAIN, "path", "/v2"));
        String api = "where kind = 'connection' and key = 'acme/api'";
        int most = ConfigObjects.MAX_STORED_TEXT;
        String rendered = "select octet_length(jsonb_build_object('p', repeat('x', $1))::text)";
        assertEquals(most, sql(rendered, most - 9).getFirst().getInteger(0), "{\"p\": \"x...\"} renders in 9 bytes more than its x");
        for (String column : List.of("body", "draft")) {
            String set = "update config_objects set " + column + " = jsonb_build_object('p', repeat('x', $1)) " + api;
            assertNull(state(set, most - 9), column + " of " + most + " bytes");
            assertEquals("23514", state(set, most - 8), column + " of one byte more");
        }
        String kept = "update config_history set body = jsonb_build_object('p', repeat('x', $1)) " + api + " and change = 'activate'";
        assertNull(state(kept, most - 9), "a kept body of " + most + " bytes");
        assertEquals("23514", state(kept, most - 8), "a kept body of one byte more");
    }

    @Test
    void theTablesHoldNoDraftVersionOrConsentWithoutItsTime() {
        Node a = node("a");
        partnerSecrets(a);
        inForce(a, API, PARTNER);
        save(a, API, with(PARTNER, "allowedHosts", List.of("other.example")));
        consent(a, SECRETS, API);
        String api = "where kind = 'connection' and key = 'acme/api'";
        assertEquals(1, sql("select 1 from config_objects " + api + " and version = 1 and draft is not null and consent is not null").size());
        assertEquals("23514", state("update config_objects set draft_at = null " + api), "a draft has the time it was saved");
        assertEquals("23514", state("update config_objects set activated_at = null " + api), "a version in force has the time it was activated");
        assertEquals("23514", state("update config_objects set consent_at = null " + api), "a consent has the time it was given");
        assertNull(state("update config_objects set draft_at = null, draft = null, draft_format = null, draft_id = null, consent = null,"
                + " consent_key_id = null, consent_tag = null, consent_at = null " + api), "no draft and no consent, no times");
    }

    @Test
    void theRowsInForceAreReadWithoutTheirDraftsAndConsents() {
        Node a = node("a");
        partnerSecrets(a);
        inForce(a, API, PARTNER);
        save(a, API, with(PARTNER, "allowedHosts", List.of("other.example")));
        consent(a, SECRETS, API);
        List<ConfigRows.ObjectRow> rows = new PgConfigRows(pool, a.secrets, PgConfigRows.LOCK_WAIT).read(ConfigRows.Tx::inForce);
        assertEquals(1, rows.size());
        ConfigRows.ObjectRow r = rows.getFirst();
        assertEquals(API, r.ref);
        assertEquals(1, r.version);
        assertTrue(r.body != null && r.activatedAt != null && r.tag != null, "the version in force is read");
        assertEquals(List.of(), java.util.Arrays.asList(r.draftId, r.draftFormat, r.draft, r.draftAt, r.draftBy, r.consent, r.consentKeyId,
                r.consentTag, r.consentAt, r.consentBy).stream().filter(java.util.Objects::nonNull).toList(), "nothing of the draft is read");
    }

    @Test
    void theTablesCheckRefusesTheKeysTheParserRefuses() {
        List<String> keys = List.of("eshop", "acme/erp", "eshop/rest", "acme/erp/rest", "a/b/c/d", "", "Eshop", "1shop", "-shop", "e_shop", "e shop",
                "eshop/", "/eshop", "e//rest", "é", "eshop\n", "a".repeat(64), "a".repeat(65), "acme/" + "a".repeat(65), "rail8", "rail8/erp",
                "rail8/rest", "subscribers/erp/rest", "by-agreement", "acme/rail8", "acme/rail8/rail8", "rail8x/rest", "acme/by-agreement/subscribers");
        long incarnation = 1;
        for (String key : keys) {
            for (Ref.Kind kind : Ref.Kind.values()) {
                boolean parses;
                try {
                    switch (kind) {
                        case SYSTEM -> Keys.system(key);
                        case CONNECTION -> Keys.connection(key);
                        case PARTY -> Keys.partner(key);
                    }
                    parses = true;
                } catch (IllegalArgumentException e) {
                    parses = false;
                }
                String state = null;
                try {
                    pool.preparedQuery("insert into config_objects (kind, key, incarnation, revision, name, name_fold, scope)"
                            + " values ($1, $2, $3, 0, 'n' || $3, 'n' || $3, '')").execute(Tuple.of(kind.id(), key, incarnation++)).await();
                } catch (PgException e) {
                    state = e.getSqlState();
                }
                assertEquals(parses ? null : "23514", state, "the " + kind.id() + " key '" + key + "'");
            }
        }
    }

    // --- the record of uses beside the deploy pool's store

    /** The deploy pool's store over this test's database. */
    static DeploymentStore deploys() {
        return new PgDeploymentStore(pool, () -> PgConnection.connect(vertx, connect).map(c -> c));
    }

    /** The version of the connection {@code ref} in force, as its row holds it. */
    static long activation(Ref ref) {
        return sql("select activation from config_objects where kind = 'connection' and key = $1", ref.key()).getFirst().getLong(0);
    }

    /** The configuration's generation. */
    static long configGeneration() {
        return sql("select generation from config_store").getFirst().getLong(0);
    }

    /** A use of {@code ref} by the flow {@code shop/orders}, its send step, with {@code adapter}. */
    static DeploymentStore.ConnectionUse send(Ref ref, String adapter) {
        return new DeploymentStore.ConnectionUse("shop", "shop/orders", "send", ref.key(), adapter, "out", false, Optional.empty());
    }

    /** Saves the record of {@code shop} with {@code configuration} through the pool's lock, as a deploy saves it; its failure, or null. */
    static Throwable recorded(String version, DeploymentStore.Configuration configuration) {
        DeploymentStore.PoolLock lock = deploys().lock().await().orElseThrow(() -> new IllegalStateException("the pool's lock is held"));
        try {
            lock.connectionUses().await();   // the deploy's check reads the uses under the lock
            DeploymentRecord record = new DeploymentRecord("shop", version, "shop", "1".repeat(40), "sha256:" + "1".repeat(64),
                    Instant.parse("2026-12-01T10:00:00Z"), List.of(), List.of());
            return lock.save(record, Map.of(), configuration, TestActors.named("test"), new JsonObject())
                    .transform(done -> Future.<Throwable>succeededFuture(done.cause())).await();
        } finally {
            lock.close().await();
        }
    }

    /** The uses the record holds, each as {@code <deployment> <flow> <connection> <adapter>}. */
    static List<String> uses() {
        return sql("select deployment, flow, connection, adapter from deployment_connection_uses order by deployment, flow, connection").stream()
                .map(r -> r.getString(0) + " " + r.getString(1) + " " + r.getString(2) + " " + r.getString(3)).toList();
    }

    /**
     * A refusal names a use's step by its labels in its flow's live step labels document, from the outermost call to the step,
     * over a retired document written later.
     */
    @Test
    void aRefusalNamesTheUsesStepByItsLabels() {
        Node a = node("a");
        save(a, API, PLAIN);
        use("billing/pull", "k3f9x2/m8q1ab", API.key(), "sftp", "out", false);
        String chain = "[{\"name\": \"fetch\", \"type\": \"process\", \"process\": \"getFiles\"}, {\"name\": %s, \"type\": \"to\"}]";
        sql("insert into step_labels (flow, commit, labels, written_at) values ('billing/pull', $1, $2::text::jsonb, now() - interval '1 day')",
                "1".repeat(40), "{\"k3f9x2/m8q1ab\": " + chain.formatted("\"files\"") + "}");
        sql("insert into step_labels (flow, commit, labels, written_at, retired_at) values ('billing/pull', $1, $2::text::jsonb, now(), now())",
                "2".repeat(40), "{\"k3f9x2/m8q1ab\": " + chain.formatted("\"old\"") + "}");

        ConfigRefusal refused = refused(() -> a.store.write(CONNECTIONS, API, new Change.Activate(etag(a, API), Optional.empty(), Optional.empty())));

        assertTrue(refused.getMessage().endsWith("but the flow billing/pull step 'fetch › files' uses it with the adapter sftp"), refused.getMessage());
    }

    /**
     * Only a retiring flow's use names a connection: an activation with another adapter is refused while a work row of the flow
     * keeps its mark, across a tick that ends no mark; once the work is done, the next tick ends the mark and the use, and the
     * activation passes with a current etag.
     */
    @Test
    void aRetiringFlowsUseRefusesAnotherAdapterUntilATickEndsItsMark() {
        Node a = node("a");
        save(a, API, PLAIN);
        sql("insert into deployment_connection_uses (deployment, flow, step, connection, adapter, direction, address)"
                + " values ('billing/pull', 'billing/pull', 'from', $1, 'sftp', 'in', false)", API.key());
        sql("insert into retiring (flow, package, version, repository, commit, content, dependencies, deployed_at, marked_at) values ('billing/pull',"
                + " 'billing', '1.0.0', 'billing', $1, $2, '[]'::jsonb, now(), now())", "1".repeat(40), "sha256:" + "1".repeat(64));
        sql("insert into work (id, flow, step) values ('m-1', 'billing/pull', 1)");

        ConfigRefusal refused = refused(() -> a.store.write(CONNECTIONS, API, new Change.Activate(etag(a, API), Optional.empty(), Optional.empty())));
        assertEquals("409 adapter-differs", refused.status() + " " + refused.code(), refused.getMessage());
        assertTrue(refused.getMessage().endsWith("but the flow billing/pull from uses it with the adapter sftp"), refused.getMessage());

        deploys().endMarks().await();
        assertEquals(List.of("billing/pull"), sql("select flow from retiring").stream().map(r -> r.getString(0)).toList(), "the work row keeps the mark");
        assertEquals(List.of("billing/pull billing/pull acme/api sftp"), uses(), "and the use");
        refused(409, "adapter-differs", () -> a.store.write(CONNECTIONS, API, new Change.Activate(etag(a, API), Optional.empty(), Optional.empty())));

        sql("delete from work where flow = 'billing/pull'");
        deploys().endMarks().await();
        assertEquals(List.of(), sql("select flow from retiring"), "the tick after the work is done ends the mark");
        assertEquals(List.of(), uses(), "and the use");
        assertEquals("web", activate(a, API).json().getJsonObject("inForce").getString("adapter"));
    }

    /**
     * The activation of a staged adapter races the deploy's record of the connection's first use. Record first: the use moves the
     * object's etag, so the activation with the etag read before it answers 412 {@code changed} and the adapter in force stays;
     * a retry with the etag it returned answers 409 {@code adapter-differs}. Activation first: the record's save finds the
     * connection changed since its check and writes nothing.
     */
    @Test
    void anActivationRacingTheRecordOfAUseIsRefusedWhicheverCommitsFirst() {
        Node a = node("a");
        inForce(a, API, PLAIN);
        long checkedAt = configGeneration();
        long version = activation(API);
        save(a, API, "sftp", values("host", "files.example"));
        String staged = etag(a, API);

        assertNull(recorded("1.0.0", new DeploymentStore.Configuration(checkedAt, List.of(send(API, "web")),
                Map.of(API.key(), new DeploymentStore.Reached(version, false)), Map.of())), "the record commits first");
        ConfigRefusal changed = refused(() -> a.store.write(CONNECTIONS, API, new Change.Activate(staged, Optional.empty(), Optional.empty())));
        assertEquals("412 changed", changed.status() + " " + changed.code(), changed.getMessage());
        assertEquals("web", read(a, API).json().getJsonObject("inForce").getString("adapter"), "the adapter in force stays");
        String current = changed.object().orElseThrow().etag();
        refused(409, "adapter-differs", () -> a.store.write(CONNECTIONS, API, new Change.Activate(current, Optional.empty(), Optional.empty())));

        Ref feed = Ref.connection("acme/feed");
        inForce(a, feed, PLAIN);
        long feedCheckedAt = configGeneration();
        long feedVersion = activation(feed);
        inForce(a, feed, with(PLAIN, "inbox", "/v2"));   // the activation commits first
        DeploymentStore.ConfigurationChanged refusal = assertInstanceOf(DeploymentStore.ConfigurationChanged.class, recorded("1.0.1",
                new DeploymentStore.Configuration(feedCheckedAt, List.of(send(API, "web"), send(feed, "web")),
                        Map.of(API.key(), new DeploymentStore.Reached(version, false), feed.key(), new DeploymentStore.Reached(feedVersion, false)), Map.of())));
        assertEquals(List.of("connection 'acme/feed' changed while the deploy checked it: deploy again"), refusal.problems());
        assertEquals(List.of("shop shop/orders acme/api web"), uses(), "nothing of the refused record is written");
    }

    /**
     * Nothing reads or writes the table of systems a deploy once wrote: with it gone from under the runtime, a deploy's record
     * with its check, the reads of the uses, a read of a used key with no row and of a key nothing uses, an activation and an
     * undeploy all pass.
     */
    @Test
    void nothingReadsOrWritesTheTableOfDeployedSystems() {
        Node a = node("a");
        sql("alter table deployment_systems rename to deployment_systems_gone");
        try {
            inForce(a, API, PLAIN);
            assertNull(recorded("1.0.0", new DeploymentStore.Configuration(configGeneration(), List.of(send(API, "web"), send(Ref.connection("acme/feed"), "web")),
                    Map.of(API.key(), new DeploymentStore.Reached(activation(API), false)), Map.of())), "a deploy's record with its check");
            assertEquals(2, deploys().connectionUses().await().size(), "the uses a listing of systems reads");

            assertEquals("web", read(a, Ref.connection("acme/feed")).json().getString("deployedAdapter"), "a used key with no row reads");
            assertEquals(404, refused(() -> a.store.read(Ref.connection("acme/other"))).status(), "a key nothing uses is not found");
            save(a, API, with(PLAIN, "inbox", "/v2"));
            activate(a, API);

            DeploymentStore.PoolLock lock = deploys().lock().await().orElseThrow();
            try {
                lock.delete("shop", TestActors.named("test"), new JsonObject()).await();
            } finally {
                lock.close().await();
            }
            assertEquals(List.of(), uses(), "the undeploy takes its uses");
        } finally {
            sql("alter table deployment_systems_gone rename to deployment_systems");
        }
    }
}
