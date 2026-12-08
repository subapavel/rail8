package dev.rail8.runtime.violation;

/** A runtime class outside the node and the admin server that names the working copies, which only those two may. */
public final class RuntimeNamesTheCopies {
    private RuntimeNamesTheCopies() {}
    public static Class<?> copies() { return dev.rail8.runtime.copies.Copies.class; }
}
