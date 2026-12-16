package dev.rail8.xslt;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * A run's inputs besides its principal one: the values of the program's parameters, each as the text of an XPath
 * expression, evaluated when the run starts, with no focus, under the run's limits. A value for a name the program does
 * not declare is not used.
 */
public final class Bindings {

    private static final Bindings NONE = new Bindings(Map.of());

    private final Map<String, String> params;

    private Bindings(Map<String, String> params) {
        this.params = params;
    }

    /** No bindings. */
    public static Bindings none() { return NONE; }

    public static Builder builder() { return new Builder(); }

    /** The parameters' values, by EQName: {@code Q{uri}local}, or a local name in no namespace; in the order they were bound. */
    Map<String, String> params() { return params; }

    /** Collects bindings. */
    public static final class Builder {
        private final Map<String, String> params = new LinkedHashMap<>();

        private Builder() { }

        /** The parameter {@code eqName} bound to the value of the XPath {@code expression}; a later one replaces it. */
        public Builder param(String eqName, String expression) {
            params.put(Objects.requireNonNull(eqName, "eqName"), Objects.requireNonNull(expression, "expression"));
            return this;
        }

        public Bindings build() { return new Bindings(java.util.Collections.unmodifiableMap(new LinkedHashMap<>(params))); }
    }
}
