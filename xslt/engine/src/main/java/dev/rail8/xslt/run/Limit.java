package dev.rail8.xslt.run;

import java.io.Serial;

/**
 * A run limit was reached, the run was cancelled, or the engine could not get something it needs from the JVM:
 * {@link #code()} names which, as the local part of a code in the engine's namespace ({@code LIMIT-FUEL},
 * {@code LIMIT-TIME}, {@code LIMIT-IO}, {@code LIMIT-FRAMES}, {@code LIMIT-BUILT}, {@code LIMIT-REGEX}, {@code CANCELLED},
 * {@code INTERNAL}). Nothing in the language catches it. It carries no stack trace.
 */
public final class Limit extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final String code;

    public Limit(String code, String message) {
        super(message, null, false, false);
        this.code = code;
    }

    /**
     * INTERNAL: the engine could not get {@code what} from the JVM, because of {@code failure}. The message names the
     * failure's class and message and, when it has a cause, its root cause's: {@code <what>: <class>: <message>; caused by
     * <root class>: <root message>}.
     */
    public static Limit internal(String what, Throwable failure) {
        Throwable root = failure;
        while (root.getCause() != null && root.getCause() != root) root = root.getCause();
        return new Limit("INTERNAL", what + ": " + failure + (root == failure ? "" : "; caused by " + root));
    }

    /** The local part of the code. */
    public String code() { return code; }
}
