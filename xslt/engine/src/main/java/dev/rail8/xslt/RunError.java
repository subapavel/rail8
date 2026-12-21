package dev.rail8.xslt;

import javax.xml.namespace.QName;
import java.io.Serial;
import java.util.Optional;

/** An error raised while a program runs, of one {@link Kind}, with a detail that may carry message data. */
public final class RunError extends XmlError {

    @Serial
    private static final long serialVersionUID = 1L;

    /** What a run error is about. */
    public enum Kind {
        /**
         * A dynamic error of the specs, {@code fn:error}, a terminating message, or a static error in a binding's
         * expression.
         */
        DYNAMIC,
        /** A type error, XPTY or XTTE. */
        TYPE,
        /** An input that is not well-formed, refers to an external entity, or is over an input limit. */
        INPUT,
        /** An input that a schema finds invalid. */
        VALIDATION,
        /** A run limit was reached; the code names it. */
        LIMIT,
        /** A value computed at the run is outside what the engine is allowed to do. */
        REFUSED,
        /**
         * The engine could not get something it needs from the JVM; the stylesheet and the input are not at fault, and
         * the next run tries again.
         */
        INTERNAL
    }

    private final Kind kind;
    private final transient String detail;

    /** An error of {@code kind} with {@code code}, found at {@code where} (null when unknown), with an optional detail. */
    public RunError(Kind kind, QName code, Where where, String message, String detail) {
        super(code, where, message);
        this.kind = java.util.Objects.requireNonNull(kind, "kind");
        this.detail = detail;
    }

    /** What the error is about. */
    public Kind kind() { return kind; }

    /** More about the error, which may carry message data. */
    public Optional<String> detail() { return Optional.ofNullable(detail); }
}
