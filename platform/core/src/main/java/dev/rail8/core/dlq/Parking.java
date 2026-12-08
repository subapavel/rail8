package dev.rail8.core.dlq;

import dev.rail8.api.Body;
import dev.rail8.api.Envelope;
import dev.rail8.api.Stage;
import dev.rail8.api.StepConfig;
import dev.rail8.core.node.FencedException;
import dev.rail8.core.record.Trail;
import io.vertx.core.Future;

import java.time.Clock;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The at-least-once failure path. A step's failure parks the step's input in the {@link Dlq} by reference — its body
 * persisted first, then the row —, waits for the row to be durable and surfaces as a {@link ParkedException}. A park that
 * fails, its persist included, leaves the original failure to surface with the park's failure suppressed, so a message is
 * never dropped silently.
 *
 * <p>A step's failure is any {@link Exception}, a checked one too ({@code Future.await()} rethrows a failed future's checked
 * cause as is), except an {@link InterruptedException}: a cancelled run is not parked, it is rethrown with the interrupt flag
 * restored. An interrupt during the park's own wait (the persist or the row) surfaces the original failure with the
 * {@link InterruptedException} suppressed and the interrupt flag restored: the cancelling caller still sees its interrupt,
 * and the park may still land. A {@link FencedException} is not parked either: the node's fence closed, the message's work
 * item is left to whichever node runs it next, and the failure passes through as is. An {@link Error} is never caught. The
 * worker's pipeline has no Parking — the worker parks the ingress itself, and only while the node's fence is open — so a
 * Parking never sees its own park fenced.
 *
 * <p>A failure further down the pipeline passes through untouched: the step it happened at parked it. {@link #park} parks a
 * message outside any step's run — when a work item has used up its attempts — and leaves its failure to the caller.
 *
 * @since 0.1
 */
public final class Parking {

    private final Dlq dlq;
    private final Clock clock;
    private final Map<String, String> versions;

    /** Every step's failure is parked. */
    public Parking(Dlq dlq, Clock clock, Map<String, String> versions) {
        this.dlq = Objects.requireNonNull(dlq, "dlq");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.versions = Map.copyOf(versions);
    }

    public Stage wrap(Stage stage, StepConfig step) {
        Objects.requireNonNull(stage, "stage");
        Objects.requireNonNull(step, "step");
        return (e, rest) -> {
            boolean[] handedOn = {false};
            try {
                return stage.apply(e, out -> { handedOn[0] = true; return rest.apply(out); });
            } catch (Exception failure) {   // a checked one too: await() rethrows a failed future's checked cause as is
                if (failure instanceof InterruptedException) {   // a cancelled run, not the step's failure: never parked
                    Thread.currentThread().interrupt();
                    throw failure;
                }
                if (handedOn[0] || failure instanceof FencedException) throw failure;   // a later step's failure: parked there (or deliberately not); a fenced send: never parked
                Future<Parked> durable = park(e, step, failure);
                Parked parked;
                try {
                    parked = durable.await();
                } catch (Exception parkFailure) {   // an interrupted await throws InterruptedException, sneakily, flag cleared
                    if (parkFailure instanceof InterruptedException) Thread.currentThread().interrupt();
                    failure.addSuppressed(parkFailure);
                    throw failure;
                }
                throw new ParkedException(parked, step.toString(), failure);
            }
        };
    }

    /**
     * Parks {@code e}, the input of {@code step}, for {@code failure}; completes with the row once it is durable. The row
     * refers to {@code e}'s body, so that body is made durable first — persisted in the store it lives in, under its own
     * key — and the row is written only after that completed: a DLQ row implies a durable body. A persist that fails, or
     * throws, fails the park with its cause and writes no row. A persist that succeeded tells the run's {@link Trail}, when one
     * is bound on the calling thread, that the key is durable: the trail does not persist it again.
     */
    public Future<Parked> park(Envelope e, StepConfig step, Throwable failure) {
        return park(e, step, failure, Optional.empty());
    }

    /** {@link #park(Envelope, StepConfig, Throwable)} keeping {@code partitionKey} on the row: a worker's park of a keyed item. */
    public Future<Parked> park(Envelope e, StepConfig step, Throwable failure, Optional<String> partitionKey) {
        return prepare(e, step, failure, partitionKey).compose(parked -> dlq.park(parked).map(parked));
    }

    /**
     * The row {@link #park(Envelope, StepConfig, Throwable, Optional)} would write, not written: {@code e}'s body made durable as a
     * park makes it — a persist that fails, or throws, fails this with its cause —, the run's {@link Trail} told, and the row built
     * on this Parking's clock. For a caller that writes the row together with another change, as a keyed item's stop does.
     */
    public Future<Parked> prepare(Envelope e, StepConfig step, Throwable failure, Optional<String> partitionKey) {
        Parked parked = Parked.of(e, step, failure, clock.instant(), versions, partitionKey);
        Optional<Trail> run = Trail.current();   // read here, on the run's thread: the persist answers on another
        return persist(e.body()).onSuccess(durable -> run.ifPresent(t -> t.durable(e.body().key()))).map(parked);
    }

    /** {@code body} made durable in its own store; what the store throws becomes the failed future's cause. */
    private static Future<Void> persist(Body body) {
        try {
            return body.store().persist(body.key());
        } catch (RuntimeException thrown) {
            return Future.failedFuture(thrown);
        }
    }
}
