package dev.rail8.xslt;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * How a source is compiled: the limits that lower the engine's, the values of a stylesheet's static parameters, and
 * whether its {@code xsl:assert} instructions are checked.
 */
public final class Options {

    private static final Options DEFAULTS = new Options(Limits.defaults(), Map.of(), false);

    private final Limits limits;
    private final Map<String, String> staticParams;
    private final boolean assertions;

    private Options(Limits limits, Map<String, String> staticParams, boolean assertions) {
        this.limits = Objects.requireNonNull(limits, "limits");
        this.staticParams = staticParams;
        this.assertions = assertions;
    }

    /** The defaults: the engine's limits, lowered by none, no static parameter set, and assertions not checked. */
    public static Options defaults() { return DEFAULTS; }

    /** The limits that lower the engine's. */
    public Limits limits() { return limits; }

    /** These options with {@code limits} lowering the engine's. */
    public Options limits(Limits limits) { return new Options(limits, staticParams, assertions); }

    /**
     * The values of a stylesheet's static parameters, by EQName ({@code Q{uri}local}, or a local name in no namespace),
     * each the text of an XPath expression evaluated once before the static phase, with no context item and the
     * standard prefixes; in the order they were set.
     */
    public Map<String, String> staticParams() { return staticParams; }

    /** These options with {@code expressions} giving the static parameters' values; a later one for a name replaces it. */
    public Options staticParams(Map<String, String> expressions) {
        Map<String, String> copy = new LinkedHashMap<>();
        expressions.forEach((k, v) -> copy.put(Objects.requireNonNull(k, "name"), Objects.requireNonNull(v, "expression")));
        return new Options(limits, java.util.Collections.unmodifiableMap(copy), assertions);
    }

    /** Whether the stylesheet's {@code xsl:assert} instructions are checked; when not, each does nothing. */
    public boolean assertions() { return assertions; }

    /** These options with the stylesheet's {@code xsl:assert} instructions checked when {@code checked}. */
    public Options assertions(boolean checked) { return new Options(limits, staticParams, checked); }
}
