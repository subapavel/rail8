package dev.rail8.core.node;

import dev.rail8.api.adapter.Mode;
import io.vertx.core.Future;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * In-memory {@link Inputs} with the rules of the Postgres one, kept beside an {@link InMemoryMembership}'s rows, on its clock
 * and under its lock: each call is one atomic step, and the membership's join stamps the old incarnation's holdings in the same
 * step. Its tokens count up from 1 and are never given twice. Single process only; for tests.
 *
 * @since 0.1
 */
public final class InMemoryInputs implements Inputs {

    /**
     * One place's row: free while {@code holder} is null, else held by its {@code holder}'s incarnation {@code epoch} under
     * {@code token}, granted by that incarnation's call {@code attempt}, with the holder's fence at its longest; {@code handoff}
     * the wait the next grant answers (zero after a voluntary release); {@code freeAfter} null or the instant before which
     * nothing is granted.
     */
    private record Row(String flow, String revision, Mode mode, boolean gone, String holder, long epoch, long token, long attempt,
                       Duration fence, Duration handoff, Instant freeAfter, Rounds rounds) {
        Row deployed(String flow, String revision, Mode mode) {
            return new Row(flow, revision, mode, false, holder, epoch, token, attempt, fence, handoff, freeAfter, rounds);
        }

        Row undeployed() {
            return new Row(flow, revision, mode, true, holder, epoch, token, attempt, fence, handoff, freeAfter, rounds);
        }

        Row held(String node, long epoch, long token, long attempt, Duration fence, Duration handoff) {
            return new Row(flow, revision, mode, false, node, epoch, token, attempt, fence, handoff, freeAfter, rounds);
        }

        /** Free, the next grant waiting {@code handoff}, and for none before {@code after} (null: none). */
        Row free(Duration handoff, Instant after) {
            return new Row(flow, revision, mode, gone, null, 0, 0, 0, null, handoff, after, rounds);
        }

        /** Free after a holding that ran no round: a run now its grant consumed is pending again. */
        Row unused(Duration handoff, Instant after) {
            rounds.runNow |= rounds.roundRunNow;
            rounds.roundRunNow = false;
            return free(handoff, after);
        }

        /** The wait a grant answers now: the old holder's fence after a forced handoff, at least what an earlier one left. */
        Duration forced() {
            return holder == null ? handoff : later(handoff, fence);
        }
    }

    /**
     * The schedule of a row's rounds, kept across its deploys, mode changes and holdings; guarded by the membership: {@code text}
     * its canonical text or null, {@code plan} raised by a changed schedule or a pause, {@code lastSlot} the last regular slot
     * consumed, {@code nextAt} when the next round is due, {@code roundRunNow} whether the current holding's grant consumed a run now.
     */
    private static final class Rounds {
        Schedule schedule;
        String text;
        long plan;
        Instant lastSlot;
        Instant nextAt;
        boolean runNow;
        boolean paused;
        Instant startedAt;
        boolean roundRunNow;
        int failures;
    }

    private final InMemoryMembership members;
    private final Map<String, Row> rows = new TreeMap<>();   // guarded by members: by place, the order a grant takes them in
    private long tokens;                                       // guarded by members: the last token given

    InMemoryInputs(InMemoryMembership members) {
        this.members = members;
    }

    /**
     * What a deploy writes for an exclusive place: the row made, or its flow, revision and mode replaced and its gone mark
     * cleared; a holding it carries stays as it is. A row in {@link Mode#ROUNDS} needs a schedule: {@link #put(Placed)}, so
     * this refuses that mode.
     */
    public void put(String place, String flow, String revision, Mode mode) {
        put(new Placed(place, flow, revision, mode, null));
    }

    /**
     * What a deploy writes for an exclusive place: the row made, or its flow, revision, mode and schedule replaced and its gone
     * mark cleared; a holding it carries stays as it is. A schedule that differs from the row's raises the plan and starts again
     * from the store's clock: the last slot is the schedule's {@link Schedule#anchor} and the next round is due at the slot after
     * it. A pause and a pending run now are kept; a place not in rounds is not paused.
     */
    public void put(Placed input) {
        synchronized (members) {
            put(input, false);
        }
    }

    /**
     * What a deploy of a package writes: every row whose flow starts with {@code prefix}, not gone, and whose place is not among
     * {@code inputs} is gone and no longer paused, and each of {@code inputs} is {@linkplain #put(Placed) put}; a pause of a gone
     * row moves to the row its flow now has.
     */
    public void deploy(String prefix, List<Placed> inputs) {
        Objects.requireNonNull(prefix, "prefix");
        synchronized (members) {
            Set<String> kept = new java.util.HashSet<>();
            for (Placed i : inputs) kept.add(i.place());
            Map<String, Boolean> pausedByFlow = new java.util.HashMap<>();
            rows.replaceAll((place, r) -> {
                if (!r.flow().startsWith(prefix) || r.gone() || kept.contains(place)) return r;
                pausedByFlow.merge(r.flow(), r.rounds().paused, Boolean::logicalOr);
                r.rounds().paused = false;
                return r.undeployed();
            });
            for (Placed i : inputs) put(i, pausedByFlow.getOrDefault(i.flow(), false));
        }
    }

