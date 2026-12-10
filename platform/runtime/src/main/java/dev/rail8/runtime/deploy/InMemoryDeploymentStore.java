package dev.rail8.runtime.deploy;

import dev.rail8.core.audit.Actor;
import dev.rail8.core.node.Inputs;
import dev.rail8.core.node.InMemoryMembership;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The {@link DeploymentStore} of a node without Postgres records (dev, tests): lost with the process. The {@code Deployments} that
 * share one such store are one pool: they share its records, its marks, its generation and its lock. It sees no work rows, so
 * {@link #endMarks} ends every mark. What each node runs is checked against an {@link InMemoryMembership} when the store has one,
 * as the Postgres store checks it against {@code nodes}; without one, every write of a listing is taken, and every node that
 * wrote one is listed with its last.
 */
public final class InMemoryDeploymentStore implements DeploymentStore {

    /**
     * One audit row of a deploy or an undeploy, as the store was given it.
     *
     * @param actor who acted, by name
     * @param action {@code deploy} or {@code undeploy}
     * @param subject {@code repository/<repository>} for a deploy, {@code package/<name>} for an undeploy
     * @param detail the commit, its author and the outcome of a deploy; the version, the repository and the commit of an undeploy
     */
    public record Audited(String actor, String action, String subject, JsonObject detail) {}

    /** By name: sorted as {@link String#compareTo} sorts. Guarded by {@code this}, with the generation and the lock's holder. */
    private final Map<String, DeploymentRecord> rows = new TreeMap<>();
    /** The marks, by flow, each with the copy of the record it ran under; guarded by {@code this}. */
    private final SortedMap<String, DeploymentRecord> marks = new TreeMap<>();
    private long generation;
    private Held holder;
    private final List<Audited> audited = new CopyOnWriteArrayList<>();
    /** What each node wrote it runs, by node id; guarded by {@code this}. */
    private final Map<String, Listing> listings = new TreeMap<>();
    /** The connections the deployed and retiring flows reach; guarded by {@code this}. */
    private final List<ConnectionUse> uses = new ArrayList<>();
    /** The generation of the configuration each package's last deploy checked, by name; guarded by {@code this}. */
    private final Map<String, Long> checked = new TreeMap<>();
    /** The step labels documents, by flow and commit, each with whether it is retired; guarded by {@code this}. */
    private final Map<StepLabels.Key, Labels> labels = new HashMap<>();
    /** The leases the listings are checked against; null: none. */
    private final InMemoryMembership membership;

    /** One step labels document and whether it is retired. */
    private record Labels(JsonObject labels, boolean retired) {}

    /** One node's rows: the epoch it wrote them under, and its packages. */
    private record Listing(long epoch, List<NodePackage> packages) {}

    /** A store whose listings are not checked against any membership. */
    public InMemoryDeploymentStore() {
        this.membership = null;
    }

    /**
     * A store whose listings are checked against {@code membership}'s leases, as the Postgres store checks them against
     * {@code nodes}, and whose records write the rows of their exclusive inputs into {@code membership}'s inputs.
     */
    public InMemoryDeploymentStore(InMemoryMembership membership) {
        this.membership = Objects.requireNonNull(membership, "membership");
    }

    @Override
    public synchronized Future<Snapshot> read() {
        return Future.succeededFuture(snapshot());
    }

    private Snapshot snapshot() {
        return new Snapshot(generation, new ArrayList<>(rows.values()), marks);
    }

    @Override
    public synchronized Future<Boolean> ensureInput(String name, String content, Inputs.Placed input) {
        if (membership == null || membership.inputs().has(input.place())) return Future.succeededFuture(true);
        if (holder != null) return Future.succeededFuture(false);
        DeploymentRecord r = rows.get(name);
        if (r != null && r.content().equals(content)) membership.inputs().putIfAbsent(input);
        return Future.succeededFuture(true);
    }

    @Override
    public synchronized Future<Boolean> writeListing(String node, long epoch, List<NodePackage> packages) {
        if (membership != null && !(membership.live(node) && membership.epoch(node) == epoch)) return Future.succeededFuture(false);
        listings.put(node, new Listing(epoch, List.copyOf(packages)));
        if (membership != null) listings.entrySet().removeIf(e -> !membership.live(e.getKey()) || membership.epoch(e.getKey()) != e.getValue().epoch());
        return Future.succeededFuture(true);
    }

    @Override
    public synchronized Future<Listings> listings() {
        SortedMap<String, List<NodePackage>> nodes = new TreeMap<>();
        if (membership == null) {
            listings.forEach((node, l) -> nodes.put(node, sorted(l.packages())));
        } else {
            membership.leased().forEach((node, epoch) -> {
                Listing l = listings.get(node);
                nodes.put(node, l == null || l.epoch() != epoch ? List.of() : sorted(l.packages()));
            });
        }
        SortedSet<String> ended = membership == null ? new TreeSet<>() : membership.ended();
        long read = rows.size() + nodes.values().stream().mapToLong(p -> Math.max(1, p.size())).sum() + ended.size();
        if (read > LISTINGS_MAX) {
            return Future.failedFuture(new IllegalStateException("the pool holds more than " + LISTINGS_MAX
                    + " records and rows of what each node runs together, the most one read takes"));
        }
        return Future.succeededFuture(new Listings(new ArrayList<>(rows.values()), nodes, ended));
    }

    /** {@code packages} sorted by name as {@link String#compareTo} sorts. */
    private static List<NodePackage> sorted(List<NodePackage> packages) {
        return packages.stream().sorted(Comparator.comparing(NodePackage::name)).toList();
    }

    @Override
    public synchronized Future<Optional<PoolLock>> lock() {
        if (holder != null) return Future.succeededFuture(Optional.empty());
        holder = new Held(snapshot());
        return Future.succeededFuture(Optional.of(holder));
    }

    @Override
    public synchronized Future<Void> endMarks() {
        uses.removeIf(u -> marks.containsKey(u.deployment()));
        marks.clear();
        return Future.succeededFuture();
    }

    @Override
    public synchronized Future<List<ConnectionUse>> connectionUses() {
        return Future.succeededFuture(List.copyOf(uses));
    }

    /** The generation of the configuration the last deploy of {@code name} checked; empty when none was written. */
    public synchronized Optional<Long> configGeneration(String name) {
        return Optional.ofNullable(checked.get(name));
    }

    @Override
    public synchronized Future<Map<StepLabels.Key, JsonObject>> stepLabels(Collection<StepLabels.Key> keys) {
        Map<StepLabels.Key, JsonObject> found = new HashMap<>();
        for (StepLabels.Key key : keys) {
            Labels kept = labels.get(key);
            if (kept != null) found.put(key, kept.labels().copy());
        }
        return Future.succeededFuture(Map.copyOf(found));
    }

    @Override
    public synchronized Future<Void> replaceStepLabels(String name, List<StepLabels> documents) {
        Set<String> flows = new HashSet<>();
        documents.forEach(d -> flows.add(d.flow()));
        labels.replaceAll((key, kept) -> key.commit().isEmpty() && key.flow().startsWith(name + "/") && !flows.contains(key.flow()) ? new Labels(kept.labels(), true) : kept);
        documents.forEach(d -> labels.put(d.key(), new Labels(d.labels().copy(), false)));
        return Future.succeededFuture();
    }

    @Override
    public synchronized Future<Void> addStepLabels(List<StepLabels> documents) {
        documents.forEach(d -> labels.putIfAbsent(d.key(), new Labels(d.labels().copy(), false)));
        return Future.succeededFuture();
    }

    /** Whether the step labels document of {@code flow} and {@code commit} is kept and retired; empty when none is kept. */
    public synchronized Optional<Boolean> retired(String flow, String commit) {
        return Optional.ofNullable(labels.get(new StepLabels.Key(flow, commit))).map(Labels::retired);
    }

    @Override
    public Future<Void> audit(Actor by, String repository, JsonObject detail) {
        audited.add(new Audited(by.name(), "deploy", "repository/" + repository, detail.copy()));
        return Future.succeededFuture();
    }

    @Override
    public Future<Void> auditUndeploy(Actor by, String name, JsonObject detail) {
        audited.add(new Audited(by.name(), "undeploy", "package/" + name, detail.copy()));
        return Future.succeededFuture();
    }

    /** The audit rows written so far, oldest first. */
    public List<Audited> audited() {
        return List.copyOf(audited);
    }

    /** The lock as one holder holds it: its writes fail once it is closed. */
    private final class Held implements PoolLock {
        private final Snapshot pool;
        private long read;
        /** The paused inputs the last save that wrote the package's inputs read with them. */
        private List<String> paused = List.of();

        Held(Snapshot pool) {
            this.pool = pool;
            this.read = pool.generation();
        }

        @Override
        public Snapshot snapshot() {
            return pool;
        }

        @Override
        public Future<List<ConnectionUse>> connectionUses() {
            return InMemoryDeploymentStore.this.connectionUses();
        }

        @Override
        public Future<Optional<Duration>> barrier(String flow, String revision, @Nullable String place) {
            return membership == null ? PoolLock.super.barrier(flow, revision, place) : membership.inputs().barrier(flow, revision, place);
        }

        @Override
        public Future<Long> save(DeploymentRecord record, Actor by, JsonObject detail) {
            return write(record.name(), record, null, null, null, new Audited(by.name(), "deploy", "repository/" + record.repository(), detail.copy()));
        }

        @Override
        public Future<Long> save(DeploymentRecord record, Map<String, Map<String, Set<dev.rail8.api.Secret.Kind>>> secretUses, Configuration configuration,
                                 Actor by, JsonObject detail) {
            return write(record.name(), record, configuration, null, null, new Audited(by.name(), "deploy", "repository/" + record.repository(), detail.copy()));
        }

        @Override
        public Future<Long> save(DeploymentRecord record, Map<String, Map<String, Set<dev.rail8.api.Secret.Kind>>> secretUses, Configuration configuration,
                                 List<Inputs.Placed> inputs, Actor by, JsonObject detail) {
            return write(record.name(), record, configuration, inputs, null, new Audited(by.name(), "deploy", "repository/" + record.repository(), detail.copy()));
        }

        @Override
        public Future<Long> save(DeploymentRecord record, Map<String, Map<String, Set<dev.rail8.api.Secret.Kind>>> secretUses, Configuration configuration,
                                 List<Inputs.Placed> inputs, List<StepLabels> written, Actor by, JsonObject detail) {
            return write(record.name(), record, configuration, inputs, written, new Audited(by.name(), "deploy", "repository/" + record.repository(), detail.copy()));
        }

        @Override
        public Future<Long> delete(String name, Actor by, JsonObject detail) {
            return write(name, null, null, List.of(), List.of(), new Audited(by.name(), "undeploy", "package/" + name, detail.copy()));
        }

        /**
         * Writes {@code record} as {@code name}'s row, or deletes the row when it is null, with its audit row {@code row}; with
         * {@code configuration}, the package's uses replaced with its own. A delete removes the package's uses; a save without a
         * configuration keeps them. The uses of a flow marked here stay under its qualified id. With {@code inputs} and a membership,
         * the rows of the package's exclusive inputs written as the Postgres store writes them. With {@code written}, the step
         * labels documents written or made live, and every other live one of a flow of the package retired.
         */
        private Future<Long> write(String name, DeploymentRecord record, Configuration configuration, List<Inputs.Placed> inputs,
                                   List<StepLabels> written, Audited row) {
            synchronized (InMemoryDeploymentStore.this) {
                if (holder != this) return Future.failedFuture(new IllegalStateException("the pool's lock is no longer held"));
                if (generation != read) return Future.failedFuture(new IllegalStateException("the pool's generation moved from " + read + " to " + generation));
                DeploymentRecord replaced = record == null ? rows.remove(name) : rows.put(name, record);
                List<String> runs = record == null ? List.of() : record.atLeastOnce();
                List<String> retiring = replaced == null ? List.of() : replaced.atLeastOnce().stream().filter(flow -> !runs.contains(flow)).toList();
                retiring.forEach(flow -> marks.putIfAbsent(flow, Snapshot.copy(replaced, flow)));
                runs.forEach(marks::remove);
                if (record == null || configuration != null) {
                    List<ConnectionUse> kept = new ArrayList<>();
                    for (ConnectionUse u : uses) {
                        if (!u.deployment().equals(name)) kept.add(u);
                        else if (retiring.contains(u.flow())) {
                            kept.add(new ConnectionUse(u.flow(), u.flow(), u.step(), u.connection(), u.adapter(), u.direction(), u.address(), u.polled()));
                        }
                    }
                    uses.clear();
                    uses.addAll(kept);
                    checked.remove(name);
                }
                if (configuration != null) {
                    uses.removeIf(u -> runs.contains(u.deployment()));   // a flow run again: its uses are its package's from now on
                    uses.addAll(configuration.uses());
                    checked.put(name, configuration.generation());
                }
                if (inputs != null && membership != null) {
                    membership.inputs().deploy(name + "/", inputs);
                    paused = membership.inputs().paused(name + "/");
                }
                if (written != null) {
                    Set<StepLabels.Key> live = new HashSet<>();
                    written.forEach(d -> live.add(d.key()));
                    labels.replaceAll((key, kept) -> key.flow().startsWith(name + "/") && !live.contains(key) ? new Labels(kept.labels(), true) : kept);
                    written.forEach(d -> labels.merge(d.key(), new Labels(d.labels().copy(), false), (kept, fresh) -> new Labels(kept.labels(), false)));
                }
                audited.add(row);
                read = ++generation;
                return Future.succeededFuture(generation);
            }
        }

        @Override
        public List<String> paused() {
            synchronized (InMemoryDeploymentStore.this) {
                return paused;
            }
        }

        @Override
        public Future<Void> close() {
            synchronized (InMemoryDeploymentStore.this) {
                if (holder == this) holder = null;
            }
            return Future.succeededFuture();
        }
    }
}
