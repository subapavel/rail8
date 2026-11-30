package dev.rail8.runtime.deploy;

import dev.rail8.api.Secret;
import dev.rail8.core.audit.Actor;
import io.vertx.core.Future;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * The record of what runs, per flow: one row per running flow with the commit it runs, one mark per flow that only drains, the
 * connections and secrets each of them uses, the flows ever deployed here, and what each node reports it runs. Postgres on a node
 * ({@link PgFlowRecordStore}), memory in dev and tests ({@link InMemoryFlowRecordStore}).
 *
 * <p>The record is every part but the nodes' own rows. Every write of the record is one transaction under the pool's lock
 * ({@link #lock}) that raises the pool's generation by one, and only while the generation is the one the lock read or last
 * wrote; otherwise it fails and writes nothing. A write takes the final state of each flow it names ({@link PoolLock#write}); a
 * mark's end is the only other write ({@link PoolLock#endMark}). A caller never writes a mark or a use by itself.
 *
 * <p>A message of a flow is admitted only while the flow has a row that runs it at-least-once, or a mark. Each store has the
 * statement that says so, under the flow's admission lock: {@link PgFlowRecordStore#admit} in the caller's transaction,
 * {@link InMemoryFlowRecordStore#admit} until the caller ends the admission. A mark ends only while no admitted write of its
 * flow is open and no work of it is left.
 *
 * @since 0.5
 */
public interface FlowRecordStore {

    /** The delivery of a flow whose messages are admitted, queued and drained: the one that leaves a mark. */
    String AT_LEAST_ONCE = "at-least-once";

    /** The deliveries a flow may have. */
    Set<String> DELIVERIES = Set.of("sync", "at-most-once", AT_LEAST_ONCE);

    /** The most flows a pool holds: a write that would leave more fails and writes nothing. */
    int FLOWS_MAX = 5_000;

    /** The most marks a pool holds: a write that would leave more fails and writes nothing. */
    int MARKS_MAX = 5_000;

    /** The most lines one write takes. */
    int LINES_MAX = FLOWS_MAX;

    /** The most flows the pool remembers it ran ({@link #ran}); beyond that the oldest that do not run are forgotten. */
    long RAN_MAX = 200_000;

    /** The most characters of a commit's subject. */
    int SUBJECT_MAX = 200;

    /** The most characters of a node's reason for a part. */
    int REASON_MAX = 500;

    /** The most rows one node writes in one pass: a row per flow and a row per drain. */
    int NODE_ROWS_MAX = FLOWS_MAX + MARKS_MAX;

    /** The most live nodes {@link #nodes} answers; a pool with more is answered with a failure that names the limit. */
    int NODES_MAX = 1_000;

    /** The most flows one {@link #ran} asks about. */
    int RAN_ASKED_MAX = 10_000;

    /** Who holds a use, and which part of a flow a node runs: the flow itself, or the drain of its mark. */
    enum Part {
        FLOW, DRAIN;

        /** The name the tables store: {@code flow} or {@code drain}. */
        public String id() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }

        /** The part named {@code id}, as {@link #id} names it. */
        public static Part of(String id) {
            return valueOf(id.toUpperCase(java.util.Locale.ROOT));
        }
    }

    /**
     * A flow's use of a connection.
     *
     * @param step       the send step's name, or {@code from} for the sender
     * @param connection the connection's key
     * @param direction  {@code in} for the sender, {@code out} for a send step
     * @param adapter    the adapter of the use
     * @param address    whether the use goes through an address field
     * @param polled     the place a polling sender polls, as the component names it; empty for any other use
     */
    record Use(String step, String connection, String direction, String adapter, boolean address, Optional<String> polled) {
        public Use {
            Objects.requireNonNull(step, "step");
            Objects.requireNonNull(connection, "connection");
            Objects.requireNonNull(adapter, "adapter");
            Objects.requireNonNull(polled, "polled");
            if (!direction.equals("in") && !direction.equals("out")) throw new IllegalArgumentException("a use's direction is in or out, not " + direction);
        }

        /** The order uses are kept and answered in: by step, connection and direction. */
        static final Comparator<Use> ORDER = Comparator.comparing(Use::step).thenComparing(Use::connection).thenComparing(Use::direction);

        /** {@code uses} sorted in {@link #ORDER}; two uses with one step, connection and direction are refused. */
        static List<Use> sorted(List<Use> uses) {
            List<Use> sorted = uses.stream().sorted(ORDER).toList();
            for (int i = 1; i < sorted.size(); i++) {
                if (ORDER.compare(sorted.get(i - 1), sorted.get(i)) == 0) {
                    throw new IllegalArgumentException("two uses of step '" + sorted.get(i).step() + "' of connection '" + sorted.get(i).connection() + "'");
                }
            }
            return sorted;
        }
    }

    /**
     * What a deploy line writes as its flow's row.
     *
     * @param repository the repository the flow was deployed from
     * @param root       the folder of the flow's package in that repository
     * @param commit     the commit, 40 lower-case hex digits
     * @param commitAt   when the commit was made, kept to the microsecond
     * @param subject    the commit's subject, at most {@link #SUBJECT_MAX} characters
     * @param content    the hash of what the flow is made of at the commit, {@code sha256:} and 64 lower-case hex digits
     * @param delivery   the flow's delivery, one of {@link #DELIVERIES}
     * @param uses       every connection the flow uses
     * @param secrets    by name, the kinds each secret the flow uses is taken as
     */
    record Deployed(String repository, String root, String commit, Instant commitAt, String subject, String content, String delivery, List<Use> uses,
                    Map<String, Set<Secret.Kind>> secrets) {
        public Deployed {
            Objects.requireNonNull(repository, "repository");
            Objects.requireNonNull(root, "root");
            checkCommit(commit);
            commitAt = commitAt.truncatedTo(ChronoUnit.MICROS);
            if (subject.length() > SUBJECT_MAX) throw new IllegalArgumentException("a commit's subject has at most " + SUBJECT_MAX + " characters");
            if (!content.matches("sha256:[0-9a-f]{64}")) throw new IllegalArgumentException("a content is sha256: and 64 lower-case hex digits, not " + content);
            if (!DELIVERIES.contains(delivery)) throw new IllegalArgumentException("a delivery is one of " + new java.util.TreeSet<>(DELIVERIES) + ", not " + delivery);
            uses = Use.sorted(uses);
            secrets = copySecrets(secrets);
        }
    }

    /**
     * One line of a write: a flow's row as {@code deployed} gives it, or, when that is empty, the flow's absence.
     *
     * @param flow     the flow, {@code <package>/<flow>}
     * @param deployed the row the flow takes; empty: the flow is removed
     * @param expect   what the request expected to replace: the record's commit, {@code none} or {@code any}
     * @param replaces the commit of the row the request read for the flow; empty when it read none
     * @param author   the author of the line's commit; empty for a removal
     */
    record Line(String flow, Optional<Deployed> deployed, String expect, Optional<String> replaces, Optional<String> author) {
        public Line {
            checkFlow(flow);
            Objects.requireNonNull(deployed, "deployed");
            Objects.requireNonNull(expect, "expect");
            Objects.requireNonNull(replaces, "replaces");
            Objects.requireNonNull(author, "author");
        }

        /** A line that writes {@code flow}'s row. */
        public static Line deploy(String flow, Deployed deployed, String expect, Optional<String> replaces, String author) {
            return new Line(flow, Optional.of(deployed), expect, replaces, Optional.of(author));
        }

        /** A line that removes {@code flow}. */
        public static Line remove(String flow, String expect, Optional<String> replaces) {
            return new Line(flow, Optional.empty(), expect, replaces, Optional.empty());
        }

        /** Whether the line brings a row that runs its flow at-least-once. */
        boolean bringsAtLeastOnce() {
            return deployed.isPresent() && deployed.get().delivery().equals(AT_LEAST_ONCE);
        }
    }

    /**
     * A running flow's row.
     *
     * @param flow       the flow, {@code <package>/<flow>}
     * @param deployed   what its last line wrote
     * @param written    the generation of its last line
     * @param deployedAt when its last line was written, by the store's clock, to the microsecond
     * @param deployedBy who wrote its last line, by the actor's name
     */
    record Flow(String flow, Deployed deployed, long written, Instant deployedAt, String deployedBy) {
        public Flow {
            Objects.requireNonNull(flow, "flow");
            Objects.requireNonNull(deployed, "deployed");
            Objects.requireNonNull(deployedAt, "deployedAt");
            Objects.requireNonNull(deployedBy, "deployedBy");
        }
    }

    /**
     * The mark of a flow that only drains: a copy of the at-least-once row it ran under when a write removed it or gave it another
     * delivery, with that row's uses.
     *
     * @param flow       the flow, {@code <package>/<flow>}
     * @param repository the copied row's repository
     * @param root       the copied row's root
     * @param commit     the copied row's commit
     * @param content    the copied row's content
     * @param marked     the generation of the write that made the mark
     * @param markedAt   when that write ran, by the store's clock, to the microsecond
     * @param uses       the copied row's connection uses
     * @param secrets    the copied row's secret uses
     */
    record Mark(String flow, String repository, String root, String commit, String content, long marked, Instant markedAt, List<Use> uses,
                Map<String, Set<Secret.Kind>> secrets) {
        public Mark {
            Objects.requireNonNull(flow, "flow");
            Objects.requireNonNull(repository, "repository");
            Objects.requireNonNull(root, "root");
            Objects.requireNonNull(commit, "commit");
            Objects.requireNonNull(content, "content");
            Objects.requireNonNull(markedAt, "markedAt");
            uses = Use.sorted(uses);
            secrets = copySecrets(secrets);
        }
    }

    /**
     * The record as one transaction read it.
     *
     * @param generation how many writes of the record the pool committed
     * @param flows      every running flow's row, by flow
     * @param marks      every mark, by flow
     */
    record Record(long generation, SortedMap<String, Flow> flows, SortedMap<String, Mark> marks) {
        public Record {
            flows = Collections.unmodifiableSortedMap(new TreeMap<>(flows));
            marks = Collections.unmodifiableSortedMap(new TreeMap<>(marks));
        }
    }

    /**
     * When a flow ran here: its first deploy line and its last.
     *
     * @param firstAt when the first deploy line of the flow was written
     * @param lastAt  when the last was
     */
    record Span(Instant firstAt, Instant lastAt) {
        public Span {
            Objects.requireNonNull(firstAt, "firstAt");
            Objects.requireNonNull(lastAt, "lastAt");
        }
    }

    /**
     * What the pool remembers of the flows it was asked about.
     *
     * @param since empty while the pool remembers every flow ever deployed here; once it forgot some, the latest {@code lastAt}
     *              of a forgotten flow: it remembers every flow whose last deploy line came later
     * @param flows each flow asked about that the pool remembers, by flow
     */
    record Ran(Optional<Instant> since, SortedMap<String, Span> flows) {
        public Ran {
            Objects.requireNonNull(since, "since");
            flows = Collections.unmodifiableSortedMap(new TreeMap<>(flows));
        }
    }

    /** Whether a node runs a part. */
    enum State { RUNNING, FAILED }

    /**
     * One part a node reports: a flow it runs, or a drain.
     *
     * @param flow    the flow, {@code <package>/<flow>}
     * @param part    the flow itself or its drain
     * @param commit  the commit of the build the node runs; empty when it runs none
     * @param written the generation the node applied for the part: the row's {@code written}, or the mark's {@code marked}
     * @param state   whether it runs
     * @param reason  why it does not run as recorded, at most {@link #REASON_MAX} characters
     */
    record NodeFlow(String flow, Part part, Optional<String> commit, long written, State state, Optional<String> reason) {
        public NodeFlow {
            checkFlow(flow);
            Objects.requireNonNull(part, "part");
            commit.ifPresent(FlowRecordStore::checkCommit);
            Objects.requireNonNull(state, "state");
            if (reason.isPresent() && reason.get().length() > REASON_MAX) throw new IllegalArgumentException("a reason has at most " + REASON_MAX + " characters");
        }
    }

    /**
     * What a live node reported of one flow.
     *
     * @param reportedAt when the node wrote its rows for its current epoch; empty when it has written none: its rows are not known
     * @param rows       its rows of the flow, by part
     */
    record NodeReport(Optional<Instant> reportedAt, List<NodeFlow> rows) {
        public NodeReport {
            Objects.requireNonNull(reportedAt, "reportedAt");
            rows = rows.stream().sorted(Comparator.comparing(NodeFlow::part)).toList();
        }
    }

    /** The pool's generation. */
    Future<Long> generation();

    /** The generation, every row with its uses and every mark with its uses, read in one transaction. */
    Future<Record> read();

    /** What the pool remembers of {@code flows}, at most {@link #RAN_ASKED_MAX} of them, read in one transaction. */
    Future<Ran> ran(Collection<String> flows);

    /**
     * Takes the pool's lock without waiting: empty when another holder has it. The lock is held until {@link PoolLock#close}, or
     * until the store loses it (on Postgres: its connection closed); then every write through it fails.
     */
    Future<Optional<PoolLock>> lock();

    /**
     * Replaces the rows of what {@code node} runs with {@code rows} and writes that they are complete for {@code epoch}, in one
     * transaction, and only while the node's membership carries {@code epoch} with a lease nobody released: answers false and
     * writes nothing otherwise. The same transaction deletes the rows and the report of every node whose epoch moved on or whose
     * lease was released. It takes no pool lock and raises no generation.
     *
     * @param node  the node that writes, about itself
     * @param epoch its incarnation
     * @param rows  every part it runs, at most {@link #NODE_ROWS_MAX}, no flow's part twice
     */
    Future<Boolean> writeNode(String node, long epoch, List<NodeFlow> rows);

    /**
     * Every node whose lease holds, by id, with what it reported of {@code flow} for its current epoch, read in one read-only
     * transaction; it fails, naming {@link #NODES_MAX}, when they are more than that. Only listings read it.
     */
    Future<SortedMap<String, NodeReport>> nodes(String flow);

    /** The pool's lock, held: the one way to write the record. */
    interface PoolLock {

        /** The record as read once the lock was taken. */
        Record record();

        /**
         * Writes the final state of every flow {@code lines} name, with one audit row per line, in one transaction that raises the
         * generation by one; answers the new generation. Inside it, in this order:
         * <ol>
         * <li>every flow whose row runs it at-least-once and that a line removes or gives another delivery is marked: its row
         * copied as its mark, {@code marked} the new generation, its uses copied to the drain;</li>
         * <li>every flow a line brings at-least-once that has a mark loses the mark and the drain's uses;</li>
         * <li>each line's row and uses replace the flow's, or the flow's row and uses are deleted; {@code written} of every row
         * written is the new generation, at the commit the row already had too;</li>
         * <li>each flow a line writes is remembered as ran, or its {@code lastAt} moves; a removal remembers nothing. Past
         * {@link #RAN_MAX} the oldest by {@code lastAt} that have no row are forgotten;</li>
         * <li>one audit row per line: the action {@code deploy}, or {@code undeploy} for a removal, the subject
         * {@code artifact/<flow>}, who wrote it as {@code by}, and the detail {@code request}, {@code generation}, {@code commit},
         * {@code author}, {@code expect}, {@code replaces}.</li>
         * </ol>
         * A flow given another delivery than at-least-once keeps its mark beside its row, the uses of the two under two holders.
         * Nothing is written when the generation is not the one this lock read or last wrote, the lock was lost, the pool would
         * hold more than {@link #FLOWS_MAX} flows or {@link #MARKS_MAX} marks, a secret use is refused ({@link SecretUsesRefused}),
         * or an audit row cannot be written.
         *
         * @param request the request's id
         * @param by      who wrote it
         * @param lines   at least one and at most {@link #LINES_MAX} lines, no flow twice
         */
        Future<Long> write(String request, Actor by, List<Line> lines);

        /**
         * Ends the mark of {@code flow} in one transaction that raises the generation by one, and only while no admitted write of the
         * flow is open (its admission lock, taken exclusive without waiting) and no work of the flow is left; answers the new
         * generation, or empty when the mark stays or there is none. The drain's uses go with the mark. It fails, writing nothing,
         * when the generation is not the one this lock read or last wrote, or the lock was lost.
         */
        Future<OptionalLong> endMark(String flow);

        /** Frees the lock; never fails. */
        Future<Void> close();
    }

    /** {@code commit}, when it is 40 lower-case hex digits. */
    static String checkCommit(String commit) {
        if (!commit.matches("[0-9a-f]{40}")) throw new IllegalArgumentException("a commit is 40 lower-case hex digits, not " + commit);
        return commit;
    }

    /** {@code flow}, when it is {@code <package>/<flow>}. */
    static String checkFlow(String flow) {
        if (!flow.matches("[^/\\s]+/[^/\\s]+")) throw new IllegalArgumentException("a flow is <package>/<flow>, not " + flow);
        return flow;
    }

    /** {@code secrets} as an unmodifiable copy whose kinds are unmodifiable copies too. */
    static Map<String, Set<Secret.Kind>> copySecrets(Map<String, Set<Secret.Kind>> secrets) {
        Map<String, Set<Secret.Kind>> copy = new TreeMap<>();
        secrets.forEach((name, kinds) -> copy.put(name, Set.copyOf(kinds)));
        return Collections.unmodifiableMap(copy);
    }
}
