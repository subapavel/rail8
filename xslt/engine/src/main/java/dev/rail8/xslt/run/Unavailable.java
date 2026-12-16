package dev.rail8.xslt.run;

import java.io.Serial;

/**
 * What the engine cannot evaluate: a call of a built-in function it names but does not implement yet, or, at build, a
 * value that depends on the run, which is then left to the run.
 */
public final class Unavailable extends UnsupportedOperationException {

    @Serial
    private static final long serialVersionUID = 1L;

    public Unavailable(String message) { super(message, null); }

    /** A call of {@code function}, which the engine does not implement yet. */
    static Unavailable function(String function) { return new Unavailable("the function " + function + " is not available yet"); }
}
