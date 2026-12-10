package dev.rail8.runtime.deploy;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import dev.rail8.core.audit.Actor;
import dev.rail8.runtime.deploy.DeploymentStore.PoolLock;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What every {@link DeploymentStore} guarantees: one row per package, written by {@code save} (an upsert by name: a second save of
 * a package replaces its row whole), {@code list} answering every row sorted by name in the order {@code DeployedPackage}s are
 * listed ({@link String#compareTo}: {@code shop-eu} before {@code shopa}, whatever the database's collation), {@code deployedAt}
 * kept to the microsecond, the pins and the at-least-once flows of each row as saved, and {@code delete} removing one row; the
 * pool's lock held by one holder at a time, every write through it raising the generation by one, and a lock that was freed
 * writing nothing; the marks of the flows a write retires, revived by a save that runs them again and ended by {@code endMarks}
 * once no work row of them is left. What each node runs: a node's write replaces its rows whole, only while its membership row
 * carries the epoch it writes with and a lease nobody released; the listings answer every record and the rows of each node whose
 * lease holds, of its current epoch, sorted by node and by name, and fail, naming the limit, past {@link DeploymentStore#LISTINGS_MAX}.
 * The step labels: one document per flow and commit, its labels as first written, live while a save runs that flow from that
 * commit and retired by a save or a delete of its package that does not; a deploy with no origin replaces its own and retires
 * those of its flows it no longer has; a restore adds the ones that are missing. Run by {@code InMemoryDeploymentStoreTest} and {@code PgDeploymentStoreIT}.
 */
public abstract class DeploymentStoreContract {

    static final String SHA_1 = "sha256:" + "1".repeat(64);
    static final String SHA_2 = "sha256:" + "2a".repeat(32);
    static final String SHA_3 = "sha256:" + "0123456789abcdef".repeat(4);
    static final String C_1 = "1".repeat(40);
    static final String C_2 = "2b".repeat(20);
    static final String C_3 = "0123456789abcdef0123456789abcdef01234567";
    static final Instant AT = Instant.parse("2026-10-27T09:30:00.123456Z");

    /** Who every write of the contract names in its audit row. */
    static final Actor BY = TestActors.named("test");

    /** The case's store: empty. */
    protected DeploymentStore store;

    /** A fresh, empty store for one case. */
    protected abstract DeploymentStore emptyStore();

    /** The audit rows of deploys and undeploys the case's store wrote, oldest first. */
    protected abstract List<InMemoryDeploymentStore.Audited> audited();

    /** Joins {@code node} to the membership the case's store checks listings against, as a new incarnation; answers its epoch. */
    protected abstract long join(String node);

    /** Ends {@code node}'s lease, released by nobody; the other nodes' leases hold on. */
    protected abstract void expire(String node);

    /** Releases {@code node}'s ended lease, as a peer does. */
    protected abstract void release(String node);

    /** Whether the step labels document of {@code flow} and {@code commit} is retired; empty when the store keeps none. */
    protected abstract Optional<Boolean> retired(String flow, String commit);

    @BeforeEach
    void openTheStore() {
        store = emptyStore();
    }

    static DeploymentRecord record(String name, String version, String commit, String content, Instant at) {
        // out of order: the record sorts them
        return new DeploymentRecord(name, version, name, commit, content, at, List.of(), List.of(name + "/orders", name + "/audit"));
    }

    static DeploymentRecord record(String name, String version, String content, List<DeploymentRecord.Pin> pins) {
        return new DeploymentRecord(name, version, name, C_1, content, AT, pins, List.of());
    }

    static DeploymentRecord.Pin pin(String name, String version, String content, String commit) {
        return new DeploymentRecord.Pin(name, version, content, name + "-repo", commit);
    }

    List<DeploymentRecord> list() {
        return store.read().await().records();
    }

    static DeploymentStore.NodePackage running(String name, String commit) {
        return new DeploymentStore.NodePackage(name, "1.0.0", name + "-repo", commit, AT, DeployedPackage.State.RUNNING, List.of());
    }

    boolean write(String node, long epoch, DeploymentStore.NodePackage... packages) {
        return store.writeListing(node, epoch, List.of(packages)).await();
    }

    Map<String, List<DeploymentStore.NodePackage>> nodes() {
        return store.listings().await().nodes();
    }

    /** The pool's lock, taken: a case that finds it held fails. */
    PoolLock lock() {
        return store.lock().await().orElseThrow(() -> new AssertionError("the pool's lock is held"));
    }

    void save(DeploymentRecord r) {
        PoolLock lock = lock();
        try {
            lock.save(r, BY, new JsonObject()).await();
        } finally {
            lock.close().await();
        }
    }

    void delete(String name) {
        PoolLock lock = lock();
        try {
            lock.delete(name, BY, new JsonObject()).await();
        } finally {
            lock.close().await();
        }
    }

    @Test
    void aNodesListingIsItsLastWriteWhole() {
        long a = join("node-a");
        assertEquals(Map.of("node-a", List.of()), nodes(), "a node that wrote nothing is listed with no packages");
        assertTrue(write("node-a", a, running("shop", C_1), running("orders", C_2)));
        assertTrue(write("node-a", a, running("shop", C_3)));
        assertEquals(Map.of("node-a", List.of(running("shop", C_3))), nodes(), "orders went with the write that left it out");
        assertTrue(write("node-a", a));
        assertEquals(Map.of("node-a", List.of()), nodes(), "a write of none empties the listing");
    }

    @Test
    void aListingKeepsEveryFieldAndIsSortedByNodeThenByName() {
        long b = join("node-b");
        long a = join("node-a");
        // the instant past the microsecond: kept to it; '-' sorts before 'a' as a Java string, not under en_US collation
        DeploymentStore.NodePackage failed = new DeploymentStore.NodePackage("shopa", "2.0.0", "shops", C_2, Instant.parse("2026-10-27T09:30:59.999999Z"),
                DeployedPackage.State.FAILED, List.of("INVALID: the package of shops at " + C_2 + " cannot be read", "a second line"));
        assertTrue(write("node-b", b, failed, running("shop-eu", C_1)));
        assertTrue(write("node-a", a, running("zeta", C_3)));
        assertEquals(List.of("node-a", "node-b"), List.copyOf(nodes().keySet()), "sorted by node");
        assertEquals(List.of(running("shop-eu", C_1), failed), nodes().get("node-b"), "every field as written, sorted by name in String order");
    }

    @Test
    void anOldIncarnationWritesNothingAndARestartHidesItsRows() {
        long first = join("node-a");
        assertTrue(write("node-a", first, running("shop", C_1)));
        long second = join("node-a");
        assertEquals(Map.of("node-a", List.of()), nodes(), "restarted: listed with no packages until it writes");
        assertFalse(write("node-a", first, running("shop", C_2)), "the old incarnation is refused");
        assertEquals(Map.of("node-a", List.of()), nodes(), "and wrote nothing");
        assertTrue(write("node-a", second, running("shop", C_3)));
        assertEquals(Map.of("node-a", List.of(running("shop", C_3))), nodes());
        assertFalse(write("ghost", 1, running("shop", C_1)), "a node that never joined writes nothing");
        assertEquals(Map.of("node-a", List.of(running("shop", C_3))), nodes());
    }

    @Test
    void aLeaseThatEndedDropsOutAndAReleasedOneWritesNothing() {
        long a = join("node-a");
        long b = join("node-b");
        assertTrue(write("node-a", a, running("shop", C_1)));
        assertTrue(write("node-b", b, running("shop", C_2)));
        expire("node-a");
        assertEquals(Map.of("node-b", List.of(running("shop", C_2))), nodes(), "a lease that ended drops out of the answer");
        assertEquals(List.of("node-a"), List.copyOf(store.listings().await().ended()), "and is listed as ended while nobody released it");
        assertTrue(write("node-a", a, running("shop", C_3)), "a lease nobody released is still its node's: it writes");
        release("node-a");
        assertEquals(List.of(), List.copyOf(store.listings().await().ended()), "a released lease is not listed");
        assertFalse(write("node-a", a, running("shop", C_1)), "a released lease writes nothing");
        assertTrue(write("node-b", b, running("shop", C_2)));
        long again = join("node-a");
        assertEquals(Map.of("node-a", List.of(), "node-b", List.of(running("shop", C_2))), nodes(), "joined again: none until it writes");
        assertTrue(write("node-a", again, running("shop", C_1)));
        assertEquals(List.of(running("shop", C_1)), nodes().get("node-a"));
    }

    @Test
    void theListingsAnswerEveryRecordBesideTheNodes() {
        DeploymentRecord shop = record("shop", "1.0.0", C_1, SHA_1, AT);
        DeploymentRecord billing = record("billing", "3.1.0", C_3, SHA_3, AT);
        save(shop);
        save(billing);
        assertEquals(List.of(billing, shop), store.listings().await().records(), "every record, sorted by name");
        assertEquals(Map.of(), nodes(), "no node holds a lease");
    }

    @Test
    void moreThanTheLimitReadsNothingAndNamesIt() {
        long a = join("node-a");
        DeploymentStore.NodePackage[] many = IntStream.range(0, DeploymentStore.LISTINGS_MAX - 1)
                .mapToObj(i -> running("p" + i, C_1)).toArray(DeploymentStore.NodePackage[]::new);
        assertTrue(write("node-a", a, many));
        save(record("shop", "1.0.0", C_1, SHA_1, AT));
        assertEquals(DeploymentStore.LISTINGS_MAX - 1, nodes().get("node-a").size(), "the limit itself is read whole");
        save(record("billing", "1.0.0", C_1, SHA_1, AT));
        Future<DeploymentStore.Listings> over = store.listings();
        Throwable failed = over.transform(done -> Future.succeededFuture(done.cause())).await();
        assertTrue(failed != null && failed.getMessage().contains(Integer.toString(DeploymentStore.LISTINGS_MAX)), "a failure that names the limit: " + failed);
    }

    @Test
    void aSaveIsListed() {
        assertEquals(List.of(), list(), "an empty store lists nothing");
        DeploymentRecord shop = record("shop", "1.0.0", C_1, SHA_1, AT);
        save(shop);
        assertEquals(List.of(shop), list(), "the row saved, every field as saved");
        assertEquals(List.of(shop), list(), "listing reads, it does not consume");
    }

    @Test
    void aSaveReplacesThePackagesRow() {
        DeploymentRecord first = record("shop", "1.0.0", C_1, SHA_1, AT);
        DeploymentRecord other = record("billing", "3.1.0", C_3, SHA_3, AT.plusSeconds(5));
        save(first);
        save(other);
        // every field differs: an upsert that keeps an old column (a coalesce, a partial update) shows here
        DeploymentRecord second = new DeploymentRecord("shop", "2.0.0", "shop-moved", C_2, SHA_2, AT.plusSeconds(3600),
                List.of(pin("common", "1.0.0", SHA_3, C_3)), List.of("shop/refunds"));
        save(second);
        assertEquals(List.of(other, second), list(), "one row per package: shop's second save replaced its first whole, billing's row stays");
    }

    @Test
    void listIsSortedByName() {
        // saved out of order; '-' (0x2d) and '2' (0x32) sort before 'a' as Java strings, but not under en_US collation
        // (which ignores the dash): the order is DeployedPackage's, String.compareTo, whatever the database's locale
        List<String> saved = List.of("zeta", "shopa", "shop-eu", "alpha", "shop2", "shop");
        for (String name : saved) save(record(name, "1.0.0", C_1, SHA_1, AT));
        assertEquals(List.of("alpha", "shop", "shop-eu", "shop2", "shopa", "zeta"), list().stream().map(DeploymentRecord::name).toList(),
                "listed by name in String order (code points), as Deployments lists its packages");
    }

    @Test
    void deployedAtRoundTripsToTheMicrosecond() {
        // .999999999: truncating keeps the second and .999999; rounding to the microsecond would carry into the next second
        Instant nanos = Instant.parse("2026-10-27T09:30:59.999999999Z");
        DeploymentRecord r = record("shop", "1.0.0", C_1, SHA_1, nanos);
        assertEquals(Instant.parse("2026-10-27T09:30:59.999999Z"), r.deployedAt(), "the record truncates deployedAt to the microsecond, never rounds");
        DeploymentRecord older = record("archive", "1.0.0", C_2, SHA_2, Instant.parse("1999-12-31T23:59:59.000001Z"));
        save(r);
        save(older);
        List<DeploymentRecord> back = list();
        assertEquals(List.of(older, r), back, "each deployedAt comes back to the microsecond");
        assertEquals(Instant.parse("2026-10-27T09:30:59.999999Z"), back.get(1).deployedAt());
        assertEquals(Instant.parse("1999-12-31T23:59:59.000001Z"), back.get(0).deployedAt(), "one microsecond is kept, not dropped");
    }

    /** Pins come back in the order saved, every field as saved; a second save replaces them whole; one without pins empties them. */
    @Test
    void pinsRoundTrip() {
        // out of name order, two versions of one name: a store that sorts, dedupes by name or keeps only the first shows here
        List<DeploymentRecord.Pin> pins = List.of(pin("util", "2.0.0", SHA_3, C_3), pin("common", "1.2.0", SHA_1, C_1),
                pin("common", "1.3.0-rc.1", SHA_2, C_2));
        DeploymentRecord invoice = record("invoice", "1.0.0", SHA_1, pins);
        DeploymentRecord common = record("common", "1.2.0", SHA_2, List.of());
        save(invoice);
        save(common);

        assertEquals(List.of(common, invoice), list(), "every field as saved, pins included");
        assertEquals(pins, list().get(1).dependencies(), "the pins in the order saved");
        assertEquals(List.of(), list().get(0).dependencies(), "no pins: an empty list, never null");

        List<DeploymentRecord.Pin> other = List.of(pin("common", "1.4.0", SHA_3, C_2));
        save(record("invoice", "1.0.1", SHA_2, other));
        assertEquals(other, list().get(1).dependencies(), "a second save replaces the pins whole: " + list());

        save(record("invoice", "1.0.2", SHA_3, List.of()));
        assertEquals(List.of(), list().get(1).dependencies(), "a save without pins empties them: " + list());
    }

    /**
     * {@code delete(name)} removes that package's row, pins included, and no other — not one whose name it
     * prefixes ({@code shop-eu}, {@code shopa}); a later save of the name is listed again, as saved.
     */
    @Test
    void aDeleteRemovesOnlyThatPackagesRow() {
        DeploymentRecord shop = record("shop", "1.0.0", SHA_1, List.of(pin("common", "1.2.0", SHA_2, C_2)));
        DeploymentRecord shopEu = record("shop-eu", "2.0.0", C_2, SHA_2, AT);
        DeploymentRecord shopa = record("shopa", "3.0.0", C_3, SHA_3, AT);
        DeploymentRecord common = record("common", "1.2.0", C_1, SHA_2, AT);
        for (DeploymentRecord r : List.of(shop, shopEu, shopa, common)) save(r);

        delete("shop");

        assertEquals(List.of(common, shopEu, shopa), list(), "shop's row is gone, every other row as saved");

        DeploymentRecord again = record("shop", "1.0.1", C_3, SHA_3, AT.plusSeconds(60));
        save(again);
        assertEquals(List.of(common, again, shopEu, shopa), list(), "a save after the delete is listed again, as saved, with no old pin");

        delete("common");
        delete("shop-eu");
        assertEquals(List.of(again, shopa), list(), "each delete removes its own row");
    }

    /** The lock is one holder's: a second one is refused, not waited for, until the first is freed; then it is taken again. */
    @Test
    void theLockIsOneHoldersAtATime() {
        PoolLock first = lock();
        Optional<PoolLock> second = store.lock().await();
        assertTrue(second.isEmpty(), "a second holder is refused while the first holds the lock");
        first.close().await();
        PoolLock again = lock();
        again.close().await();
    }

    /**
     * Each save and each delete raises the generation by one and answers it, a delete of a package with no row too; a lock reads
     * the pool as it was when taken, and a read answers the generation with the records.
     */
    @Test
    void eachWriteRaisesTheGeneration() {
        long start = store.read().await().generation();
        DeploymentRecord shop = record("shop", "1.0.0", C_1, SHA_1, AT);
        PoolLock lock = lock();
        try {
            assertEquals(new DeploymentStore.Snapshot(start, List.of()), lock.snapshot(), "the pool as the lock read it");
            assertEquals(start + 1, lock.save(shop, BY, new JsonObject()).await(), "a save raises the generation");
            assertEquals(start + 2, lock.delete("billing", BY, new JsonObject()).await(), "a delete raises it, a row there or not");
        } finally {
            lock.close().await();
        }
        assertEquals(new DeploymentStore.Snapshot(start + 2, List.of(shop)), store.read().await(), "the generation and the records, read together");
        PoolLock next = lock();
        try {
            assertEquals(new DeploymentStore.Snapshot(start + 2, List.of(shop)), next.snapshot(), "the next lock reads what the last one wrote");
        } finally {
            next.close().await();
        }
    }

    /**
     * A save appends the deploy's audit row, the subject the record's repository; a delete appends the undeploy's, the subject the
     * package; each with who acted and the detail as given. A write that fails appends none.
     */
    @Test
    void eachWriteAppendsItsAuditRow() {
        Actor alice = new Actor("alice", OptionalLong.of(7), "session", Optional.of("0123456789abcdef"), "10.0.0.7");
        DeploymentRecord shop = new DeploymentRecord("shop", "1.0.0", "shop-repo", C_1, SHA_1, AT, List.of(), List.of());
        JsonObject deployed = new JsonObject().put("commit", C_1).put("author", "A <a@example.com>").put("outcome", "deployed");
        JsonObject undeployed = new JsonObject().put("version", "1.0.0").put("commit", C_1);
        PoolLock lock = lock();
        try {
            lock.save(shop, alice, deployed).await();
            lock.delete("shop", alice, undeployed).await();
        } finally {
            lock.close().await();
        }
        assertTrue(failsLater(lock.save(shop, alice, deployed)), "fixture: a save through a freed lock fails");
        assertEquals(List.of(new InMemoryDeploymentStore.Audited("alice", "deploy", "repository/shop-repo", deployed),
                new InMemoryDeploymentStore.Audited("alice", "undeploy", "package/shop", undeployed)), audited(), "one row per write, none for the failed one");
    }

    /** A lock that was freed writes nothing: its save and its delete fail, and the pool stays as it was. */
    @Test
    void aFreedLockWritesNothing() {
        DeploymentRecord shop = record("shop", "1.0.0", C_1, SHA_1, AT);
        save(shop);
        DeploymentStore.Snapshot before = store.read().await();
        PoolLock lock = lock();
        lock.close().await();

        assertTrue(failsLater(lock.save(record("billing", "1.0.0", C_2, SHA_2, AT), BY, new JsonObject())), "a save through a freed lock fails");
        assertTrue(failsLater(lock.delete("shop", BY, new JsonObject())), "a delete through a freed lock fails");
        assertEquals(before, store.read().await(), "nothing written");
    }

    /**
     * A save whose record no longer runs a flow at-least-once that the row it replaces ran so marks it; a later save that runs it
     * again ends the mark; a delete marks every flow the row ran at-least-once. A new package's first save marks nothing.
     */
    @Test
    void aSaveThatDropsAFlowMarksItAndOneThatRunsItAgainRevivesIt() {
        DeploymentRecord shop = record("shop", "1.0.0", C_1, SHA_1, AT);   // runs shop/audit and shop/orders at-least-once
        save(shop);
        assertEquals(List.of(), store.read().await().marked(), "a first save marks nothing");

        DeploymentRecord dropped = new DeploymentRecord("shop", "2.0.0", "shop", C_2, SHA_2, AT, List.of(), List.of("shop/orders"));
        save(dropped);
        assertEquals(List.of("shop/audit"), store.read().await().marked(), "the flow the new version no longer runs at-least-once is marked");

        save(shop);
        assertEquals(List.of(), store.read().await().marked(), "a version that runs it at-least-once again ends its mark");

        save(record("billing", "1.0.0", C_3, SHA_3, AT));
        delete("shop");
        DeploymentStore.Snapshot after = store.read().await();
        assertEquals(List.of("shop/audit", "shop/orders"), after.marked(), "a delete marks every flow the row ran at-least-once");
        assertEquals(List.of("billing"), after.records().stream().map(DeploymentRecord::name).toList(), "the other package's row stays");
    }

    /**
     * Each mark keeps a copy of the record its flow ran under, pins included, its at-least-once flows the marked one alone: a
     * save's copy is the row it replaced, a delete's the row it deleted.
     */
    @Test
    void aMarkKeepsACopyOfTheRecordItsFlowRanUnder() {
        DeploymentRecord shop = new DeploymentRecord("shop", "1.0.0", "shop", C_1, SHA_1, AT, List.of(pin("tools", "1.2.0", SHA_3, C_3)),
                List.of("shop/orders", "shop/audit"));
        save(shop);
        save(new DeploymentRecord("shop", "2.0.0", "shop", C_2, SHA_2, AT.plusSeconds(60), List.of(), List.of("shop/orders")));
        assertEquals(Map.of("shop/audit", DeploymentStore.Snapshot.copy(shop, "shop/audit")), store.read().await().marks(), "the replaced row's copy");

        DeploymentRecord billing = record("billing", "1.0.0", C_3, SHA_3, AT);
        save(billing);
        delete("billing");
        assertEquals(DeploymentStore.Snapshot.copy(billing, "billing/orders"), store.read().await().marks().get("billing/orders"), "the deleted row's copy");
        assertEquals(List.of("billing/audit", "billing/orders", "shop/audit"), store.read().await().marked());
    }

    /** {@code endMarks} ends a mark whose flow has no work row left, and writes no record and no generation. */
    @Test
    void aMarkWithoutWorkRowsEnds() {
        save(record("shop", "1.0.0", C_1, SHA_1, AT));
        delete("shop");
        DeploymentStore.Snapshot marked = store.read().await();
        assertEquals(List.of("shop/audit", "shop/orders"), marked.marked(), "fixture: the delete marked both flows");

        store.endMarks().await();

        assertEquals(new DeploymentStore.Snapshot(marked.generation(), List.of()), store.read().await(), "the marks end; the generation stays");
    }

    /**
     * A save with its configuration replaces the package's connection uses with its own; the uses of a flow the save retires
     * stay under the flow's qualified id until {@code endMarks} ends its mark, and a save that runs it again takes them back; a
     * delete keeps the uses of every flow it ran under their qualified ids.
     */
    @Test
    void aSaveWithItsConfigurationReplacesTheUsesAndARetiringFlowKeepsItsUses() {
        DeploymentStore.ConnectionUse orders = use("shop", "shop/orders", "from", "erp/inbox", "in", Optional.of("/orders"));
        DeploymentStore.ConnectionUse audit = use("shop", "shop/audit", "post", "erp/api", "out", Optional.empty());
        save(record("shop", "1.0.0", C_1, SHA_1, AT), configuration(List.of(orders, audit)));
        assertEquals(sorted(List.of(orders, audit)), sorted(store.connectionUses().await()), "the uses of its flows are recorded");

        DeploymentRecord dropped = new DeploymentRecord("shop", "2.0.0", "shop", C_2, SHA_2, AT, List.of(), List.of("shop/orders"));
        save(dropped, configuration(List.of(orders)));
        DeploymentStore.ConnectionUse retiring = use("shop/audit", "shop/audit", "post", "erp/api", "out", Optional.empty());
        assertEquals(sorted(List.of(orders, retiring)), sorted(store.connectionUses().await()), "the retiring flow's use stays under its id");

        save(record("shop", "1.0.0", C_1, SHA_1, AT), configuration(List.of(orders, audit)));
        assertEquals(sorted(List.of(orders, audit)), sorted(store.connectionUses().await()), "a save that runs the flow again takes its uses back");

        save(dropped, configuration(List.of(orders)));
        store.endMarks().await();
        assertEquals(List.of(orders), store.connectionUses().await(), "once its mark ends, the retired flow's use goes");

        delete("shop");
        assertEquals(List.of(use("shop/orders", "shop/orders", "from", "erp/inbox", "in", Optional.of("/orders"))), store.connectionUses().await(),
                "a delete keeps the uses of each flow it ran under the flow's id");
    }

    /**
     * A flow that a new version still runs, though no longer at-least-once, keeps its new uses under its package while its earlier
     * ones drain under its qualified id; a later save or a delete moves only the uses of the flows the replaced row ran
     * at-least-once, so the drain's uses stay one set and the running flow's go with its package.
     */
    @Test
    void aFlowRunInAnotherModeKeepsItsUsesUnderItsPackageWhileItsEarlierOnesDrain() {
        DeploymentStore.ConnectionUse orders = use("shop", "shop/orders", "from", "erp/inbox", "in", Optional.of("/orders"));
        DeploymentStore.ConnectionUse audit = use("shop", "shop/audit", "post", "erp/api", "out", Optional.empty());
        DeploymentStore.ConnectionUse draining = use("shop/audit", "shop/audit", "post", "erp/api", "out", Optional.empty());
        save(record("shop", "1.0.0", C_1, SHA_1, AT), configuration(List.of(orders, audit)));   // both at-least-once

        DeploymentRecord sync = new DeploymentRecord("shop", "2.0.0", "shop", C_2, SHA_2, AT, List.of(), List.of("shop/orders"));
        save(sync, configuration(List.of(orders, audit)));   // shop/audit runs sync from now on
        assertEquals(sorted(List.of(orders, audit, draining)), sorted(store.connectionUses().await()), "the sync flow's uses and its drain's");

        DeploymentRecord again = new DeploymentRecord("shop", "2.0.1", "shop", C_3, SHA_3, AT, List.of(), List.of("shop/orders"));
        save(again, configuration(List.of(orders, audit)));
        assertEquals(sorted(List.of(orders, audit, draining)), sorted(store.connectionUses().await()),
                "a save that does not retire the sync flow again leaves its drain's uses as they are");

        delete("shop");
        assertEquals(sorted(List.of(use("shop/orders", "shop/orders", "from", "erp/inbox", "in", Optional.of("/orders")), draining)),
                sorted(store.connectionUses().await()), "a delete keeps the drains, and the sync flow's uses go with the package");
    }

    /** The pool's lock reads the connection uses the pool's records hold, as the store does. */
    @Test
    void theLockReadsTheUsesTheRecordsHold() {
        DeploymentStore.ConnectionUse orders = use("shop", "shop/orders", "from", "erp/inbox", "in", Optional.of("/orders"));
        save(record("shop", "1.0.0", C_1, SHA_1, AT), configuration(List.of(orders)));

        PoolLock lock = lock();
        try {
            assertEquals(List.of(orders), lock.connectionUses().await(), "the lock reads the connection uses");
        } finally {
            lock.close().await();
        }
    }

    /** A document of step labels for {@code flow} under {@code commit}: its one step {@code k3f9x2} named {@code name}. */
    static StepLabels labels(String flow, String commit, String name) {
        return new StepLabels(flow, commit, new JsonObject().put("k3f9x2", new io.vertx.core.json.JsonArray()
                .add(new JsonObject().put("name", name).put("type", "xslt"))));
    }

    /** The name the document of {@code flow} under {@code commit} gives step {@code k3f9x2}; empty when there is no document. */
    Optional<String> labelOf(String flow, String commit) {
        StepLabels.Key key = new StepLabels.Key(flow, commit);
        return Optional.ofNullable(store.stepLabels(List.of(key)).await().get(key))
                .map(d -> d.getJsonArray("k3f9x2").getJsonObject(0).getString("name"));
    }

    void save(DeploymentRecord r, List<StepLabels> labels) {
        PoolLock lock = lock();
        try {
            lock.save(r, Map.of(), configuration(List.of()), List.of(), labels, BY, new JsonObject()).await();
        } finally {
            lock.close().await();
        }
    }

    /**
     * A save writes each flow's document under its commit; a later commit that renames the step writes its own and retires the
     * earlier one, whose labels stay as they were: a row recorded under the earlier commit still reads its name.
     */
    @Test
    void aRenameWritesTheNewCommitsDocumentAndKeepsTheEarlierOne() {
        save(record("shop", "1.0.0", C_1, SHA_1, AT), List.of(labels("shop/orders", C_1, "Enrich")));
        assertEquals(Optional.of("Enrich"), labelOf("shop/orders", C_1));
        assertEquals(Optional.of(false), retired("shop/orders", C_1), "the document of the commit that runs is live");

        save(record("shop", "1.1.0", C_2, SHA_2, AT), List.of(labels("shop/orders", C_2, "Add region")));

        assertEquals(Optional.of("Enrich"), labelOf("shop/orders", C_1), "the earlier commit keeps its labels");
        assertEquals(Optional.of(true), retired("shop/orders", C_1), "and is retired");
        assertEquals(Optional.of("Add region"), labelOf("shop/orders", C_2));
        assertEquals(Optional.of(false), retired("shop/orders", C_2));
    }

    /** A save that no longer runs a flow retires its document, labels kept, so the rows of the deleted flow keep their names. */
    @Test
    void aFlowDroppedFromThePackageKeepsItsDocumentRetired() {
        save(record("shop", "1.0.0", C_1, SHA_1, AT), List.of(labels("shop/orders", C_1, "Enrich"), labels("shop/audit", C_1, "Log")));

        save(record("shop", "1.1.0", C_2, SHA_2, AT), List.of(labels("shop/orders", C_2, "Enrich")));

        assertEquals(Optional.of("Log"), labelOf("shop/audit", C_1));
        assertEquals(Optional.of(true), retired("shop/audit", C_1));
    }

    /** Going back to a commit makes its document live again with the labels it was first written with; the later one retires. */
    @Test
    void aRollbackRevivesTheEarlierDocumentAsItWasWritten() {
        save(record("shop", "1.0.0", C_1, SHA_1, AT), List.of(labels("shop/orders", C_1, "Enrich")));
        save(record("shop", "1.1.0", C_2, SHA_2, AT), List.of(labels("shop/orders", C_2, "Add region")));

        save(record("shop", "1.0.0", C_1, SHA_1, AT), List.of(labels("shop/orders", C_1, "Something else")));

        assertEquals(Optional.of(false), retired("shop/orders", C_1), "revived");
        assertEquals(Optional.of("Enrich"), labelOf("shop/orders", C_1), "a commit's file fixes its labels: the first ones stay");
        assertEquals(Optional.of(true), retired("shop/orders", C_2));
    }

    /** A flow a save keeps unchanged runs on from the commit it was built from: its document under that commit stays live. */
    @Test
    void aFlowKeptFromAnEarlierCommitKeepsItsDocumentLive() {
        save(record("shop", "1.0.0", C_1, SHA_1, AT), List.of(labels("shop/orders", C_1, "Enrich"), labels("shop/audit", C_1, "Log")));

        save(record("shop", "1.1.0", C_2, SHA_2, AT), List.of(labels("shop/orders", C_2, "Add region"), labels("shop/audit", C_1, "Log")));

        assertEquals(Optional.of(false), retired("shop/audit", C_1));
        assertEquals(Optional.of(true), retired("shop/orders", C_1));
    }

    /** A delete retires its package's documents and no other package's, though one's name starts with the other's. */
    @Test
    void aDeleteRetiresItsPackagesDocumentsOnly() {
        save(record("shop", "1.0.0", C_1, SHA_1, AT), List.of(labels("shop/orders", C_1, "Enrich")));
        save(record("shop-eu", "1.0.0", C_1, SHA_1, AT), List.of(labels("shop-eu/orders", C_1, "Enrich")));

        delete("shop");

        assertEquals(Optional.of(true), retired("shop/orders", C_1));
        assertEquals(Optional.of("Enrich"), labelOf("shop/orders", C_1), "kept for the rows that name it");
        assertEquals(Optional.of(false), retired("shop-eu/orders", C_1));
    }

    /** A save given no labels leaves the documents as they are. */
    @Test
    void aSaveWithoutLabelsKeepsTheDocuments() {
        save(record("shop", "1.0.0", C_1, SHA_1, AT), List.of(labels("shop/orders", C_1, "Enrich")));

        save(record("shop", "1.1.0", C_2, SHA_2, AT));

        assertEquals(Optional.of(false), retired("shop/orders", C_1));
    }

    /** A deploy with no origin writes under the empty commit, replacing the labels its document had, and makes it live. */
    @Test
    void aDeployWithNoOriginReplacesItsDocument() {
        store.replaceStepLabels("shop", List.of(labels("shop/orders", "", "Enrich"))).await();
        store.replaceStepLabels("shop", List.of(labels("shop/orders", "", "Add region"))).await();

        assertEquals(Optional.of("Add region"), labelOf("shop/orders", ""));
        assertEquals(Optional.of(false), retired("shop/orders", ""));
        assertEquals(Optional.empty(), labelOf("shop/orders", C_1), "no other document");
    }

    /**
     * A deploy with no origin retires the empty-commit document of each flow of its package it no longer has, labels kept; a
     * document of another package, though its name starts with this one's, and a document under a commit stay live. An undeploy,
     * which has no flows, retires every one of them.
     */
    @Test
    void aDeployWithNoOriginRetiresTheDocumentsOfTheFlowsItDropped() {
        save(record("shop", "1.0.0", C_1, SHA_1, AT), List.of(labels("shop/billing", C_1, "Bill")));
        store.replaceStepLabels("shop", List.of(labels("shop/orders", "", "Enrich"), labels("shop/audit", "", "Log"))).await();
        store.replaceStepLabels("shop-eu", List.of(labels("shop-eu/audit", "", "Log"))).await();

        store.replaceStepLabels("shop", List.of(labels("shop/orders", "", "Enrich"))).await();

        assertEquals(Optional.of(true), retired("shop/audit", ""), "a flow the deploy no longer has");
        assertEquals(Optional.of("Log"), labelOf("shop/audit", ""), "kept for the rows that name it");
        assertEquals(Optional.of(false), retired("shop/orders", ""));
        assertEquals(Optional.of(false), retired("shop-eu/audit", ""), "another package's");
        assertEquals(Optional.of(false), retired("shop/billing", C_1), "a document under a commit");

        store.replaceStepLabels("shop", List.of()).await();

        assertEquals(Optional.of(true), retired("shop/orders", ""), "an undeploy retires the rest");
        assertEquals(Optional.of(false), retired("shop-eu/audit", ""));
    }

    /**
     * A restore writes the document of each flow and commit that has none, live: a record saved before the store kept labels. A
     * document already there keeps its labels and whether it is retired.
     */
    @Test
    void aRestoreAddsTheDocumentsThatAreMissingAndKeepsTheOthers() {
        save(record("shop", "1.0.0", C_1, SHA_1, AT), List.of(labels("shop/orders", C_1, "Enrich"), labels("shop/audit", C_1, "Log")));
        save(record("shop", "1.1.0", C_2, SHA_2, AT), List.of(labels("shop/orders", C_2, "Add region")));

        store.addStepLabels(List.of(labels("shop/orders", C_1, "Something else"), labels("shop/audit", C_1, "Other"),
                labels("shop/billing", C_2, "Bill"))).await();

        assertEquals(Optional.of("Bill"), labelOf("shop/billing", C_2), "written");
        assertEquals(Optional.of(false), retired("shop/billing", C_2), "live");
        assertEquals(Optional.of("Enrich"), labelOf("shop/orders", C_1), "a commit's file fixes its labels: the first ones stay");
        assertEquals(Optional.of(true), retired("shop/orders", C_1), "retired stays retired");
        assertEquals(Optional.of(true), retired("shop/audit", C_1));
    }

    static DeploymentStore.ConnectionUse use(String deployment, String flow, String step, String connection, String direction, Optional<String> polled) {
        return new DeploymentStore.ConnectionUse(deployment, flow, step, connection, "http", direction, false, polled);
    }

    static DeploymentStore.Configuration configuration(List<DeploymentStore.ConnectionUse> uses) {
        return new DeploymentStore.Configuration(0, uses, Map.of(), Map.of());
    }

    static List<DeploymentStore.ConnectionUse> sorted(List<DeploymentStore.ConnectionUse> uses) {
        return uses.stream().sorted(Comparator.comparing(DeploymentStore.ConnectionUse::deployment).thenComparing(DeploymentStore.ConnectionUse::flow))
                .toList();
    }

    void save(DeploymentRecord r, DeploymentStore.Configuration configuration) {
        PoolLock lock = lock();
        try {
            lock.save(r, Map.of(), configuration, BY, new JsonObject()).await();
        } finally {
            lock.close().await();
        }
    }

    /** Whether {@code write} fails, once it completed. */
    static boolean failsLater(Future<Long> write) {
        return write.transform(done -> Future.succeededFuture(done.failed())).await();
    }
}
