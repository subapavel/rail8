package dev.rail8.core.flow;

import dev.rail8.api.Deadline;
import dev.rail8.api.Envelope;
import dev.rail8.api.adapter.Use;
import io.vertx.core.Future;

/**
 * A producer that runs an adapter's send part. A send step hands each of its sends the step's {@link Use}, built once at the
 * flow's build ({@link StepUse}), where it hands any other producer the step's {@code Call}. It answers as that producer does.
 *
 * @since 0.5
 */
public interface UseProducer {

    /** One send of {@code e} with no message bound: the send's deadline is the producer's own. */
    Future<Envelope> send(Envelope e, Use use);

    /** One send of {@code e} with {@code d} the time left until its deadline, re-read at each {@code remaining()}. */
    Future<Envelope> send(Envelope e, Use use, Deadline d);
}
