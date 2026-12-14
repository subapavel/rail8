package dev.rail8.xslt;

import java.util.Map;

/** What an {@link Engine} compiles. */
public sealed interface Source permits XPathSource {

    /**
     * An XPath 3.1 expression, with the namespaces its prefixes are bound to, besides the predeclared {@code xml},
     * {@code xs}, {@code xsi}, {@code fn}, {@code map}, {@code array}, {@code math} and {@code err}; the prefix
     * {@code ""} binds the default namespace for element and type names.
     */
    static Source xpath(String text, Map<String, String> namespaces, Files documents, Options options) {
        return new XPathSource(text, namespaces, documents, options);
    }
}
