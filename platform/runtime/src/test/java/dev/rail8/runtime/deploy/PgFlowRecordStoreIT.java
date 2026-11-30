package dev.rail8.runtime.deploy;

import dev.rail8.api.Secret;
import dev.rail8.runtime.db.Migrations;
import dev.rail8.runtime.secret.SecretStore;
import dev.rail8.runtime.secret.StoreKey;
import dev.rail8.testkit.FakeTimer;
import dev.rail8.testkit.SharedPostgres;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.pgclient.PgConnection;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Transaction;
import io.vertx.sqlclient.Tuple;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Postgres record of what runs passes the contract over its own tables: an admitted write is a transaction held open on a
 * connection of its own, work is a row of {@code work}, and an audit row is refused by a check on the {@code audit} table. Its
 * lock is freed with its connection, a flow's use of a secret that is not set writes nothing, and the record per package beside it
 * is left as it was.
 */
class PgFlowRecordStoreIT extends FlowRecordStoreContract {

    static final SharedPostgres pg = SharedPostgres.database();
    static Vertx vertx;
    static Pool pool;
    static PgConnectOptions connect;
    /** The connections the stores opened for their locks, latest last. */
    static final List<SqlConnection> opened = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void start() {
        pg.start();
        vertx = Vertx.vertx();
        connect = new PgConnectOptions().setHost(pg.getHost()).setPort(pg.getMappedPort(5432))
                .setDatabase(pg.getDatabaseName()).setUser(pg.getUsername()).setPassword(pg.getPassword()).setCachePreparedStatements(true);
        pool = PgBuilder.pool().connectingTo(connect).with(new PoolOptions().setMaxSize(4)).using(vertx).build();
        Migrations.migrate(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
    }

    @AfterAll
    static void stop() {
        pool.close().await();
        vertx.close().await();
        pg.stop();
    }

    @Override
    protected FlowRecordStore emptyStore(long ranMax) {
        pool.query("truncate deployed_flows, draining_flows, flow_connection_uses, ran, node_flows, node_reports, work").execute().await();
        pool.query("update deploy_pool set generation = 0, ran_since = null").execute().await();
        pool.query("delete from nodes").execute().await();
        pool.query("delete from audit where subject like 'artifact/%'").execute().await();
        pool.query("delete from secret_uses where user_kind in ('flow', 'drain')").execute().await();
        pool.query("delete from secrets").execute().await();
        secret(S_VALUE, Secret.Kind.VALUE);
        secret(S_LOGIN, Secret.Kind.CREDENTIALS);
        StoreKey key = StoreKey.fromEnv(Map.of(StoreKey.VARIABLE, Base64.getEncoder().encodeToString(new byte[32]))).orElseThrow();
        SecretStore secrets = SecretStore.postgres(pool, key, "node-1", clock, new FakeTimer(clock));
        return new PgFlowRecordStore(pool, () -> PgConnection.connect(vertx, connect).map(c -> {
            opened.add(c);
            return (SqlConnection) c;
        }), secrets, clock, ranMax);
    }

    /** A row of {@code secrets} for {@code name} of {@code kind}: what a use of it is checked against. */
    static void secret(String name, Secret.Kind kind) {
        pool.preparedQuery("insert into secrets values ('installation', $1, $2, 1, '\\x0000000000000000', '\\x000000000000000000000000', '\\x00', now(), now(), 'test')")
                .execute(Tuple.of(name, kind.id())).await();
    }

    PgFlowRecordStore pgStore() {
        return (PgFlowRecordStore) store;
    }

    @Override
    protected List<InMemoryFlowRecordStore.Audited> audited() {
        List<InMemoryFlowRecordStore.Audited> rows = new ArrayList<>();
        pool.query("select at, actor, action, subject, detail from audit where subject like 'artifact/%' order by id").execute().await()
                .forEach(r -> rows.add(new InMemoryFlowRecordStore.Audited(r.getOffsetDateTime(0).toInstant(), r.getString(1), r.getString(2), r.getString(3),
                        new JsonObject(r.getValue(4).toString()))));
        return rows;
    }

    @Override
    protected AutoCloseable refuseAudit(String subject) {
        pool.query("alter table audit add constraint flow_records_refused check (subject <> '" + subject.replace("'", "''") + "') not valid").execute().await();
        return () -> pool.query("alter table audit drop constraint flow_records_refused").execute().await();
    }

    @Override
    protected void raiseGenerationOutsideTheLock() {
        pool.query("update deploy_pool set generation = generation + 1").execute().await();
    }

    @Override
    protected void admit(String... flows) {
        pool.withTransaction(tx -> pgStore().admit(tx, List.of(flows))).await();
    }

    @Override
    protected AutoCloseable admitOpen(String... flows) {
        SqlConnection writer = pool.getConnection().await();
        Transaction open = writer.begin().await();
        pgStore().admit(writer, List.of(flows)).await();
        return () -> {
            try {
                open.commit().await();
            } finally {
                writer.close().await();
            }
        };
    }

    @Override
    protected void work(String flow, boolean queued) {
        if (queued) pool.preparedQuery("insert into work(id, flow, step) values ('m-' || $1, $1, 1)").execute(Tuple.of(flow)).await();
        else pool.preparedQuery("delete from work where flow = $1").execute(Tuple.of(flow)).await();
    }

    @Override
    protected long join(String node) {
        return pool.preparedQuery("insert into nodes (node, epoch, lease_until) values ($1, 1, now() + interval '30 seconds') "
                + "on conflict (node) do update set epoch = nodes.epoch + 1, lease_until = excluded.lease_until returning epoch")
                .execute(Tuple.of(node)).await().iterator().next().getLong(0);
    }

    @Override
    protected void release(String node) {
        pool.preparedQuery("update nodes set lease_until = null where node = $1").execute(Tuple.of(node)).await();
    }

    /** A lock whose connection closes without freeing it, as when its node vanished, is freed with the connection; it writes nothing more. */
    @Test
    void aLockIsFreedWithItsConnection() {
        FlowRecordStore.PoolLock held = lock();
        assertTrue(store.lock().await().isEmpty(), "fixture: the lock is held");

        opened.get(opened.size() - 2).close().await();   // the holder's connection; the refused one was opened after it

        FlowRecordStore.PoolLock next = store.lock().await().orElseThrow(() -> new AssertionError("the lock went with its connection"));
        next.close().await();
        assertTrue(failure(() -> held.write("req", BY, List.of(deploy("orders/invoice", alo(C_1))))) != null, "the lost lock writes nothing");
        assertEquals(Map.of(), read().flows());
    }

    /** A flow that uses a secret that is not set fails the write, which writes nothing, and names the secret, never a value. */
    @Test
    void aUseOfASecretThatIsNotSetWritesNothing() {
        write(deploy("orders/invoice", alo(C_1, use("send", "erp"))));
        FlowRecordStore.Record before = read();
        Throwable refused = failure(() -> {
            FlowRecordStore.PoolLock lock = lock();
            return lock.write("req", BY, List.of(remove("orders/invoice"),
                    deploy("orders/status", deployed(C_2, SHA_2, "sync", List.of(), Map.of("missing", Set.of(Secret.Kind.VALUE)))))).eventually(lock::close);
        });
        assertInstanceOf(SecretUsesRefused.class, refused);
        assertTrue(refused.getMessage().contains("secret://missing"), refused.getMessage());
        assertEquals(before, read(), "no row, mark or use written");
    }

    /** The store's writes leave the record per package as it was: its tables are not this store's. */
    @Test
    void theRecordPerPackageIsLeftAsItWas() {
        pool.query("truncate deployments, retiring, deployment_connection_uses").execute().await();
        write(deploy("orders/invoice", alo(C_1, use("send", "erp"))));
        write(remove("orders/invoice"));
        long rows = pool.query("select (select count(*) from deployments) + (select count(*) from retiring) + (select count(*) from deployment_connection_uses)")
                .execute().await().iterator().next().getLong(0);
        assertEquals(0, rows);
        assertEquals(Optional.of("drain orders/invoice"), Optional.ofNullable(pool.query("select holder || ' ' || flow from flow_connection_uses").execute().await()
                .iterator().next().getString(0)), "the drain's use is in this store's table");
    }
}
