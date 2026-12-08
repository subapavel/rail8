package dev.rail8.runtime.violation;

/** A class held to the rule of the working copies that names a message's envelope, the message store and the deploy's cache. */
public final class CopiesNameTheMessagePath {
    private CopiesNameTheMessagePath() {}
    public static Class<?> envelope() { return dev.rail8.api.Envelope.class; }
    public static Class<?> messages() { return dev.rail8.runtime.store.PgMessageStore.class; }
    public static Class<?> deploys() { return dev.rail8.runtime.git.GitCache.class; }
    public static Class<?> allowed() { return dev.rail8.runtime.access.Caller.class; }
}
