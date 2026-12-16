package dev.rail8.xslt;

import java.util.Objects;

/** The source {@link Source#stylesheet} makes. */
record StylesheetSource(String principal, Files modules, Files documents, Options options) implements Source {
    StylesheetSource {
        Objects.requireNonNull(principal, "principal");
        Objects.requireNonNull(modules, "modules");
        Objects.requireNonNull(documents, "documents");
        Objects.requireNonNull(options, "options");
    }
}
