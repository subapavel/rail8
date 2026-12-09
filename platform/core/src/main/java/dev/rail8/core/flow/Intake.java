package dev.rail8.core.flow;

import dev.rail8.api.Envelope;
import dev.rail8.api.Refused;
import dev.rail8.core.record.Snapshot;
import io.vertx.core.Future;

import java.time.Duration;
import java.util.Optional;
import java.util.function.BooleanSupplier;

/**
 * The durable save an at-least-once {@link Delivery} answers by: the ingress body made durable, the ingress snapshot recorded
 * and the work item queued for step 1 of {@code flow}. Two implementations exist: core's {@link SequentialIntake} (the body's
 * persist beside the record, then the enqueue) and the runtime's Postgres intake (all three in one transaction; saves made
 * concurrently may share a transaction as a group, each answered on its own. Just before the commit the group asks every member:
 * one whose answer was decided, or whose input no longer holds its place, fails there for good, the group rolls back, and the
 * other members run again together in call order. A failure before the commit that no member's data causes (a failed BEGIN, a
 * lost connection, a deadlock) runs the members again together once. After any other failed statement, or a second such failure
 * in a row, each member runs again alone, in call order, so a member whose data fails never fails its neighbours. A member is in
 * one transaction at a time and is never run again once its commit was sent.)
 *
 * @since 0.1
 */
public interface Intake {

    /**
     * Saves {@code arrived} — its body made durable in its own store, {@code ingress} (its payload kept) recorded, the item queued
     * for step 1 of {@code flow} under {@code partitionKey} (null: an unordered item). The future succeeds once all three are
     * durable, with the id the answer names: {@code arrived}'s own. A save that fails queues nothing, except one whose last
     * write (the enqueue, or the commit that holds it) was already sent when it failed: that item may land, an accepted
     * duplicate of at-least-once delivery. {@code abandoned} is the delivery's answer: complete once that answer is decided (the
     * save timeout's Nack, the stop's deadline). Its {@link Future#isComplete()} is asked just before that last write, and true
     * queues nothing and fails the future; an intake that groups saves asks it also when the save is taken into a
     * group and again once the group's connection came, true there failing the save with nothing sent for it; a save may also end a wait of its own
     * once it completes (an intake waiting for room for its body stops waiting, retryable, nothing saved). A save that fails
     * before the last write may already have asked it.
     *
     * <p>{@code keepInput} says whether the flow keeps its input body beyond its run (the flow's
     * {@code RecordingPolicy.keepsBody()}): an intake with body references keeps one for the ingress body only when true
     * (false: the item names the body, nothing else does); an intake without references ignores it.
     */
    default Future<String> save(Envelope arrived, Snapshot ingress, String flow, String partitionKey, boolean keepInput, Future<?> abandoned) {
        return save(arrived, ingress, flow, partitionKey, keepInput, abandoned, null);
    }

    /**
     * As {@link #save(Envelope, Snapshot, String, String, boolean, Future)}, for a message that came through an input which
     * receives on one node at a time. {@code holds} answers whether this node still holds that input under the holding the
     * message was admitted under, with its fence open. It is asked as the last step before the save's last write is sent, right
     * after {@code abandoned}; false fails the save with {@link Refused} {@code BUSY} and nothing is saved for it. Null for a
     * message of any other input: nothing is asked.
     */
    Future<String> save(Envelope arrived, Snapshot ingress, String flow, String partitionKey, boolean keepInput, Future<?> abandoned,
                        BooleanSupplier holds);

    /** The failure of a save whose input no longer holds its place at the last write: refused, the caller tries again later. */
    static Refused notHeld() {
        return new Refused(Refused.Reason.BUSY, Optional.of(Duration.ofSeconds(1)));
    }
}
