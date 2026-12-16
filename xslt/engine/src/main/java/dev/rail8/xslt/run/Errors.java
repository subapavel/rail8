package dev.rail8.xslt.run;

import dev.rail8.xslt.xdm.XdmError;

/** The errors code raises, at the offset of the construct that raises them. */
public final class Errors {

    private Errors() { }

    /** A dynamic error of the specs. */
    public static XdmError dynamic(String code, String message, int at) { return XdmError.at(code, message, at); }

    /** A type error of the specs. */
    public static XdmError type(String code, String message, int at) { return XdmError.at(code, message, at); }

    /** XPDY0002: the focus is absent. */
    public static XdmError noFocus(int at) { return XdmError.at("XPDY0002", "the context item is absent", at); }

    /** {@code e} placed at {@code at} when it has no place yet. */
    public static XdmError placed(XdmError e, int at) {
        return e.offset() >= 0 || at < 0 ? e : new XdmError(e.code(), e.getMessage(), at);
    }
}
