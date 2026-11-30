package dev.rail8.runtime.deploy;

import dev.rail8.api.Secret;
import dev.rail8.core.audit.Actor;
import dev.rail8.runtime.deploy.FlowRecordStore.Deployed;
import dev.rail8.runtime.deploy.FlowRecordStore.Flow;
import dev.rail8.runtime.deploy.FlowRecordStore.Line;
import dev.rail8.runtime.deploy.FlowRecordStore.Mark;
import dev.rail8.runtime.deploy.FlowRecordStore.NodeFlow;
import dev.rail8.runtime.deploy.FlowRecordStore.NodeReport;
import dev.rail8.runtime.deploy.FlowRecordStore.Part;
import dev.rail8.runtime.deploy.FlowRecordStore.PoolLock;
import dev.rail8.runtime.deploy.FlowRecordStore.Span;
import dev.rail8.runtime.deploy.FlowRecordStore.State;
import dev.rail8.runtime.deploy.FlowRecordStore.Use;
import dev.rail8.runtime.queue.NotAdmittedException;
import dev.rail8.testkit.FakeClock;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.SortedMap;
import java.util.function.Supplier;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What every {@link FlowRecordStore} guarantees, on a fake clock: a write lands whole with one audit row per line and raises the
 * generation by one, or writes nothing; it marks an at-least-once flow it removes or gives another delivery, with the row's commit
 * and uses, and deletes the mark of a flow it brings back at-least-once; it remembers the flows it deploys, never one it removes,
 * and forgets the oldest that do not run past its limit; a flow is admitted only while a row runs it at-least-once or a mark
 * drains it, and a mark ends only while no admitted write of its flow is open and no work of it is left; each node's rows are
 * replaced whole with its report, under its epoch and lease. Run by {@code InMemoryFlowRecordStoreTest} and
 * {@code PgFlowRecordStoreIT}; the secrets {@link #S_VALUE} (a value) and {@link #S_LOGIN} (credentials) are set in both.
 */
public abstract class FlowRecordStoreContract {

    static final String SHA_1 = "sha256:" + "1".repeat(64);
    static final String SHA_2 = "sha256:" + "2a".repeat(32);
    static final String SHA_3 = "sha256:" + "0123456789abcdef".repeat(4);
    static final String C_1 = "1".repeat(40);
    static final String C_2 = "2b".repeat(20);
    static final String C_3 = "0123456789abcdef0123456789abcdef01234567";
    static final Instant COMMITTED = Instant.parse("2026-11-20T10:15:30.123456Z");
    static final String S_VALUE = "orders-key";
    static final String S_LOGIN = "erp-login";

    /** Who every write of the contract names in its audit rows. */
    static final Actor BY = TestActors.named("eva");

    /** The clock of the case's store, at {@link #START}. */
    static final Instant START = Instant.parse("2026-11-30T08:00:00.000001Z");
    protected final FakeClock clock = FakeClock.at(START);

    /** The case's store: empty. */
    protected FlowRecordStore store;

    /** A fresh, empty store for one case on {@link #clock}, remembering at most {@code ranMax} flows. */
    protected abstract FlowRecordStore emptyStore(long ranMax);

    /** The audit rows of the case's store, oldest first. */
    protected abstract List<InMemoryFlowRecordStore.Audited> audited();

    /** Until the answer is closed, the audit row whose subject is {@code subject} cannot be written. */
    protected abstract AutoCloseable refuseAudit(String subject);

    /** Raises the pool's generation as a writer outside this store's lock does. */
    protected abstract void raiseGenerationOutsideTheLock();

    /** Admits a write of messages of {@code flows}, which then commits. */
    protected abstract void admit(String... flows);

    /** Admits a write of messages of {@code flows}, which stays open until the answer is closed: then it commits. */
    protected abstract AutoCloseable admitOpen(String... flows);

    /** Leaves a work row of {@code flow}, or with {@code queued} false, takes every work row of it away. */
    protected abstract void work(String flow, boolean queued);

    /** Joins {@code node} to the membership as a new incarnation; answers its epoch. */
    protected abstract long join(String node);

    /** Releases {@code node}'s lease, as a peer does. */
    protected abstract void release(String node);

    @BeforeEach
    void openTheStore() {
        store = emptyStore(FlowRecordStore.RAN_MAX);
    }

    // ------------------------------------------------------------------------------------------------------------- fixtures

    static Use use(String step, String connection) {
        return new Use(step, connection, step.equals("from") ? "in" : "out", "http", false, Optional.empty());
    }

    static Deployed deployed(String commit, String content, String delivery, List<Use> uses, Map<String, Set<Secret.Kind>> secrets) {
        return new Deployed("orders-repo", "packages/orders", commit, COMMITTED, "Invoice to the ERP", content, delivery, uses, secrets);
    }

    static Deployed alo(String commit, Use... uses) {
        return deployed(commit, SHA_1, FlowRecordStore.AT_LEAST_ONCE, List.of(uses), Map.of());
    }

    static Deployed sync(String commit, Use... uses) {
        return deployed(commit, SHA_2, "sync", List.of(uses), Map.of());
    }

    static Line deploy(String flow, Deployed d) {
        return Line.deploy(flow, d, "any", Optional.empty(), "Ada <ada@example.com>");
    }

    static Line remove(String flow) {
        return Line.remove(flow, "any", Optional.empty());
    }

    /** The pool's lock, taken: a case that finds it held fails. */
    PoolLock lock() {
        return store.lock().await().orElseThrow(() -> new AssertionError("the pool's lock is held"));
    }

    /** {@code lines} written under a lock of their own; answers the new generation. */
    long write(Line... lines) {
        PoolLock lock = lock();
        try {
            return lock.write("req-" + clock.instant().toEpochMilli(), BY, List.of(lines)).await();
        } finally {
            lock.close().await();
        }
    }

    /** {@code flow}'s mark ended under a lock of its own. */
    OptionalLong endMark(String flow) {
        PoolLock lock = lock();
        try {
            return lock.endMark(flow).await();
        } finally {
            lock.close().await();
        }
    }

    FlowRecordStore.Record read() {
        return store.read().await();
    }

    SortedMap<String, Span> ran(String... flows) {
        return store.ran(List.of(flows)).await().flows();
    }

    /** The failure of {@code call}, or null when it succeeded. */
    static Throwable failure(Supplier<Future<?>> call) {
        return call.get().transform(done -> Future.succeededFuture(done.cause())).await();
    }

    static Instant now(FakeClock clock) {
        return clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
    }

    // ------------------------------------------------------------------------------------------------------------- writes

    /** A write of three flows lands whole: each row as its line wrote it, every row's {@code written} the one new generation. */
    @Test
    void aWriteOfThreeFlowsLandsWholeAndRaisesTheGenerationByOne() {
        long before = store.generation().await();
        Deployed invoice = deployed(C_1, SHA_1, FlowRecordStore.AT_LEAST_ONCE,
                List.of(new Use("from", "erp-in", "in", "sftp", false, Optional.of("/outbox")), use("send", "erp")),
                Map.of(S_VALUE, Set.of(Secret.Kind.VALUE)));
        Deployed status = sync(C_2, use("from", "web"));
        Deployed audit = deployed(C_3, SHA_3, "at-most-once", List.of(), Map.of(S_LOGIN, Set.of(Secret.Kind.CREDENTIALS)));

        long written = write(deploy("orders/invoice", invoice), deploy("orders/status", status),
                Line.deploy("shop/audit", audit, "none", Optional.empty(), "Bob <bob@example.com>"));

        assertEquals(before + 1, written, "one write, one generation");
        assertEquals(written, store.generation().await());
        FlowRecordStore.Record record = read();
        assertEquals(written, record.generation());
        assertEquals(Map.of("orders/invoice", new Flow("orders/invoice", invoice, written, now(clock), "eva"),
                "orders/status", new Flow("orders/status", status, written, now(clock), "eva"),
                "shop/audit", new Flow("shop/audit", audit, written, now(clock), "eva")), record.flows(), "every row as its line wrote it, its uses with it");
        assertEquals(Map.of(), record.marks());
        List<InMemoryFlowRecordStore.Audited> rows = audited();
        assertEquals(List.of("artifact/orders/invoice", "artifact/orders/status", "artifact/shop/audit"), rows.stream().map(InMemoryFlowRecordStore.Audited::subject).toList(),
                "one audit row per line");
        InMemoryFlowRecordStore.Audited last = rows.get(2);
        assertEquals(new InMemoryFlowRecordStore.Audited(now(clock), "eva", "deploy", "artifact/shop/audit", new JsonObject().put("request", "req-" + clock.instant().toEpochMilli())
                .put("generation", written).put("commit", C_3).put("author", "Bob <bob@example.com>").put("expect", "none").putNull("replaces")), last);
    }

    /** An audit row that cannot be written, the last of the write, fails the whole write: rows, uses, ran and generation stay. */
    @Test
    void anAuditRowThatCannotBeWrittenFailsTheWriteWhole() throws Exception {
        write(deploy("orders/invoice", alo(C_1, use("send", "erp"))));
        FlowRecordStore.Record before = read();
        int rows = audited().size();
        clock.advance(Duration.ofMinutes(1));
        try (AutoCloseable refused = refuseAudit("artifact/shop/audit")) {
            Throwable failed = failure(() -> {
                PoolLock lock = lock();
                return lock.write("req", BY, List.of(remove("orders/invoice"), deploy("orders/status", sync(C_2)), deploy("shop/audit", alo(C_3))))
                        .eventually(lock::close);
            });
            assertTrue(failed != null, "the write fails with its last audit row");
        }
        assertEquals(before, read(), "no row, mark, use or generation of it written");
        assertEquals(rows, audited().size(), "and none of its audit rows");
        assertEquals(Map.of("orders/invoice", new Span(START.truncatedTo(java.time.temporal.ChronoUnit.MICROS), START.truncatedTo(java.time.temporal.ChronoUnit.MICROS))),
                ran("orders/invoice", "orders/status", "shop/audit"), "nor a flow remembered");
    }

    /** A lock whose generation another writer raised meanwhile writes nothing; neither does a lock that was freed. */
    @Test
    void aStaleGenerationWritesNothing() {
        PoolLock lock = lock();
        try {
            raiseGenerationOutsideTheLock();
            long raised = store.generation().await();
            assertTrue(failure(() -> lock.write("req", BY, List.of(deploy("orders/invoice", alo(C_1))))) != null, "the stale write fails");
            assertTrue(failure(() -> lock.endMark("orders/invoice")) != null, "so does an end of a mark under it");
            assertEquals(Map.of(), read().flows(), "and wrote nothing");
            assertEquals(raised, store.generation().await());
            assertEquals(Map.of(), ran("orders/invoice"));
        } finally {
            lock.close().await();
        }
        PoolLock freed = lock();
        freed.close().await();
        assertTrue(failure(() -> freed.write("req", BY, List.of(deploy("orders/invoice", alo(C_1))))) != null, "a freed lock writes nothing");
        assertEquals(Map.of(), read().flows());
    }

    /** One holder at a time; each write through the lock raises the generation it writes next. */
    @Test
    void theLockIsOneHoldersAtATimeAndWritesOnFromItsOwnGeneration() {
        PoolLock lock = lock();
        try {
            assertTrue(store.lock().await().isEmpty(), "a second holder is refused");
            long first = lock.write("req-1", BY, List.of(deploy("orders/invoice", alo(C_1)))).await();
            long second = lock.write("req-2", BY, List.of(deploy("orders/invoice", alo(C_2)))).await();
            assertEquals(first + 1, second, "the lock writes on from the generation it wrote");
            assertEquals(new FlowRecordStore.Record(0, new java.util.TreeMap<>(), new java.util.TreeMap<>()), lock.record(), "the record as the lock read it");
        } finally {
            lock.close().await();
        }
        lock().close().await();
    }

    /** A write with no line, with a flow twice or with more lines than the most refuses before anything is written. */
    @Test
    void aWriteOfNoLineOrOfAFlowTwiceIsRefused() {
        PoolLock lock = lock();
        try {
            assertTrue(failure(() -> lock.write("req", BY, List.of())) instanceof IllegalArgumentException);
            assertTrue(failure(() -> lock.write("req", BY, List.of(deploy("orders/invoice", alo(C_1)), remove("orders/invoice")))) instanceof IllegalArgumentException);
            List<Line> many = IntStream.rangeClosed(0, FlowRecordStore.LINES_MAX).mapToObj(i -> remove("orders/f" + i)).toList();
            assertTrue(failure(() -> lock.write("req", BY, many)) instanceof IllegalArgumentException);
            assertEquals(0, store.generation().await(), "nothing written");
        } finally {
            lock.close().await();
        }
    }

    // ------------------------------------------------------------------------------------------------------------- marks

    /** An at-least-once flow made synchronous leaves a mark with the old commit and the old uses; the active row has its own. */
    @Test
    void anAtLeastOnceFlowMadeSynchronousLeavesAMarkWithTheOldCommitAndUses() {
        Deployed before = deployed(C_1, SHA_1, FlowRecordStore.AT_LEAST_ONCE, List.of(use("from", "erp-in"), use("send", "erp")),
                Map.of(S_VALUE, Set.of(Secret.Kind.VALUE)));
        write(deploy("orders/invoice", before));
        clock.advance(Duration.ofMinutes(5));
        Deployed after = deployed(C_2, SHA_2, "sync", List.of(use("from", "web")), Map.of(S_LOGIN, Set.of(Secret.Kind.CREDENTIALS)));

        long g = write(deploy("orders/invoice", after));

        FlowRecordStore.Record record = read();
        assertEquals(new Flow("orders/invoice", after, g, now(clock), "eva"), record.flows().get("orders/invoice"), "the active row with its own uses");
        assertEquals(Map.of("orders/invoice", new Mark("orders/invoice", "orders-repo", "packages/orders", C_1, SHA_1, g, now(clock),
                List.of(use("from", "erp-in"), use("send", "erp")), Map.of(S_VALUE, Set.of(Secret.Kind.VALUE)))), record.marks(),
                "the mark: the old row's commit and content, its uses under the drain");
        clock.advance(Duration.ofMinutes(5));
        write(deploy("orders/invoice", sync(C_3)));
        assertEquals(g, read().marks().get("orders/invoice").marked(), "a synchronous flow written again keeps its mark as it was");
    }

    /** A removed at-least-once flow leaves a mark; a removed synchronous one leaves none. */
    @Test
    void aRemovedAtLeastOnceFlowLeavesAMark() {
        write(deploy("orders/invoice", alo(C_1, use("send", "erp"))), deploy("orders/status", sync(C_2, use("from", "web"))));

        long g = write(remove("orders/invoice"), remove("orders/status"));

        FlowRecordStore.Record record = read();
        assertEquals(Map.of(), record.flows(), "both rows gone");
        assertEquals(Map.of("orders/invoice", new Mark("orders/invoice", "orders-repo", "packages/orders", C_1, SHA_1, g, now(clock),
                List.of(use("send", "erp")), Map.of())), record.marks(), "the at-least-once flow drains; the synchronous one does not");
    }

    /** A flow that drains and comes back at-least-once loses its mark and the drain's uses; the backlog is its own again. */
    @Test
    void aReturningFlowDeletesItsMarkAndTheDrainsUses() {
        write(deploy("orders/invoice", deployed(C_1, SHA_1, FlowRecordStore.AT_LEAST_ONCE, List.of(use("send", "erp")), Map.of(S_VALUE, Set.of(Secret.Kind.VALUE)))),
                deploy("orders/status", alo(C_1, use("send", "crm"))));
        write(deploy("orders/invoice", sync(C_2, use("from", "web"))), remove("orders/status"));
        assertEquals(Set.of("orders/invoice", "orders/status"), read().marks().keySet(), "fixture: both drain");

        Deployed back = alo(C_3, use("send", "erp-2"));
        long g = write(deploy("orders/invoice", back), deploy("orders/status", back));

        FlowRecordStore.Record record = read();
        assertEquals(Map.of(), record.marks(), "both marks gone, with the drain's uses");
        assertEquals(new Flow("orders/invoice", back, g, now(clock), "eva"), record.flows().get("orders/invoice"), "the row has its new uses alone");
        assertEquals(new Flow("orders/status", back, g, now(clock), "eva"), record.flows().get("orders/status"));

        long again = write(remove("orders/invoice"));
        assertEquals(new Mark("orders/invoice", "orders-repo", "packages/orders", C_3, SHA_1, again, now(clock), List.of(use("send", "erp-2")), Map.of()),
                read().marks().get("orders/invoice"), "marked again: the earlier drain left no use behind");
    }

    // ------------------------------------------------------------------------------------------------------------- ran

    /** A removal makes no row of {@code ran} and leaves the row of a flow that ran as it was. */
    @Test
    void aRemovalMakesNoRowOfRan() {
        write(deploy("orders/invoice", alo(C_1)));
        clock.advance(Duration.ofHours(1));

        write(remove("orders/invoice"), remove("orders/never"));

        Instant first = START.truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        assertEquals(Map.of("orders/invoice", new Span(first, first)), ran("orders/invoice", "orders/never"),
                "a flow never deployed is not remembered by its removal; the removed one keeps its last deploy line");
        assertEquals(Optional.empty(), store.ran(List.of("orders/invoice")).await().since(), "nothing forgotten");
    }

    /** A deploy line at the commit the row already has moves {@code lastAt} and {@code written}. */
    @Test
    void aDeployLineAtTheSameCommitMovesLastAtAndWritten() {
        long first = write(deploy("orders/invoice", alo(C_1)));
        Instant at = now(clock);
        clock.advance(Duration.ofMinutes(10));

        long again = write(deploy("orders/invoice", alo(C_1)));

        assertEquals(first + 1, again);
        assertEquals(new Flow("orders/invoice", alo(C_1), again, now(clock), "eva"), read().flows().get("orders/invoice"), "written again, at the same commit");
        assertEquals(Map.of("orders/invoice", new Span(at, now(clock))), ran("orders/invoice"), "the first line stays, the last moves");
    }

    /** Past the most it remembers, a write forgets the oldest flows by their last line that do not run, and says since when. */
    @Test
    void pastItsLimitAWriteForgetsTheOldestFlowsThatDoNotRun() {
        store = emptyStore(2);
        Instant t0 = now(clock);
        write(deploy("orders/a", sync(C_1)));
        write(remove("orders/a"));
        clock.advance(Duration.ofMinutes(1));
        Instant t1 = now(clock);
        write(deploy("orders/b", sync(C_1)));
        write(remove("orders/b"));
        clock.advance(Duration.ofMinutes(1));
        write(deploy("orders/c", sync(C_1)));
        assertEquals(Set.of("orders/b", "orders/c"), ran("orders/a", "orders/b", "orders/c").keySet(), "a, the oldest that does not run, went");
        assertEquals(Optional.of(t0), store.ran(List.of("orders/a")).await().since(), "since its last line");

        clock.advance(Duration.ofMinutes(1));
        write(deploy("orders/d", sync(C_1)));
        assertEquals(Set.of("orders/c", "orders/d"), ran("orders/a", "orders/b", "orders/c", "orders/d").keySet(), "b went; c runs and stays");
        assertEquals(Optional.of(t1), store.ran(List.of()).await().since());

        clock.advance(Duration.ofMinutes(1));
        write(deploy("orders/e", sync(C_1)));
        assertEquals(Set.of("orders/c", "orders/d", "orders/e"), ran("orders/c", "orders/d", "orders/e").keySet(),
                "a flow that runs is never forgotten, whatever the limit");
        assertEquals(Optional.of(t1), store.ran(List.of()).await().since());
    }

    // ------------------------------------------------------------------------------------------------------------- limits

    /** A write that would leave more flows than the most, or more marks, fails and writes nothing. */
    @Test
    void aWritePastTheLimitsOfThePoolWritesNothing() {
        List<Line> all = IntStream.range(0, FlowRecordStore.FLOWS_MAX).mapToObj(i -> deploy("orders/f" + i, alo(C_1))).toList();
        long full = write(all.toArray(Line[]::new));
        assertEquals(FlowRecordStore.FLOWS_MAX, read().flows().size(), "the most itself is written");

        assertTrue(failure(() -> {
            PoolLock lock = lock();
            return lock.write("req", BY, List.of(deploy("orders/one-more", alo(C_1)))).eventually(lock::close);
        }) != null, "one flow more fails");
        assertEquals(full, store.generation().await(), "and wrote nothing");

        long drained = write(IntStream.range(0, FlowRecordStore.FLOWS_MAX).mapToObj(i -> remove("orders/f" + i)).toArray(Line[]::new));
        assertEquals(FlowRecordStore.MARKS_MAX, read().marks().size(), "the most marks itself is written");
        write(deploy("orders/one-more", alo(C_1)));
        assertTrue(failure(() -> {
            PoolLock lock = lock();
            return lock.write("req", BY, List.of(remove("orders/one-more"))).eventually(lock::close);
        }) != null, "one mark more fails");
        assertEquals(drained + 1, store.generation().await(), "and wrote nothing");
        assertTrue(read().flows().containsKey("orders/one-more"));
    }

    // ------------------------------------------------------------------------------------------------------------- admission

    /** A message is admitted for a flow a row runs at-least-once or a mark drains; any other is refused, the refused named. */
    @Test
    void aFlowIsAdmittedOnlyWhileARowRunsItAtLeastOnceOrAMarkDrainsIt() {
        write(deploy("orders/invoice", alo(C_1)), deploy("orders/status", sync(C_1)), deploy("orders/old", alo(C_1)));
        write(remove("orders/old"));

        admit("orders/invoice", "orders/old");

        NotAdmittedException refused = assertThrows(NotAdmittedException.class, () -> admit("orders/status", "orders/invoice", "orders/gone"));
        assertEquals(List.of("orders/gone", "orders/status"), refused.flows(), "the refused flows, sorted");
    }

    /**
     * A mark does not end while an admitted write of its flow has not committed, nor while work of it is left; once neither holds
     * it ends, the generation raised, and a sender after the end is refused.
     */
    @Test
    void aMarkDoesNotEndWhileAnAdmittedEnqueueHasNotCommitted() throws Exception {
        write(deploy("orders/invoice", alo(C_1, use("send", "erp"))));
        write(remove("orders/invoice"));
        long marked = store.generation().await();

        try (AutoCloseable open = admitOpen("orders/invoice")) {
            assertEquals(OptionalLong.empty(), endMark("orders/invoice"), "the open write keeps the mark");
            assertEquals(Set.of("orders/invoice"), read().marks().keySet());
            assertEquals(marked, store.generation().await(), "and raised nothing");
        }
        work("orders/invoice", true);
        assertEquals(OptionalLong.empty(), endMark("orders/invoice"), "its work keeps the mark");
        work("orders/invoice", false);

        assertEquals(OptionalLong.of(marked + 1), endMark("orders/invoice"), "no open write and no work: the mark ends");

        assertEquals(Map.of(), read().marks(), "with the drain's uses");
        assertThrows(NotAdmittedException.class, () -> admit("orders/invoice"), "a sender after the end is refused");
        assertEquals(OptionalLong.empty(), endMark("orders/invoice"), "no mark: nothing ends, nothing is raised");
        assertEquals(marked + 1, store.generation().await());
    }

    /** A mark's end raises the generation by one, and leaves the flow's row of another delivery as it was. */
    @Test
    void aMarksEndRaisesTheGeneration() {
        write(deploy("orders/invoice", alo(C_1, use("send", "erp"))));
        long g = write(deploy("orders/invoice", sync(C_2, use("from", "web"))));

        PoolLock lock = lock();
        try {
            assertEquals(OptionalLong.of(g + 1), lock.endMark("orders/invoice").await());
            long next = lock.write("req", BY, List.of(deploy("orders/status", sync(C_1)))).await();
            assertEquals(g + 2, next, "the lock writes on from the generation the end raised");
        } finally {
            lock.close().await();
        }
        assertEquals(new Flow("orders/invoice", sync(C_2, use("from", "web")), g, now(clock), "eva"), read().flows().get("orders/invoice"));
    }

    // ------------------------------------------------------------------------------------------------------------- nodes

    static NodeFlow running(String flow, Part part, String commit, long written) {
        return new NodeFlow(flow, part, Optional.of(commit), written, State.RUNNING, Optional.empty());
    }

    boolean writeNode(String node, long epoch, NodeFlow... rows) {
        return store.writeNode(node, epoch, List.of(rows)).await();
    }

    /** A node's rows of one pass replace its earlier ones whole, with its report; a node that wrote none has not reported. */
    @Test
    void aNodesRowsAreItsLastPassWholeWithItsReport() {
        long a = join("node-a");
        long b = join("node-b");
        NodeFlow failed = new NodeFlow("orders/invoice", Part.FLOW, Optional.empty(), 3, State.FAILED, Optional.of("the commit cannot be fetched"));
        assertTrue(writeNode("node-a", a, running("orders/invoice", Part.DRAIN, C_1, 2), failed, running("orders/status", Part.FLOW, C_2, 3)));

        assertEquals(Map.of("node-a", new NodeReport(Optional.of(now(clock)), List.of(failed, running("orders/invoice", Part.DRAIN, C_1, 2))),
                "node-b", new NodeReport(Optional.empty(), List.of())), store.nodes("orders/invoice").await(),
                "node-a's two parts of the flow, every field as written; node-b has not reported");

        clock.advance(Duration.ofSeconds(5));
        assertTrue(writeNode("node-a", a, running("orders/status", Part.FLOW, C_2, 4)));
        assertTrue(writeNode("node-b", b));
        assertEquals(Map.of("node-a", new NodeReport(Optional.of(now(clock)), List.of()), "node-b", new NodeReport(Optional.of(now(clock)), List.of())),
                store.nodes("orders/invoice").await(), "the parts left out went; a complete, empty pass is a report");
    }

    /** An old incarnation and a released lease write nothing; a write sweeps the rows of released nodes and of old epochs. */
    @Test
    void anOldIncarnationOrAReleasedLeaseWritesNothing() {
        long first = join("node-a");
        long b = join("node-b");
        assertTrue(writeNode("node-a", first, running("orders/invoice", Part.FLOW, C_1, 1)));
        long second = join("node-a");
        assertEquals(new NodeReport(Optional.empty(), List.of()), store.nodes("orders/invoice").await().get("node-a"), "restarted: nothing reported yet");
        assertFalse(writeNode("node-a", first, running("orders/invoice", Part.FLOW, C_2, 1)), "the old incarnation writes nothing");
        assertFalse(writeNode("ghost", 1, running("orders/invoice", Part.FLOW, C_1, 1)), "a node that never joined writes nothing");
        assertTrue(writeNode("node-a", second, running("orders/invoice", Part.FLOW, C_3, 1)));
        assertTrue(writeNode("node-b", b, running("orders/invoice", Part.FLOW, C_3, 1)));
        release("node-b");
        assertFalse(writeNode("node-b", b, running("orders/invoice", Part.FLOW, C_1, 1)), "a released lease writes nothing");
        assertEquals(Set.of("node-a"), store.nodes("orders/invoice").await().keySet(), "a released node is not listed");
        long again = join("node-b");
        assertEquals(new NodeReport(Optional.empty(), List.of()), store.nodes("orders/invoice").await().get("node-b"), "joined again: its old rows are not its");
        assertTrue(writeNode("node-b", again));
    }

    /** A node's pass with one flow's part twice, or a write that is not the node's own record, is refused. */
    @Test
    void aPassWithAPartTwiceIsRefused() {
        long a = join("node-a");
        assertTrue(failure(() -> store.writeNode("node-a", a, List.of(running("orders/invoice", Part.FLOW, C_1, 1), running("orders/invoice", Part.FLOW, C_2, 1))))
                instanceof IllegalArgumentException);
        assertEquals(new NodeReport(Optional.empty(), List.of()), store.nodes("orders/invoice").await().get("node-a"), "nothing written");
    }

    /** Every line's audit row names its commit, the request's expectation and what it replaces; a removal's has no commit. */
    @Test
    void aRemovalsAuditRowIsAnUndeploy() {
        write(deploy("orders/invoice", alo(C_1)));
        clock.advance(Duration.ofSeconds(1));
        long g = write(Line.remove("orders/invoice", C_1, Optional.of(C_1)));
        List<InMemoryFlowRecordStore.Audited> rows = new ArrayList<>(audited());
        assertEquals(new InMemoryFlowRecordStore.Audited(now(clock), "eva", "undeploy", "artifact/orders/invoice", new JsonObject()
                .put("request", "req-" + clock.instant().toEpochMilli()).put("generation", g).putNull("commit").putNull("author").put("expect", C_1)
                .put("replaces", C_1)), rows.getLast());
    }
}
