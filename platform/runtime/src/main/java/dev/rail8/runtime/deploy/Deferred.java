package dev.rail8.runtime.deploy;

/**
 * A consumer whose intake may wait for the opening of its flow: started while its flow is shut, it takes in nothing — it asks
 * no lease, starts no inner consumer and reads nothing — until {@link #enable}.
 */
interface Deferred {

    /** Opens the intake, once; later calls, and calls after the consumer stopped, do nothing. Never throws. */
    void enable();
}
