package dev.rail8.xslt.types;

import java.io.Serial;

/**
 * A rule of XML Schema that a type, a facet or a literal breaks. {@link #code()} is the rule's name as the specification
 * of the version in use writes it, such as {@code cvc-pattern-valid} or {@code maxInclusive-valid-restriction};
 * {@link #where()} is the {@link Facet#where()} of the facet at fault, or -1 when no single facet is. The message never
 * quotes the literal or the facet's value.
 */
public final class TypeProblem extends Exception {

    @Serial
    private static final long serialVersionUID = 1L;

    private final String code;
    private final int where;

    TypeProblem(String code, int where, String message) {
        this(code, where, message, null);
    }

    /** A problem whose cause is the error reading a literal gave. */
    TypeProblem(String code, int where, String message, Throwable cause) {
        super(message, cause, false, false);
        this.code = code;
        this.where = where;
    }

    /** The name of the rule that is broken. */
    public String code() { return code; }

    /** The facet at fault, as the caller numbered it; -1 when none. */
    public int where() { return where; }
}
