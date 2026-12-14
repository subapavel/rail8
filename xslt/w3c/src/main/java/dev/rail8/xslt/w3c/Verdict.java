package dev.rail8.xslt.w3c;

/** What one case came to, as a report line says it. */
public enum Verdict {
    /** The candidate met the case's expected result. */
    PASS,
    /** The candidate did not. */
    FAIL,
    /** The runner could not set the case up for the candidate; the detail says what it lacks. Counted, never a pass. */
    NOT_RUN,
    /** The case's dependencies exclude the engine's profile ({@link Profile}); not counted as applicable. */
    NOT_APPLICABLE
}
