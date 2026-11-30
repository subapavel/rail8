package dev.rail8.runtime.deploy;

import dev.rail8.core.audit.Actor;
import dev.rail8.core.node.InMemoryMembership;
import dev.rail8.runtime.queue.NotAdmittedException;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;

/**
 * The {@link FlowRecordStore} of a pool without Postgres (dev, tests): lost with the process. Whatever shares one such store is one
 * pool: its record, its generation and its lock. Its work is what {@code work} answers, asked for one flow at a time: the seam
 * through which a mark's end asks whether work of the flow is left. An admitted write stays open from {@link #admit} until the
 * caller ends it ({@link Admitted#end}); a mark's end waits for no such write and ends nothing while one is open. Its audit rows
 * are kept in memory ({@link #audited}), each first offered to {@code auditable}: a row it refuses fails the write it belongs to.
 * What each node runs is checked against an {@link InMemoryMembership}, as the Postgres store checks it against {@code nodes}.
 */
public final class InMemoryFlowRecordStore implements FlowRecordStore {

    /**
     * One audit row of a write, as the store wrote it.
     *
     * @param at      when, by the store's clock, to the microsecond
     * @param actor   who wrote it, by name
     * @param action  {@code deploy}, or {@code undeploy} for a removal
     * @param subject {@code artifact/<flow>}
     * @param detail  the request's id, the generation it writes, the commit, its author, what the request expected and what it replaces
     */
    public record Audited(Instant at, String actor, String action, String subject, JsonObject detail) {}

    private final Clock clock;
    private final InMemoryMembership membership;
    private final Predicate<String> work;
    private final Predicate<Audited> auditable;
    private final long ranMax;

    // Everything below is guarded by this.
    private long generation;
    private Held holder;
    private final SortedMap<String, Flow> flows = new TreeMap<>();
    private final SortedMap<String, Mark> marks = new TreeMap<>();
    private final Map<String, Span> ran = new HashMap<>();
    private Instant ranSince;
    /** How many open admitted writes hold each flow's admission. */
    private final Map<String, Integer> admitted = new HashMap<>();
    /** Each node's last pass: the epoch it wrote under, when, and its rows. */
    private final Map<String, Pass> passes = new TreeMap<>();
    private final List<Audited> audited = new CopyOnWriteArrayList<>();

    private record Pass(long epoch, Instant at, List<NodeFlow> rows) {}

    /**
     * A store on {@code clock} whose nodes are checked against {@code membership}, whose mark's end asks {@code work} whether work
     * of a flow is left, which writes every audit row and remembers at most {@link #RAN_MAX} flows.
     */
    public InMemoryFlowRecordStore(Clock clock, InMemoryMembership membership, Predicate<String> work) {
        this(clock, membership, work, row -> true, RAN_MAX);
    }

