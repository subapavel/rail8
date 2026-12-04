package dev.rail8.core.node;

import dev.rail8.api.adapter.Mode;
import io.vertx.core.Future;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * The store of the exclusive right to receive on an input that runs on one node at a time: one row per place, held by one
 * incarnation of one node — its id and its epoch in the {@link Membership} — under a token that the store never gives twice,
 * also after a row is deleted and made again. The runtime keeps it in Postgres beside the membership's rows; {@link
 * InMemoryInputs} is the in-memory one.
 *
 * <p>A holding has no lifetime of its own: it lasts until its holder releases it by its exact token, until a join of the same
 * node id stamps it free (no grant before the old incarnation's lease end), or until the holder's row in the membership is
 * released by a peer or replaced. A holder whose lease merely ran out keeps it. A row is granted to a claimant only while it is
 * not gone, the claimant runs the row's revision, the row is free or its holder is released or replaced, and its {@code
 * free_after} is past, all measured by the store's clock. Only a voluntary release hands the place on at once: after a forced
 * handoff (a stamp, or a holder released or replaced) the grant answers a {@link Grant#handoff} wait on the claimant's monotonic clock,
 * which no step of the store's clock can shorten.
 *
 * <p>A {@code CONNECTION} place is held for the life of a generation. A {@code ROUNDS} place is held for one round: it is granted
 * only while a round is due by the store's clock ({@link Round}), or a run now is pending, and released with the round's {@link
 * Result}. {@link Holdings} is the node's queue in front of these calls: one call at a time.
 *
 * @since 0.1
 */
public interface Inputs {

    /** The wait before the retry of a round that failed as the {@code failures}-th in a row (from 1): 1, 2, 4, 8, 16, then 30 s. */
    static Duration retryAfter(int failures) {
        if (failures < 1) throw new IllegalArgumentException("failures in a row: at least 1, was " + failures);
        return failures > 5 ? Duration.ofSeconds(30) : Duration.ofSeconds(1L << (failures - 1));
    }

    /**
     * A place a node runs and asks to hold.
     *
     * @param place the place: the connection's key and the input's place fields
     * @param revision the hash of the flow the node runs there: a row of another revision is not granted
     * @param mode the flow's mode there: a row of another mode is not granted
     * @param schedule for {@code ROUNDS}, the schedule the flow there runs, or null; null for {@code CONNECTION}. A store that
     *                 keeps the rows a deploy writes reads the schedule from the row; one with no such rows (a node alone) runs
     *                 the rounds by this one
     * @since 0.1
     */
    record Claim(String place, String revision, Mode mode, @Nullable Schedule schedule) {
        public Claim {
            Objects.requireNonNull(place, "place");
            Objects.requireNonNull(revision, "revision");
            if (Objects.requireNonNull(mode, "mode") == Mode.LISTENS) throw new IllegalArgumentException("a listening input is not exclusive: " + place);
            if (schedule != null && mode != Mode.ROUNDS) throw new IllegalArgumentException("only an input in rounds has a schedule: " + place);
        }

        /** A claim of {@code place} in {@code mode}, with no schedule. */
        public Claim(String place, String revision, Mode mode) {
            this(place, revision, mode, null);
        }

        /** A claim of a place held by one lasting connection. */
        public Claim(String place, String revision) {
            this(place, revision, Mode.CONNECTION);
        }
    }

    /**
     * An exclusive input as a deploy writes its row.
     *
     * @param place the place
     * @param flow the flow that runs it, {@code <package>/<flow>}
     * @param revision that flow's hash
     * @param mode {@code CONNECTION} or {@code ROUNDS}
     * @param schedule the schedule of its rounds: given exactly for {@code ROUNDS}
     * @since 0.1
     */
    record Placed(String place, String flow, String revision, Mode mode, @Nullable Schedule schedule) {
        public Placed {
            Objects.requireNonNull(place, "place");
            Objects.requireNonNull(flow, "flow");
            Objects.requireNonNull(revision, "revision");
            if (Objects.requireNonNull(mode, "mode") == Mode.LISTENS) throw new IllegalArgumentException("a listening input is not exclusive: " + place);
            if ((mode == Mode.ROUNDS) != (schedule != null)) throw new IllegalArgumentException("a schedule is given exactly for an input in rounds: " + place);
        }
    }

    /**
     * The round a grant of a {@code ROUNDS} place starts, as the store's row answered it; every instant is on the store's clock.
     *
     * @param plan the row's plan at the grant: a release writes the next slots only while it is still this one, so a schedule
     *             changed, a pause or a resume decided during the round stays
     * @param schedule the row's schedule
     * @param lastSlot the last regular slot consumed before this round
     * @param startedAt the round's start
     * @param regular whether a regular slot is due: the input is not paused and the first slot after {@code lastSlot} is at or
     *                before {@code startedAt}. A regular round consumes every slot up to its start; any other (a run now, a retry, a
     *                continuation) consumes none
     * @param runNow whether the grant consumed a pending run now; a release with no round restores it
     * @since 0.1
     */
    record Round(long plan, Schedule schedule, Instant lastSlot, Instant startedAt, boolean regular, boolean runNow) {
        public Round {
            Objects.requireNonNull(schedule, "schedule");
            Objects.requireNonNull(lastSlot, "lastSlot");
            Objects.requireNonNull(startedAt, "startedAt");
        }

        /** The round {@code schedule} starts at {@code startedAt}, after {@code lastSlot}, while the input is or is not {@code paused}. */
        public static Round of(long plan, Schedule schedule, Instant lastSlot, Instant startedAt, boolean paused, boolean runNow) {
            return new Round(plan, schedule, lastSlot, startedAt, !paused && !schedule.next(lastSlot).isAfter(startedAt), runNow);
        }

        /** The last regular slot consumed once this round ran. */
        public Instant consumed() {
            return regular ? schedule.consumed(lastSlot, startedAt) : lastSlot;
        }

        /** The first regular slot after this round. */
        public Instant nextSlot() {
            return schedule.next(consumed());
        }
    }

    /**
     * How a round ended.
     *
     * @since 0.1
     */
    enum Outcome {
        /** It returned: the next round is due at the next regular slot. */
        DONE,
        /** It ran out of time: its continuation is due at once. */
        CUT,
        /** It threw: its retry is due after a backoff, or at the next regular slot when that comes first. */
        FAILED
    }

    /**
     * The result of a round, recorded by its release.
     *
     * @param found the arrivals it admitted
     * @param delivered the arrivals its flow accepted or replied to
     * @param outcome how it ended
     * @param error what failed, scrubbed, for {@link Outcome#FAILED}; the store keeps its first 1000 characters
     * @since 0.1
     */
    record Result(long found, long delivered, Outcome outcome, @Nullable String error) {
        public Result {
            Objects.requireNonNull(outcome, "outcome");
            if (found < 0 || delivered < 0) throw new IllegalArgumentException("negative counts: found " + found + ", delivered " + delivered);
        }
    }

    /**
     * When the next round of a {@code ROUNDS} place is due, as the store reads it.
     *
     * @param place the place
     * @param in how long until its next round is due, computed by the store's clock: zero while a run now is pending or it is due
     * @param paused whether it is paused: then only a run now is granted
     * @param runNow whether a run now is pending
     * @since 0.1
     */
    record Due(String place, Duration in, boolean paused, boolean runNow) {
        public Due {
            Objects.requireNonNull(place, "place");
            Objects.requireNonNull(in, "in");
        }
    }

    /**
     * A place held by one incarnation of one node.
     *
     * @param place the place
     * @param token the holding's token: a release names it, and no other holding of any place ever carries it
     * @since 0.1
     */
    record Holding(String place, long token) {
        public Holding {
            Objects.requireNonNull(place, "place");
        }
    }

    /**
     * A holding granted, and how long its claimant waits before it uses the place.
     *
     * @param holding the holding, adopted by the claimant from the answer on
     * @param handoff zero when the place was free after a voluntary release, or never held; after a forced handoff (the last holder's
     *             row in the membership was released by a peer or replaced by a join), the old holder's fence at its longest: the
     *             claimant uses the place only once it has itself observed this long on its monotonic clock, counted from the
     *             answer. A wait not yet observed carries over to the next grant when the holding is released by a tick or stamped
     *             by a join.
     * @param round for a {@code ROUNDS} place, the round it starts; null for a {@code CONNECTION} place
     * @since 0.1
     */
    record Grant(Holding holding, Duration handoff, @Nullable Round round) {
        public Grant {
            Objects.requireNonNull(holding, "holding");
            Objects.requireNonNull(handoff, "handoff");
        }

        /** The grant of a {@code CONNECTION} place. */
        public Grant(Holding holding, Duration handoff) {
            this(holding, handoff, null);
        }
    }

    /**
     * What one tick did.
     *
     * @param released the holdings of the ticking incarnation that it had not adopted, released by their exact tokens
     * @param granted the claims granted, each under a new token
     * @param due each {@code ROUNDS} claim not granted whose row is in use, of its revision and mode: when its next round is due
     * @since 0.1
     */
    record Tick(List<Holding> released, List<Grant> granted, List<Due> due) {
        public Tick {
            released = List.copyOf(released);
            granted = List.copyOf(granted);
            due = List.copyOf(due);
        }

        /** A tick that read no {@code ROUNDS} place. */
        public Tick(List<Holding> released, List<Grant> granted) {
            this(released, granted, List.of());
        }
    }

    /**
     * One transaction for {@code node}'s incarnation {@code epoch}: first every row it holds under a token not in {@code adopted},
     * granted by an earlier attempt than this one, is released (the orphan of an answer the node never took; a run now its grant
     * consumed is pending again), then each of {@code claims} it may take is granted, then the {@code ROUNDS} claims not granted
     * are read ({@link Tick#due}). Nothing is granted once the incarnation's row is released or replaced; a row another claimant is
     * granting or releasing at the same time is skipped, never waited for. A {@code ROUNDS} claim is granted only while its run
     * now is pending, or it is not paused and its next round is due: its grant consumes the run now and starts the round.
     *
     * @param attempt the number of this call in the node's queue, higher than that of every earlier call of the incarnation: a tick
     *                that ran late never releases what a later one granted
     * @param fence the claimant's fence at its longest, half its lease: each holding granted records it, for the wait of a forced
     *              handoff after it; and the store ends the call once it has run that long
     * @param adopted the tokens the node uses: none of them is released
     */
    Future<Tick> tick(String node, long epoch, long attempt, Duration fence, List<Claim> claims, Set<Long> adopted);

    /**
     * Releases {@code holding} of {@code node}'s incarnation {@code epoch}, voluntarily: the next grant of the place waits for
     * nothing. For a {@code ROUNDS} place it ran no round: a run now its grant consumed is pending again, and nothing else changes.
     * True when exactly that holding was held and is now free.
     */
    Future<Boolean> release(String node, long epoch, Holding holding);

    /**
     * Releases {@code holding} of a {@code ROUNDS} place, granted to {@code node}'s incarnation {@code epoch} for {@code round},
     * after the round ran, voluntarily: its {@code result} and the failures in a row are recorded. While the row's plan is still the
     * round's, the round's {@link Round#consumed} slot becomes the last one, and the next round is due at the round's {@link
     * Round#nextSlot}, or earlier: at once for {@link Outcome#CUT}, and for {@link Outcome#FAILED} after 1, 2, 4, 8, 16 and then
     * 30 s, by the failures in a row. A run now requested during the round stays pending. Answers when the next round is due,
     * or empty, changing nothing, when exactly that holding was not held.
     */
    Future<Optional<Due>> release(String node, long epoch, Holding holding, Round round, Result result);

    /**
     * The start barrier of a new generation of {@code flow} at {@code revision}, in any mode: empty while it is barred, else the
     * wait, on the caller's monotonic clock from the answer, before the generation may start (zero for none). It is barred while
     * {@code place} is given and its row is missing, gone, or of another flow or revision (the deploy that names this revision
     * has not committed yet), or while a row naming {@code flow} under another revision is not gone (the same) or is held by a
     * live incarnation (the old reader still drains). Otherwise the wait is the longest fence of a holder of such a row whose
     * incarnation was released or replaced, and of a forced handoff such a row has not yet answered: that reader may still read
     * until then.
     *
     * @param place the place of the generation's exclusive input; null for a flow whose input is not exclusive
     */
    Future<Optional<Duration>> barrier(String flow, String revision, @Nullable String place);
}
