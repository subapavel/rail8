package dev.rail8.xslt.regex;

import java.io.Serial;

/** A pattern, its flags or a replacement string that cannot be used. The caller maps it to its error code. */
public final class RegexError extends Exception {

    @Serial
    private static final long serialVersionUID = 1L;

    /** What is wrong. */
    public enum Kind {
        /** The pattern is not in the dialect. */
        SYNTAX,
        /** A flag other than {@code s m i x q}, or any flag in an XSD dialect. */
        FLAGS,
        /** The replacement string of {@code fn:replace} is wrong. */
        REPLACEMENT,
        /** The pattern passes {@code patternBytes}, {@code nesting} or {@code programBytes}. */
        LIMIT
    }

    private final Kind kind;
    private final int offset;

    RegexError(Kind kind, String message, int offset) {
        super(message, null, false, false);
        this.kind = kind;
        this.offset = offset;
    }

    public Kind kind() { return kind; }

    /** The index into the pattern or replacement, in UTF-16 units; -1 when none applies. */
    public int offset() { return offset; }
}
