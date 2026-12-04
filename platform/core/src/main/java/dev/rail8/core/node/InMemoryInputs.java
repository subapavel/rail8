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
                       Duration fence, Duration handoff, Instant freeAfter) {
        Row deployed(String flow, String revision, Mode mode) {
            return new Row(flow, revision, mode, false, holder, epoch, token, attempt, fence, handoff, freeAfter);
        }

        Row undeployed() {
            return new Row(flow, revision, mode, true, holder, epoch, token, attempt, fence, handoff, freeAfter);
        }

        Row held(String node, long epoch, long token, long attempt, Duration fence, Duration handoff) {
            return new Row(flow, revision, mode, false, node, epoch, token, attempt, fence, handoff, freeAfter);
        }

        /** Free, the next grant waiting {@code handoff}, and for none before {@code after} (null: none). */
        Row free(Duration handoff, Instant after) {
            return new Row(flow, revision, mode, gone, null, 0, 0, 0, null, handoff, after);
        }

        /** The wait a grant answers now: the old holder's fence after a forced handoff, at least what an earlier one left. */
        Duration forced() {
            return holder == null ? handoff : later(handoff, fence);
        }
    }

    private final InMemoryMembership members;
    private final Map<String, Row> rows = new TreeMap<>();   // guarded by members: by place, the order a grant takes them in
    private long tokens;                                       // guarded by members: the last token given

    InMemoryInputs(InMemoryMembership members) {
        this.members = members;
    }

    /**
     * What a deploy writes for an exclusive place: the row made, or its flow, revision and mode replaced and its gone mark
     * cleared; a holding it carries stays as it is.
     */
    public void put(String place, String flow, String revision, Mode mode) {
        Objects.requireNonNull(place, "place");
        Objects.requireNonNull(flow, "flow");
        Objects.requireNonNull(revision, "revision");
        if (Objects.requireNonNull(mode, "mode") == Mode.LISTENS) throw new IllegalArgumentException("a listening input is not exclusive: " + place);
        synchronized (members) {
            Row old = rows.get(place);
            rows.put(place, old == null ? new Row(flow, revision, mode, false, null, 0, 0, 0, null, Duration.ZERO, null)
                    : old.deployed(flow, revision, mode));
        }
    }

    /** What an undeploy writes: no deployed flow uses {@code place} any more, and it is never granted; its holding stays. */
    public void gone(String place) {
        synchronized (members) {
            Row r = rows.get(place);
            if (r != null) rows.put(place, r.undeployed());
        }
    }

    /**
     * What a deploy of a package writes for the rows it does not name: every row whose flow starts with {@code prefix} and
     * whose place is not among {@code kept} is gone; its holding stays.
     */
    public void goneUnless(String prefix, Set<String> kept) {
        Objects.requireNonNull(prefix, "prefix");
        synchronized (members) {
            rows.replaceAll((place, r) -> r.flow().startsWith(prefix) && !kept.contains(place) ? r.undeployed() : r);
        }
    }

    /** Whether {@code place} has a row, gone or not. */
    public boolean has(String place) {
        synchronized (members) {
            return rows.containsKey(Objects.requireNonNull(place, "place"));
        }
    }

    /** Makes the row of {@code place}, as {@link #put} does, only when it has none; answers whether it made one. */
    public boolean putIfAbsent(String place, String flow, String revision, Mode mode) {
        synchronized (members) {
            if (rows.containsKey(Objects.requireNonNull(place, "place"))) return false;
            put(place, flow, revision, mode);
            return true;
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
                return r.free(r.handoff(), r.freeAfter());   // never used: the wait it was granted with carries over
            });
            List<Grant> granted = new ArrayList<>();
            if (members.holds(node, epoch)) {
                Instant now = members.now();
                Map<String, String> wanted = new TreeMap<>();
                for (Claim c : claims) wanted.putIfAbsent(c.place(), c.revision());
                wanted.forEach((place, revision) -> {
                    Row r = rows.get(place);
                    if (r == null || r.gone() || r.mode() != Mode.CONNECTION || !r.revision().equals(revision)) return;
                    if (r.holder() != null && members.holds(r.holder(), r.epoch())) return;   // held by a live incarnation, lease run out or not
                    if (r.freeAfter() != null && r.freeAfter().isAfter(now)) return;
                    long token = ++tokens;
                    Duration wait = r.forced();
                    rows.put(place, r.held(node, epoch, token, attempt, fence, wait));
                    granted.add(new Grant(new Holding(place, token), wait));
                });
            }
            return Future.succeededFuture(new Tick(released, granted));
        }
    }

    @Override public Future<Boolean> release(String node, long epoch, Holding holding) {
        synchronized (members) {
            Row r = rows.get(holding.place());
            if (r == null || !node.equals(r.holder()) || r.epoch() != epoch || r.token() != holding.token()) return Future.succeededFuture(false);
            rows.put(holding.place(), r.free(Duration.ZERO, r.freeAfter()));
            return Future.succeededFuture(true);
        }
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
     * and the next grant waits for the old holder's fence: a forced handoff.
     */
    void stamp(String node, Instant oldLeaseEnd) {
        synchronized (members) {
            rows.replaceAll((place, r) -> node.equals(r.holder()) ? r.free(r.forced(), oldLeaseEnd) : r);
        }
    }

    private static Duration later(Duration a, Duration b) {
        return a.compareTo(b) >= 0 ? a : b;
    }
}
