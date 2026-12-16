package dev.rail8.xslt;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** How a source is compiled: the limits that lower the engine's, and the values of a stylesheet's static parameters. */
public final class Options {

    private static final Options DEFAULTS = new Options(Limits.defaults(), Map.of());

    private final Limits limits;
    private final Map<String, String> staticParams;

    private Options(Limits limits, Map<String, String> staticParams) {
        this.limits = Objects.requireNonNull(limits, "limits");
        this.staticParams = staticParams;
    }

    /** The defaults: the engine's limits, lowered by none, and no static parameter set. */
    public static Options defaults() { return DEFAULTS; }

    /** The limits that lower the engine's. */
    public Limits limits() { return limits; }

    /** These options with {@code limits} lowering the engine's. */
    public Options limits(Limits limits) { return new Options(limits, staticParams); }

    /**
     * The values of a stylesheet's static parameters, by EQName ({@code Q{uri}local}, or a local name in no namespace),
     * each the text of an {@code xs:untypedAtomic} value, fixed before the static phase; in the order they were set.
     */
    public Map<String, String> staticParams() { return staticParams; }

    /** These options with {@code values} as the static parameters' values; a later one for a name replaces it. */
    public Options staticParams(Map<String, String> values) {
        Map<String, String> copy = new LinkedHashMap<>();
        values.forEach((k, v) -> copy.put(Objects.requireNonNull(k, "name"), Objects.requireNonNull(v, "value")));
        return new Options(limits, java.util.Collections.unmodifiableMap(copy));
    }
}
