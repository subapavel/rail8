package dev.rail8.xslt.xsl;

import dev.rail8.xslt.Where;
import dev.rail8.xslt.xdm.QName;

import java.io.Serial;

/**
 * A static error in a stylesheet: its code, its message, and where it is; either a place in a module or an offset in the
 * text being read, which whoever reads that text places.
 */
public final class StaticError extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    final transient QName code;
    final transient Where where;
    final int offset;

    /** The error's code. */
    public QName code() { return code; }

    /** Where it is, or null when not known. */
    public Where where() { return where; }

    StaticError(String local, String message, int offset) {
        super(message, null, false, false);
        this.code = QName.of(Names.ERR, local);
        this.where = null;
        this.offset = offset;
    }

    StaticError(QName code, String message, Where where) {
        super(message, null, false, false);
        this.code = code;
        this.where = where;
        this.offset = -1;
    }

    StaticError(String local, String message, Where where) {
        this(QName.of(Names.ERR, local), message, where);
    }
}