    /** What an operator's run now writes: a run now of {@code place} is pending. */
    public void runNow(String place) {
        synchronized (members) {
            Row r = rows.get(place);
            if (r != null) r.rounds().runNow = true;
        }
    }

    /** What an operator's pause writes: {@code place} is paused and its plan raised. */
    public void pause(String place) {
        synchronized (members) {
            Row r = rows.get(place);
            if (r != null) {
                r.rounds().paused = true;
                r.rounds().plan++;
            }
        }
    }

    private void put(Placed input, boolean paused) {
        Row old = rows.get(input.place());
        Rounds rounds = old == null ? new Rounds() : old.rounds();
        String text = input.schedule() == null ? null : input.schedule().canonical();
        if (!Objects.equals(text, rounds.text)) {
            if (old != null) rounds.plan++;
            rounds.schedule = input.schedule();
            rounds.text = text;
            rounds.lastSlot = text == null ? null : input.schedule().anchor(members.now());
            rounds.nextAt = text == null ? null : input.schedule().next(rounds.lastSlot);
        }
        rounds.paused = input.mode() == Mode.ROUNDS && (rounds.paused || paused);
        rows.put(input.place(), old == null ? new Row(input.flow(), input.revision(), input.mode(), false, null, 0, 0, 0, null, Duration.ZERO, null, rounds)
                : old.deployed(input.flow(), input.revision(), input.mode()));
    }

    /**
     * What an undeploy writes: no deployed flow uses {@code place} any more, it is never granted, and its pause ends; its holding
     * stays.
     */
    public void gone(String place) {
        synchronized (members) {
            Row r = rows.get(place);
            if (r == null) return;
            r.rounds().paused = false;
            rows.put(place, r.undeployed());
        }
    }

    /** Whether {@code place} has a row, gone or not. */
    public boolean has(String place) {
        synchronized (members) {
            return rows.containsKey(Objects.requireNonNull(place, "place"));
        }
    }

    /** Makes the row of {@code input}'s place, as {@link #put(Placed)} does, only when it has none; answers whether it made one. */
    public boolean putIfAbsent(Placed input) {
        synchronized (members) {
            if (rows.containsKey(input.place())) return false;
            put(input, false);
            return true;
        }
    }

    /** The flows starting with {@code prefix} whose input is in use and paused, sorted. */
    public List<String> paused(String prefix) {
        synchronized (members) {
            return rows.values().stream().filter(r -> r.flow().startsWith(prefix) && !r.gone() && r.rounds().paused).map(Row::flow).sorted().distinct().toList();
        }
    }

    /** Deletes the row of {@code place} when it is gone, free, and its {@code freeAfter} is null or past; answers whether it did. */
    public boolean delete(String place) {
        synchronized (members) {
            Row r = rows.get(place);
            if (r == null || !r.gone() || r.holder() != null || (r.freeAfter() != null && r.freeAfter().isAfter(members.now()))) return false;
            rows.remove(place);
            return true;
        }
    }

