package dev.rail8.xslt;

import java.io.OutputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/**
 * A run's inputs besides its principal one. Every value is the text of an XPath expression, evaluated when the run starts,
 * with no focus, under the run's limits. A value for a name the program does not declare is not used. For an XPath
 * program only the parameters are read.
 */
public final class Bindings {

    private static final Bindings NONE = new Builder().build();

    private final Map<String, String> params;
    private final String initialTemplate;
    private final String initialMode;
    private final String initialFunction;
    private final List<String> functionArgs;
    private final String initialMatchSelection;
    private final String globalContextItem;
    private final Map<String, String> templateParams;
    private final Map<String, String> tunnelParams;
    private final Map<String, List<Input>> collections;
    private final Function<String, Optional<OutputStream>> secondaryResults;
    private final long maxSecondaryBytes;

    private Bindings(Builder b) {
        this.params = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(b.params));
        this.initialTemplate = b.initialTemplate;
        this.initialMode = b.initialMode;
        this.initialFunction = b.initialFunction;
        this.functionArgs = b.functionArgs;
        this.initialMatchSelection = b.initialMatchSelection;
        this.globalContextItem = b.globalContextItem;
        this.templateParams = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(b.templateParams));
        this.tunnelParams = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(b.tunnelParams));
        this.collections = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(b.collections));
        this.secondaryResults = b.secondaryResults;
        this.maxSecondaryBytes = b.maxSecondaryBytes;
    }

    /** No bindings. */
    public static Bindings none() { return NONE; }

    public static Builder builder() { return new Builder(); }

    /** The parameters' values, by EQName: {@code Q{uri}local}, or a local name in no namespace; in the order they were bound. */
    Map<String, String> params() { return params; }

    String initialTemplate() { return initialTemplate; }

    String initialMode() { return initialMode; }

    String initialFunction() { return initialFunction; }

    List<String> functionArgs() { return functionArgs; }

    String initialMatchSelection() { return initialMatchSelection; }

    String globalContextItem() { return globalContextItem; }

    Map<String, String> templateParams() { return templateParams; }

    Map<String, String> tunnelParams() { return tunnelParams; }

    Map<String, List<Input>> collections() { return collections; }

    Function<String, Optional<OutputStream>> secondaryResults() { return secondaryResults; }

    long maxSecondaryBytes() { return maxSecondaryBytes; }

    /** Collects bindings; a later value for the same thing replaces an earlier one. */
    public static final class Builder {
        private final Map<String, String> params = new LinkedHashMap<>();
        private String initialTemplate;
        private String initialMode;
        private String initialFunction;
        private List<String> functionArgs = List.of();
        private String initialMatchSelection;
        private String globalContextItem;
        private final Map<String, String> templateParams = new LinkedHashMap<>();
        private final Map<String, String> tunnelParams = new LinkedHashMap<>();
        private final Map<String, List<Input>> collections = new LinkedHashMap<>();
        private Function<String, Optional<OutputStream>> secondaryResults;
        private long maxSecondaryBytes;

        private Builder() { }

        /** The stylesheet starts by calling the named template {@code eqName}. */
        public Builder initialTemplate(String eqName) {
            initialTemplate = Objects.requireNonNull(eqName, "eqName");
            return this;
        }

        /** The stylesheet starts in the mode {@code eqName}: {@code #default} or {@code #unnamed} allowed. */
        public Builder initialMode(String eqName) {
            initialMode = Objects.requireNonNull(eqName, "eqName");
            return this;
        }

        /** The stylesheet starts by calling the function {@code eqName} with the values of {@code argumentExpressions}. */
        public Builder initialFunction(String eqName, List<String> argumentExpressions) {
            initialFunction = Objects.requireNonNull(eqName, "eqName");
            functionArgs = List.copyOf(argumentExpressions);
            return this;
        }

        /** The items the initial mode is applied to; by default the document node of the run's input. */
        public Builder initialMatchSelection(String expression) {
            initialMatchSelection = Objects.requireNonNull(expression, "expression");
            return this;
        }

        /** The global context item; by default the document node of the run's input. */
        public Builder globalContextItem(String expression) {
            globalContextItem = Objects.requireNonNull(expression, "expression");
            return this;
        }

        /** The global parameter {@code eqName} bound to the value of {@code expression}. */
        public Builder param(String eqName, String expression) {
            params.put(Objects.requireNonNull(eqName, "eqName"), Objects.requireNonNull(expression, "expression"));
            return this;
        }

        /** A parameter of the initial template or mode, a tunnel parameter when {@code tunnel}. */
        public Builder templateParam(String eqName, String expression, boolean tunnel) {
            (tunnel ? tunnelParams : templateParams).put(Objects.requireNonNull(eqName, "eqName"),
                    Objects.requireNonNull(expression, "expression"));
            return this;
        }

        /** The documents of the collection {@code uri}; {@code ""} names the default collection. */
        public Builder collection(String uri, List<Input> documents) {
            collections.put(Objects.requireNonNull(uri, "uri"), List.copyOf(documents));
            return this;
        }

        /**
         * Where secondary results go: the stream for an absolute {@code out:} URI, or empty to refuse it; at most
         * {@code maxBytesEach} bytes each.
         */
        public Builder secondaryResults(Function<String, Optional<OutputStream>> byAbsoluteHref, long maxBytesEach) {
            secondaryResults = Objects.requireNonNull(byAbsoluteHref, "byAbsoluteHref");
            if (maxBytesEach < 0) throw new IllegalArgumentException("maxBytesEach must be 0 or more");
            maxSecondaryBytes = maxBytesEach;
            return this;
        }

        public Bindings build() { return new Bindings(this); }
    }
}
