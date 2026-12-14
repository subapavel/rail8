package dev.rail8.xslt.xml;

/** What a parse runs in: the engine's runtime, the input's limits, the meter of retained bytes and the checkpoint. */
public record ParseEnv(XmlRuntime runtime, InputLimits limits, Meter meter, Checkpoint checkpoint) { }
