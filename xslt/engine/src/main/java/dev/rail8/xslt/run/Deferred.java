package dev.rail8.xslt.run;

import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceIterator;

/**
 * A global variable's value computed when it is first read: a stylesheet's global variables and parameters. A reference
 * to the variable asks for {@link #value}, which computes it once in its own context.
 */
public interface Deferred extends Sequence {

    /** The value, computed on the first call; {@code c} is the context of the reference. */
    Sequence value(Ctx c);

    @Override
    default SequenceIterator iterate() { throw new IllegalStateException("a deferred value is read through value()"); }
}
