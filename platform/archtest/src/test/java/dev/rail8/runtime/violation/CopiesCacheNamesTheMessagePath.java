package dev.rail8.runtime.violation;

/** A class held to the rule of the copies' cache that names a message's envelope and the deploy's cache. */
public final class CopiesCacheNamesTheMessagePath {
    private CopiesCacheNamesTheMessagePath() {}
    public static Class<?> envelope() { return dev.rail8.api.Envelope.class; }
    public static Class<?> deploys() { return dev.rail8.runtime.git.GitCache.class; }
}
