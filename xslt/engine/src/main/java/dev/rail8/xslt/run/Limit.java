package dev.rail8.xslt.run;

import java.io.Serial;

/**
 * A run limit was reached, or the run was cancelled: {@link #code()} names which, as the local part of a code in the
 * engine's namespace ({@code LIMIT-FUEL}, {@code LIMIT-TIME}, {@code LIMIT-IO}, {@code LIMIT-FRAMES}, {@code LIMIT-BUILT},
 * {@code LIMIT-REGEX}, {@code CANCELLED}). Nothing in the language catches it. It carries no stack trace.
 */
public final class Limit extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final String code;

    public Limit(String code, String message) {
        super(message, null, false, false);
        this.code = code;
    }

    /** The local part of the code. */
    public String code() { return code; }
}
