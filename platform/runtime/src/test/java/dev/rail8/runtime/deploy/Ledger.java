package dev.rail8.runtime.deploy;

import dev.rail8.api.Secret;
import dev.rail8.core.audit.Actor;
import dev.rail8.core.node.Inputs;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.core.Promise;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * A {@link DeploymentStore} at the SPI boundary of {@code Deployments} (P1-09c3a test fixture): an {@link InMemoryDeploymentStore}
 * whose lock records every save call, traces it ({@code "save <name> <version>"} at the call, on the calling thread), and can be told to
 * fail or to hold the next save. A failed save writes nothing; a held one writes once it is released.
 *
 * <p>P2-02c: deletes likewise — traced {@code "delete <name>"} at the call, recorded, the next one failed ({@link #failNextDelete},
 * deletes nothing) or held ({@link #holdNextDelete}, deletes once released).
 *
 * <p>A save or a delete can also write and then lose its reply ({@link #loseNextSaveReply}, {@link #loseNextDeleteReply}), and
 * the next audit row written outside them can be held ({@link #holdNextAudit}). The next write of what a node runs can fail,
 * writing nothing ({@link #failNextListing}).
 */
final class Ledger implements DeploymentStore {

    private final InMemoryDeploymentStore rows;
    private final List<DeploymentRecord> saves = new CopyOnWriteArrayList<>();
    private final List<Hold> holds = new CopyOnWriteArrayList<>();
    private final Consumer<String> trace;
    private volatile Throwable failNext;
    private volatile Hold holdNext;
    private final List<String> deletes = new CopyOnWriteArrayList<>();
    private volatile Throwable failNextDelete;
    private volatile Hold holdNextDelete;
    private volatile boolean loseNextSave;
    private volatile boolean loseNextDelete;
    private volatile Hold holdNextAudit;
    private volatile boolean failNextListing;

    Ledger(Consumer<String> trace) {
        this(trace, new InMemoryDeploymentStore());
    }

    /** A ledger over {@code rows}: a pool's store, whose systems, uses and rows of exclusive inputs its saves write as well. */
    Ledger(Consumer<String> trace, InMemoryDeploymentStore rows) {
        this.trace = Objects.requireNonNull(trace, "trace");
        this.rows = Objects.requireNonNull(rows, "rows");
    }

    /** A save held at its call until {@link #release} or {@link #fail}; {@link #reached} counts down at the call. */
    static final class Hold {
        private final Promise<Void> gate = Promise.promise();
        private final CountDownLatch reached = new CountDownLatch(1);

        CountDownLatch reached() { return reached; }

        void release() { gate.tryComplete(); }

        void fail(String message) { gate.tryFail(new IllegalStateException(message)); }
    }

    /** The next save fails with an {@link IllegalStateException} carrying {@code message}, and writes nothing. */
    void failNextSave(String message) {
        failNextSave(new IllegalStateException(Objects.requireNonNull(message, "message")));
    }

    /** The next save fails with {@code failure} itself (FIX-172b: a pool's refusal), and writes nothing. */
    void failNextSave(Throwable failure) {
        failNext = Objects.requireNonNull(failure, "failure");
    }

    /** The next save waits for the hold; released, it writes and succeeds. */
    Hold holdNextSave() {
        Hold h = new Hold();
        holds.add(h);
        holdNext = h;
        return h;
    }

    /** The next delete fails with an {@link IllegalStateException} carrying {@code message}, and deletes nothing. */
    void failNextDelete(String message) {
        failNextDelete(new IllegalStateException(Objects.requireNonNull(message, "message")));
    }

    /** The next delete fails with {@code failure} itself (FIX-172b F1: a pool's refusal), and deletes nothing. */
    void failNextDelete(Throwable failure) {
        failNextDelete = Objects.requireNonNull(failure, "failure");
    }

    /** The next delete waits for the hold; released, it deletes and succeeds. */
    Hold holdNextDelete() {
        Hold h = new Hold();
        holds.add(h);
        holdNextDelete = h;
        return h;
    }

    /** The next save writes, then fails with {@link RecordUnknown}: a commit whose reply was lost. */
    void loseNextSaveReply() {
        loseNextSave = true;
    }

    /** The next delete deletes, then fails with {@link RecordUnknown}: a commit whose reply was lost. */
    void loseNextDeleteReply() {
        loseNextDelete = true;
    }

    /** The next write of what a node runs fails and writes nothing. */
    void failNextListing() {
        failNextListing = true;
    }

    /** The next audit row written outside a save or a delete waits for the hold; released, it is written. */
    Hold holdNextAudit() {
        Hold h = new Hold();
        holds.add(h);
        holdNextAudit = h;
        return h;
    }

    /** The name of every delete call, in order, failed or held ones included. */
    List<String> deletes() {
        return List.copyOf(deletes);
    }

    /** Every save call, in order, failed or held ones included. */
    List<DeploymentRecord> saves() {
        return List.copyOf(saves);
    }

    /** What the store holds now, as {@link #list()} answers it, awaited. */
    List<DeploymentRecord> rows() {
        return list().await();
    }

    /** The audit rows written, oldest first. */
    List<InMemoryDeploymentStore.Audited> audited() {
        return rows.audited();
    }

    /** Writes every record of {@code from} into {@code to} through its lock: a record the pool would refuse, written by hand. */
    static void copy(DeploymentStore from, DeploymentStore to) {
        PoolLock lock = to.lock().await().orElseThrow(() -> new IllegalStateException("the pool's lock is held"));
        try {
            for (DeploymentRecord r : from.read().await().records()) lock.save(r, TestActors.named("test"), new JsonObject()).await();
        } finally {
            lock.close().await();
        }
    }

    /** Releases every hold: nothing a case held outlives it. */
    void releaseAll() {
        holds.forEach(Hold::release);
    }

    /** Saves {@code record} through the pool's lock, as a deploy saves it (traced, held or failed as told), and frees the lock. */
    Future<Void> save(DeploymentRecord record) {
        return lock().compose(held -> {
            PoolLock lock = held.orElseThrow(() -> new IllegalStateException("the pool's lock is held"));
            return lock.save(record, TestActors.named("test"), new JsonObject()).eventually(lock::close).mapEmpty();
        });
    }

    /** Every record, as {@link #read()} answers them. */
    Future<List<DeploymentRecord>> list() {
        return rows.read().map(Snapshot::records);
    }

    @Override
    public Future<Boolean> writeListing(String node, long epoch, List<NodePackage> packages) {
        if (failNextListing) {
            failNextListing = false;
            return Future.failedFuture(new IllegalStateException("the write of what node " + node + " runs failed (test)"));
        }
        return rows.writeListing(node, epoch, packages);
    }

    @Override
    public Future<Listings> listings() {
        return rows.listings();
    }

    @Override
    public Future<Snapshot> read() {
        return rows.read();
    }

    @Override
    public Future<List<DeployedSystem>> systems() {
        return rows.systems();
    }

    @Override
    public Future<List<ConnectionUse>> connectionUses() {
        return rows.connectionUses();
    }

    @Override
    public Future<Boolean> ensureInput(String name, String content, Inputs.Placed input) {
        return rows.ensureInput(name, content, input);
    }

    @Override
    public Future<Optional<PoolLock>> lock() {
        return rows.lock().map(held -> held.map(Traced::new));
    }

    @Override
    public Future<Void> audit(Actor by, String repository, JsonObject detail) {
        return held(() -> rows.audit(by, repository, detail));
    }

    @Override
    public Future<Void> auditUndeploy(Actor by, String name, JsonObject detail) {
        return held(() -> rows.auditUndeploy(by, name, detail));
    }

    /** {@code write} once the hold of the next audit row, if one is set, is released. */
    private Future<Void> held(java.util.function.Supplier<Future<Void>> write) {
        Hold held = holdNextAudit;
        holdNextAudit = null;
        if (held == null) return write.get();
        held.reached.countDown();
        return held.gate.future().compose(v -> write.get());
    }

    /** {@code written}, its answer replaced by {@link RecordUnknown} when {@code lost}: what it wrote stays. */
    private static Future<Long> answered(Future<Long> written, boolean lost) {
        return lost ? written.compose(generation -> Future.failedFuture(new RecordUnknown("the reply of the commit was lost (test)", null))) : written;
    }

    @Override
    public Future<Void> endMarks() {
        return rows.endMarks();
    }

    /** The lock of the wrapped store, its saves and deletes recorded, traced, and failed or held as told. */
    private final class Traced implements PoolLock {
        private final PoolLock lock;

        Traced(PoolLock lock) {
            this.lock = lock;
        }

        @Override
        public Snapshot snapshot() {
            return lock.snapshot();
        }

        @Override
        public Future<List<DeployedSystem>> systems() {
            return lock.systems();
        }

        @Override
        public Future<List<ConnectionUse>> connectionUses() {
            return lock.connectionUses();
        }

        @Override
        public Future<Optional<Duration>> barrier(String flow, String revision, @Nullable String place) {
            return lock.barrier(flow, revision, place);
        }

        @Override
        public Future<Long> save(DeploymentRecord record, Actor by, JsonObject detail) {
            return saved(record, () -> lock.save(record, by, detail));
        }

        @Override
        public Future<Long> save(DeploymentRecord record, Map<String, Map<String, Set<Secret.Kind>>> uses, Configuration configuration,
                                 List<Inputs.Placed> inputs, Actor by, JsonObject detail) {
            return saved(record, () -> lock.save(record, uses, configuration, inputs, by, detail));
        }

        /** {@code write}, the save of {@code record}, recorded, traced, and failed or held as told. */
        private Future<Long> saved(DeploymentRecord record, Supplier<Future<Long>> write) {
            saves.add(record);
            trace.accept("save " + record.name() + " " + record.version());
            Throwable failure = failNext;
            failNext = null;
            if (failure != null) return Future.failedFuture(failure);
            boolean lost = loseNextSave;
            loseNextSave = false;
            Hold held = holdNext;
            holdNext = null;
            if (held == null) return answered(write.get(), lost);
            held.reached.countDown();
            return answered(held.gate.future().compose(v -> write.get()), lost);
        }

        @Override
        public Future<Long> delete(String name, Actor by, JsonObject detail) {
            deletes.add(name);
            trace.accept("delete " + name);
            Throwable failure = failNextDelete;
            failNextDelete = null;
            if (failure != null) return Future.failedFuture(failure);
            boolean lost = loseNextDelete;
            loseNextDelete = false;
            Hold held = holdNextDelete;
            holdNextDelete = null;
            if (held == null) return answered(lock.delete(name, by, detail), lost);
            held.reached.countDown();
            return answered(held.gate.future().compose(v -> lock.delete(name, by, detail)), lost);
        }

        @Override
        public Future<Void> close() {
            return lock.close();
        }
    }
}
