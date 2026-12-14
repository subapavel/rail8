package dev.rail8.xslt.regex;

/** The run's fuel, deadline and interrupt, as one call. The interpreter implements it. */
@FunctionalInterface
public interface Meter {

    /**
     * Charges units of fuel. Throws the run's LIMIT error when the fuel is spent, the deadline has passed or the thread
     * is interrupted; returns normally otherwise.
     */
    void charge(long units);
}
