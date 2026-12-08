package dev.rail8.runtime.violation;

/** A runtime class outside the copies that names the copies' cache, which only the copies may. */
public final class RuntimeNamesTheCopiesCache {
    private RuntimeNamesTheCopiesCache() {}
    public static Class<?> cache() { return dev.rail8.runtime.git.CopiesCache.class; }
}
