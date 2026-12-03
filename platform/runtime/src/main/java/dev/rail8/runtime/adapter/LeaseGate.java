package dev.rail8.runtime.adapter;

import java.time.Instant;

/**
 * A consumer that takes messages only while the node holds its flow's lease: the lease's holder tells it how long the lease
 * it holds is valid, before it starts the consumer and on every hold after that.
 */
public interface LeaseGate {

    /** The lease this node holds is valid until {@code until}; {@link Instant#MIN} when it holds none. Never blocks. */
    void leaseUntil(Instant until);
}
