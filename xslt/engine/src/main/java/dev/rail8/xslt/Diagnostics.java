package dev.rail8.xslt;

import javax.xml.namespace.QName;

/** Where a run's messages, warnings and refusals go. */
public interface Diagnostics {

    /** An {@code xsl:message}, its text, and whether it ends the run. */
    void message(Where where, String text, boolean terminate);

    /** A warning with its code. */
    void warning(Where where, QName code, String text);

    /** Something the engine was asked to do and refused, by kind. */
    void refused(Where where, String kind);

    /** Diagnostics that keep nothing. */
    static Diagnostics discard() {
        return new Diagnostics() {
            @Override public void message(Where where, String text, boolean terminate) { }

            @Override public void warning(Where where, QName code, String text) { }

            @Override public void refused(Where where, String kind) { }
        };
    }
}
