package dev.rail8.core.node;

import io.vertx.core.Future;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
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
 * <p>These calls hold a {@code CONNECTION} place, whose holding lasts the life of a generation. {@link Holdings} is the node's
 * queue in front of them: one call at a time.
 *
 * @since 0.1
 */
public interface Inputs {

    /**
     * A place a node runs and asks to hold.
     *
     * @param place the place: the connection's key and the input's place fields
     * @param revision the hash of the flow the node runs there: a row of another revision is not granted
     * @since 0.1
     */
    record Claim(String place, String revision) {
        public Claim {
            Objects.requireNonNull(place, "place");
            Objects.requireNonNull(revision, "revision");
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
     * @since 0.1
     */
    record Grant(Holding holding, Duration handoff) {
        public Grant {
            Objects.requireNonNull(holding, "holding");
            Objects.requireNonNull(handoff, "handoff");
        }
    }

    /**
     * What one tick did.
     *
     * @param released the holdings of the ticking incarnation that it had not adopted, released by their exact tokens
     * @param granted the claims granted, each under a new token
     * @since 0.1
     */
    record Tick(List<Holding> released, List<Grant> granted) {
        public Tick {
            released = List.copyOf(released);
            granted = List.copyOf(granted);
        }
    }

    /**
     * One transaction for {@code node}'s incarnation {@code epoch}: first every row it holds under a token not in {@code adopted},
     * granted by an earlier attempt than this one, is released (the orphan of an answer the node never took), then each of
     * {@code claims} it may take is granted. Nothing is granted once the incarnation's row is released or replaced; a row another
     * claimant is granting or releasing at the same time is skipped, never waited for.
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
     * nothing. True when exactly that holding was held and is now free.
     */
    Future<Boolean> release(String node, long epoch, Holding holding);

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
