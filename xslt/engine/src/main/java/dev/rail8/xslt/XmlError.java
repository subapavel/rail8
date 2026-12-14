package dev.rail8.xslt;

import javax.xml.namespace.QName;
import java.io.Serial;
import java.util.Optional;

/**
 * An error the engine raises: its code, the spec's in {@code Q{http://www.w3.org/2005/xqt-errors}} or the engine's own in
 * {@code Q{urn:rail8:xslt}}, and where it was found when that is known. The message never carries message data.
 */
public abstract sealed class XmlError extends RuntimeException permits BuildError, RunError {

    @Serial
    private static final long serialVersionUID = 1L;

    /** The namespace of the engine's own codes. */
    public static final String ENGINE_CODES = "urn:rail8:xslt";

    private final QName code;
    private final transient Where where;

    XmlError(QName code, Where where, String message) {
        super(code + (where == null ? "" : " at " + where) + ": " + message, null, false, false);
        this.code = code;
        this.where = where;
    }

    /** The error's code. */
    public QName code() { return code; }

    /** Where it was found. */
    public Optional<Where> where() { return Optional.ofNullable(where); }
}