    @Override public Future<Tick> tick(String node, long epoch, long attempt, Duration fence, List<Claim> claims, Set<Long> adopted) {
        Objects.requireNonNull(node, "node");
        Objects.requireNonNull(fence, "fence");
        Set<Long> used = Set.copyOf(adopted);
        synchronized (members) {
            List<Holding> released = new ArrayList<>();
            rows.replaceAll((place, r) -> {
                if (!node.equals(r.holder()) || r.epoch() != epoch || r.attempt() >= attempt || used.contains(r.token())) return r;
                released.add(new Holding(place, r.token()));
                return r.unused(r.handoff(), r.freeAfter());   // never used: the wait it was granted with carries over
            });
            Instant now = members.now();
            Map<String, Claim> wanted = new TreeMap<>();
            for (Claim c : claims) wanted.putIfAbsent(c.place(), c);
            List<Grant> granted = new ArrayList<>();
            if (members.holds(node, epoch)) {
                wanted.forEach((place, c) -> {
                    Row r = rows.get(place);
                    if (r == null || r.gone() || r.mode() != c.mode() || !r.revision().equals(c.revision())) return;
                    if (r.holder() != null && members.holds(r.holder(), r.epoch())) return;   // held by a live incarnation, lease run out or not
                    if (r.freeAfter() != null && r.freeAfter().isAfter(now)) return;
                    Rounds rr = r.rounds();
                    if (c.mode() == Mode.ROUNDS && !(rr.runNow || (!rr.paused && rr.nextAt != null && !rr.nextAt.isAfter(now)))) return;
                    long token = ++tokens;
                    Duration wait = r.forced();
                    rows.put(place, r.held(node, epoch, token, attempt, fence, wait));
                    Round round = null;
                    if (c.mode() == Mode.ROUNDS) {
                        rr.startedAt = now;
                        rr.roundRunNow = rr.runNow;
                        rr.runNow = false;
                        round = Round.of(rr.plan, rr.schedule, rr.lastSlot, now, rr.paused, rr.roundRunNow);
                    }
                    granted.add(new Grant(new Holding(place, token), wait, round));
                });
            }
            List<Due> due = new ArrayList<>();
            wanted.forEach((place, c) -> {
                Row r = rows.get(place);
                if (c.mode() != Mode.ROUNDS || granted.stream().anyMatch(g -> g.holding().place().equals(place))) return;
                if (r == null || r.gone() || r.mode() != Mode.ROUNDS || !r.revision().equals(c.revision())) return;
                due.add(due(place, r.rounds(), now));
            });
            return Future.succeededFuture(new Tick(released, granted, due));
        }
    }

    @Override public Future<Boolean> release(String node, long epoch, Holding holding) {
        synchronized (members) {
            Row r = rows.get(holding.place());
            if (r == null || !node.equals(r.holder()) || r.epoch() != epoch || r.token() != holding.token()) return Future.succeededFuture(false);
            rows.put(holding.place(), r.unused(Duration.ZERO, r.freeAfter()));
            return Future.succeededFuture(true);
        }
    }

    @Override public Future<Optional<Due>> release(String node, long epoch, Holding holding, Round round, Result result) {
        synchronized (members) {
            Row r = rows.get(holding.place());
            if (r == null || !node.equals(r.holder()) || r.epoch() != epoch || r.token() != holding.token()) return Future.succeededFuture(Optional.empty());
            Rounds rr = r.rounds();
            Instant now = members.now();
            rr.failures = result.outcome() == Outcome.FAILED ? rr.failures + 1 : 0;
            if (rr.plan == round.plan()) {
                Instant next = round.nextSlot();
                Instant earlier = switch (result.outcome()) {
                    case DONE -> next;
                    case CUT -> now;
                    case FAILED -> now.plus(Inputs.retryAfter(rr.failures));
                };
                rr.lastSlot = round.consumed();
                rr.nextAt = earlier.isBefore(next) ? earlier : next;
            }
            rr.roundRunNow = false;
            rows.put(holding.place(), r.free(Duration.ZERO, r.freeAfter()));
            return Future.succeededFuture(Optional.of(due(holding.place(), rr, now)));
        }
    }

    /** When the next round of {@code place} is due, read at {@code now}. */
    private static Due due(String place, Rounds rr, Instant now) {
        Duration wait = rr.runNow || rr.nextAt == null || !rr.nextAt.isAfter(now) ? Duration.ZERO : Duration.between(now, rr.nextAt);
        return new Due(place, wait, rr.paused, rr.runNow);
    }

    @Override public Future<Optional<Duration>> barrier(String flow, String revision, @Nullable String place) {
        Objects.requireNonNull(flow, "flow");
        Objects.requireNonNull(revision, "revision");
        synchronized (members) {
            if (place != null) {
                Row mine = rows.get(place);
                if (mine == null || mine.gone() || !mine.flow().equals(flow) || !mine.revision().equals(revision)) return Future.succeededFuture(Optional.empty());
            }
            Duration wait = Duration.ZERO;
            for (Row r : rows.values()) {
                if (!r.flow().equals(flow) || r.revision().equals(revision)) continue;
                if (!r.gone() || (r.holder() != null && members.holds(r.holder(), r.epoch()))) return Future.succeededFuture(Optional.empty());
                wait = later(wait, r.forced());
            }
            return Future.succeededFuture(Optional.of(wait));
        }
    }

    /**
     * The membership's join of {@code node}: every holding of its earlier incarnations is freed, no grant before {@code oldLeaseEnd},
     * and the next grant waits for the old holder's fence: a forced handoff. A run now a round's grant consumed is pending again.
     */
    void stamp(String node, Instant oldLeaseEnd) {
        synchronized (members) {
            rows.replaceAll((place, r) -> node.equals(r.holder()) ? r.unused(r.forced(), oldLeaseEnd) : r);
        }
    }

    private static Duration later(Duration a, Duration b) {
        return a.compareTo(b) >= 0 ? a : b;
    }
}
