package dev.rail8.xslt;

import java.util.Map;
import java.util.Objects;

/** The source {@link Source#xpath} makes. */
record XPathSource(String text, Map<String, String> namespaces, Files documents, Options options) implements Source {
    XPathSource {
        Objects.requireNonNull(text, "text");
        namespaces = Map.copyOf(namespaces);
        Objects.requireNonNull(documents, "documents");
        Objects.requireNonNull(options, "options");
    }
}
