package dev.rail8.xslt.run;

import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceType;

/**
 * The function conversion rules to one sequence type, for code outside this package: a value converted to the declared
 * type of a variable, a parameter or a result, or the error the caller names when it cannot be.
 */
public final class Convert {

    private final Coerce coerce;

    /** Conversion to {@code type}; {@code compatible} applies XPath 1.0 compatibility mode's rules. */
    public Convert(SequenceType type, boolean compatible) { this.coerce = new Coerce(type, compatible); }

    /** Whether the conversion changes nothing and checks nothing. */
    public boolean none() { return coerce.none(); }

    public SequenceType type() { return coerce.type(); }

    /** {@code value} converted, held: error {@code code} when it cannot be. */
    public Sequence apply(Sequence value, Ctx c, String code, int at) { return c.hold(coerce.apply(value, c, code, at)); }
}
