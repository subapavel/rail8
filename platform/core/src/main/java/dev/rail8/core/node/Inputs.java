package dev.rail8.core.node;

import io.vertx.core.Future;

import java.util.List;
import java.util.Objects;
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
 * free_after} is past, all measured by the store's clock.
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
     * What one tick did.
     *
     * @param released the holdings of the ticking incarnation that it had not adopted, released by their exact tokens
     * @param granted the claims granted, each under a new token
     * @since 0.1
     */
    record Tick(List<Holding> released, List<Holding> granted) {
        public Tick {
            released = List.copyOf(released);
            granted = List.copyOf(granted);
        }
    }

    /**
     * One transaction for {@code node}'s incarnation {@code epoch}: first every row it holds under a token not in {@code adopted}
     * is released (the orphan of an answer the node never took), then each of {@code claims} it may take is granted. Nothing is
     * granted once the incarnation's row is released or replaced; a claim of a row another claimant is granting at the same time
     * is skipped, never waited for.
     *
     * @param adopted the tokens the node uses: none of them is released
     */
    Future<Tick> tick(String node, long epoch, List<Claim> claims, Set<Long> adopted);

    /** Releases {@code holding} of {@code node}'s incarnation {@code epoch}: true when exactly that holding was held and is now free. */
    Future<Boolean> release(String node, long epoch, Holding holding);
}
