package dev.rail8.xslt;

import java.util.Objects;

/** How a source is compiled: the limits that lower the engine's. */
public final class Options {

    private static final Options DEFAULTS = new Options(Limits.defaults());

    private final Limits limits;

    private Options(Limits limits) {
        this.limits = Objects.requireNonNull(limits, "limits");
    }

    /** The defaults: the engine's limits, lowered by none. */
    public static Options defaults() { return DEFAULTS; }

    /** The limits that lower the engine's. */
    public Limits limits() { return limits; }

    /** These options with {@code limits} lowering the engine's. */
    public Options limits(Limits limits) { return new Options(limits); }
}
