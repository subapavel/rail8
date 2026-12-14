package dev.rail8.xslt.regex;

/** The run's fuel, deadline and interrupt, as one call. The interpreter implements it. */
@FunctionalInterface
public interface Meter {

    /**
     * Charges units of fuel, 0 or more. Throws the run's LIMIT error when the fuel is spent, the deadline has passed or
     * the thread is interrupted; returns normally otherwise. A call with 0 charges nothing and throws only for the
     * deadline or the interrupt.
     */
    void charge(long units);
}
