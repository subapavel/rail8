package dev.rail8.xslt;

import java.util.Map;

/** What an {@link Engine} compiles. */
public sealed interface Source permits XPathSource, StylesheetSource {

    /**
     * An XPath 3.1 expression, with the namespaces its prefixes are bound to, besides the predeclared {@code xml},
     * {@code xs}, {@code xsi}, {@code fn}, {@code map}, {@code array}, {@code math} and {@code err}; the prefix
     * {@code ""} binds the default namespace for element and type names.
     */
    static Source xpath(String text, Map<String, String> namespaces, Files documents, Options options) {
        return new XPathSource(text, namespaces, documents, options);
    }

    /**
     * An XSLT 3.0 stylesheet: its principal module is the file {@code modules} spells {@code principal}; the modules it
     * includes, imports and uses are found among {@code modules} by the absolute URI their references resolve to, the
     * principal's spelling as their base.
     */
    static Source stylesheet(String principal, Files modules, Files documents, Options options) {
        return new StylesheetSource(principal, modules, documents, options);
    }
}
