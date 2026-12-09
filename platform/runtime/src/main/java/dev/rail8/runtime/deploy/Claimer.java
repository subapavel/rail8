package dev.rail8.runtime.deploy;

import dev.rail8.api.adapter.Mode;
import dev.rail8.core.node.Inputs;
import dev.rail8.core.node.Schedule;
import org.jspecify.annotations.Nullable;

/**
 * A generation that takes a place in the node's {@link HeldConsumer.Places} and claims it at the node's ticks: one on a lasting holding
 * ({@link HeldConsumer}), or one that holds its place for one round at a time ({@link RoundsConsumer}). The node's queue
 * calls {@link #claiming} and the grants, and the deploy that opens its flow calls {@link #opened}; none of them blocks.
 */
interface Claimer {

    /** The revision it claims. */
    String revision();

    /** The mode it claims in: {@code CONNECTION} or {@code ROUNDS}. */
    Mode mode();

    /** For {@code ROUNDS}, the schedule its flow runs; null for {@code CONNECTION}. */
    default @Nullable Schedule schedule() {
        return null;
    }

    /** Whether it claims its place now: a tick lists it. */
    boolean claiming();

    /** A tick granted the place for a lasting holding; throws when it is not used, and the queue releases it. */
    void granted(Inputs.Holding holding);

    /** A tick granted the place for {@code round}; throws when it is not used, and the queue releases it with no round. */
    void granted(Inputs.Holding holding, Inputs.Round round);

    /** Its flow opened: a generation barred from its start asks its barrier again at once; nothing otherwise. */
    void opened();

    /** Why it keeps its place without taking messages, for the next generation's refusal; null when it does not. */
    @Nullable String stalled();
}
