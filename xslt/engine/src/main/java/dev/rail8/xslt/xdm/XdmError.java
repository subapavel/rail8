package dev.rail8.xslt.xdm;

/**
 * An error the specifications name by a code: a static error found while an expression is read, or a dynamic or type
 * error raised by an operation on values. {@code offset} is the position in the expression's text the error was found at,
 * or -1 when it has none. The compiler and the run turn it into the public error with its place.
 */
public final class XdmError extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final transient QName code;
    private final int offset;

    public XdmError(QName code, String message, int offset) {
        super(message, null, false, false);
        this.code = code;
        this.offset = offset;
    }

    /** An error with the spec's code {@code local} in the error namespace, at no position. */
    public static XdmError of(String local, String message) { return new XdmError(QName.of(Namespaces.ERR, local), message, -1); }

    /** An error with the spec's code {@code local} in the error namespace, at {@code offset} in the expression. */
    public static XdmError at(String local, String message, int offset) {
        return new XdmError(QName.of(Namespaces.ERR, local), message, offset);
    }

    public QName code() { return code; }

    public int offset() { return offset; }
}
