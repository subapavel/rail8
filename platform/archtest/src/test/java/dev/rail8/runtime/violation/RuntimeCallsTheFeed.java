package dev.rail8.runtime.violation;

/** A runtime class outside the node and the admin server that names the feed, which only those two may. */
public final class RuntimeCallsTheFeed {
    private RuntimeCallsTheFeed() {}
    public static Class<?> feed() { return dev.rail8.runtime.feed.Feed.class; }
}
