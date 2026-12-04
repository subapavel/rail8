package dev.rail8.runtime.node;

import dev.rail8.api.adapter.Mode;
import dev.rail8.core.node.Inputs;
import dev.rail8.core.node.Inputs.Claim;
import dev.rail8.core.node.Inputs.Holding;
import dev.rail8.core.node.Membership;
import dev.rail8.runtime.db.Migrations;
import dev.rail8.testkit.SharedPostgres;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.pgclient.PgConnection;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code PgInputs} on V42's and V43's {@code inputs}, on a pool of four, beside {@code PgMembership} on a dedicated connection,
 * passes the {@link InputsContract}. Time is the database's: {@link #time} moves every stored lease end, free_after and instant of
 * the rounds the other way instead of waiting. Beyond the contract: a grant whose lock a join of the same node id waits for is stamped by that join; two
 * claimants on two connections race for one place again and again; and a claimed row another transaction holds is skipped by
 * a tick, which neither waits for it nor grants it.
 */
class PgInputsIT extends InputsContract {

    static final SharedPostgres pg = SharedPostgres.database();
    static Vertx vertx;
    PgConnection joins;
    PgConnection admin;
    Pool pool;
    PgMembership members;
    PgInputs inputs;

    @BeforeAll
    static void start() {
        pg.start();
        vertx = Vertx.vertx();
        Migrations.migrate(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
    }

    @AfterAll
    static void stop() { vertx.close().await(); pg.stop(); }

    static PgConnectOptions options() {
        return new PgConnectOptions().setHost(pg.getHost()).setPort(pg.getMappedPort(5432)).setDatabase(pg.getDatabaseName())
                .setUser(pg.getUsername()).setPassword(pg.getPassword());
    }

    @BeforeEach
    void connect() {
        admin = PgConnection.connect(vertx, options()).await();
        admin.query("truncate nodes, inputs").execute().await();
        joins = PgConnection.connect(vertx, options()).await();
        pool = PgBuilder.pool().connectingTo(options()).with(new PoolOptions().setMaxSize(4)).using(vertx).build();
        members = new PgMembership(joins);
        inputs = new PgInputs(pool);
    }

    @AfterEach
    void disconnect() {
        pool.close().await();
        joins.close().await();
        admin.close().await();
    }

    @Override Inputs inputs() { return inputs; }

    @Override Membership membership() { return members; }

    @Override void put(String place, String flow, String revision, Mode mode) {
        admin.preparedQuery("insert into inputs(place, flow, revision, mode) values ($1, $2, $3, $4) on conflict (place) do update"
                + " set flow = excluded.flow, revision = excluded.revision, mode = excluded.mode, gone = false")
                .execute(Tuple.of(place, flow, revision, mode.name().toLowerCase(java.util.Locale.ROOT))).await();
    }

    @Override void deploy(String pkg, Inputs.Placed... inputs) {
        PgInputs.deploy(admin, pkg, List.of(inputs)).await();
    }

    @Override void runNow(String place) {
        admin.preparedQuery("update inputs set run_now = true where place = $1").execute(Tuple.of(place)).await();
    }

    @Override void pause(String place) {
        admin.preparedQuery("update inputs set paused = true, plan = plan + 1 where place = $1").execute(Tuple.of(place)).await();
    }

    @Override void gone(String place) {
        admin.preparedQuery("update inputs set gone = true where place = $1").execute(Tuple.of(place)).await();
    }

    @Override boolean delete(String place) {
        return admin.preparedQuery("delete from inputs where place = $1 and gone and holder_node is null and (free_after is null or free_after <= now())")
                .execute(Tuple.of(place)).await().rowCount() == 1;
    }

    @Override void time(Duration by) {
        Tuple shift = Tuple.of(by.toMillis() / 1000.0);
        admin.preparedQuery("update nodes set lease_until = lease_until - make_interval(secs => $1) where lease_until is not null").execute(shift).await();
        admin.preparedQuery("update inputs set free_after = free_after - make_interval(secs => $1), last_slot = last_slot - make_interval(secs => $1),"
                + " next_at = next_at - make_interval(secs => $1), started_at = started_at - make_interval(secs => $1)").execute(shift).await();
    }

    @Test
    void aGrantWhoseLockAJoinOfTheSameIdWaitsForIsStampedByThatJoin() {
        put(P, "shop/orders", REV, Mode.CONNECTION);
        long old = join("n-a");
        // the grant's last statement waits on an advisory lock the test holds, after its first statement locked n-a's row
        admin.query("""
                create function hold_grants() returns trigger language plpgsql as $$
                begin perform pg_advisory_xact_lock(655); return new; end $$""").execute().await();
        admin.query("create trigger hold_grants before update on inputs for each row when (new.holder_node is not null) execute function hold_grants()")
                .execute().await();
        admin.query("select pg_advisory_lock(655)").execute().await();
        try {
            Future<Inputs.Tick> grant = inputs.tick("n-a", old, 1, F, List.of(new Claim(P, REV)), Set.of());
            waitUntil("advisory");   // the grant holds its locks and waits in its last statement
            Future<Long> rejoin = members.join("n-a", L);
            waitUntil("tuple|transactionid");   // the join waits for the grant's lock on n-a's row
            assertFalse(rejoin.isComplete(), "the join waits for the grant");
            admin.query("select pg_advisory_unlock(655)").execute().await();

            List<Holding> granted = await(grant).granted().stream().map(Inputs.Grant::holding).toList();
            assertEquals(1, granted.size(), "the grant committed first");
            long current = await(rejoin);
            assertEquals(old + 1, current);
            Row row = admin.preparedQuery("select holder_node, free_after from inputs where place = $1").execute(Tuple.of(P)).await().iterator().next();
            assertNull(row.getString(0), "the join stamped the grant that committed before it");
            assertNotNull(row.getValue(1), "with no grant before the old incarnation's lease end");
            assertFalse(release("n-a", old, granted.get(0)), "the old holding's release matches nothing");
        } finally {
            admin.query("select pg_advisory_unlock_all()").execute().await();
            admin.query("drop trigger hold_grants on inputs").execute().await();
            admin.query("drop function hold_grants()").execute().await();
        }
    }

    @Test
    void twoClaimantsOnTwoConnectionsRaceAgainAndAgainAndExactlyOneHoldsEachTime() {
        put(P, "shop/orders", REV, Mode.CONNECTION);
        long a = join("n-a");
        long b = join("n-b");
        for (int round = 0; round < 40; round++) {
            Future<Inputs.Tick> first = inputs.tick("n-a", a, round, F, List.of(new Claim(P, REV)), Set.of());
            Future<Inputs.Tick> second = inputs.tick("n-b", b, round, F, List.of(new Claim(P, REV)), Set.of());
            List<Holding> byA = await(first).granted().stream().map(Inputs.Grant::holding).toList();
            List<Holding> byB = await(second).granted().stream().map(Inputs.Grant::holding).toList();
            assertEquals(1, byA.size() + byB.size(), "round " + round + ": exactly one holds (a " + byA + ", b " + byB + ")");
            assertTrue(byA.isEmpty() ? release("n-b", b, byB.get(0)) : release("n-a", a, byA.get(0)), "round " + round + ": the holder releases");
        }
    }

    @Test
    void aClaimedRowAnotherTransactionHoldsIsSkippedNotWaitedForAndNotGranted() {
        String other = "partner-ftp|in";
        put(P, "shop/orders", REV, Mode.CONNECTION);
        put(other, "shop/orders", REV, Mode.CONNECTION);
        long a = join("n-a");
        admin.query("begin").execute().await();
        try {
            admin.preparedQuery("select 1 from inputs where place = $1 for update").execute(Tuple.of(other)).await();
            List<Inputs.Grant> granted = await(inputs.tick("n-a", a, 1, F, List.of(new Claim(P, REV), new Claim(other, REV)), Set.of())).granted();
            assertEquals(List.of(P), granted.stream().map(g -> g.holding().place()).toList(), "the free row only, while the other one is held");
        } finally {
            admin.query("rollback").execute().await();
        }
    }

    /**
     * Two first joins of one node id: the later one stalls at its write to {@code nodes} (a test trigger waits on an advisory lock,
     * on its connection only) while the other commits epoch 1 and that incarnation takes the place. The later join, epoch 2,
     * must stamp that holding: no grant before epoch 1's lease end.
     */
    @Test
    void twoFirstJoinsOfOneIdLeaveNoHoldingOfTheFirstIncarnationUnstamped() {
        put(P, "shop/orders", REV, Mode.CONNECTION);
        PgConnection second = PgConnection.connect(vertx, options()).await();
        admin.query("""
                create function hold_joins() returns trigger language plpgsql as $$
                begin if current_setting('rail8.hold_join', true) = 'on' then perform pg_advisory_xact_lock(664); end if; return null; end $$""")
                .execute().await();
        admin.query("create trigger hold_joins before insert on nodes for each statement execute function hold_joins()").execute().await();
        admin.query("select pg_advisory_lock(664)").execute().await();
        try {
            second.query("set rail8.hold_join = 'on'").execute().await();
            Future<Long> later = new PgMembership(second).join("n-a", L);
            waitUntil("advisory");   // the later join waits at its write to nodes
            long first = join("n-a");
            Holding h = claim("n-a", first, P).get(0);
            admin.query("select pg_advisory_unlock(664)").execute().await();

            long current = await(later);
            assertEquals(first + 1, current, "the later join replaced the first incarnation");
            assertFalse(release("n-a", first, h), "and stamped its holding: its release matches nothing");
            assertEquals(List.of(), claim("n-a", current, P), "no grant before the first incarnation's lease end");
        } finally {
            admin.query("select pg_advisory_unlock_all()").execute().await();
            second.close().await();
            admin.query("drop trigger hold_joins on nodes").execute().await();
            admin.query("drop function hold_joins()").execute().await();
        }
    }

    @Test
    void anOrphanAnotherTransactionHoldsIsSkippedNotWaitedForAndALaterTickReleasesIt() {
        put(P, "shop/orders", REV, Mode.CONNECTION);
        long a = join("n-a");
        Holding lost = claim("n-a", a, P).get(0);   // its answer was lost: the node never adopted it
        admin.query("begin").execute().await();
        try {
            admin.preparedQuery("select 1 from inputs where place = $1 for update").execute(Tuple.of(P)).await();   // as another node's tick
            assertEquals(List.of(), tick("n-a", a, Set.of()).released(), "the orphan another transaction holds is skipped, not waited for");
        } finally {
            admin.query("rollback").execute().await();
        }
        assertEquals(List.of(lost), tick("n-a", a, Set.of()).released(), "a later tick releases it");
    }

    @Test
    void aTickStalledInTheDatabaseIsEndedThereOnceItHasRunForTheFence() {
        put(P, "shop/orders", REV, Mode.CONNECTION);
        long a = join("n-a");
        holdGrants();
        try {
            Future<Inputs.Tick> stalled = inputs.tick("n-a", a, 1, Duration.ofMillis(500), List.of(new Claim(P, REV)), Set.of());
            waitUntil("advisory");   // the tick holds its locks and waits in its last statement, for longer than its fence
            try {
                stalled.await(10, java.util.concurrent.TimeUnit.SECONDS);
            } catch (Exception expected) {
                // the server ended the transaction: the call fails
            }
            assertTrue(stalled.failed(), "the server ended the stalled tick: " + stalled);
            Row row = admin.preparedQuery("select holder_node from inputs where place = $1 for update nowait").execute(Tuple.of(P)).await()
                    .iterator().next();
            assertNull(row.getString(0), "its locks are gone and it granted nothing");
        } finally {
            releaseGrants();
        }
    }

    /**
     * A peer's release does not wait for a grant's key share on the row it releases (a deploy's write holds the same lock, and
     * never holds back a release), so the grant may still go to the released incarnation. That holder is fenced; the next
     * holder takes the place from it only after its fence.
     */
    @Test
    void aGrantToAnIncarnationAPeerReleasesMeanwhileIsTakenOverOnlyAfterItsFence() {
        put(P, "shop/orders", REV, Mode.CONNECTION);
        long a = join("n-a");
        long b = join("n-b");
        time(L.plusSeconds(1));
        assertTrue(await(membership().renew("n-b", b, L)).renewed(), "fixture: b is live, a expired");
        holdGrants();
        try {
            Future<Inputs.Tick> grant = inputs.tick("n-a", a, 1, F, List.of(new Claim(P, REV)), Set.of());
            waitUntil("advisory");   // a's grant holds a's row for key share and waits in its last statement
            assertEquals(List.of("n-a"), await(membership().release(List.of("n-a"))), "the peer's release does not wait for the grant");
            admin.query("select pg_advisory_unlock(655)").execute().await();
            assertEquals(1, await(grant).granted().size(), "the grant to the released incarnation commits");
        } finally {
            releaseGrants();
        }
        assertEquals(F, grant("n-b", b, F, P).handoff(), "the next holder waits for the released holder's fence");
    }

    /** From here every grant waits in its last statement, holding its locks, until {@link #releaseGrants} (advisory lock 655). */
    void holdGrants() {
        admin.query("""
                create function hold_grants() returns trigger language plpgsql as $$
                begin perform pg_advisory_xact_lock(655); return new; end $$""").execute().await();
        admin.query("create trigger hold_grants before update on inputs for each row when (new.holder_node is not null) execute function hold_grants()")
                .execute().await();
        admin.query("select pg_advisory_lock(655)").execute().await();
    }

    void releaseGrants() {
        admin.query("select pg_advisory_unlock_all()").execute().await();
        admin.query("drop trigger hold_grants on inputs").execute().await();
        admin.query("drop function hold_grants()").execute().await();
    }

    /** Waits, by asking the server, until another session of this database waits on a lock of one of {@code events}. */
    void waitUntil(String events) {
        for (int i = 0; i < 10_000; i++) {
            Row r = admin.preparedQuery("select count(*) from pg_stat_activity where datname = current_database() and wait_event_type in ('Lock')"
                    + " and wait_event ~ $1 and pid <> pg_backend_pid()").execute(Tuple.of("^(" + events + ")$")).await().iterator().next();
            if (r.getLong(0) > 0) return;
        }
        throw new AssertionError("no session came to wait on " + events);
    }
}
