package dev.rail8.runtime.deploy;

import dev.rail8.api.Secret;
import dev.rail8.core.audit.Actor;
import dev.rail8.core.node.Inputs;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Where the pool's {@link DeploymentRecord}s, its generation and the audit rows of the deploys live: Postgres on a node
 * ({@link PgDeploymentStore}), memory in dev and tests ({@link InMemoryDeploymentStore}). Records are written only under the
 * pool's lock ({@link #lock}), one holder at a time across the pool, and each write raises the pool's generation by one. Beside
 * the records, each node writes what it runs itself ({@link #writeListing}), so that any node can answer for the whole pool
 * ({@link #listings}); nothing reads those rows to decide anything.
 *
 * @since 0.1
 */
public interface DeploymentStore {

    /**
     * The pool as one read saw it.
     *
     * @param generation how many deploys and undeploys the pool committed
     * @param records every record, sorted by name as {@link String#compareTo} sorts ({@code Deployments} lists its packages so),
     *                whatever the database's collation
     * @param marks the flows the pool retires, by qualified id, sorted: each was run at-least-once by a record that a later write
     *              replaced with one that does not run it so, or deleted; the work queue still takes messages for it, and its rows are
     *              drained, until {@link #endMarks} ends its mark. Each maps to the copy of the record it ran under, which the mark
     *              keeps: name, version, repository, commit, content, {@code deployedAt} and pins, its at-least-once flows the
     *              marked one alone
     */
    record Snapshot(long generation, List<DeploymentRecord> records, SortedMap<String, DeploymentRecord> marks) {
        public Snapshot {
            records = List.copyOf(records);
            marks = Collections.unmodifiableSortedMap(new TreeMap<>(marks));
        }

        /** A pool that retires no flow. */
        public Snapshot(long generation, List<DeploymentRecord> records) {
            this(generation, records, new TreeMap<>());
        }

        /** The qualified ids of the flows the pool retires, sorted. */
        public List<String> marked() {
            return List.copyOf(marks.keySet());
        }

        /** The copy a mark keeps of {@code record}, the record {@code flow} ran under: its at-least-once flows {@code flow} alone. */
        public static DeploymentRecord copy(DeploymentRecord record, String flow) {
            return new DeploymentRecord(record.name(), record.version(), record.repository(), record.commit(), record.content(), record.deployedAt(),
                    record.dependencies(), List.of(flow));
        }
    }

    /**
     * One package as the node that runs it lists it: its row of what each node runs.
     *
     * @param name the package's name
     * @param version its manifest's version; a {@link DeployedPackage.State#FAILED} package's is its record's
     * @param repository the repository it was deployed from; a FAILED package's is its record's
     * @param commit the commit it was deployed from, 40 lower-case hex digits; a FAILED package's is its record's
     * @param deployedAt when the deploy that the node runs wrote it, to the microsecond
     * @param state whether the node runs it
     * @param behind why the node's last install of the package's record was refused, one line each, at most
     *               {@link #BEHIND_LINES} lines of at most {@link #BEHIND_LINE_MAX} characters; empty when it was not
     */
    record NodePackage(String name, String version, String repository, String commit, Instant deployedAt, DeployedPackage.State state,
                       List<String> behind) {
        public NodePackage {
            behind = List.copyOf(behind);
        }
    }

    /**
     * What the pool runs, read in one read-only transaction.
     *
     * @param records every record of the pool, sorted by name as {@link String#compareTo} sorts
     * @param nodes each node whose lease holds, by id, sorted as {@link String#compareTo} sorts: its rows of its current epoch,
     *              sorted by name the same way; empty for a node that wrote none
     * @param ended each node whose lease ended and that nobody released yet, sorted the same way: it has stopped its own sends
     *              and completions, and its rows are not answered
     */
    record Listings(List<DeploymentRecord> records, SortedMap<String, List<NodePackage>> nodes, SortedSet<String> ended) {
        public Listings {
            records = List.copyOf(records);
            TreeMap<String, List<NodePackage>> copy = new TreeMap<>();
            nodes.forEach((node, packages) -> copy.put(node, List.copyOf(packages)));
            nodes = Collections.unmodifiableSortedMap(copy);
            ended = Collections.unmodifiableSortedSet(new TreeSet<>(ended));
        }
    }

    /** The most lines of why a node's package is behind ({@link NodePackage#behind}). */
    int BEHIND_LINES = 20;

    /** The most characters of one line of why a node's package is behind ({@link NodePackage#behind}). */
    int BEHIND_LINE_MAX = 500;

    /**
     * The most rows {@link #listings} reads, records, nodes' packages and ended nodes together; a node that wrote none counts as one. A pool
     * that holds more is answered with a failure that names the limit, never with a part of it.
     */
    int LISTINGS_MAX = 10_000;

    /**
     * A deployed flow's use of a connection, as the pool records it with the package's record.
     *
     * @param deployment the package; for a flow that retires, its qualified id until its drain ends
     * @param flow       the flow's qualified id, {@code <package>/<flow>}
     * @param step       the send step's name, or {@code from} for the sender
     * @param connection the connection's key
     * @param adapter    the adapter of the use
     * @param direction  {@code in} for the sender, {@code out} for a send step
     * @param address    whether the use goes through an address field
     * @param polled     a polling sender's place within the connection
     * @since 0.4
     */
    record ConnectionUse(String deployment, String flow, String step, String connection, String adapter, String direction, boolean address,
                         Optional<String> polled) {
        public ConnectionUse {
            Objects.requireNonNull(polled, "polled");
        }
    }

    /**
     * What a deploy checked of the configuration of the environment, written in its record's transaction: the generation it
     * checked against, the connections its flows reach, and the state it read of each connection and system they reach, which
     * the write compares again when the generation moved.
     *
     * @param generation  the generation of the snapshot the deploy checked
     * @param uses        every connection its flows reach
     * @param connections the version of each reached connection in that snapshot, and whether it was stopped
     * @param named       each system of a reached connection, with whether it had an instance name
     * @since 0.4
     */
    record Configuration(long generation, List<ConnectionUse> uses, Map<String, Reached> connections, Map<String, Boolean> named) {
        public Configuration {
            uses = List.copyOf(uses);
            connections = Map.copyOf(connections);
            named = Map.copyOf(named);
        }
    }

    /** A reached connection as the deploy's snapshot held it: its version, and whether it was stopped. */
    record Reached(long version, boolean stopped) { }

    /**
     * The answer of a save or a delete through the pool's lock was lost once its {@code COMMIT} may have been sent: the commit
     * was sent and its reply never came, came as a FATAL or PANIC error, came as an error after which neither the write's token
     * nor its transaction's status shows whether it landed, or did not come within the store's bound. Whether the write landed
     * is unknown; every other failure of a write means nothing of it was written.
     *
     * @since 0.5
     */
    final class RecordUnknown extends RuntimeException {
        public RecordUnknown(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * The configuration changed between a deploy's check and its record's write so that a connection or a system its flows reach
     * is no longer what the check read; nothing is written. Each line names the connection or the system, never a value.
     *
     * @since 0.4
     */
    final class ConfigurationChanged extends RuntimeException {
        private final List<String> problems;

        public ConfigurationChanged(List<String> problems) {
            super(String.join("; ", problems), null, true, false);
            this.problems = List.copyOf(problems);
        }

        public List<String> problems() {
            return problems;
        }
    }

    /** The pool's generation, every record and every mark, read in one snapshot. */
    Future<Snapshot> read();

    /** Every connection the pool's deployed and retiring flows reach. A store that keeps none answers none. */
    default Future<List<ConnectionUse>> connectionUses() {
        return Future.succeededFuture(List.of());
    }

    /**
     * Replaces the rows of what {@code node} runs with {@code packages}, whole, in one transaction, and only while the node's
     * membership row carries {@code epoch} with a lease that was not released: answers false and writes nothing otherwise. The same
     * transaction deletes the rows of every node whose epoch moved on or whose lease was released. It takes no pool lock and raises
     * no generation.
     *
     * @param node the node that writes, about itself
     * @param epoch its incarnation, as its membership joined it
     * @param packages each package it lists from git
     */
    Future<Boolean> writeListing(String node, long epoch, List<NodePackage> packages);

    /**
     * Every record, the rows of every node whose lease holds, of its current epoch, and the nodes whose lease ended unreleased, read
     * in one read-only transaction; it fails,
     * naming {@link #LISTINGS_MAX}, when they are more than that.
     */
    Future<Listings> listings();

    /**
     * Ends the mark of each retired flow whose work rows are gone, each in a transaction of its own and only while no write of a message for
     * it is between its admission and its commit (the flow's admission lock, taken without waiting): a mark it cannot lock stays.
     */
    Future<Void> endMarks();

    /**
     * Takes the pool's lock without waiting: empty when another holder has it. The lock is held until {@link PoolLock#close}, or
     * until the store loses it (on Postgres: its connection closed); then every write through it fails.
     */
    Future<Optional<PoolLock>> lock();

    /**
     * Appends the audit row of one deploy that wrote no record, a refused or a failed one: when (the store's clock), who deployed
     * ({@code by}: the actor, the user, how they proved who they are and the id of their credential), the action {@code deploy},
     * the subject {@code repository/<repository>} and {@code detail}, which names the commit and the outcome. Never a body or a
     * credential's secret.
     */
    Future<Void> audit(Actor by, String repository, JsonObject detail);

    /**
     * Appends the audit row of one undeploy whose delete's answer was lost ({@link RecordUnknown}): as {@link #audit} does, with
     * the action {@code undeploy}, the subject {@code package/<name>} and {@code detail}, which names the package's version and the
     * outcome.
     */
    Future<Void> auditUndeploy(Actor by, String name, JsonObject detail);

    /**
     * Writes the record of the secrets used by the flows of package {@code name}'s record, whose content is {@code content}, unless
     * it is known already, and marks the record as one whose uses are known; under the pool's lock taken without waiting. Answers
     * false, writing nothing, while another holds that lock, and true once the uses are known, or no such record is left. A store
     * that keeps no record of uses answers true.
     *
     * @throws SecretUsesRefused (as the future's failure) a name is not set or not of a kind its use takes: nothing is written
     */
    default Future<Boolean> backfillUses(String name, String content, Map<String, Map<String, Set<Secret.Kind>>> uses) {
        return Future.succeededFuture(true);
    }

    /**
     * Writes the row of {@code input}, whose flow is of package {@code name}, when its place has none and the package's record
     * still has the content {@code content}: the row of an input deployed before deploys wrote them. Answers true at once when
     * the place has a row; else writes under the pool's lock taken without waiting: answers false, writing nothing, while another
     * holds that lock, else true. A store that keeps no rows answers true.
     */
    default Future<Boolean> ensureInput(String name, String content, Inputs.Placed input) {
        return Future.succeededFuture(true);
    }

    /**
     * The step labels documents of {@code keys} that are kept, by key; a key with none is absent. A store that keeps no labels
     * answers none.
     */
    default Future<Map<StepLabels.Key, JsonObject>> stepLabels(Collection<StepLabels.Key> keys) {
        return Future.succeededFuture(Map.of());
    }

    /**
     * Writes each of {@code documents}, replacing the labels of a document of the same flow and commit and making it live, and
     * retires every other live document of a flow of package {@code name} under the empty commit: what a deploy with no origin
     * writes, and with no documents what its undeploy retires. A store that keeps no labels writes nothing.
     */
    default Future<Void> replaceStepLabels(String name, List<StepLabels> documents) {
        return Future.succeededFuture();
    }

    /**
     * Writes each of {@code documents} whose flow and commit have none, live; a document already there keeps its labels and
     * whether it is retired: what a restore writes for a record saved before the store kept labels. A store that keeps no labels
     * writes nothing.
     */
    default Future<Void> addStepLabels(List<StepLabels> documents) {
        return Future.succeededFuture();
    }

    /**
     * The pool's lock, held: the one way to write records. Each write is one transaction that changes one record, raises the
     * generation by one and appends the write's audit row, and only while the generation is the one this lock read or last wrote:
     * otherwise it fails and writes nothing. A row that cannot be appended fails the write, and nothing of it is written.
     */
    interface PoolLock {

        /** The pool as read once the lock was taken. */
        Snapshot snapshot();

        /** Every connection the pool's deployed and retiring flows reach, as {@link DeploymentStore#connectionUses}, read on the lock's own connection. */
        default Future<List<ConnectionUse>> connectionUses() {
            return Future.succeededFuture(List.of());
        }

        /**
         * The start barrier of the flow {@code flow} at {@code revision}, with the place of its exclusive input or null, as the
         * node's {@code Inputs} answer it, read on the lock's own connection: empty while barred, else how long the generation
         * waits first. A store that keeps no rows answers that it may start now.
         */
        default Future<Optional<Duration>> barrier(String flow, String revision, @Nullable String place) {
            return Future.succeededFuture(Optional.of(Duration.ZERO));
        }

        /**
         * Writes {@code record} as its package's one row (a row the package had is replaced whole); answers the new generation. In
         * the same transaction each flow the replaced row runs at-least-once and {@code record} does not is marked, with a copy of
         * that row, the mark of each flow {@code record} runs at-least-once ends, and the deploy's audit row is appended: as
         * {@link #audit} appends one, with the subject {@code repository/<record's repository>}. A failure is
         * {@link RecordUnknown} when the write may have landed; any other failure wrote nothing.
         *
         * @param by who deployed
         * @param detail the commit, its author and the outcome
         */
        Future<Long> save(DeploymentRecord record, Actor by, JsonObject detail);

        /**
         * As {@link #save(DeploymentRecord, Actor, JsonObject)}, and in the same transaction the record of the secrets the package's
         * flows use replaced with {@code uses} (by the flow's local id, the names it uses and the kinds each use takes), each name
         * checked again against the secret store's rows, and the record marked as one whose uses are known. A store that keeps
         * no record of uses saves the record alone.
         *
         * @throws SecretUsesRefused (as the future's failure) a name is not set or not of a kind its use takes: nothing is written
         */
        default Future<Long> save(DeploymentRecord record, Map<String, Map<String, Set<Secret.Kind>>> uses, Actor by, JsonObject detail) {
            return save(record, by, detail);
        }

        /**
         * As {@link #save(DeploymentRecord, Map, Actor, JsonObject)}, and in the same transaction the package's
         * connection uses replaced with those of {@code configuration} and its generation written on the record, under the lock
         * every activation of the configuration takes. The uses of each flow the save marks to retire stay, under the flow's
         * qualified id, until its mark ends. When the configuration's generation is not the one checked, each reached connection
         * and system is compared again with what the check read.
         *
         * @throws ConfigurationChanged (as the future's failure) a reached connection or system changed: nothing is written
         */
        default Future<Long> save(DeploymentRecord record, Map<String, Map<String, Set<Secret.Kind>>> uses, Configuration configuration, Actor by,
                                  JsonObject detail) {
            return save(record, uses, by, detail);
        }

        /**
         * As {@link #save(DeploymentRecord, Map, Configuration, Actor, JsonObject)}, and in the same transaction the row of each of
         * {@code inputs} written: made, or its flow, revision, mode and schedule replaced and its gone mark cleared, its holding
         * kept, a changed schedule raising its plan and starting its slots again from the database's clock; and every other row of
         * a flow of the package marked gone and no longer paused, a pause moving to the row its flow now has. A store that keeps
         * no rows saves without them.
         */
        default Future<Long> save(DeploymentRecord record, Map<String, Map<String, Set<Secret.Kind>>> uses, Configuration configuration,
                                  List<Inputs.Placed> inputs, Actor by, JsonObject detail) {
            return save(record, uses, configuration, by, detail);
        }

        /**
         * As {@link #save(DeploymentRecord, Map, Configuration, List, Actor, JsonObject)}, and in the same transaction each of
         * {@code labels} written when its flow and commit have no document, and made live when they have one, its labels kept: a
         * commit's file fixes them. Every other live document of a flow of the package is retired. A store that keeps no labels
         * saves without them.
         */
        default Future<Long> save(DeploymentRecord record, Map<String, Map<String, Set<Secret.Kind>>> uses, Configuration configuration,
                                  List<Inputs.Placed> inputs, List<StepLabels> labels, Actor by, JsonObject detail) {
            return save(record, uses, configuration, inputs, by, detail);
        }

        /**
         * Deletes the row of the package {@code name}, and no other, marking each flow it ran at-least-once with a copy of it, the
         * row of each exclusive input of its flows gone and each live step labels document of its flows retired, in one transaction with the undeploy's audit row: who undeployed ({@code by}, as {@link #audit} records it), the action
         * {@code undeploy}, the subject {@code package/<name>} and {@code detail}; answers the new generation, raised whether a row
         * was there or not. A failure is {@link RecordUnknown} when the delete may have landed; any other failure deleted nothing.
         *
         * @param by who undeployed
         * @param detail the version, the repository and the commit the package ran
         */
        Future<Long> delete(String name, Actor by, JsonObject detail);

        /**
         * The flows of the package whose exclusive input is in use and paused, sorted, as the last save on this lock that wrote the
         * package's inputs read them in its own transaction; none before such a save. A store that keeps no rows answers none.
         */
        default List<String> paused() {
            return List.of();
        }

        /** Frees the lock; never fails. */
        Future<Void> close();
    }
}
