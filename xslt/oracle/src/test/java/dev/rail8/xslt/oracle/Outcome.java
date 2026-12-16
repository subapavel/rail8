package dev.rail8.xslt.oracle;

/**
 * What one side gave for a case: the canonical text of its result, the code of the error it raised, or its statement
 * that it cannot run the case yet. Two sides agree on a case when both give the same text or the same code.
 */
public sealed interface Outcome {

    /**
     * A result, as text: for an expression, its value in canonical form, its effective boolean value and its first string
     * values, each of the three either text or the code of the error it raised; for a stylesheet, its serialized bytes.
     */
    record Value(String text) implements Outcome { }

    /** An error, by its code as an EQName, {@code Q{uri}local}. */
    record Raised(String code) implements Outcome { }

    /** The side does not do what the case needs yet: the case is not compared. */
    record Cannot(String why) implements Outcome { }

    /** Whether {@code a} and {@code b} are the same result or the same error. */
    static boolean agree(Outcome a, Outcome b) {
        return a.equals(b);
    }
}