    /** As the constructor above, writing only the audit rows {@code auditable} takes, and remembering at most {@code ranMax} flows. */
    public InMemoryFlowRecordStore(Clock clock, InMemoryMembership membership, Predicate<String> work, Predicate<Audited> auditable, long ranMax) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.membership = Objects.requireNonNull(membership, "membership");
        this.work = Objects.requireNonNull(work, "work");
        this.auditable = Objects.requireNonNull(auditable, "auditable");
        if (ranMax < 1) throw new IllegalArgumentException("the store remembers at least one flow");
        this.ranMax = ranMax;
    }

    /** A write of messages admitted by {@link #admit}: open, holding its flows' admission, until it ends. */
    public final class Admitted {
        private final List<String> flows;
        private boolean ended;

        private Admitted(List<String> flows) {
            this.flows = flows;
        }

        /** The write ended, committed or not: its flows' admission is no longer held by it. Ending it again does nothing. */
        public void end() {
            synchronized (InMemoryFlowRecordStore.this) {
                if (ended) return;
                ended = true;
                flows.forEach(f -> admitted.computeIfPresent(f, (k, n) -> n == 1 ? null : n - 1));
            }
        }
    }

    /**
     * Admits a write of messages of {@code flows}: each flow's admission is held until the answer ends, and the write fails with
     * {@link NotAdmittedException}, holding nothing, when a flow has neither a row that runs it at-least-once nor a mark.
     */
    public synchronized Future<Admitted> admit(Collection<String> flows) {
        TreeSet<String> refused = new TreeSet<>();
        for (String f : flows) {
            Flow row = this.flows.get(f);
            if (!(row != null && row.deployed().delivery().equals(AT_LEAST_ONCE)) && !marks.containsKey(f)) refused.add(f);
        }
        if (!refused.isEmpty()) return Future.failedFuture(new NotAdmittedException(List.copyOf(refused)));
        List<String> held = List.copyOf(new TreeSet<>(flows));
        held.forEach(f -> admitted.merge(f, 1, Integer::sum));
        return Future.succeededFuture(new Admitted(held));
    }

    /** The audit rows written so far, oldest first. */
    public List<Audited> audited() {
        return List.copyOf(audited);
    }

    /** Raises the generation by one, as a writer outside this store's lock does: a lock taken before writes nothing after it. */
    synchronized void raiseGeneration() {
        generation++;
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    @Override
    public synchronized Future<Long> generation() {
        return Future.succeededFuture(generation);
    }

    @Override
    public synchronized Future<Record> read() {
        return Future.succeededFuture(record());
    }

    private Record record() {
        return new Record(generation, flows, marks);
    }

    @Override
    public synchronized Future<Ran> ran(Collection<String> asked) {
        if (asked.size() > RAN_ASKED_MAX) return Future.failedFuture(new IllegalArgumentException("at most " + RAN_ASKED_MAX + " flows are asked about at once"));
        SortedMap<String, Span> known = new TreeMap<>();
        for (String f : asked) {
            Span s = ran.get(f);
            if (s != null) known.put(f, s);
        }
        return Future.succeededFuture(new Ran(Optional.ofNullable(ranSince), known));
    }

    @Override
    public synchronized Future<Optional<PoolLock>> lock() {
        if (holder != null) return Future.succeededFuture(Optional.empty());
        holder = new Held(record());
        return Future.succeededFuture(Optional.of(holder));
    }

    @Override
    public synchronized Future<Boolean> writeNode(String node, long epoch, List<NodeFlow> rows) {
        try {
            FlowRecordRules.checkPass(rows);
        } catch (IllegalArgumentException refused) {
            return Future.failedFuture(refused);
        }
        if (!(membership.live(node) && membership.epoch(node) == epoch)) return Future.succeededFuture(false);
        passes.entrySet().removeIf(e -> !membership.live(e.getKey()) || membership.epoch(e.getKey()) != e.getValue().epoch());
        passes.put(node, new Pass(epoch, now(), List.copyOf(rows)));
        return Future.succeededFuture(true);
    }

    @Override
    public synchronized Future<SortedMap<String, NodeReport>> nodes(String flow) {
        SortedMap<String, Long> live = membership.leased();
        if (live.size() > NODES_MAX) return Future.failedFuture(new IllegalStateException("the pool has more than " + NODES_MAX + " live nodes, the most one read takes"));
        SortedMap<String, NodeReport> reports = new TreeMap<>();
        live.forEach((node, epoch) -> {
            Pass p = passes.get(node);
            if (p == null || p.epoch() != epoch) {
                reports.put(node, new NodeReport(Optional.empty(), List.of()));
            } else {
                reports.put(node, new NodeReport(Optional.of(p.at()), p.rows().stream().filter(r -> r.flow().equals(flow)).toList()));
            }
        });
        return Future.succeededFuture(reports);
    }

    /** The lock as one holder holds it: its writes fail once it is closed. */
    private final class Held implements PoolLock {
        private final Record read;
        /** The generation the next write raises: the one read, then the one the last write committed. */
        private long expected;

        Held(Record read) {
            this.read = read;
            this.expected = read.generation();
        }

        @Override
        public Record record() {
            return read;
        }

        /** Fails when this lock no longer holds the pool, or the generation is not the one it expects. */
        private void checkHeld() {
            if (holder != this) throw new IllegalStateException("the pool's lock is no longer held");
            if (generation != expected) throw new IllegalStateException("the pool's generation is no longer " + expected);
        }

        @Override
        public Future<Long> write(String request, Actor by, List<Line> lines) {
            synchronized (InMemoryFlowRecordStore.this) {
                try {
                    FlowRecordRules.checkLines(lines);
                    checkHeld();
                    return Future.succeededFuture(apply(request, by, lines));
                } catch (RuntimeException refused) {
                    return Future.failedFuture(refused);
                }
            }
        }

        /** The write, on copies that replace the store's state only once every check passed. */
        private long apply(String request, Actor by, List<Line> lines) {
            long next = expected + 1;
            Instant now = now();
            SortedMap<String, Flow> newFlows = new TreeMap<>(flows);
            SortedMap<String, Mark> newMarks = new TreeMap<>(marks);
            for (Line l : lines) {   // a row that runs at-least-once and that the line removes or gives another delivery is marked
                Flow row = flows.get(l.flow());
                if (row != null && row.deployed().delivery().equals(AT_LEAST_ONCE) && !l.bringsAtLeastOnce()) {
                    Deployed d = row.deployed();
                    if (newMarks.containsKey(l.flow())) throw new IllegalStateException("flow " + l.flow() + " runs at-least-once and has a mark");
                    newMarks.put(l.flow(), new Mark(l.flow(), d.repository(), d.root(), d.commit(), d.content(), next, now, d.uses(), d.secrets()));
                }
            }
            for (Line l : lines) {   // a flow brought back at-least-once drains no more
                if (l.bringsAtLeastOnce()) newMarks.remove(l.flow());
            }
            for (Line l : lines) {
                if (l.deployed().isPresent()) newFlows.put(l.flow(), new Flow(l.flow(), l.deployed().get(), next, now, by.name()));
                else newFlows.remove(l.flow());
            }
            if (newFlows.size() > FLOWS_MAX) throw new IllegalStateException("the pool would hold " + newFlows.size() + " flows, more than " + FLOWS_MAX);
            if (newMarks.size() > MARKS_MAX) throw new IllegalStateException("the pool would hold " + newMarks.size() + " marks, more than " + MARKS_MAX);
            List<Audited> rows = lines.stream().map(l -> new Audited(now, by.name(), l.deployed().isPresent() ? "deploy" : "undeploy", "artifact/" + l.flow(),
                    FlowRecordRules.detail(request, next, l))).toList();
            for (Audited row : rows) {
                if (!auditable.test(row)) throw new IllegalStateException("the audit row of " + row.subject() + " cannot be written");
            }
            Map<String, Span> newRan = new HashMap<>(ran);
            for (Line l : lines) {
                if (l.deployed().isPresent()) newRan.merge(l.flow(), new Span(now, now), (was, line) -> new Span(was.firstAt(), now));
            }
            Instant since = forget(newRan, newFlows.keySet());

            flows.clear();
            flows.putAll(newFlows);
            marks.clear();
            marks.putAll(newMarks);
            ran.clear();
            ran.putAll(newRan);
            ranSince = since;
            audited.addAll(rows);
            generation = next;
            expected = next;
            return next;
        }

        /**
         * Forgets from {@code remembered} the oldest flows by {@code lastAt}, then by id, that have no row, until it holds at most the
         * most it remembers; answers the latest {@code lastAt} forgotten so far.
         */
        private Instant forget(Map<String, Span> remembered, Set<String> running) {
            Instant since = ranSince;
            int over = (int) Math.max(0, remembered.size() - ranMax);
            if (over == 0) return since;
            List<Map.Entry<String, Span>> doomed = remembered.entrySet().stream().filter(e -> !running.contains(e.getKey()))
                    .sorted(Comparator.comparing((Map.Entry<String, Span> e) -> e.getValue().lastAt()).thenComparing(Map.Entry::getKey)).limit(over).toList();
            for (Map.Entry<String, Span> e : doomed) {
                remembered.remove(e.getKey());
                if (since == null || e.getValue().lastAt().isAfter(since)) since = e.getValue().lastAt();
            }
            return since;
        }

        @Override
        public Future<OptionalLong> endMark(String flow) {
            synchronized (InMemoryFlowRecordStore.this) {
                try {
                    checkHeld();
                } catch (IllegalStateException refused) {
                    return Future.failedFuture(refused);
                }
                if (admitted.containsKey(flow) || !marks.containsKey(flow) || work.test(flow)) return Future.succeededFuture(OptionalLong.empty());
                marks.remove(flow);
                generation = ++expected;
                return Future.succeededFuture(OptionalLong.of(generation));
            }
        }

        @Override
        public Future<Void> close() {
            synchronized (InMemoryFlowRecordStore.this) {
                if (holder == this) holder = null;
            }
            return Future.succeededFuture();
        }
    }
}
